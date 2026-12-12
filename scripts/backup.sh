#!/usr/bin/env bash
# 知微数据备份。
#
# 源数据（必须备份，丢了无法恢复）：MySQL 业务库、MinIO 对象（文档原文件、解析全文、导出报表）、
#   Nacos 配置（三个环境命名空间里的配置，上线后以控制台里改过的为准，仓库里只有初始版本）。
# 派生数据（可以从源数据重建，默认不备份）：Elasticsearch 全文索引（后台"全量重建索引"）、
#   Milvus 向量索引（docker exec zhiwei-ai python -m app.rechunk 从 MinIO 原文重建）、Redis（缓存、短期标记、布隆过滤器，启动时自动重建）。
#
# 用法：
#   bash scripts/backup.sh          # 备份 MySQL + MinIO + Nacos 配置
#   bash scripts/backup.sh --all    # 另外备份 Milvus / etcd / ES / Redis 数据卷（会短暂停止 Milvus 与 etcd）
#
# 密码：优先取同名环境变量，其次读项目根目录的 .env（start.sh 首次部署时生成的随机密码就在这里）。
# 输出：backups/<时间戳>/，默认保留最近 7 份。恢复步骤见 docs/deployment.md 的"备份与恢复"。
# 任何一步失败：打印原因、删除这次不完整的备份目录、退出码非 0——不会留下一个"看起来像备份"的空文件。
set -euo pipefail

cd "$(dirname "$0")/.."
ROOT="$(pwd)"
STAMP="$(date +%Y%m%d-%H%M%S)"
OUT="backups/${STAMP}"
KEEP="${KEEP:-7}"
mkdir -p "${OUT}"

# Git Bash 下 docker 的 -v 需要 Windows 路径，并关闭 MSYS 的路径改写
if command -v cygpath >/dev/null 2>&1; then
  HOST_OUT="$(cygpath -w "${ROOT}/${OUT}")"
  export MSYS_NO_PATHCONV=1
else
  HOST_OUT="${ROOT}/${OUT}"
fi

log() { printf '[%s] %s\n' "$(date +%H:%M:%S)" "$*"; }

# .env 是 docker compose 的格式（值可以含空格、不加引号），不能当 shell 脚本 source，只取需要的键
env_or() {
  local name="$1" default="$2" value="${!1:-}"
  if [ -z "$value" ] && [ -f .env ]; then
    value=$(sed -n "s/^${name}=//p" .env | tail -n1 | tr -d '\r')
  fi
  printf '%s' "${value:-$default}"
}
MYSQL_PASSWORD="$(env_or MYSQL_PASSWORD zhiwei123)"
REDIS_PASSWORD="$(env_or REDIS_PASSWORD zhiwei123)"

# 失败时删掉不完整的备份目录；--all 期间停掉的 Milvus 也要拉起来
MILVUS_STOPPED=0
on_exit() {
  local status=$?
  if [ "$MILVUS_STOPPED" = 1 ]; then
    docker start zhiwei-milvus-etcd zhiwei-milvus >/dev/null || true
  fi
  if [ "$status" != 0 ]; then
    log "ERROR: 备份失败（退出码 ${status}），已删除不完整的 ${OUT}；原因见上方输出"
    rm -rf "${OUT}"
  fi
}
trap on_exit EXIT

# MySQL：--single-transaction 在 InnoDB 上拿一致性快照，不锁表，备份期间业务照常读写
log "MySQL -> ${OUT}/mysql-zhiwei_agent.sql.gz"
# 密码经 MYSQL_PWD 传进容器，不出现在命令行（ps 看不到，也没有"命令行带密码不安全"的告警）；错误输出保留，失败原因直接可见
docker exec -e MYSQL_PWD="${MYSQL_PASSWORD}" zhiwei-mysql mysqldump -uroot --single-transaction --routines --triggers \
  --set-gtid-purged=OFF --default-character-set=utf8mb4 zhiwei_agent | gzip > "${OUT}/mysql-zhiwei_agent.sql.gz"

# 数据卷打包：用一次性的 alpine 容器只读挂载卷，不需要进入业务容器
backup_volume() {
  local volume="$1" file="$2"
  log "volume ${volume} -> ${OUT}/${file}"
  docker run --rm -v "${volume}:/data:ro" -v "${HOST_OUT}:/backup" alpine:3.20 \
    tar czf "/backup/${file}" -C /data .
}

# MinIO 对象是一个个独立文件，在线打包即可（备份期间新写入的对象可能不在本次备份里）
backup_volume zhiwei_minio-data minio-data.tgz

# Nacos 配置：用 Nacos 自带的导出接口按命名空间导出 zip（与控制台"导出"相同），在线导出不停机。
# 在 Nacos 容器里调用，避开宿主机 curl 的路径与编码差异
for ns in zhiwei-dev zhiwei-test zhiwei-prod; do
  log "Nacos ${ns} -> ${OUT}/nacos-${ns}.zip"
  docker exec zhiwei-nacos curl -fsS \
    "http://localhost:8848/nacos/v1/cs/configs?export=true&tenant=${ns}&group=&appName=&ids=&dataId=" \
    > "${OUT}/nacos-${ns}.zip"
done

if [[ "${1:-}" == "--all" ]]; then
  # Milvus 与 etcd 的元数据必须一致：停机打包，几秒钟后自动拉起
  log "stopping milvus / milvus-etcd for a consistent snapshot"
  docker stop zhiwei-milvus zhiwei-milvus-etcd >/dev/null
  MILVUS_STOPPED=1
  backup_volume zhiwei_milvus-etcd-data milvus-etcd-data.tgz
  backup_volume zhiwei_milvus-data milvus-data.tgz
  docker start zhiwei-milvus-etcd zhiwei-milvus >/dev/null
  MILVUS_STOPPED=0
  log "milvus restarted"
  # Redis 先触发一次 AOF 重写，让磁盘上的文件是最新的（密码经 REDISCLI_AUTH 传入）
  docker exec -e REDISCLI_AUTH="${REDIS_PASSWORD}" zhiwei-redis redis-cli bgrewriteaof >/dev/null || true
  sleep 2
  backup_volume zhiwei_redis-data redis-data.tgz
  backup_volume zhiwei_es-data es-data.tgz
fi

# 校验：压缩包能完整解开，SQL 末尾有 mysqldump 的结束标记
gzip -t "${OUT}/mysql-zhiwei_agent.sql.gz"
if ! gzip -dc "${OUT}/mysql-zhiwei_agent.sql.gz" | tail -n 1 | grep -q "Dump completed"; then
  log "ERROR: mysql dump looks truncated"
  exit 1
fi
for f in "${OUT}"/*.tgz; do gzip -t "$f"; done
# Nacos 导出至少要有一份配置（命名空间不存在时导出的是空包）；zip 里文件名是明文，不依赖 unzip 命令
for f in "${OUT}"/nacos-*.zip; do
  if ! grep -aq "DEFAULT_GROUP/.*\.yaml" "$f"; then
    log "ERROR: $f 里没有任何配置，先确认 Nacos 正常、配置已导入（sh deploy/nacos/import.sh）"
    exit 1
  fi
done

log "done: $(du -sh "${OUT}" | cut -f1) in ${OUT}"

# 只保留最近 KEEP 份
ls -1d backups/*/ 2>/dev/null | sort | head -n -"${KEEP}" | while read -r old; do
  log "pruning ${old}"
  rm -rf "${old}"
done
