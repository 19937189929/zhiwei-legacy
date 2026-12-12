#!/bin/bash
# 容器首次初始化时，在 01-schema.sql 之后按编号执行全部升级脚本。
#
# 为什么这样做：01-schema.sql 是最早的基线，后续每一轮的表结构变化都写成可重复执行的升级脚本
# （先判断列 / 索引 / 表是否存在）。新环境"基线 + 全部升级"与老环境"逐个升级"得到同一份结构，
# 不需要同时维护一份越来越大的完整建表脚本，也就不会出现两边不一致。
#
# MySQL 官方镜像只在数据目录为空（第一次启动）时执行 /docker-entrypoint-initdb.d 下的脚本；
# 升级脚本目录由 docker-compose 挂载到 /docker-entrypoint-upgrade。
set -euo pipefail

for script in /docker-entrypoint-upgrade/*.sql; do
  [ -e "$script" ] || continue
  echo "[zhiwei-init] applying $(basename "$script")"
  mysql --protocol=socket -uroot -p"${MYSQL_ROOT_PASSWORD}" --default-character-set=utf8mb4 < "$script"
done
