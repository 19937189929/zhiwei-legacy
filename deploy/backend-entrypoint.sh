#!/bin/sh
# Java 服务的启动入口（deploy/backend.Dockerfile 的 ENTRYPOINT）。
#
# 链路追踪是可选的：只有设置了 SW_AGENT_COLLECTOR_BACKEND_SERVICES（./start.sh --trace 会设置）且
# /skywalking 下有 agent（由 compose 的 skywalking-agent 一次性任务下载到数据卷）时才挂 -javaagent，
# 否则和以前完全一样地启动。agent 的其余配置直接读环境变量（SW_AGENT_NAME、SW_LOGGING_DIR 等）。
#
# -DJM.LOG.PATH：Nacos 3 客户端默认把日志写到 ${user.home}/logs/nacos，系统用户 zhiwei 没有 home 目录，
# 建目录失败会让 Spring Boot 的日志系统初始化报错、服务起不来，所以固定指到已授权的 /app/logs。
# -DJM.SNAPSHOT.PATH：Nacos 客户端的本地快照（配置快照、服务列表缓存）默认也在 ${user.home} 下，写不进去时
# Nacos 短暂不可用就拿不到配置、启动失败；有快照时用上次的配置照常启动。目录按服务名分开（多个服务共用一个数据卷时
# 不会互相覆盖），compose 把 /app/snapshot 挂成数据卷、Helm 挂成 emptyDir，重建容器 / 容器重启后快照还在。
set -e

opts="-DJM.LOG.PATH=/app/logs -DJM.SNAPSHOT.PATH=/app/snapshot/${APP_NAME:-app} ${JAVA_OPTS:-}"
if [ -n "${SW_AGENT_COLLECTOR_BACKEND_SERVICES:-}" ] && [ -f /skywalking/skywalking-agent.jar ]; then
  # 服务名默认取模块名（如 zhiwei-chat），与 Nacos 里的服务名一致
  export SW_AGENT_NAME="${SW_AGENT_NAME:-$APP_NAME}"
  # agent 目录以只读方式挂载，日志写到可写的 /app/logs
  export SW_LOGGING_DIR="${SW_LOGGING_DIR:-/app/logs/skywalking}"
  opts="$opts -javaagent:/skywalking/skywalking-agent.jar"
  echo "SkyWalking agent enabled: service=$SW_AGENT_NAME collector=$SW_AGENT_COLLECTOR_BACKEND_SERVICES"
fi

# exec 让 JVM 成为 1 号进程，docker stop 的 SIGTERM 直接送达 JVM，Spring 才能优雅停机
# shellcheck disable=SC2086
exec java $opts -jar /app/app.jar
