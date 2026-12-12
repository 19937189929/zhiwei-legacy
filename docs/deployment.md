# 部署

完整步骤（镜像、编排、数据卷、Nginx、端口、HTTPS、扩容、Helm）见 **[使用与运维手册](operations-manual.md)**。最短路径：

```bash
./start.sh --no-demo          # 生产环境不生成演示数据；Windows：start.cmd -NoDemo
```

首次运行从 `.env.example` 生成 `.env` 并填入随机密钥。不想在服务器上编译时，在 `.env` 设置 `ZHIWEI_IMAGE_PREFIX=ghcr.io/19937189929/zhiwei` 后执行 `./start.sh --pull --no-demo`（GitHub Actions 发布的 amd64 / arm64 镜像）。

| 镜像 | Dockerfile |
| --- | --- |
| `zhiwei/gateway`、`zhiwei/user`、`zhiwei/knowledge`、`zhiwei/chat`、`zhiwei/admin` | [`deploy/backend.Dockerfile`](../deploy/backend.Dockerfile)（构建参数 `MODULE` 选择模块） |
| `zhiwei/ai` | [`ai-service/Dockerfile`](../ai-service/Dockerfile) |
| `zhiwei/web`（前端 + Nginx） | [`deploy/web.Dockerfile`](../deploy/web.Dockerfile)，站点配置 [`deploy/nginx/default.conf.template`](../deploy/nginx/default.conf.template) |

## 上线检查

**密钥与账号**

- 手工准备 `.env` 时替换 `.env.example` 里的全部默认值（`JWT_SECRET` 至少 32 字节）。
- 首次启动前用 `ADMIN_PASSWORD` 设置平台超管 `admin` 的强密码；生产环境加 `--no-demo`（演示数据会开通演示企业并使用统一密码）。
- `ZHIWEI_PUBLIC_URL` 设为浏览器访问的地址（如 `https://kb.example.com`）：预签名下载链接用它签名，经 Nginx `/zhiwei/` 转发到 MinIO，不需要开放 MinIO 端口。
- `NACOS_NAMESPACE=zhiwei-prod`（Helm 默认）：关闭 Swagger、刷新令牌 Cookie 只走 HTTPS、数据库强制 TLS、跨域只放行 `ZHIWEI_PUBLIC_URL`。参数在 Nacos 生产命名空间里调，密钥只放环境变量 / Secret（见 [运维手册 §9](operations-manual.md#9-配置项与环境变量)）。

**网络**

- 只对外暴露 Nginx。业务服务信任网关写入的 `X-User-*` 请求头，端口暴露会被伪造身份；生产不要叠加 `docker-compose.ports.yml`。
- 启用 HTTPS（手册 §7.5），并设 `AGENT_AUTH_COOKIESECURE=true`，刷新令牌 Cookie 只在 HTTPS 下发送。

**数据**

- 原文件、解析全文、导出报表在 MinIO，向量在 Milvus，业务数据在 MySQL，全部挂命名卷（卷名固定 `zhiwei_*`，清单见手册 §6）；Java 服务无状态。AI 服务的 `DATA_DIR` 只在 `VECTOR_STORE=local` 时存本地索引。
- **`docker compose down -v` 会删除数据卷**，日常只用 `./start.sh stop`。
- 已有数据库升级时按编号执行 [`deploy/mysql/upgrade/`](../deploy/mysql/upgrade/) 下的脚本（手册 §12.4）。
- 所有 Java 服务把 JVM 时区固定为 `Asia/Shanghai`（`APP_TIMEZONE` 可覆盖，各服务必须一致），与数据库连接的 `serverTimezone` 一致，不依赖系统时区。
- RabbitMQ 固定 `hostname`（数据目录按 `rabbit@<主机名>` 存放）；Redis 开 AOF、`noeviction`（吊销点、登录锁、额度预占都不能被淘汰）。

**备份**

| 数据 | 性质 | `scripts/backup.sh` |
| --- | --- | --- |
| MySQL `zhiwei_agent` | 源数据 | 默认包含（`mysqldump --single-transaction`） |
| MinIO（原文件、解析全文、导出报表） | 源数据 | 默认包含 |
| Nacos 配置（三个命名空间） | 源数据（控制台调过的参数只在这里） | 默认包含（导出接口，不停机） |
| Elasticsearch 全文索引 | 派生，"全量重建索引"恢复 | `--all` |
| Milvus / etcd 向量索引 | 派生，`python -m app.rechunk` 从原文重建 | `--all` |
| Redis | 缓存与短期标记 | `--all` |

```bash
bash scripts/backup.sh          # 输出到 backups/<时间戳>/，保留最近 7 份
bash scripts/backup.sh --all
```

恢复步骤见手册 §12.3。强制重建全部有状态容器、备份恢复到临时库后，`scripts/data_fingerprint.py` 的数据指纹前后一致。

**多实例**

- 限流、额度预占、令牌吊销都在 Redis，是集群级的；Redis 不可用时限流退化为单实例令牌桶。
- 文件在 MinIO、向量在 Milvus，AI 服务可直接多实例部署，不需要粘性路由。

更多限制见 [设计取舍](design-decisions.md#已知限制)。
