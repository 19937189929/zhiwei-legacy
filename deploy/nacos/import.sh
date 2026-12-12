#!/bin/sh
# 把 deploy/nacos/<环境>/ 下的配置发布到 Nacos 的对应命名空间；命名空间不存在时先创建。
#
#   sh deploy/nacos/import.sh                三套环境（dev / test / prod）全部导入
#   sh deploy/nacos/import.sh dev            只导入开发环境
#   FORCE=1 sh deploy/nacos/import.sh prod   用仓库里的版本覆盖已有配置（Nacos 保留历史版本，可在控制台回滚）
#
# 默认**跳过已存在的配置**：仓库里的文件只是初始版本，上线后以 Nacos 控制台里的为准，
# 每次部署都覆盖会把运维在控制台里做的修改冲掉。docker compose 的 nacos-init 任务与 Helm 的 Job 都用默认模式。
#
# 环境变量：
#   NACOS_ADDR       Nacos 地址，host:port（默认 127.0.0.1:8848）
#   NACOS_USERNAME   Nacos 开启鉴权时的账号 / 密码（未开启留空）
#   NACOS_PASSWORD
#   NACOS_CONFIG_DIR 配置目录（默认本脚本所在目录）
#   FORCE=1          覆盖已存在的配置
set -eu

NACOS="http://${NACOS_ADDR:-127.0.0.1:8848}/nacos"
DIR="${NACOS_CONFIG_DIR:-$(cd "$(dirname "$0")" && pwd)}"
GROUP=DEFAULT_GROUP
ENVS="${*:-dev test prod}"

log() { printf '[nacos-init] %s\n' "$*"; }

# Nacos 刚启动时控制台接口还不可用：最多等 3 分钟
i=0
until curl -fsS "${NACOS}/v1/console/health/readiness" >/dev/null 2>&1; do
  i=$((i + 1))
  [ "$i" -ge 90 ] && { log "Nacos ${NACOS} 3 分钟内没有就绪，放弃"; exit 1; }
  sleep 2
done

# 开启鉴权时先登录拿 accessToken，之后每个请求都带上
TOKEN=""
if [ -n "${NACOS_USERNAME:-}" ]; then
  TOKEN=$(curl -fsS -X POST "${NACOS}/v1/auth/login" \
    --data-urlencode "username=${NACOS_USERNAME}" --data-urlencode "password=${NACOS_PASSWORD:-}" \
    | sed -n 's/.*"accessToken":"\([^"]*\)".*/\1/p')
  [ -n "$TOKEN" ] || { log "Nacos 登录失败，检查 NACOS_USERNAME / NACOS_PASSWORD"; exit 1; }
fi
auth() { [ -n "$TOKEN" ] && printf 'accessToken=%s&' "$TOKEN"; return 0; }

# 没配账号但 Nacos 开了鉴权：所有接口都回 403。先探一次，给出能照着做的提示，而不是一句 curl 的 403
if [ -z "$TOKEN" ]; then
  # 用配置接口探测：2.3.x 的命名空间列表不校验鉴权，读配置才会 403
  probe=$(curl -s -o /dev/null -w '%{http_code}' "${NACOS}/v1/cs/configs?dataId=__probe__&group=DEFAULT_GROUP")
  if [ "$probe" = 403 ] || [ "$probe" = 401 ]; then
    log "Nacos ${NACOS} 开启了鉴权：请设置 NACOS_USERNAME / NACOS_PASSWORD 后重试"
    exit 1
  fi
fi

env_label() {
  case "$1" in
    dev) echo "开发环境" ;; test) echo "测试环境" ;; prod) echo "生产环境" ;; *) echo "$1" ;;
  esac
}

ensure_namespace() {
  ns="zhiwei-$1"
  if curl -fsS "${NACOS}/v1/console/namespaces?$(auth)" | grep -q "\"namespace\":\"${ns}\""; then
    return 0
  fi
  curl -fsS -X POST "${NACOS}/v1/console/namespaces?$(auth)" \
    --data-urlencode "customNamespaceId=${ns}" \
    --data-urlencode "namespaceName=$(env_label "$1")" \
    --data-urlencode "namespaceDesc=知微 $(env_label "$1")（${ns}）" >/dev/null
  log "创建命名空间 ${ns}（$(env_label "$1")）"
}

created=0; skipped=0
for env in $ENVS; do
  [ -d "${DIR}/${env}" ] || { log "没有 ${DIR}/${env} 目录，可选：dev test prod"; exit 1; }
  ensure_namespace "$env"
  ns="zhiwei-${env}"
  for file in "${DIR}/${env}"/*.yaml; do
    [ -e "$file" ] || continue
    data_id=$(basename "$file")
    # Windows 的 Git Bash 里 curl 是原生 Windows 程序，读不了 /d/... 这样的路径，换成 D:\... 形式
    upload="$file"
    command -v cygpath >/dev/null 2>&1 && upload=$(cygpath -w "$file")
    code=$(curl -s -o /dev/null -w '%{http_code}' \
      "${NACOS}/v1/cs/configs?$(auth)dataId=${data_id}&group=${GROUP}&tenant=${ns}")
    if [ "$code" = 200 ] && [ "${FORCE:-0}" != 1 ]; then
      skipped=$((skipped + 1))
      continue
    fi
    result=$(curl -fsS -X POST "${NACOS}/v1/cs/configs?$(auth)" \
      --data-urlencode "dataId=${data_id}" \
      --data-urlencode "group=${GROUP}" \
      --data-urlencode "tenant=${ns}" \
      --data-urlencode "type=yaml" \
      --data-urlencode "content@${upload}")
    [ "$result" = true ] || { log "发布 ${ns}/${data_id} 失败：${result}"; exit 1; }
    created=$((created + 1))
    log "发布 ${ns}/${data_id}"
  done
done
log "完成：发布 ${created} 份，已存在跳过 ${skipped} 份（FORCE=1 可覆盖）"
