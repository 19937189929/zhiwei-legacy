#!/bin/sh
# 下载 SkyWalking Java agent 到 /skywalking（compose 的 skywalking-agent 一次性任务执行，目录是数据卷）。
#
# 已经下载过同一版本时直接退出，所以只有第一次 ./start.sh --trace 需要联网（约 46MB）。
# 依次尝试国内镜像与 Apache 官方地址；都失败时可以用 SKYWALKING_AGENT_URL 指定一个能访问的地址。
#
# 除了默认插件，再启用几个可选插件与引导插件：网关（Spring Cloud Gateway / WebFlux）、Spring MVC 6+ 注解、MyBatis，
# 否则网关这一跳和 SQL 调用在链路里看不到。
# 没有启用 trace-ignore（忽略健康检查）：实测被忽略请求里跨线程的后续操作会变成大量孤儿链路，
# 连业务请求的链路也被拆散；健康检查产生的链路在界面里按服务 / 端点筛选即可（见运维手册）。
set -eu

VERSION="${SKYWALKING_AGENT_VERSION:-9.8.0}"
PLUGINS="spring-cloud-gateway-4.x spring-webflux-6.x springmvc-annotation-6.x mybatis-3.x"
# 跨线程传递链路上下文：Feign 调用跑在熔断器的线程池里、请求跑在虚拟线程上，不启用的话
# 对话服务调知识服务 / 账号服务的那一段会断成单独的链路
BOOTSTRAP="jdk-threadpool jdk-virtual-thread-executor"
# 改了插件或忽略规则文件时改这个修订号，让已下载的 agent 重新准备
REVISION=4
DEST=/skywalking
FILE="apache-skywalking-java-agent-${VERSION}.tgz"
# 版本号和启用的插件一起作为标记：任何一项变了都重新准备
MARK="$VERSION r$REVISION $PLUGINS $BOOTSTRAP"

if [ -f "$DEST/skywalking-agent.jar" ] && [ "$(cat "$DEST/.version" 2>/dev/null)" = "$MARK" ]; then
  echo "SkyWalking agent ${VERSION} 已就绪"
  exit 0
fi

URLS="${SKYWALKING_AGENT_URL:-}
https://mirrors.aliyun.com/apache/skywalking/java-agent/${VERSION}/${FILE}
https://mirrors.tuna.tsinghua.edu.cn/apache/skywalking/java-agent/${VERSION}/${FILE}
https://dlcdn.apache.org/skywalking/java-agent/${VERSION}/${FILE}
https://archive.apache.org/dist/skywalking/java-agent/${VERSION}/${FILE}"

TMP=$(mktemp -d)
for url in $URLS; do
  echo "下载 $url"
  if wget -q -T 60 -O "$TMP/agent.tgz" "$url" && tar -tzf "$TMP/agent.tgz" >/dev/null 2>&1; then
    break
  fi
  rm -f "$TMP/agent.tgz"
done
[ -f "$TMP/agent.tgz" ] || { echo "SkyWalking agent 下载失败，可设置 SKYWALKING_AGENT_URL 后重试"; exit 1; }

tar -xzf "$TMP/agent.tgz" -C "$TMP" 2>/dev/null
AGENT="$TMP/skywalking-agent"
for plugin in $PLUGINS; do
  cp "$AGENT"/optional-plugins/apm-${plugin}-plugin-*.jar "$AGENT/plugins/" 2>/dev/null || echo "可选插件 $plugin 不存在，跳过"
done
for plugin in $BOOTSTRAP; do
  cp "$AGENT"/bootstrap-plugins/apm-${plugin}-plugin-*.jar "$AGENT/plugins/" 2>/dev/null || echo "引导插件 $plugin 不存在，跳过"
done

# 先清空再复制：换版本时不会残留旧版本的插件
find "$DEST" -mindepth 1 -delete
cp -r "$AGENT"/. "$DEST"/
echo "$MARK" > "$DEST/.version"
rm -rf "$TMP"
echo "SkyWalking agent ${VERSION} 已下载到 $DEST"
