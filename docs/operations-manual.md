# 知微 · 使用与运维手册

第一部分面向部署 / 运维人员，第二部分面向使用者与管理员。开发调试见 [本地开发指南](development.md)，架构见 [架构](architecture.md)。

---

## 目录

**第一部分 · 部署与运维**

1. [部署形态](#1-部署形态)
2. [环境要求](#2-环境要求)
3. [端口总表](#3-端口总表)
4. [一键部署](#4-一键部署)
5. [镜像说明](#5-镜像说明)
6. [数据卷与挂载](#6-数据卷与挂载)
7. [Nginx 配置](#7-nginx-配置)
8. [端口与地址在哪里改](#8-端口与地址在哪里改)
9. [配置项与环境变量](#9-配置项与环境变量)
10. [接入大模型](#10-接入大模型)
11. [本地开发模式](#11-本地开发模式)
12. [日常运维（含全部运维界面）](#12-日常运维)
13. [常见问题](#13-常见问题)

**第二部分 · 使用指南**

14. [账号与角色](#14-账号与角色)
15. [用户工作台](#15-用户工作台)
16. [管理后台](#16-管理后台)

---

# 第一部分 · 部署与运维

## 1. 部署形态

| 形态 | 适用场景 | 启动方式 |
| --- | --- | --- |
| **一键部署**（推荐） | 体验、演示、测试、单机生产 | `./start.sh`（Windows：`start.cmd`），等价于 `docker compose up -d --build --wait` |
| **本地开发** | 改代码、断点调试 | `./start.sh --dev`：容器里只跑中间件，Java / Python / 前端在宿主机运行 |

编排文件只有 `docker-compose.yml`（中间件 + 全部应用），另有两份可选叠加文件：

| 文件 | 作用 |
| --- | --- |
| `docker-compose.ports.yml` | 把内部端口映射到宿主机 `127.0.0.1`（调试、Swagger、端到端测试）。`./start.sh --ports` |
| `docker-compose.dev.yml` | 不启动应用容器，Nginx 挂载宿主机的前端产物并反代到宿主机的网关与 AI 服务。`./start.sh --dev` |

```text
浏览器
  │ :8686（唯一对外端口）
  ▼
┌────────────── zhiwei-nginx（web 镜像：前端静态文件 + 反代 + IP 限流）──────────────┐
│  /            → 前端静态文件                                                      │
│  /api/**      → gateway:8090                                                      │
│  /mcp         → ai:8000（外部 AI 助手接入，个人访问令牌）                          │
│  /zhiwei/**   → minio:9000（预签名下载，链接带签名才能访问）                       │
└───────────────────────────────────────────────────────────────────────────────────┘
  ▼
zhiwei-gateway :8090 ──(Nacos 服务发现 lb://)──► user :8081 / knowledge :8082 / chat :8083 / admin :8085
                                                            │                    │ SSE
                                                            │ RabbitMQ           ▼
                                                            └───────────────► ai :8000（解析 / 检索 / Agent）
中间件：mysql :3306 · redis :6379 · rabbitmq :5672 · elasticsearch :9200 · minio :9000
        milvus :19530（+ milvus-etcd :2379）· nacos :8848/9848
```

容器之间用**服务名**互访（`mysql`、`redis`、`nacos`、`gateway`……）。默认只有 Nginx 映射到宿主机。

## 2. 环境要求

| 项 | 最低 | 建议 |
| --- | --- | --- |
| CPU | 4 核 | 8 核 |
| 内存（分配给 Docker） | 8 GB | 12 GB 以上 |
| 磁盘 | 20 GB 可用 | 按文档量预留：原文 + 解析全文 + 向量约为原文的 3 倍 |
| 系统 | Linux（amd64 / arm64）、macOS（Intel / Apple Silicon）、Windows 10/11（WSL2 后端） | — |
| Docker | Docker Engine 24+ / Docker Desktop 4.x | — |
| Docker Compose | **2.24 及以上** | `docker compose version` 查看 |

宿主机不需要 JDK、Maven、Python、Node.js：编译在镜像构建阶段完成，演示数据在容器里生成。

容器内存上限：Java 业务服务各 1 GB（`JAVA_MEM_LIMIT`）、网关 768 MB（`GATEWAY_MEM_LIMIT`）、AI 服务 1 GB（`AI_MEM_LIMIT`）、ES 1.5 GB，前三项可在 `.env` 里调整。

## 3. 端口总表

**默认只对外开放 8686**（Nginx），其余端口只在容器网络内可达，运维界面默认打不开。需要时：

- `./start.sh --ports`：映射中间件与各服务端口（RabbitMQ / Nacos / MinIO 控制台、Milvus WebUI、Swagger）；
- `./start.sh --trace` / `--monitor` / `--tools`：额外启动 SkyWalking、Prometheus + Grafana、Attu 与 Kibana；
- `./start.sh --ops`：以上全部；`./start.sh ui` 列出所有界面的地址、账号密码和是否已开启（见 §12.1）。

除知微本身外，所有映射都只绑定 `127.0.0.1`。

| 组件 | 宿主机端口 | 容器内端口 | 端口在哪里定义 | 默认是否映射 |
| --- | --- | --- | --- | --- |
| Nginx（前端 + 反代 + 下载） | **8686** | 80 | `.env` → `ZHIWEI_PORT`、`ZHIWEI_BIND`；模板里 `listen 80` | **是** |
| 网关 gateway | 8090 | 8090 | `backend/zhiwei-gateway/src/main/resources/application.yml` → `server.port` | `--ports` 时 |
| 账号 user | 8081 | 8081 | `zhiwei-user/.../application.yml` → `server.port` | `--ports` 时 |
| 知识 knowledge | 8082 | 8082 | `zhiwei-knowledge/.../application.yml` | `--ports` 时 |
| 对话 chat | 8083 | 8083 | `zhiwei-chat/.../application.yml` | `--ports` 时 |
| 运营 admin | 8085 | 8085 | `zhiwei-admin/.../application.yml` | `--ports` 时 |
| AI 服务 ai | 8000 | 8000 | `ai-service/Dockerfile` 的 `CMD --port 8000` + 环境变量 `REGISTER_PORT` | `--ports` 时 |
| MySQL | 3307 | 3306 | `docker-compose.ports.yml` | `--ports` 时 |
| Redis | 6379 | 6379 | `docker-compose.ports.yml` | `--ports` 时 |
| RabbitMQ AMQP / 管理台 | 5672 / 15672 | 5672 / 15672 | `docker-compose.ports.yml` | `--ports` 时 |
| Elasticsearch | 9200 | 9200 | `docker-compose.ports.yml` | `--ports` 时 |
| MinIO API / 控制台 | 9020 / 9021 | 9000 / 9001 | `docker-compose.ports.yml` | `--ports` 时 |
| Milvus gRPC / 健康检查 | 19530 / 9091 | 19530 / 9091 | `docker-compose.ports.yml` | `--ports` 时 |
| Nacos HTTP / gRPC | 8848 / 9848 | 8848 / 9848 | `docker-compose.ports.yml`（gRPC 端口固定为 HTTP 端口 + 1000） | `--ports` 时 |
| SkyWalking UI（可选） | 8088 | 8080 | `.env` → `SKYWALKING_UI_PORT` | `--trace` 时 |
| Prometheus（可选） | 9090 | 9090 | `.env` → `PROMETHEUS_PORT` | `--monitor` 时 |
| Grafana（可选） | 3000 | 3000 | `.env` → `GRAFANA_PORT` | `--monitor` 时 |
| Attu · Milvus 管理界面（可选） | 3001 | 3000 | `.env` → `ATTU_PORT` | `--tools` 时 |
| Kibana · Elasticsearch 管理界面（可选） | 5601 | 5601 | `.env` → `KIBANA_PORT` | `--tools` 时 |
| 前端开发服务器 | 5173 | — | `frontend/vite.config.ts` → `server.port`（仅本地开发） | — |

> 业务服务（8081–8085、8000）信任网关写入的 `X-User-*` 请求头，**绝不能对外暴露**，否则可以伪造任意用户身份。

## 4. 一键部署

以下命令都在仓库根目录执行。

### 4.1 启动

```bash
./start.sh            # Windows：双击 start.cmd，或 PowerShell 里 .\start.ps1
```

脚本依次：

1. 检查 Docker 是否运行、Compose ≥ 2.24、Docker 内存 ≥ 8 GB；
2. 首次运行时从 `.env.example` 生成 `.env`，把 `JWT_SECRET`、`INTERNAL_TOKEN`、MySQL / Redis / RabbitMQ / MinIO / Grafana 密码换成随机值（`--dev` 时保留默认值）；
3. `docker compose up -d --build --wait`，全部健康后返回；
4. 生成演示数据（默认开启，`--no-demo` 关闭；已有演示数据时跳过）；
5. 打印访问地址与账号。

首次约 15~25 分钟（拉镜像 + 编译 + 演示数据），之后约 2 分钟；国内网络加 `--cn`。

| 命令 | 作用 |
| --- | --- |
| `./start.sh` | 启动；更新代码后重新执行即重新构建 |
| `./start.sh --no-demo` | 不生成演示数据（只有平台超管） |
| `./start.sh --ports` | 额外把内部端口映射到 `127.0.0.1` |
| `./start.sh --trace` | 同时启动 SkyWalking 链路追踪，自动给 5 个 Java 服务挂 agent |
| `./start.sh --monitor` | 同时启动 Prometheus + Grafana |
| `./start.sh --tools` | 同时启动 Attu 与 Kibana |
| `./start.sh --ops` | 以上四项全部打开（内存上限合计多约 4 GB：OAP 2 GB、Kibana 1 GB、Prometheus 与 Grafana 各 512 MB） |
| `./start.sh ui` | 列出所有运维界面的地址、账号密码与是否已开启 |
| `./start.sh --dev` | 只启动中间件（本地开发，自带端口映射、不生成演示数据） |
| `./start.sh --cn` | 构建时使用国内镜像源（Maven / npm / pip，写入 `.env` 的 `MAVEN_MIRROR` 等） |
| `./start.sh --pull` | 拉取预构建镜像，不在本机编译（见 §4.5） |
| `./start.sh stop` | 停止，保留数据 |
| `./start.sh status` | 查看各容器状态 |
| `./start.sh logs [服务名]` | 查看日志 |
| `./start.sh reset` | 删除全部数据（需输入 yes 确认） |

Windows 参数：`-NoDemo`、`-Ports`、`-Trace`、`-Monitor`、`-Tools`、`-Ops`、`-Dev`、`-Cn`、`-Pull`，子命令相同（`.\start.ps1 ui`）。参数可组合，例如 `./start.sh --ports --trace`。

不用脚本、手动部署：

```bash
cp .env.example .env              # 修改其中的密钥和密码
docker compose up -d --build --wait
docker compose --profile demo run --rm seed    # 可选：演示数据
```

### 4.2 首次启动时发生了什么

- MySQL 执行 `deploy/mysql/init/01-schema.sql` 建表，再由 `02-apply-upgrades.sh` 按编号执行 `deploy/mysql/upgrade/*.sql`；
- `nacos-init` 把 `deploy/nacos/` 下三套环境的配置导入 Nacos（§9.2）；
- 账号服务创建平台超管 `admin`（密码取 `.env` 的 `ADMIN_PASSWORD`，默认 `Admin@123456`），不创建任何企业；
- MinIO 的 `zhiwei` 桶由服务自动创建，Milvus 集合在第一篇文档解析时自动创建。

### 4.3 验证

```bash
./start.sh status                  # 所有容器都应是 healthy（seed 是一次性任务，执行完就退出）
docker exec zhiwei-ai python -c "import urllib.request;print(urllib.request.urlopen('http://127.0.0.1:8000/health').read().decode())"
python scripts/verify_demo.py      # 数据一致性验收（需要宿主机 Python 3）
```

浏览器打开 `http://<服务器>:8686`，用 `yunfan / li_na / Demo@123456` 登录 → 对话 → 选"公司制度库" → 问"出差去上海住宿标准是多少？"，回答应带 `[1]` 这样的引用编号。

AI 服务 `/health` 字段：`rabbitmq`（解析任务消费者是否连上）、`nacos`（`registered` / `disabled` / `unavailable`）、`instance`（注册的 `ip:port`）、`vectorStoreStatus`（Milvus `ok` / `unavailable`）、`nacosConfig`（读取 `zhiwei-ai.yaml` 的结果，不是 `loaded:` 时在用环境变量和默认值运行）、`agentConfig.cachedTenants`（已缓存配置的企业数）。

### 4.4 部署到服务器

1. 克隆仓库，执行 `./start.sh --no-demo`；
2. 编辑 `.env`：`ZHIWEI_PUBLIC_URL` 改成浏览器访问本系统的地址（如 `http://10.0.0.8:8686` 或 `https://zhiwei.example.com`），`ADMIN_PASSWORD` 改成强密码；再执行一次 `./start.sh`；
3. 防火墙 / 安全组只放行 8686（或 HTTPS 的 443，见 §7.5）；
4. 登录平台超管，修改密码，在「租户管理」里开通企业。

上线前的完整检查见 [部署 · 上线检查](deployment.md)。

### 4.5 使用预构建镜像

GitHub Actions 在打 `v*` 标签时构建镜像（gateway、user、knowledge、chat、admin、ai、web，另有 Helm 演示数据用的 seed；均为 amd64 + arm64）推送到 GHCR，并发布 OCI Helm Chart。服务器上不想编译时，在 `.env` 里设置：

```bash
ZHIWEI_IMAGE_PREFIX=ghcr.io/19937189929/zhiwei
ZHIWEI_VERSION=1.2.3
```

然后 `./start.sh --pull`。内网环境可在构建机上导出镜像：

```bash
docker save $(docker compose config --images | grep zhiwei/) | gzip > zhiwei-images.tgz   # 构建机
gunzip -c zhiwei-images.tgz | docker load                                                    # 服务器
```

服务器上需要的文件：`docker-compose.yml`、`.env`、`deploy/`、`scripts/`（演示数据可选）、`start.sh`。

### 4.6 日常操作

```bash
./start.sh logs chat               # 查看某个服务的日志
docker compose restart chat        # 重启单个服务
./start.sh stop                    # 停止全部（保留数据）
git pull && ./start.sh             # 升级：只重建有变化的容器；已有数据库还要执行新增的升级脚本（§12.4）
```

> **不要执行 `docker compose down -v`**：`-v` 会删除全部数据卷。需要清空时用 `./start.sh reset`。

## 5. 镜像说明

### 5.1 Java 服务镜像（`deploy/backend.Dockerfile`）

| 项 | 值 |
| --- | --- |
| 构建阶段 | `maven:3.9-eclipse-temurin-21`，`mvn package -DskipTests` 构建整个后端 |
| 运行阶段 | `eclipse-temurin:21-jre`，只拷贝 `MODULE` 对应的 fat jar 为 `/app/app.jar` |
| 构建参数 | `MODULE`（必填）、`PORT`（仅文档用途）、`MAVEN_MIRROR`（可选） |
| 运行用户 | `zhiwei`（uid/gid 10001），非 root |
| 工作目录 | `/app`；日志写到 `/app/logs/<服务名>.log`（同时输出到控制台） |
| 启动命令 | `deploy/backend-entrypoint.sh`：`exec java -DJM.LOG.PATH=/app/logs -DJM.SNAPSHOT.PATH=/app/snapshot/<服务名> $JAVA_OPTS -jar /app/app.jar`；设置了 `SW_AGENT_COLLECTOR_BACKEND_SERVICES` 且 `/skywalking` 下有 agent 时自动加 `-javaagent` |
| 线程模型 | 业务服务开启虚拟线程（`spring.threads.virtual.enabled`）；网关是 WebFlux |
| 时区 | `TZ=Asia/Shanghai`；JVM 时区由程序固定为 `Asia/Shanghai`（`APP_TIMEZONE` 可覆盖，所有服务必须一致） |
| JVM 参数 | `JAVA_OPTS`，默认 `-XX:MaxRAMPercentage=60 -XX:+ExitOnOutOfMemoryError`（堆按容器内存上限的比例分配） |

**链路追踪**：`./start.sh --trace` 时，`skywalking-agent` 一次性任务把 SkyWalking Java agent 9.8 下载到数据卷 `zhiwei_skywalking-agent`（依次尝试阿里云、清华、Apache 官方，只下载一次），启动 OAP 与 UI（9.7），再重建 5 个 Java 服务并挂上 agent，服务名即模块名（`zhiwei-chat` 等）。agent 日志在容器的 `/app/logs/skywalking/`。界面见 §12.1。

### 5.2 AI 服务镜像（`ai-service/Dockerfile`）

| 项 | 值 |
| --- | --- |
| 基础镜像 | `python:3.12-slim`，已装 OCR 依赖（`requirements-ocr.txt`） |
| 构建参数 | `PIP_INDEX_URL`（可选） |
| 运行用户 | `zhiwei`（uid 10001） |
| 监听 | `uvicorn app.main:app --host 0.0.0.0 --port 8000 --proxy-headers` |
| 数据目录 | `/app/data`（`DATA_DIR`），只在 `VECTOR_STORE=local` 时存本地向量索引；compose 用 Milvus，挂载命名卷 `zhiwei_ai-data` |
| 健康检查 | 镜像内置 `HEALTHCHECK`，请求 `http://127.0.0.1:8000/health` |
| 服务注册 | `REGISTER_IP=auto` 时取容器 IP 注册到 Nacos，Java 对话服务据此回连 |

### 5.3 Elasticsearch 镜像（`deploy/elasticsearch.Dockerfile`）

官方 `elasticsearch:9.2.8` + IK 中文分词插件，`./start.sh` 时随其他镜像一起构建（标签 `zhiwei/elasticsearch:9.2.8-ik`），发布流程推到 `ghcr.io/19937189929/zhiwei/elasticsearch:9.2.8-ik`，Helm 默认用它。

- IK 必须与 ES 版本完全一致：升级 ES 时同时改 `ES_VERSION` 构建参数（compose 与 Dockerfile 默认值、Helm 默认镜像标签）。
- 构建时要能访问 `release.infinilabs.com` 下载插件；内网环境把 zip 放进构建上下文，`--build-arg IK_URL=file:///...`。
- 用外部 ES（Helm `infra.elasticsearch.enabled=false`）时最好也装上同版本 IK；没装时知识服务退回 standard 分词（中文按单字），日志有告警。

### 5.4 前端 / Nginx 镜像（`deploy/web.Dockerfile`）

| 项 | 值 |
| --- | --- |
| 构建阶段 | `node:20-alpine`，`npm ci && npm run build` |
| 运行阶段 | `nginx:1.27-alpine`，静态文件在 `/usr/share/nginx/html` |
| 配置 | `deploy/nginx/default.conf.template` → 容器启动时渲染为 `/etc/nginx/conf.d/default.conf` |
| 环境变量 | `GATEWAY_UPSTREAM`（默认 `gateway:8090`）、`AI_UPSTREAM`（`ai:8000`）、`MINIO_UPSTREAM`（`minio:9000`）、`TRUSTED_PROXY_CIDR`（`127.0.0.1/32`）、`NGINX_ENTRYPOINT_LOCAL_RESOLVERS=1`；限速变量 `NGINX_RATE_*` / `NGINX_BURST_*` / `NGINX_CONN_PER_IP` 由 compose（Helm 为 `services.web.rateLimit.*`）注入，见 §7.3 |
| 构建参数 | `NPM_REGISTRY`（可选） |
| 健康检查 | 镜像内置 `HEALTHCHECK`，请求 `/index.html` |

## 6. 数据卷与挂载

### 6.1 命名数据卷（持久化数据）

卷名显式固定为 `<前缀>_*`，前缀默认 `zhiwei`（`.env` 的 `ZHIWEI_DATA_PREFIX` 可改，用于同机隔离另一套数据），不随目录名或 `-p` 项目名变化。

| 卷名 | 挂到哪个容器的哪个路径 | 存什么 | 性质 | 备份 |
| --- | --- | --- | --- | --- |
| `zhiwei_mysql-data` | mysql `/var/lib/mysql` | 全部业务数据 | **源数据** | 默认包含 |
| `zhiwei_minio-data` | minio `/data` | 原文件、解析全文、导出报表；Milvus 段文件（`milvus` 桶） | **源数据** | 默认包含 |
| `zhiwei_nacos-data`、`zhiwei_nacos-logs` | nacos `/home/nacos/data`、`/home/nacos/logs` | 三个环境的配置、服务注册信息、日志 | 配置是源数据，其余可重建 | 配置默认备份（导出 zip，§12.3） |
| `zhiwei_redis-data` | redis `/data` | AOF：吊销点、额度预占、限流计数、缓存 | 半持久 | `--all` |
| `zhiwei_rabbitmq-data` | rabbitmq `/var/lib/rabbitmq` | 未消费的持久化消息 | 半持久 | 不备份 |
| `zhiwei_es-data` | elasticsearch `/usr/share/elasticsearch/data` | 文档全文索引 | 派生，"全量重建索引"恢复 | `--all` |
| `zhiwei_milvus-data`、`zhiwei_milvus-etcd-data` | milvus `/var/lib/milvus`、etcd `/etcd` | 向量索引元数据 | 派生，重新切片（§12.5）重建 | `--all` |
| `zhiwei_ai-data` | ai `/app/data` | 仅 `VECTOR_STORE=local` 时的本地索引 | 可重建 | 不备份 |
| `zhiwei_nacos-snapshot` | 各 Java 服务 `/app/snapshot` | Nacos 客户端配置快照与服务列表缓存（§9.4） | 可重建 | 不备份 |
| `zhiwei_skywalking-agent` | 各 Java 服务 `/skywalking`（只读） | SkyWalking agent（`--trace` 时下载） | 可重建 | 不备份 |
| `zhiwei_prometheus-data`、`zhiwei_grafana-data` | prometheus `/prometheus`、grafana `/var/lib/grafana` | 指标（保留 15 天）、Grafana 用户与设置 | 可观测数据 | 不备份 |

查看卷的实际存储位置：`docker volume inspect zhiwei_mysql-data`。

### 6.2 绑定挂载（宿主机文件 → 容器）

| 宿主机路径 | 容器路径 | 用途 | 改了之后 |
| --- | --- | --- | --- |
| `deploy/mysql/init/` | mysql `/docker-entrypoint-initdb.d`（只读） | 首次初始化：建表 + 执行升级脚本 | 只在数据卷为空时执行 |
| `deploy/mysql/upgrade/` | mysql `/docker-entrypoint-upgrade`（只读） | 编号升级脚本，均可重复执行 | 已有库手工执行，见 §12.4 |
| `deploy/milvus/user.yaml` | milvus `/milvus/configs/user.yaml`（只读） | Milvus 覆盖配置 | `docker compose restart milvus` |
| `deploy/nacos/` | nacos-init `/nacos-config`（只读） | 三套环境的初始配置 | 已存在的配置不覆盖，见 §9.2 |
| `deploy/monitoring/` | prometheus、grafana（只读） | 抓取配置、告警规则、看板 | `docker compose restart prometheus grafana` |
| `deploy/nginx/default.conf.template` | nginx `/etc/nginx/templates/default.conf.template`（只读，**仅 `--dev`**） | Nginx 站点配置模板 | `docker compose restart nginx` |
| `frontend/dist/` | nginx `/usr/share/nginx/html`（只读，**仅 `--dev`**） | 前端构建产物 | `npm run build` 后刷新浏览器 |
| `scripts/`、`deploy/demo/` | seed `/work/...`（只读） | 演示数据脚本与语料 | 一次性任务 |

一键部署时 Nginx 用 web 镜像自带的模板和静态文件。不重建镜像改 Nginx 配置：在 `docker-compose.yml` 的 `nginx` 下挂载模板：

```yaml
    volumes:
      - ./deploy/nginx/default.conf.template:/etc/nginx/templates/default.conf.template:ro
```

### 6.3 应用日志挂载（可选）

Java 服务日志同时写到控制台和容器内 `/app/logs/<服务名>.log`（按天、按大小滚动，`.gz` 归档）。需要持久化或交给日志采集时加挂载：

```yaml
  chat:
    volumes:
      - chat-logs:/app/logs        # 命名卷：首次挂载继承镜像目录的属主（uid 10001），无需改权限

volumes:
  chat-logs:
    name: zhiwei_chat-logs
```

挂宿主机目录（`./logs/chat:/app/logs`）时，Linux 上先 `sudo chown -R 10001:10001 ./logs/chat`，否则服务启动失败。日志目录也可用环境变量 `LOGGING_FILE_PATH` 改到别处。

### 6.4 把数据放到指定磁盘

- 改 Docker 数据根目录（`/etc/docker/daemon.json` 的 `data-root`），影响所有容器；
- 或在 `docker-compose.yml` 末尾把卷定义成绑定到指定目录的本地卷（目录需事先创建；已有数据先按 §12.3 备份再迁移）：

```yaml
volumes:
  mysql-data:
    name: zhiwei_mysql-data
    driver: local
    driver_opts: { type: none, o: bind, device: /data/zhiwei/mysql }
```

## 7. Nginx 配置

配置文件只有一份：[`deploy/nginx/default.conf.template`](../deploy/nginx/default.conf.template)。

### 7.1 模板机制

nginx 官方镜像启动时把 `/etc/nginx/templates/*.template` 中的 `${变量}` 替换成环境变量的值，输出到 `/etc/nginx/conf.d/` 下同名文件（去掉 `.template`），覆盖镜像自带的 `default.conf`。

- 只替换 `NGINX_ENVSUBST_FILTER` 列出的变量（上游地址、可信代理网段、DNS、限速参数），`$host`、`$remote_addr` 等 nginx 变量原样保留；
- 文件被 include 在主配置的 `http {}` 块里，**不能**再写 `include mime.types`、`sendfile`、`keepalive_timeout`（会报 `directive is duplicate`）；
- 上游带 `resolve` 参数、按 DNS TTL 重新解析，单独重建网关 / AI 容器后不用重启 Nginx（需要 nginx 1.27.3+）；
- 查看渲染结果：`docker exec zhiwei-nginx cat /etc/nginx/conf.d/default.conf`；检查语法：`docker exec zhiwei-nginx nginx -t`。

### 7.2 网关地址 `GATEWAY_UPSTREAM`

| 变量 | 一键部署 | 本地开发（`docker-compose.dev.yml`） | 说明 |
| --- | --- | --- | --- |
| `GATEWAY_UPSTREAM` | `gateway:8090` | `host.docker.internal:8090` | 网关在别的机器时填 `10.0.0.12:8090` |
| `AI_UPSTREAM` | `ai:8000` | `host.docker.internal:8000` | `/mcp` 的转发目标 |
| `MINIO_UPSTREAM` | `minio:9000` | `minio:9000` | 预签名下载的转发目标 |
| `TRUSTED_PROXY_CIDR` | `127.0.0.1/32`（`.env` 可改） | `127.0.0.1/32` | Nginx 前面有负载均衡 / CDN 时改成它们的网段，才会用 `X-Forwarded-For` 还原客户端 IP |

一键部署的值在 `docker-compose.yml` → `nginx.environment`。网关多副本时在模板的 `upstream zhiwei_gateway {}` 里追加 `server` 行，`max_fails=3 fail_timeout=10s` 自动摘除连续失败的副本。

### 7.3 关键参数

| 位置 | 参数 | 当前值 | 说明 |
| --- | --- | --- | --- |
| http | `client_max_body_size` | 25m | 上传上限。知识服务单文件上限 20MB（Nacos `zhiwei-knowledge.yaml` 的 `spring.servlet.multipart.max-file-size` 与 `agent.storage.max-bytes`），三处一起改 |
| http | `limit_req_zone api_per_ip` | 30r/s，burst 60（`NGINX_RATE_API` / `NGINX_BURST_API`） | 普通接口每 IP 限速 |
| http | `limit_req_zone chat_per_ip` | 2r/s，burst 4（`NGINX_RATE_CHAT` / `NGINX_BURST_CHAT`） | 对话流每 IP 限速 |
| http | `limit_req_zone auth_per_ip` | 5r/s，burst 10（`NGINX_RATE_AUTH` / `NGINX_BURST_AUTH`） | 登录 / 注册限速 |
| server | `limit_conn conn_per_ip` | 50（`NGINX_CONN_PER_IP`） | 每 IP 并发连接上限 |
| `/api/chat/stream` | `proxy_buffering off`、`proxy_read_timeout 310s` | — | SSE 必须关缓冲；读超时要大于 Java 侧 SSE 最长 300 秒 |
| `/mcp` | `proxy_read_timeout 60s`，共用 `api_per_ip`（burst 30） | — | 只转发这一个路径，AI 服务其他接口仍只在内网 |
| `/api/` | `proxy_read_timeout 130s`、`proxy_next_upstream` | — | 网关副本连接失败时换一个重试，POST 不重试 |
| `/zhiwei/` | 只允许 GET / HEAD，`proxy_read_timeout 300s` | — | 预签名下载，见 §7.6 |
| `/assets/` | `expires 30d` + `immutable` | — | 带内容哈希的静态资源长缓存 |
| `/`、`/index.html` | `Cache-Control: no-cache` | — | 发版后用户立刻拿到新入口页 |

限速与 burst 在 `.env` 里设置后 `./start.sh` 生效（Helm：`services.web.rateLimit.*`）。只调高速率、不调 burst，高并发时照样会被拒。Nginx 之后还有网关（按 IP）、对话（按用户）、登录（按用户名）三处令牌桶，阈值在 Nacos 的 `agent.rate-limit.*`（`zhiwei-gateway.yaml` / `zhiwei-chat.yaml` / `zhiwei-user.yaml`），发布即生效、不用重启。

限流命中返回 429（`{"code":42902,...}`）、上游故障返回 503（`{"code":50300,...}`），格式与后端统一。

### 7.4 改完配置如何生效

| 形态 | 操作 |
| --- | --- |
| 本地开发（挂载模板） | 改 `deploy/nginx/default.conf.template` → `docker compose restart nginx` |
| 一键部署（模板在镜像里） | 改模板 → `docker compose up -d --build nginx` |
| 只改了环境变量（上游地址、限速等） | 改 `.env` 或 compose → `./start.sh`（重建容器、重新渲染） |

### 7.5 启用 HTTPS

1. 把证书放到 `deploy/nginx/certs/`（`fullchain.pem`、`privkey.pem`）；
2. 在模板末尾追加 443 站点（原 80 站点改成跳转）：

```nginx
server {
    listen 443 ssl;
    http2 on;
    server_name zhiwei.example.com;
    ssl_certificate     /etc/nginx/certs/fullchain.pem;
    ssl_certificate_key /etc/nginx/certs/privkey.pem;
    ssl_protocols TLSv1.2 TLSv1.3;
    # 其余 location 与 80 站点相同（复制过来）
}
```

3. 在 compose 的 `nginx` 下增加端口映射 `"443:443"`、证书挂载 `./deploy/nginx/certs:/etc/nginx/certs:ro`，并按 §6.2 挂载模板（或重建 web 镜像）；
4. `.env` 的 `ZHIWEI_PUBLIC_URL` 改成 `https://...`；
5. 刷新令牌 Cookie 只走 HTTPS：用 `zhiwei-prod` 命名空间（已设 `agent.auth.cookie-secure: true`），或给账号服务设环境变量 `AGENT_AUTH_COOKIESECURE=true`。

### 7.6 文档下载（预签名链接）

Java 服务用 `ZHIWEI_PUBLIC_URL` 给 MinIO 下载链接签名，链接形如 `http://<本站>/zhiwei/uploads/...?X-Amz-Signature=...`，经 Nginx 的 `location /zhiwei/` 转发到 MinIO，不需要开放 MinIO 端口。

- `ZHIWEI_PUBLIC_URL` 必须和浏览器地址栏完全一致（协议、主机、端口），否则签名校验失败；换端口、域名、加 HTTPS 只改这一处；
- 转发时必须原样传递 `Host`（`proxy_set_header Host $http_host;`），不能改写路径。

### 7.7 不用容器、在宿主机上装 Nginx

需要 nginx 1.27.3 及以上（模板用了 upstream 的 `resolve` 参数）。

```bash
cd frontend && npm ci && npm run build        # 产物在 frontend/dist
sudo cp -r dist/* /usr/share/nginx/html/
cd ..
export GATEWAY_UPSTREAM=127.0.0.1:8090 AI_UPSTREAM=127.0.0.1:8000 MINIO_UPSTREAM=127.0.0.1:9000 \
  NGINX_LOCAL_RESOLVERS=$(awk '/^nameserver/{print $2; exit}' /etc/resolv.conf) TRUSTED_PROXY_CIDR=127.0.0.1/32 \
  NGINX_RATE_API=30r/s NGINX_RATE_CHAT=2r/s NGINX_RATE_AUTH=5r/s NGINX_CONN_PER_IP=50 \
  NGINX_BURST_API=60 NGINX_BURST_CHAT=4 NGINX_BURST_AUTH=10
envsubst '${GATEWAY_UPSTREAM} ${AI_UPSTREAM} ${MINIO_UPSTREAM} ${NGINX_LOCAL_RESOLVERS} ${TRUSTED_PROXY_CIDR} ${NGINX_RATE_API} ${NGINX_RATE_CHAT} ${NGINX_RATE_AUTH} ${NGINX_CONN_PER_IP} ${NGINX_BURST_API} ${NGINX_BURST_CHAT} ${NGINX_BURST_AUTH}' \
  < deploy/nginx/default.conf.template | sudo tee /etc/nginx/conf.d/zhiwei.conf
sudo nginx -t && sudo systemctl reload nginx
```

主配置 `http {}` 里要有 `include /etc/nginx/conf.d/*.conf;`，并停用发行版自带的默认站点（它也是 80 端口的 `default_server`）。

## 8. 端口与地址在哪里改

### 8.1 改对外端口（最常见）

```bash
# .env
ZHIWEI_PORT=80
ZHIWEI_PUBLIC_URL=http://localhost      # 和浏览器访问地址保持一致
```

然后 `./start.sh`。中间件的调试端口在 `docker-compose.ports.yml` 里改（如 MySQL 用 3306：`"127.0.0.1:3306:3306"`）；一键部署时应用连容器内端口，不受影响；本地开发时应用连宿主机端口，要同时设 `MYSQL_PORT=3306`（Java 默认 3307）。

### 8.2 改某个 Java 服务自身的端口

服务之间经 Nacos 发现，不写死端口，只改服务自己：

- 环境变量 `SERVER_PORT=9081`（加在 `docker-compose.yml` 对应服务的 `environment` 里，同时改它的健康检查地址）；
- 或改 `backend/<模块>/src/main/resources/application.yml` 的 `server.port` 后重新构建。

网关端口变了时还要改：Nginx 的 `GATEWAY_UPSTREAM`、`docker-compose.ports.yml` 的映射、本地开发时 Vite 代理（环境变量 `VITE_API_TARGET`，默认 `http://127.0.0.1:8090`）。

### 8.3 改 AI 服务端口

三处一致：`ai-service/Dockerfile` 的 `CMD ... --port 8000`（或在 compose 里用 `command:` 覆盖）、环境变量 `REGISTER_PORT`、镜像 `HEALTHCHECK` 里的地址；另外改 Nginx 的 `AI_UPSTREAM`。Java 对话服务按 Nacos 服务名 `zhiwei-ai` 寻址，不用改。

### 8.4 基础设施地址：应用通过哪些环境变量找到它们

| 依赖 | Java 环境变量（默认值 = 开发环境的本机地址） | 一键部署的值 | AI 服务环境变量 |
| --- | --- | --- | --- |
| MySQL | `MYSQL_HOST=127.0.0.1` `MYSQL_PORT=3307` `MYSQL_USER=root` `MYSQL_PASSWORD` | `mysql` / `3306` | — |
| Redis | `REDIS_HOST=127.0.0.1` `REDIS_PORT=6379` `REDIS_PASSWORD` | `redis` / `6379` | — |
| RabbitMQ | `RABBITMQ_HOST` `RABBITMQ_PORT=5672` `RABBITMQ_USER` `RABBITMQ_PASSWORD` | `rabbitmq` / `5672` | `RABBITMQ_URL=amqp://用户:密码@rabbitmq:5672/` |
| Nacos | `NACOS_ADDR=127.0.0.1:8848` `NACOS_NAMESPACE=zhiwei-dev` | `nacos:8848` / `.env` 的 `NACOS_NAMESPACE` | `NACOS_SERVER_ADDR=nacos:8848` `NACOS_NAMESPACE` |
| Elasticsearch | `ES_URIS=http://127.0.0.1:9200`（知识服务） | `http://elasticsearch:9200` | — |
| MinIO | `MINIO_ENDPOINT=http://127.0.0.1:9020` `MINIO_PUBLIC_ENDPOINT` `MINIO_ACCESS_KEY` `MINIO_SECRET_KEY`（知识、运营服务） | `http://minio:9000`；对外地址取 `ZHIWEI_PUBLIC_URL` | — |
| Milvus | — | — | `MILVUS_URI=http://milvus:19530` |
| AI 服务 | `AI_SERVICE_URL=http://zhiwei-ai`（对话服务，按 Nacos 服务名负载均衡） | 同左 | — |
| Java 服务（AI 调用） | — | — | 走 Nacos；兜底 `JAVA_KNOWLEDGE_URL` `JAVA_CHAT_URL` `JAVA_USER_URL` `JAVA_ADMIN_URL` |

一键部署的值写在 `docker-compose.yml` 的 `x-java-env` 和 `ai.environment` 里。它们是 Nacos 配置里 `${MYSQL_HOST}` 等占位符的取值；开发环境的占位符带本机默认值，测试 / 生产环境不带（§9.2）。

## 9. 配置项与环境变量

### 9.1 配置放在哪里

| 层 | 放什么 | 在哪里改 | 生效方式 |
| --- | --- | --- | --- |
| 代码里的 `application.yml` | 端口、服务名、Nacos 连接、网关路由表、MyBatis 映射、SSE 超时 | 改代码、重新构建 | 重新部署 |
| **Nacos 配置中心** | 按环境区分的参数：连接参数结构、连接池、熔断、令牌有效期、上传上限、跨域、Swagger 开关、日志级别；AI 服务的切块 / 检索 / 重排 / OCR 参数 | Nacos 控制台（`--ports` 时 <http://127.0.0.1:8848/nacos>）→ 配置管理 | 见 §9.4 |
| 环境变量（`.env` / Kubernetes Secret） | 密钥与地址：数据库密码、JWT 密钥、内部令牌、MinIO 密钥、重排模型 Key、中间件主机名 | `.env` 后 `./start.sh` | 重建容器 |
| 管理后台「Agent 配置」 | 每家企业的提示词、检索条数、工具开关与步数、模型服务 | 控制台页面 | 保存即下发到全部 AI 实例，保留版本 |

Nacos 里的密钥写成 `${MYSQL_PASSWORD}` 这样的占位符，值在服务启动时从环境变量解析，有 Nacos 权限的人拿不到密码。

### 9.2 命名空间（环境）与配置文件

一个命名空间就是一套环境，服务注册和配置读取都在同一命名空间里，不同环境的服务互相看不见：

| 命名空间 ID | 名称 | 用途 | 和开发环境的区别 |
| --- | --- | --- | --- |
| `zhiwei-dev` | 开发环境 | 本机开发、一键部署的默认环境 | —（连接参数带本机默认值） |
| `zhiwei-test` | 测试环境 | 联调、测试 | 连接地址与密钥不给默认值（没注入就启动失败）；导出次数每天 50 次 |
| `zhiwei-prod` | 生产环境 | 正式上线 | 同上，另外：关闭 Swagger；刷新令牌 Cookie 只走 HTTPS；数据库强制 TLS（`sslMode=REQUIRED`）；跨域只放行 `ZHIWEI_PUBLIC_URL`；连接池放大；不暴露 metrics、gateway 端点 |

每个命名空间 8 份配置（Group `DEFAULT_GROUP`，YAML），初始内容在 [`deploy/nacos/<环境>/`](../deploy/nacos/)：

| Data ID | 谁读取 | 内容 |
| --- | --- | --- |
| `zhiwei-common.yaml` | 全部 5 个 Java 服务 | Redis 连接、JWT 密钥与 issuer、内部令牌、监控端点、日志级别 |
| `zhiwei-service-common.yaml` | 账号 / 知识 / 对话 / 运营（网关不读） | 数据库、RabbitMQ、Redis 连接池、两级缓存、Swagger 开关、Feign 熔断默认值 |
| `zhiwei-gateway.yaml` | 网关 | 跨域、路由级熔断、并发舱壁与超时、每 IP 令牌桶 |
| `zhiwei-user.yaml` | 账号服务 | 令牌有效期、Cookie 是否仅 HTTPS、平台超管初始化、登录限流 |
| `zhiwei-knowledge.yaml` | 知识服务 | ES、MinIO、上传上限、单篇文档字符上限 |
| `zhiwei-chat.yaml` | 对话服务 | 并发流上限、用户令牌桶、AI 服务的熔断参数 |
| `zhiwei-admin.yaml` | 运营服务 | 导出限额、MinIO、AI 服务名 |
| `zhiwei-ai.yaml` | AI 服务（Python） | 切块（`chunk_size`、`chunk_overlap`、`chunk_strategy`）、检索条数、重排开关与候选数、各类超时、检索库对账间隔；键名即 `ai-service/app/core/config.py` 的字段名（OCR 参数 `ocr_enabled`、`ocr_max_pages` 等也可在这里加） |

Java 服务按 `zhiwei-common.yaml` → `zhiwei-service-common.yaml` → `<服务名>.yaml` 的顺序导入，后者覆盖前者。每份 Java 配置都带完整性标记 `zhiwei.config-loaded.<名称>: true`（如 `zhiwei-user: true`，不要删），缺了任何一份，服务启动时报 `Nacos 配置缺失：nacos:8848 的命名空间 zhiwei-xxx（Group DEFAULT_GROUP）里没有 zhiwei-user.yaml…` 并退出。AI 服务的优先级是 环境变量 > `ai-service/.env` > Nacos > 代码默认值，读不到 Nacos 时用默认值继续，`/health` 的 `nacosConfig` 显示读取结果。

**导入**：一键部署时 `nacos-init`（Helm 里是 Job）在应用启动前导入三套环境，命名空间不存在先创建；**已存在的配置跳过**，重新部署不会冲掉控制台里的修改。手工导入：

```bash
sh deploy/nacos/import.sh                 # 三套环境，已存在的跳过（--ports 时 Nacos 在 127.0.0.1:8848）
sh deploy/nacos/import.sh prod            # 只导入生产环境
FORCE=1 sh deploy/nacos/import.sh dev     # 用仓库版本覆盖（Nacos 保留历史版本，可在控制台回滚）
NACOS_ADDR=10.0.0.5:8848 NACOS_USERNAME=nacos NACOS_PASSWORD=xxx sh deploy/nacos/import.sh prod   # 远程、带鉴权
```

`python deploy/nacos/check.py` 检查三套环境结构一致（Data ID 与键一致，值可不同，CI 会跑）。

**线上与仓库的漂移**：导入只补缺不覆盖，仓库新增的配置项不会自动进入已部署环境。升级前对比：

```bash
python deploy/nacos/check.py --nacos 127.0.0.1:8848              # 三个环境；开启鉴权时先设 NACOS_USERNAME / NACOS_PASSWORD
python deploy/nacos/check.py --nacos 10.0.0.5:8848 --env prod
```

只比键、不比值：`✗ 缺少 xxx` 表示仓库有、Nacos 没有，到控制台补上，或确认没改过后用 `FORCE=1 sh deploy/nacos/import.sh <环境>` 覆盖；`? 多出 xxx` 只是提示。有缺项时退出码为 1，可放进发版流水线。

### 9.3 切换环境

`.env` 里的 `NACOS_NAMESPACE` 决定 Java 与 AI 服务读哪个命名空间，改完 `./start.sh`：

```bash
NACOS_NAMESPACE=zhiwei-test    # 默认 zhiwei-dev
```

Helm 用 `--set nacos.namespace=zhiwei-test`（Chart 默认 `zhiwei-prod`）。切到测试 / 生产环境前确认：

- 所有连接变量都已注入（compose 与 Helm 默认都注入；缺了启动日志报 `Could not resolve placeholder 'XXX'`）；
- 生产环境：对外入口是 HTTPS（否则刷新令牌 Cookie 不下发，访问令牌 30 分钟过期后要重新登录；`localhost` 例外）、`ZHIWEI_PUBLIC_URL` 是真实对外地址、数据库支持 TLS（MySQL 8 默认自带证书即可）、`ADMIN_PASSWORD` 已设强密码；
- 宿主机开发（`./start.sh --dev`）时 Java 服务默认读 `zhiwei-dev`；AI 服务需要 `ai-service/.env` 里 `NACOS_CONFIG_ENABLED=true`（`.env.example` 已带上）。

### 9.4 修改配置

Nacos 控制台选命名空间 → 配置管理 → 编辑 → 发布。是否需要重启：

| 改了什么 | 生效方式 |
| --- | --- |
| `logging.level.*` | 热更新，几秒内生效（日志出现 `Refresh keys changed`） |
| `agent.jwt.*`、`agent.storage.*`、`agent.internal.*`、`agent.rate-limit.*` 等 `@ConfigurationProperties` 绑定的项 | 热更新 |
| 数据库 / Redis / MQ / ES 连接与连接池、熔断参数、跨域、Swagger、导出限额等启动时注入的参数 | 重启对应服务：`docker restart zhiwei-<服务名>` |
| `zhiwei-ai.yaml` | `docker restart zhiwei-ai`；改了切块参数还要重新切片（§12.5） |

改坏了（如 YAML 缩进错误）：正在运行的实例不受影响，下次重启时启动失败并报出哪份配置有问题；在控制台"历史版本"里回滚。

**Nacos 暂时不可用时**：已在跑的服务不受影响；重启的服务从本地快照读配置、从本地缓存读服务列表，注册失败不退出，Nacos 恢复后自动补注册。快照在 `/app/snapshot/<服务名>`，compose 挂在数据卷 `zhiwei_nacos-snapshot` 上（重建容器后还在）；Helm 挂 emptyDir（Pod 重新调度后没有）。全新部署第一次启动时没有快照，Nacos 必须可用。

环境变量（只放密钥与地址）：

| 变量 | 谁用 | 说明 |
| --- | --- | --- |
| `NACOS_ADDR` / `NACOS_NAMESPACE` | Java（AI 服务是 `NACOS_SERVER_ADDR` / `NACOS_NAMESPACE`） | Nacos 地址与环境 |
| `NACOS_USERNAME` / `NACOS_PASSWORD` | Java、AI 服务、导入脚本、漂移检查 | Nacos 开启鉴权时填写；Helm 里密码在 Secret |
| `MYSQL_HOST` `MYSQL_PORT` `MYSQL_USER` `MYSQL_PASSWORD` | 4 个业务服务 | 数据库 |
| `REDIS_HOST` `REDIS_PORT` `REDIS_PASSWORD` | 全部 Java | Redis |
| `RABBITMQ_HOST` `RABBITMQ_PORT` `RABBITMQ_USER` `RABBITMQ_PASSWORD` | 4 个业务服务 | 消息队列 |
| `ES_URIS` | 知识服务 | Elasticsearch |
| `MINIO_ENDPOINT` `MINIO_PUBLIC_ENDPOINT` `MINIO_ACCESS_KEY` `MINIO_SECRET_KEY` | 知识、运营服务 | 对象存储；对外地址用于预签名下载链接 |
| `JWT_SECRET` / `INTERNAL_TOKEN` | 全部 Java（`INTERNAL_TOKEN` 也给 AI 服务） | JWT 签名密钥（≥ 32 字节）、服务间调用令牌；`INTERNAL_TOKEN` 同时派生模型密钥与 PDF 密码的加密密钥（§10） |
| `SEED_ADMIN_PASSWORD`（compose 取 `.env` 的 `ADMIN_PASSWORD`） | 账号服务 | 首次启动创建的平台超管 `admin` 的密码 |
| `ZHIWEI_PUBLIC_URL` | 网关（生产环境跨域白名单）、MinIO 签名 | 对外访问地址 |
| `AI_SERVICE_URL` | 对话服务 | 默认 `http://zhiwei-ai`（Nacos 服务名） |
| `JAVA_OPTS` | 全部 Java（仅容器） | JVM 参数 |
| AI 服务：`RERANK_BASE_URL` `RERANK_API_KEY` `RERANK_MODEL` | AI 服务 | 远程重排模型（可选，留空用本地重排） |
| AI 服务：`MILVUS_URI` `RABBITMQ_URL` `REGISTER_IP` `REGISTER_PORT` `LEXICON_DIR` `AGENT_CONFIG_TTL_SECONDS` | AI 服务 | 连接地址、注册地址、追加词表目录、企业配置缓存时间（默认 30 秒）；完整列表见 [`ai-service/.env.example`](../ai-service/.env.example) |
| AI 服务：`OCR_ENABLED`（默认 true）`OCR_MAX_PAGES`（默认 100）`OCR_RENDER_SCALE` `OCR_MIN_PAGE_CHARS` | AI 服务 | 扫描件文字识别；也可在 `zhiwei-ai.yaml` 用小写键设置 |

大模型不在部署配置里，见 §10。

### 9.5 已有环境修改基础设施密码

`.env` 里的密码只在数据卷第一次初始化时生效。已运行的环境先改账号再改 `.env`（以 MySQL 为例）：

```bash
docker exec -it zhiwei-mysql mysql -uroot -p旧密码 -e "ALTER USER 'root'@'%' IDENTIFIED BY '新密码'; ALTER USER 'root'@'localhost' IDENTIFIED BY '新密码';"
# 改 .env 里的 MYSQL_PASSWORD=新密码，然后重建引用它的容器
./start.sh
```

RabbitMQ：`docker exec zhiwei-rabbitmq rabbitmqctl change_password zhiwei 新密码`；Redis 密码来自启动参数，改 `.env` 后 `./start.sh` 即可；MinIO 在控制台（`--ports` 时 `127.0.0.1:9021`）修改，Milvus 与 MinIO 共用 `.env` 的同一组变量。全新环境直接 `./start.sh reset` 后重新部署。

## 10. 接入大模型

部署时不需要任何模型配置。每家企业在自己的控制台接入 OpenAI 兼容接口（官方、DeepSeek / 通义千问 / 硅基流动等，或中转站），费用由企业和服务商直接结算。

企业管理员登录 → 控制台「Agent 配置」→「模型服务」：

| 项 | 说明 |
| --- | --- |
| 接口地址 | 对话接口，含 `/v1`，例如 `https://api.deepseek.com/v1`；按钮可一键填入常见服务商 |
| API 密钥 | 只写不读：保存后只显示 `sk-…abcd`，留空表示保留已保存的密钥；"清除密钥"回到离线模式 |
| 对话模型 | 必填（填了地址和密钥却没填模型名，保存会被拒绝） |
| 接口协议 | `Chat Completions`（默认，几乎所有服务商都支持）或 `Responses`（OpenAI 新接口，Codex 用的就是它）。同一个中转站两种协议的速度可能差很多，而且会随时间变化（实测某中转站一段时间 Chat Completions 超时、Responses 2 秒，过一阵反过来）：用"测试连接"对比后选更快的一种 |
| 向量服务 | 默认"和对话使用同一个服务"。中转站不提供向量接口时取消勾选，单独填向量接口地址和密钥（阿里云百炼、硅基流动，或本机 Ollama：`http://host.docker.internal:11434/v1`，密钥留空）；单独填写地址时不会把对话的密钥发给它 |
| 向量模型 | 可选；留空使用内置离线向量（检索主要依赖关键词） |

"测试连接"用页面上未保存的值并行测两种接口协议和向量接口（每项最多 30 秒），分别显示回复、耗时或失败原因（如 `HTTP 401：invalid api key`），两种协议都通时标出更快的一种，可一键改用。"保存"后立即生效：运营服务通知全部 AI 实例丢弃该企业的配置缓存（通知没送到的实例最迟 `AGENT_CONFIG_TTL_SECONDS`，默认 30 秒）。

**向量怎么配**（只有"和对话使用同一个服务"勾着时，才只需要填模型名）：

| 场景 | 勾选"同一服务" | 向量接口地址 | 向量密钥 | 向量模型（示例） |
| --- | --- | --- | --- | --- |
| 对话服务本身有向量接口（OpenAI、硅基流动等） | 勾选 | —（用对话的地址） | —（用对话的密钥） | `text-embedding-3-small`、`BAAI/bge-m3` |
| 中转站没有向量接口，向量用阿里云百炼 | 不勾 | `https://dashscope.aliyuncs.com/compatible-mode/v1` | 百炼 API Key（`sk-…`） | `text-embedding-v4` |
| 向量用本机 Ollama | 不勾 | `http://host.docker.internal:11434/v1` | 留空 | `ollama list` 里的名字，如 `qwen3-embedding:0.6b`、`nomic-embed-text` |

- **Ollama**：先 `ollama pull qwen3-embedding:0.6b`，确认 `ollama serve` 在运行。Ollama 默认闲置 5 分钟就卸载模型，之后第一次提问要等模型重新加载（实测 2~20 秒，看显卡和磁盘缓存），在宿主机设环境变量 `OLLAMA_KEEP_ALIVE=24h` 后重启 Ollama 可避免；Ollama 没运行时向量化自动退回本地向量：提问只走关键词检索（BM25），照常能回答；这期间解析的文档要在 Ollama 恢复后重新切片。Windows 上用 Ollama 桌面程序（托盘常驻）比命令行 `ollama serve` 稳妥，关掉终端也不会停。Linux 服务器上 Ollama 默认只监听 `127.0.0.1`，要设 `OLLAMA_HOST=0.0.0.0` 容器才连得到（编排已为 AI 服务映射 `host.docker.internal`）；Ollama 在别的机器上就直接填它的地址。
- **批量**：各家单次条数上限不同（阿里云百炼 `text-embedding-v4` 只有 10 条），AI 服务被拒后自动缩小批量重试并记住，不需要配置。
- 测试连接通过后保存，再对已有文档执行重新切片（§12.5），已有文档才用新向量模型。

地址、密钥、对话模型任一为空时该企业是**离线模式**：抽取式回答 + 内置本地向量，解析、检索、引用、Agent 工具照常可用。各企业配置互相独立。

- **密钥安全**：密钥在 MySQL、备份、AI 服务缓存里都是密文（AES-256-GCM），只在调用模型时在内存里解密。加密密钥由 `INTERNAL_TOKEN` 派生——**更换 `INTERNAL_TOKEN` 后旧密文无法解密**（加密 PDF 的打开密码同理），页面提示"无法解密，请重新填写"，期间该企业处于离线模式。
- **换向量模型后要重新切片**：新模型只用于之后解析的文档；已有文档执行 `docker exec zhiwei-ai python -m app.rechunk`（§12.5）后才用新模型做语义检索。"文档索引"页的"全量重建索引"只重建 ES，不重新生成向量。
- 服务商不提供 `/embeddings` 时，向量化自动退回本地向量，测试连接的"向量"一行显示失败原因；可以把向量单独接到别的服务。
- **回答慢**：先点"测试连接"看两种协议的耗时，选更快的一种。中转站拥堵时带工具的请求可能排队几十秒：AI 服务在带工具的请求超过 `llm_tool_patience_seconds`（默认 10 秒）还没有输出时，并行起一条快路径（关键词路由执行工具 + 不带工具生成），谁先出字用谁；AI 服务日志 `llm turn took …s, first output …s` 记录每次模型调用的耗时，`start fast path in parallel` / `fast path answered first` 表示触发了对冲。
- **`模型服务限流（429）`**：中转站或服务商按频率 / 额度限流，稍后再试或到服务商处查看额度；遇到 429 不会回退重试，避免加重限流。
- 修改需要 `console:agent:edit` 权限（内置企业管理员角色有），每次保存是一个新版本，记入操作日志。
- 排查某企业在某实例上缓存的配置（只返回地址、模型、在线 / 离线，不返回密钥；没有缓存时 `cached: false`）：

  ```bash
  docker exec zhiwei-ai python -c "import urllib.request,os;print(urllib.request.urlopen(urllib.request.Request('http://127.0.0.1:8000/v1/config?tenantId=<企业ID>',headers={'X-Internal-Token':os.environ['INTERNAL_TOKEN']})).read().decode())"
  ```

## 11. 本地开发模式

```bash
./start.sh --dev                                        # 中间件（端口映射到 127.0.0.1）+ Nginx（挂载 frontend/dist）
cd backend && mvn clean install -DskipTests && cd ..    # 需要 JDK 21
java -jar backend/zhiwei-user/target/zhiwei-user-1.0.0.jar   # 其余 4 个服务同理
cd ai-service && python -m uvicorn app.main:app --port 8000
cd frontend && npm run dev                              # http://localhost:5173，/api 代理到 8090
```

两种形态**不要同时运行**：宿主机和容器里的服务会以同名注册到 Nacos、同时消费同一批队列。`./start.sh --dev` 会把应用容器停掉（scale 0）；切回一键部署前先停掉宿主机上的进程。`.env` 里的中间件密码不是默认值时，宿主机上的服务要设置同名环境变量（`MYSQL_PASSWORD`、`REDIS_PASSWORD`、`RABBITMQ_PASSWORD`、`MINIO_SECRET_KEY`）。

完整步骤见 [本地开发指南](development.md)。

## 12. 日常运维

### 12.1 运维界面与健康检查

#### 一条命令打开全部界面

```bash
./start.sh --ops      # Windows：.\start.ps1 -Ops
./start.sh ui         # 每个界面的地址、账号密码（取自 .env）、是否已开启
```

| 界面 | 地址 | 账号 / 密码 | 开启方式 | 用来看什么 |
| --- | --- | --- | --- | --- |
| 知微 | <http://localhost:8686> | 见 §14 | 默认 | 业务系统 |
| RabbitMQ 管理台 | <http://127.0.0.1:15672> | `RABBITMQ_USER` / `RABBITMQ_PASSWORD` | `--ports` | 队列积压、死信、消费者数 |
| Nacos 控制台 | <http://127.0.0.1:8848/nacos> | 未开启鉴权 | `--ports` | 服务实例、配置中心 |
| MinIO 控制台 | <http://127.0.0.1:9021> | `MINIO_ACCESS_KEY` / `MINIO_SECRET_KEY` | `--ports` | 原文件、解析全文、导出报表、Milvus 段文件 |
| Milvus WebUI | <http://127.0.0.1:9091/webui> | 无需登录 | `--ports` | Milvus 运行状态、慢请求 |
| Attu | <http://127.0.0.1:3001> | 无需登录，地址已预填 `milvus:19530`，点"连接" | `--tools` | 向量集合、切块内容 |
| Kibana | <http://127.0.0.1:5601> | 无需登录 | `--tools` | ES 索引、文档内容、查询调试 |
| SkyWalking | <http://127.0.0.1:8088> | 无需登录 | `--trace` | 服务拓扑、调用链、慢接口、SQL |
| Prometheus | <http://127.0.0.1:9090> | 无需登录 | `--monitor` | 抓取目标、告警、PromQL |
| Grafana | <http://127.0.0.1:3000> | admin / `GRAFANA_PASSWORD` | `--monitor` | "知微 · 服务总览"看板 |
| Swagger | <http://127.0.0.1:8081/swagger-ui.html>（8082 / 8083 / 8085 同理） | 无需登录 | `--ports` | 账号 / 知识 / 对话 / 运营服务接口文档（生产环境关闭） |
| AI 服务接口文档 | <http://127.0.0.1:8000/docs> | 无需登录 | `--ports` | FastAPI 接口文档 |

不开 Kibana 时可用 <http://127.0.0.1:9200/_cat/indices?v> 查 ES。MySQL（`127.0.0.1:3307`，root / `MYSQL_PASSWORD`）、Redis（`127.0.0.1:6379`，`REDIS_PASSWORD`）用 DBeaver、Navicat 等客户端连接（需要 `--ports`）。网关路由表：<http://127.0.0.1:8090/actuator/gateway/routes>。

#### 各界面使用要点

- **RabbitMQ**：Queues 页看 `agent.ingest.dead`（解析失败）和 `agent.consumer.failed`（消费失败）是否积压，处理见 §12.5。
- **Nacos**：先在左上角切换命名空间（默认 `zhiwei-dev`，`public` 里没有内容）。"服务列表"应有 6 个服务（5 个 Java + `zhiwei-ai`）；"配置管理"里是本环境的 8 份配置，编辑发布、历史版本回滚都在这里。
- **MinIO**：桶 `zhiwei` 存原文（`uploads/`）、解析全文和导出报表；桶 `milvus` 是 Milvus 段文件，不要手动删。用户与策略管理用 `mc` 命令行。
- **Kibana**：业务索引是 `kb_document`；在 Discover 建一个指向 `kb_document` 的数据视图（不用时间字段）即可浏览；Dev Tools 里可写 `GET kb_document/_search`。`.internal.` 开头的索引是 Kibana 自己的。
- **Attu**：集合 `zw_chunks_local_hash_384`（离线向量空间；接了向量模型的企业是 `zw_chunks_<向量空间>_<维度>`），"数据"页可按 `doc_id` 查切块原文。
- **SkyWalking**：链路列表混有健康检查、Prometheus 抓取和发件箱轮询，找业务请求时选服务（如 `zhiwei-chat`）和端点（如 `POST:/api/chat/stream`），或按持续时间排序。数据在 OAP 内存 H2 里，保留 3 天，OAP 重启即清空。Python AI 服务没挂 agent，链路到调用 `zhiwei-ai` 为止，AI 内部耗时看 Grafana"问答链路"面板。agent 日志里的 `TracedCommand ... intercept failure` 不影响业务。去掉追踪：执行一次不带 `--trace` 的 `./start.sh`，再 `docker compose --profile trace stop`。
- **Grafana**：首页是"知微 · 服务总览"，可按服务筛选；界面已设为中文。

界面语言：Nacos、Grafana、Kibana 默认中文；SkyWalking、Attu 在设置里选中文；MinIO、RabbitMQ、Prometheus、Milvus WebUI、Swagger 只有英文。

#### 健康检查

| 对象 | 地址 / 命令 |
| --- | --- |
| 所有容器 | `./start.sh status` |
| Java 服务 | `GET /actuator/health`（含 liveness / readiness）、`/actuator/metrics`、`/actuator/prometheus` |
| AI 服务 | `GET /health`（字段见 §4.3）、`/metrics` |

**监控告警**：Prometheus 抓取 5 个 Java 服务、AI 服务、RabbitMQ、Milvus 的指标（`deploy/monitoring/prometheus.yml`），告警规则在 `deploy/monitoring/alerts.yml`：

| 告警 | 条件 | 处理 |
| --- | --- | --- |
| ServiceDown | 实例 1 分钟抓不到 | `./start.sh logs <服务名>` |
| HighErrorRate / SlowApi | 5xx 超过 5% / 接口 P95 超过 2 秒 | 看 Grafana"最慢的接口"面板 |
| CircuitBreakerOpen | 熔断器打开 | 下游持续失败，先查下游 |
| JvmHeapHigh | 堆使用超过 90% 持续 10 分钟 | 调大 `JAVA_MEM_LIMIT` |
| DbPoolExhausted | 连接池有请求排队 | 调大 `maximum-pool-size` 或排查慢 SQL |
| DeadLetterBacklog / QueueBacklog | 死信队列有消息 / 普通队列积压超过 100 | 见 §12.5 |
| RerankFallbackFrequent | 远程重排频繁失败 | 检查 `RERANK_BASE_URL` |

看板 JSON 由 `deploy/monitoring/build_dashboard.py` 生成，改面板时改脚本再运行。需要推送告警时另加 Alertmanager。

### 12.2 日志

```bash
docker logs -f --tail 200 zhiwei-knowledge          # 实时
docker logs --since 1h zhiwei-chat | grep ERROR     # 最近 1 小时的错误
```

每条日志带 `trace=` 请求 ID，前端报错时显示的 traceId 可以直接在各服务日志里搜。

### 12.3 备份与恢复

```bash
bash scripts/backup.sh          # MySQL + MinIO + Nacos 配置，输出到 backups/<时间戳>/，保留最近 7 份（KEEP 可改）
bash scripts/backup.sh --all    # 另含 Milvus/etcd、Redis、Elasticsearch（会短暂停止 Milvus 与 etcd）
```

密码从环境变量或 `.env` 读取。任何一步失败都会删除这次不完整的备份目录并以非 0 退出，cron 里以退出码判断成败。建议每天执行一次，并把 `backups/` 同步到另一台机器。各数据卷的性质见 §6.1。

**恢复 MySQL**：

```bash
gzip -dc backups/<时间戳>/mysql-zhiwei_agent.sql.gz | docker exec -i -e MYSQL_PWD="$(grep '^MYSQL_PASSWORD=' .env | cut -d= -f2-)" zhiwei-mysql mysql -uroot --default-character-set=utf8mb4 zhiwei_agent
```

**恢复 Nacos 配置**（命名空间要先存在，`sh deploy/nacos/import.sh` 会创建）：

```bash
curl -X POST "http://127.0.0.1:8848/nacos/v1/cs/configs?import=true&namespace=zhiwei-prod" \
  -F "policy=OVERWRITE" -F "file=@backups/<时间戳>/nacos-zhiwei-prod.zip"
```

Nacos 删除命名空间不会删除其中的配置，要先在"配置管理"里删配置再删命名空间。

**恢复数据卷**（先 `docker compose stop` 使用该卷的容器，恢复后 `./start.sh`）：

```bash
docker run --rm -v zhiwei_minio-data:/data -v "$(pwd)/backups/<时间戳>:/backup" alpine:3.20 sh -c "rm -rf /data/* && tar xzf /backup/minio-data.tgz -C /data"
```

派生数据不必恢复：ES 在管理后台「文档索引」全量重建，向量用重新切片重建（§12.5）。

### 12.4 数据库升级

全新环境由 MySQL 初始化脚本自动执行全部升级脚本。已有环境升级版本时，执行 `deploy/mysql/upgrade/` 下新增的脚本（当前到 `013-message-tool-answered.sql`；都可重复执行，全部重跑也可以）：

```bash
PW=$(grep '^MYSQL_PASSWORD=' .env | cut -d= -f2-)
for f in deploy/mysql/upgrade/*.sql; do
  docker exec -i -e MYSQL_PWD="$PW" zhiwei-mysql mysql -uroot --default-character-set=utf8mb4 zhiwei_agent < "$f"
done
```

- `--default-character-set=utf8mb4` 不能省，否则脚本里的中文注释被双重编码。表和字段注释在 DataGrip / Navicat 里显示乱码时，执行一次 `007-fix-comment-encoding.sql`（只改注释）。
- `009-remove-packages.sql` 删除套餐与计费相关的表和字段，执行前先备份（§12.3）。
- `010-document-password.sql` 给 `kb_document` 加 `file_password`（加密 PDF 的打开密码密文）。
- `011-agent-provider-split.sql` 给 `agent_config` 加 `llm_wire_api`（接口协议）、`embedding_base_url` / `embedding_api_key`（单独的向量服务）。
- `012-mask-audit-secrets.sql` 把审计日志里已经写进去的明文 API 密钥打码（旧版本运营服务的审计参数用 `toString` 记录，会带出密钥）。升级前的备份里仍有明文，按需清理或重新生成备份，并考虑更换密钥。
- `013-message-tool-answered.sql` 给 `chat_message` 加 `tool_answered`（回答来自额度、用量等数据类工具，不算知识缺口）。

### 12.5 索引维护

- **ES 旧数据卷升级到 9.2**：Elasticsearch 9 只能读取 8.x 后期版本写过的数据目录。数据卷由 8.11 写入的环境，先用 8.19 启动一次（全新部署不需要）：

  ```bash
  docker compose stop knowledge elasticsearch
  docker run -d --name es-819 -e discovery.type=single-node -e xpack.security.enabled=false \
    -e "ES_JAVA_OPTS=-Xms512m -Xmx512m" -v zhiwei_es-data:/usr/share/elasticsearch/data \
    docker.elastic.co/elasticsearch/elasticsearch:8.19.9
  # 等 docker logs es-819 出现 started、索引状态变为 yellow/green 后
  docker stop es-819 && docker rm es-819
  ./start.sh
  ```

  也可以直接清空 `zhiwei_es-data` 后在「文档索引」全量重建。

- **全文索引重建**：管理后台「文档索引」页，单篇或全量；全量在后台执行，可重复点击（幂等）。只用已落盘的全文重建 ES，不动向量。

- **全文索引的映射升级**：读写经别名 `kb_document`，指向带时间戳的物理索引。知识服务启动时检查映射：没有索引就按映射新建；映射不对（旧版本由 ES 自动推断的索引、刚给 ES 装上 IK）就自动迁移——建新索引、从 MySQL 和对象存储回填全部可检索文档（跨企业）、原子切换别名、删旧索引，迁移期间搜索照常。日志 `search index migration done: N documents copied` 表示完成；多实例只有一个实例执行，ES 不可用时每 5 分钟重试。手动查看：`curl http://127.0.0.1:9200/_cat/aliases/kb_document`（需 `--ports`）。

- **重新切片**（向量索引）：改了切片代码（`ai-service/app/services/structure.py`、`layout.py`、`chunker.py`、`extract.py`）、`chunk_size` / `chunk_overlap` / `chunk_strategy`、领域词典或向量模型后，对已就绪的文档执行一次；新上传的文档自动按新规则处理。重新切片会把清洗后的全文一并回传知识服务，同时重写落盘全文和 ES 索引。

  切分策略 `CHUNK_STRATEGY`（Nacos `zhiwei-ai.yaml` 的 `chunk_strategy`）：默认 `structure`（识别章节结构、按节切分、每片第一行是章节路径，PDF 先清洗页眉页脚和目录）；出问题时改成 `legacy`（按字数切分），`docker restart zhiwei-ai` 后重新切片即回退。

  ```bash
  docker exec zhiwei-ai python -m app.rechunk                     # 全平台，显示进度，跑完退出
  docker exec zhiwei-ai python -m app.rechunk --kb <知识库ID>
  docker exec zhiwei-ai python -m app.rechunk --concurrency 8     # 同时处理 8 篇（默认 4，最多 16）
  docker exec zhiwei-ai python -m app.rechunk --no-wait           # 只启动后台任务
  docker exec zhiwei-ai python -m app.rechunk --status            # 查看当前 / 最近一次任务
  # 输出示例：文档 44 篇：成功 44，失败 0；片段数 78 -> 78；耗时 2.8 秒（并发 4）
  ```

  - 任务在 AI 服务进程后台运行，命令行断开不影响；AI 服务重启会中断，重新执行即可（整篇覆盖写入，幂等）；
  - 同一实例同时只允许一个任务，重复启动退出码 2；有文档失败时退出码 1（一篇失败不影响其他篇）；处理期间旧切片一直可检索；
  - 也是**向量索引的灾备恢复手段**：Milvus 数据丢失或集合被误删时，从 MinIO 原文重建全部可检索文档，集合不存在自动创建，不用重启 AI 服务；
  - 接口：`POST http://ai:8000/v1/index/rechunk?kb_id=&concurrency=`（202）、`GET http://ai:8000/v1/index/rechunk`（进度），需 `X-Internal-Token`。

- **检索词表**：`ai-service/app/resources/lexicon/` 下的 `user_dict.txt`（领域词典）和 `synonyms.txt`（同义词）。只改同义词：`docker restart zhiwei-ai`；改了领域词典：要删集合再重新切片：

  ```bash
  docker exec zhiwei-ai python -c "from pymilvus import MilvusClient; MilvusClient('http://milvus:19530').drop_collection('zw_chunks_local_hash_384')"
  docker exec zhiwei-ai python -m app.rechunk
  ```

  集合名是 `zw_chunks_<向量空间>_<维度>`，换过向量模型的按实际名字删（Attu 里能看到）。不改镜像补充词表：把文件放到宿主机目录并设置 `LEXICON_DIR`。验证 Milvus 是否加载了词典：`docker exec zhiwei-ai python -m app.check_tokenizer`。

- **检索库（Milvus）对账**：AI 服务每小时自动清理已删除 / 已被取代文档的残留向量（`index_reconcile_interval_seconds`）；手工触发 `POST http://ai:8000/v1/index/reconcile`（需 `X-Internal-Token`）。

- **从旧版本的本地 JSON 索引升级到 Milvus**：`docker exec zhiwei-ai python -m app.workers.migrate_index --dry-run` 预览，去掉 `--dry-run` 导入（向量原样搬运，不调模型，可重复执行）；`/health` 显示 `vectorStoreStatus: ok` 后可删除本地索引目录。

- **全文索引（ES）孤儿清理**：自动处理，不用手工删。
  - 删除文档时 ES 不可用：`IndexCleanupConsumer` 每 30 秒重试一次，最多 20 次（约 10 分钟）。日志 `delete document index failed (attempt n/20)` 是正常重试，`gave up after 20 attempts` 表示交给对账；
  - `SearchIndexReconciler` 每小时 47 分对账一次（多实例只有一个在跑；cron 可用 `agent.knowledge.index-reconcile-cron` 调），清理已删除 / 已被取代 / 数据库里不存在的文档；MySQL 或 ES 不可用时整轮放弃，不会误删。手工触发：

    ```bash
    docker exec zhiwei-knowledge curl -s -X POST http://localhost:8082/internal/knowledge/search-index/reconcile -H "X-Internal-Token: <INTERNAL_TOKEN>"
    ```

    返回 `checked`（扫描条数）、`removed`（清理条数），`skipped: true` 表示另一实例正在对账。Prometheus 指标 `zhiwei_search_reconcile_removed_total` 持续增长说明删除链路有问题。

- **解析失败**：文档进入死信后列表里显示失败原因，在知识库页点"重新解析"。加密 PDF 在"重新解析"时填写打开密码（§15.1）。

### 12.6 重置为干净的演示环境

**会删除全部数据，先按 §12.3 备份**：

```bash
./start.sh reset      # 输入 yes 确认，删除全部数据卷
./start.sh            # 重新部署并生成演示数据
```

### 12.7 扩容（多实例）

服务无状态，状态都在 MySQL、Redis、MinIO、Milvus：

```bash
# 去掉 container_name 后才能用 --scale；或复制一份服务定义改名
docker compose up -d --scale chat=2
```

- 多副本自动注册到 Nacos，网关和 Feign 轮询健康实例；
- 限流、额度预占、定时任务（分布式锁）都是集群级的；Redis 不可用时限流退化为单实例内存令牌桶；
- 网关多副本时在 Nginx 的 `upstream` 里追加 `server`（§7.2）；
- AI 服务多副本共享 Milvus 索引，不需要粘性路由。

容量参考见 [压测报告](load-test.md)：最先到顶的是网关 CPU（读接口）、账号服务的 BCrypt（登录）和 Milvus（问答）。Nacos 里的网关舱壁 `resilience4j.bulkhead`、对话并发上限、Hikari 连接池是**每实例**的，要跟着实例数调；令牌桶 `agent.rate-limit.*` 在 Redis 里，是**集群级**的。

### 12.8 Kubernetes 部署（Helm Chart）

Chart 在 `deploy/helm/zhiwei`，镜像与一键部署相同（§4.5）。

```bash
# 试用：中间件也装在集群里（单副本），开启演示数据
helm install zhiwei oci://ghcr.io/19937189929/zhiwei/charts/zhiwei -n zhiwei --create-namespace \
  --set global.imageRegistry=ghcr.io/19937189929/zhiwei \
  --set ingress.host=kb.example.com --set publicUrl=https://kb.example.com \
  --set secrets.jwtSecret=$(openssl rand -hex 32) --set secrets.internalToken=$(openssl rand -hex 16) \
  --set demo.enabled=true

# 生产：接入已有中间件，应用开 HPA
helm install zhiwei ... --set infra.mysql.enabled=false --set external.mysql.host=mysql.prod \
  --set autoscaling.enabled=true   # 其余组件同理，键名见 values.yaml
```

- 只有一个 Ingress，指向 Web；Web 里的 Nginx 再分发到网关（`/api`）、AI 服务（`/mcp`）、对象存储（`/zhiwei/`）；
- `publicUrl` 必须与浏览器地址完全一致（下载链接用它签名）；
- `services.web.trustedProxyCidr` 设为 Ingress Controller 的 Pod 网段（默认 `10.0.0.0/8`），限流才能按真实客户端 IP；
- 密钥在 Secret 里，`helm upgrade` 沿用已有值；也可用 `secrets.existingSecret` 引用自己管理的 Secret；
- 默认命名空间 `nacos.namespace=zhiwei-prod`；
- 内置中间件都是单副本 StatefulSet，只适合试用和测试；
- 修改 `deploy/mysql/`、`deploy/milvus/user.yaml`、`deploy/nginx/default.conf.template`、`deploy/nacos/` 后执行 `bash deploy/helm/sync-files.sh` 同步进 Chart（CI 用 `--check` 校验）。

## 13. 常见问题

| 现象 | 原因与处理 |
| --- | --- |
| 启动脚本提示 Compose 版本过低 | 升级到 2.24 及以上 |
| 启动脚本提示内存不足 | Docker Desktop → Settings → Resources → Memory 调到 8 GB 以上；WSL2 后端改 `%UserProfile%\.wslconfig` 的 `memory` |
| 拉取镜像失败（403 / 超时） | 检查 Docker 的 `registry-mirrors` 配置，去掉失效的加速器 |
| Java 容器反复重启，日志 `Failed to create parent directories for [/app/logs/...]` | 挂载的宿主机日志目录属主不对，`chown -R 10001:10001` 该目录（§6.3） |
| 某个容器一直不健康，`--wait` 超时 | `./start.sh logs <服务名>`；常见是内存不足被杀（`docker inspect` 里 `OOMKilled: true`），调大 `JAVA_MEM_LIMIT` 或 Docker 内存 |
| Java 服务启动报 `Nacos 配置缺失` 或 `Could not resolve placeholder` | 前者：对应 Data ID 没导入，`sh deploy/nacos/import.sh`（§9.2）；后者：缺环境变量（§9.4） |
| 扫描件解析失败："未识别出文字" | 扫描太模糊、倾斜或是空白页，换一份 200 DPI 以上、端正的扫描件。超过 `OCR_MAX_PAGES`（默认 100）的页不识别 |
| 扫描件解析失败："没有启用文字识别（OCR）" | `OCR_ENABLED=false`，或 OCR 引擎没装上（AI 服务日志 `ocr engine unavailable`）；官方镜像自带，本机开发执行 `pip install -r ai-service/requirements-ocr.txt` |
| 加密 PDF 提示"打开密码不正确" | 确认填的是**打开**密码（不是权限密码）；更换过 `INTERNAL_TOKEN` 后旧密文解不开，重新填写 |
| 8686 端口被占用 | `.env` 里改 `ZHIWEI_PORT` 和 `ZHIWEI_PUBLIC_URL`，重新 `./start.sh` |
| Windows 上 `--ports` 时报端口被占用 | Windows 动态保留端口。管理员执行 `net stop winnat` → `./start.sh --ports` → `net start winnat` |
| RabbitMQ / Nacos / MinIO 控制台打不开 | 默认只开放 8686，用 `./start.sh --ports`（或 `--ops`）；`./start.sh ui` 显示每个界面是否已开启 |
| MinIO 控制台登录失败 | 账号密码是 `.env` 的 `MINIO_ACCESS_KEY` / `MINIO_SECRET_KEY`（`./start.sh ui` 直接显示）；控制台端口是 **9021** |
| SkyWalking 打不开，或显示 No Data | 打不开：用 `./start.sh --trace` 启动。No Data：Java 服务没挂 agent（例如单独 `docker compose --profile trace up` 起的 OAP），用 `./start.sh --trace` 重新启动再访问几次知微 |
| `--trace` 时某个 Java 服务一直不健康，日志停在 `SkyWalking agent version: 9.8.0` 之后、CPU 几乎为 0 | SkyWalking agent 偶发的启动死锁（`docker exec zhiwei-<服务> kill -3 1` 后 `docker logs` 可见 `main` 与 `SkywalkingAgent-…-JVMService-produce-0` 互相等锁）。`docker restart zhiwei-<服务>` 即可 |
| `--trace` 卡在 skywalking-agent 或下载失败 | 镜像源都访问不了：`.env` 设 `SKYWALKING_AGENT_URL` 为能访问的 `apache-skywalking-java-agent-9.8.0.tgz` 地址后重试 |
| Grafana 用 `.env` 里的密码登录失败 | `GRAFANA_PASSWORD` 只在数据卷为空时生效；忘记密码：`docker exec zhiwei-grafana grafana cli admin reset-admin-password 新密码` |
| 运维界面端口被占用 | `.env` 里改 `GRAFANA_PORT`、`PROMETHEUS_PORT`、`SKYWALKING_UI_PORT`、`ATTU_PORT`、`KIBANA_PORT`；中间件端口在 `docker-compose.ports.yml` 里改 |
| 对话回答等到最后才一次性出现 | 反代缓冲了 SSE。自建反代 / CDN 对 `/api/chat/stream` 关闭缓冲（`proxy_buffering off` 或响应头 `X-Accel-Buffering: no`） |
| 长回答在 60 秒左右被截断 | 反代读超时太短，至少 310 秒（§7.3） |
| 全文搜索搜到已删除的文档（点开 404），`verify_demo.py` 报"全文索引与可检索文档一一对应"失败 | ES 残留了已删除文档的索引。等下一轮整点 47 分的自动对账，或按 §12.5 手工触发 |
| 上传文件报 413 | 超过 Nginx `client_max_body_size`（25m）或知识服务 20MB 上限 |
| 文档下载链接打不开 / 签名不匹配 | `ZHIWEI_PUBLIC_URL` 和浏览器地址不一致（主机名、端口、协议），改 `.env` 后 `./start.sh` |
| 文档一直"排队中" | AI 服务没连上 RabbitMQ：看 `/health` 的 `rabbitmq` 字段和 `docker logs zhiwei-ai` |
| 页面提示"××服务繁忙或暂不可用，已触发熔断保护"（HTTP 503） | 看网关日志 `gateway circuit breaker fallback for <服务>: <原因>`：`BulkheadFullException` 是并发超过网关舱壁（`zhiwei-gateway.yaml` 的 `resilience4j.bulkhead.configs.default.max-concurrent-calls`，默认 200，改完重启网关）；`TimeoutException` 是下游超过 10 秒没响应；`ConnectException` / `PrematureCloseException` 是下游没起来或连接断开；`CircuitBreakerStatusCodeException: 500` 是下游报错，看下游日志 |
| 提问提示"AI 服务繁忙，已触发熔断保护" | AI 服务不可用或连续失败；检查 AI 容器状态与 Nacos 里 `zhiwei-ai` 的实例，恢复后自动放行 |
| 回答没有引用、提示"知识库中没有检索到" | 没有相关资料；或 Milvus 不可用（`/health` 的 `vectorStoreStatus`）；或文档已过期 / 密级高于你的可见级别 |
| 改了 `.env` 的数据库密码后服务连不上 | 密码只在首次初始化时生效，按 §9.5 先改数据库账号 |
| 发版后部分用户页面 404 | 浏览器或 CDN 缓存了旧 `index.html`；CDN 也要对 `index.html` 不缓存 |
| 宿主机进程和容器同时在跑，请求时好时坏 | 两边注册了同名服务，停掉一边（§11） |

---

# 第二部分 · 使用指南

## 14. 账号与角色

登录需要"企业编码 + 用户名 + 密码"。平台方的企业编码是 `zhiwei`。演示账号（完整清单见 [演示数据说明](demo-data.md)）：

| 企业编码 | 账号 | 身份 | 密码 |
| --- | --- | --- | --- |
| `zhiwei` | `admin` | 平台超级管理员（开通 / 停用企业、菜单） | `Admin@123456` |
| `yunfan` | `zhou_my` | 云帆智造 · 企业管理员 | `Demo@123456` |
| `yunfan` | `lin_xf` | 研发中心负责人（CTO，可见机密文档） | `Demo@123456` |
| `yunfan` | `chen_j` | 知识管理员（全公司范围） | `Demo@123456` |
| `yunfan` | `wu_qian` | HRBP（自定义数据范围：研发中心 + 产品部） | `Demo@123456` |
| `yunfan` | `li_na` | 前端工程师（普通成员） | `Demo@123456` |
| `yunfan` | `deng_chao` | 前端实习生（个人额度已用完） | `Demo@123456` |
| `xinghe` | `gu_yan` | 星河咨询 · 企业管理员（未接入大模型，离线模式） | `Demo@123456` |

可见的菜单、按钮、成员和知识库由角色的**菜单 / 按钮权限**和**数据范围**（全部、本部门及以下、本部门、自定义部门、仅本人）决定；角色还规定可见的**最高文档密级**。企业管理员在「角色管理」里配置。

## 15. 用户工作台

登录后进入工作台（`/app`）：

| 菜单 | 用途 |
| --- | --- |
| 首页 | 常用入口、本月额度、最近会话；可直接输入问题开始对话 |
| 对话 | 流式问答 |
| 知识库 | 创建知识库、上传与管理文档 |
| 用量 | 近 7 / 14 / 30 天的 Token 用量、本月额度与存储空间 |
| 通知 | 解析完成 / 失败、任务指派、超期提醒等站内信 |
| 个人中心 | 昵称、密码、登录记录 |
| 我的任务 | 派给我的文档修订任务 |

### 15.1 知识库

1. 「知识库」→「新建知识库」，填写名称、描述，选择**可见范围**：仅自己 / 本部门共享 / 全公司共享。共享的知识库出现在同事的「共享给我」里。
2. 上传文档：PDF、DOCX、Markdown、TXT，单个文件不超过 20MB。同一知识库内完全相同的文件只保存一份。
3. 状态依次为 **排队中 → 解析中 → 可检索**。解析中的文档显示进度条和当前阶段（下载原文、提取文字、识别扫描页、切分、生成向量、写入检索库），完成后弹出提示。
   - **扫描件**（页面只有图片的 PDF）自动识别文字（OCR），每页约 1~2 秒，进度显示如"识别扫描页文字 3/12"；
   - **加密 PDF**：只限制打印 / 复制的直接解析；设置了**打开密码**的提示"请填写密码"，在文档的"…"菜单里选"填写密码并重新解析"，密码只以密文保存；
   - 其他失败（文件损坏、没有文字……）显示原因，可点"重新解析"。临时故障（如下载超时）自动重试，列表显示"等待第 n/3 次自动重试"。
4. 文档管理：
   - **密级**：公开 / 内部 / 机密。读者只能检索到不高于自己角色可见级别的文档；机密文档被引用时记审计日志。
   - **新版本**：旧版本变为"已被取代"、不再参与回答，保留在"历史版本"里；相关修订任务自动完成。
   - **有效期**：过期文档不再用于回答；到期前 7 天给负责人生成"即将过期"的修订任务。
   - **下载**：生成 10 分钟有效的下载链接。

### 15.2 对话

1. 「对话」→ 选择要绑定的知识库（也可不绑定）和模式：**问答**（简洁直接）、**分析**（结论 + 依据 + 建议）、**报告**（结构化长篇）。
2. 回车发送（Shift+回车换行）。生成过程中显示执行步骤（检索、调用的工具），可随时"停止"。
3. 回答中的 `[1]`、`[2]` 是引用编号，点击或点来源卡片在侧栏查看原文片段和相关度。
4. Agent 会按问题查询你的账户数据，例如"我这个月额度还剩多少""最近有哪些文档解析失败""有没有未读通知"。
5. 每条回答可 👍 / 👎；点踩进入「反馈处理」，被引用文档差评率高时生成修订任务。
6. 同一会话同时只能生成一个回答；提问过于频繁时提示稍后再试；本月 Token 额度用完后无法发起新对话。

### 15.3 我的任务

修订任务来自：被引用文档差评率偏高、文档即将过期 / 已过期、运营把"知识缺口"转成的补充资料任务。默认派给知识库创建者，有截止时间；超期未处理会通知负责人和他的上级。

- **开始处理** → 完成后点"完成"并写处理说明；无需处理的点"关闭"；
- 给来源文档上传新版本并解析成功后，相关任务**自动完成**。

## 16. 管理后台

工作台右上角「控制台」进入管理后台（`/admin`），菜单随角色不同：

| 菜单 | 用途 | 典型角色 |
| --- | --- | --- |
| 平台概览 | 用户、文档、会话、Token、解析状态等指标与趋势 | 管理员 |
| 组织架构 | 部门树、负责人、部门 Token 额度 | 企业管理员 |
| 用户管理 | 新增成员、启停、分配角色、调整个人额度、重置密码 | 企业管理员 / 部门负责人（本部门范围） |
| 角色管理 | 角色的菜单与按钮权限、数据范围、最高可见密级 | 企业管理员 |
| 菜单管理 | 维护菜单与按钮权限点（新增页面后在这里登记，再在角色里勾选） | 企业管理员 / 平台管理员 |
| 文档索引 | 跨知识库查看文档与解析状态，单篇 / 全量重建索引，文档质量排行 | 知识管理员 |
| 额度管理 | 企业每月总额度、部门额度分配（默认不限）；成员额度在用户管理里调 | 企业管理员（部门负责人可往下分配本部门额度） |
| 反馈处理 | 用户点踩的回答，标记已处理 | 运营 |
| 用量报表 | 导出用量 CSV（异步生成，每人每天 5 次，10 分钟有效的下载链接） | 管理员 |
| 操作日志 | 系统管理类操作的审计记录（敏感字段已脱敏） | 企业管理员 |
| 修订任务 | 数据范围内的全部修订任务，可指派，"扫描"立即生成待办 | 知识管理员 |
| 知识缺口 | 反复被问到但没有资料的问题（同义问题自动归并），可"转为任务"或"忽略" | 知识管理员 |
| Agent 配置 | 本企业的系统提示词、温度、检索条数、工具开关与步数、**模型服务**；每次保存生成新版本，立即生效 | 企业管理员 |
| 租户管理 | 入驻企业的开通、停用、到期时间 | 平台超级管理员 |

常见管理流程：

- **新员工入职**：「用户管理」新增成员 → 选择部门与角色 → 设置初始密码；新成员的 Token 与存储额度默认不限。
- **接入大模型**：「Agent 配置」→ 模型服务 → 填接口地址、密钥、对话模型 → 测试连接 → 保存（§10）。
- **控制模型费用**：「额度管理」设置企业每月总额度，再给部门分配月度上限，部门额度用完后该部门无法提问。「用户管理 → 调整额度」给个别成员设上限，设为 0 即暂停该成员提问。
- **处理差评**：「反馈处理」查看点踩回答 → 定位引用的文档 → 上传新版本 → 相关修订任务自动完成。
- **补充资料**：「知识缺口」按被问次数排序 → 转为任务派给知识库负责人 → 负责人上传新文档。
