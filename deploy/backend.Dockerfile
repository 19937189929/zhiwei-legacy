# syntax=docker/dockerfile:1.7
#
# 后端通用镜像：一个 Dockerfile 构建网关 / 账号 / 知识 / 对话 / 运营 5 个服务，MODULE 选择打进镜像的模块。
#
#   docker build -f deploy/backend.Dockerfile --build-arg MODULE=zhiwei-gateway -t zhiwei/gateway:1.0.0 .
#
# 构建阶段不依赖 MODULE：5 次构建命中同一层缓存，整个后端只编译一次；
# Maven 本地仓库放在 BuildKit 缓存挂载里，改代码重建时不用重新下载依赖。
# SkyWalking agent 不打进镜像（约 50MB）：./start.sh --trace 时由 compose 下载到数据卷并挂载到 /skywalking，
# 启动脚本 deploy/backend-entrypoint.sh 检测到后自动加 -javaagent。
# 国内网络构建慢时传 --build-arg MAVEN_MIRROR=https://maven.aliyun.com/repository/public（compose 从 .env 读取）。

# 编译阶段固定在构建机的原生架构上运行（--platform=$BUILDPLATFORM）：jar 与架构无关，
# 多架构发布时不必在 QEMU 模拟下跑 Maven（慢十倍以上），只有运行阶段按目标架构拉 JRE 镜像
FROM --platform=$BUILDPLATFORM maven:3.9-eclipse-temurin-21 AS build
ARG MAVEN_MIRROR=""
WORKDIR /build
COPY backend/ .
# settings.xml 写在 /tmp：/root/.m2 是缓存挂载，写进去的文件不会留在镜像里
RUN --mount=type=cache,target=/root/.m2 \
    if [ -n "$MAVEN_MIRROR" ]; then \
      printf '<settings><mirrors><mirror><id>build-mirror</id><mirrorOf>central</mirrorOf><url>%s</url></mirror></mirrors></settings>' "$MAVEN_MIRROR" > /tmp/settings.xml; \
    else \
      printf '<settings/>' > /tmp/settings.xml; \
    fi \
    && mvn -q -B -s /tmp/settings.xml package -DskipTests

FROM eclipse-temurin:21-jre
ARG MODULE
# 仅作文档用途：实际监听端口由各服务 application.yml 的 server.port 决定，可用环境变量 SERVER_PORT 覆盖
ARG PORT=8080
# APP_NAME：开启链路追踪时作为 SkyWalking 里的服务名
ENV TZ=Asia/Shanghai \
    APP_NAME=${MODULE} \
    JAVA_OPTS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
WORKDIR /app
# 非 root 运行：容器逃逸时拿到的也只是普通用户。
# 日志目录要提前建好并交给这个用户：logback 往相对路径 logs/ 写文件，/app 归 root 所有时会启动失败
RUN groupadd --system --gid 10001 zhiwei && useradd --system --uid 10001 --gid zhiwei zhiwei \
    && mkdir -p /app/logs /app/snapshot && chown -R zhiwei:zhiwei /app
COPY --from=build --chown=zhiwei:zhiwei "/build/${MODULE}/target/${MODULE}-1.0.0.jar" app.jar
COPY --chmod=755 deploy/backend-entrypoint.sh /usr/local/bin/zhiwei-entrypoint
# 去掉可能的 CRLF：在 Windows 上编辑过的脚本带 \r，内核找不到解释器 "/bin/sh\r"，容器报 no such file or directory
RUN sed -i 's/\r$//' /usr/local/bin/zhiwei-entrypoint
USER zhiwei
# 日志同时输出到控制台（docker logs 可看）和 logs/<服务名>.log 滚动文件；需要持久化文件日志时挂载 /app/logs。
# 不写 VOLUME：否则每次重建容器都会留下一个匿名卷
EXPOSE ${PORT}
# 启动脚本里 exec java：JVM 是 1 号进程，docker stop 时能优雅停机；开启链路追踪时自动挂 SkyWalking agent
ENTRYPOINT ["/usr/local/bin/zhiwei-entrypoint"]
