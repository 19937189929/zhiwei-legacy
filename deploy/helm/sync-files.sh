#!/usr/bin/env bash
# 把 Helm Chart 需要的配置文件从 deploy/ 同步进 deploy/helm/zhiwei/files/。
#
# 为什么是复制：Helm 只能读 Chart 目录里的文件（.Files.Get），而这些 SQL / 配置的唯一来源在 deploy/ 下，
# compose 直接挂载它们。符号链接在 Windows 克隆后会变成普通文本文件，所以用复制 + CI 校验：
#   bash deploy/helm/sync-files.sh          同步
#   bash deploy/helm/sync-files.sh --check  只检查是否一致（CI 用），不一致时退出码 1
set -euo pipefail
cd "$(dirname "$0")/../.."

CHART=deploy/helm/zhiwei/files
PAIRS=(
  "deploy/mysql/init:$CHART/mysql/init"
  "deploy/mysql/upgrade:$CHART/mysql/upgrade"
  "deploy/milvus/user.yaml:$CHART/milvus/user.yaml"
  "deploy/nginx/default.conf.template:$CHART/nginx/default.conf.template"
  "deploy/nacos:$CHART/nacos"
)

if [ "${1:-}" = "--check" ]; then
  status=0
  for pair in "${PAIRS[@]}"; do
    src=${pair%%:*}; dst=${pair#*:}
    if ! diff -r "$src" "$dst" >/dev/null 2>&1; then
      echo "不一致：$src 与 $dst，请执行 bash deploy/helm/sync-files.sh"
      status=1
    fi
  done
  exit $status
fi

for pair in "${PAIRS[@]}"; do
  src=${pair%%:*}; dst=${pair#*:}
  rm -rf "$dst"
  mkdir -p "$(dirname "$dst")"
  cp -r "$src" "$dst"
  echo "synced $src -> $dst"
done
