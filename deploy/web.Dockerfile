# syntax=docker/dockerfile:1.7
#
# 前端镜像：构建 React 静态文件，与接入层 Nginx 打成一个镜像。在仓库根目录构建：
#
#   docker build -f deploy/web.Dockerfile -t zhiwei/web:1.0.0 .
#
# 运行时用环境变量 GATEWAY_UPSTREAM 指定网关地址（默认 gateway:8090，即 compose 网络里的网关容器）。

# 前端产物是静态文件，与架构无关：构建阶段固定在构建机原生架构上运行，多架构发布时不走 QEMU 模拟
FROM --platform=$BUILDPLATFORM node:20-alpine AS build
# 国内网络可传 --build-arg NPM_REGISTRY=https://registry.npmmirror.com
ARG NPM_REGISTRY=https://registry.npmjs.org
WORKDIR /web
COPY frontend/package.json frontend/package-lock.json ./
RUN --mount=type=cache,target=/root/.npm npm ci --no-audit --no-fund --registry="$NPM_REGISTRY"
COPY frontend/ .
RUN npm run build

FROM nginx:1.27-alpine
ENV TZ=Asia/Shanghai \
    GATEWAY_UPSTREAM=gateway:8090 \
    AI_UPSTREAM=ai:8000 \
    MINIO_UPSTREAM=minio:9000 \
    NGINX_ENTRYPOINT_LOCAL_RESOLVERS=1 \
    TRUSTED_PROXY_CIDR=127.0.0.1/32 \
    NGINX_ENVSUBST_FILTER=^(GATEWAY_UPSTREAM|AI_UPSTREAM|MINIO_UPSTREAM|NGINX_LOCAL_RESOLVERS|TRUSTED_PROXY_CIDR)$
# 模板名必须是 default.conf.template：启动时生成 conf.d/default.conf，覆盖镜像自带的默认站点
COPY deploy/nginx/default.conf.template /etc/nginx/templates/default.conf.template
COPY --from=build /web/dist /usr/share/nginx/html
EXPOSE 80
HEALTHCHECK --interval=15s --timeout=3s --retries=3 CMD wget -q -O /dev/null http://127.0.0.1/index.html || exit 1
