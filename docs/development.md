# 本地开发

只想跑起来体验、不改代码时直接 `./start.sh`，见 [README](../README.md)。

## 环境要求

JDK 21、Maven 3.8+、Python 3.11+、Node.js 20+、Docker（Desktop 或 Engine + Compose v2）。

## 1. 启动基础设施

```bash
./start.sh --dev        # Windows：start.cmd -Dev
```

只在容器里启动中间件与 Nginx，应用服务不启动（`docker-compose.dev.yml` 里 scale 为 0），首次启动自动建表并执行升级脚本。生成的 `.env` 用默认密码，与各服务的本地默认值一致，宿主机上的服务不用额外配置。不要同时运行容器里的应用服务：两套服务会以同名注册到 Nacos。

| 组件 | 地址 | 账号 |
| --- | --- | --- |
| MySQL | `127.0.0.1:3307` | `root / zhiwei123` |
| Redis | `127.0.0.1:6379` | 密码 `zhiwei123` |
| RabbitMQ 控制台 | <http://localhost:15672> | `zhiwei / zhiwei123` |
| Nacos 控制台 | <http://localhost:8848/nacos> | 未开启鉴权 |
| Elasticsearch | <http://localhost:9200> | 9.2 单节点 |
| MinIO API / 控制台 | <http://localhost:9020> / <http://localhost:9021> | `zhiwei / zhiwei123456` |
| Milvus | `127.0.0.1:19530`，<http://localhost:9091/healthz> | 2.6 单机版，对象存储复用 MinIO 的 `milvus` 桶 |

数据库结构 = `deploy/mysql/init/01-schema.sql` + `deploy/mysql/upgrade/` 下按编号执行的升级脚本（都可重复执行），已有 MySQL 的升级方法见 [运维手册 §12.4](operations-manual.md#124-数据库升级)。

## 2. Java 服务

```bash
cd backend && mvn clean install -DskipTests
java -jar backend/zhiwei-user/target/zhiwei-user-1.0.0.jar      # knowledge / chat / admin / gateway 同理，各开一个终端
```

启动顺序不限，服务经 Nacos 互相发现。首次启动只有平台超管 `zhiwei / admin / Admin@123456`，演示数据用 `python scripts/seed_demo.py` 生成（见 [演示数据](demo-data.md)）。

- 必须用 JDK 21 构建：更高版本下 Lombok 不生成 getter，编译会失败。
- 只改了公共模块（`zhiwei-common*`、`zhiwei-api`）时，`mvn install` 不会刷新服务的 fat jar，要对服务 `mvn clean install`。Windows 上服务运行时 jar 被占用，先停服务再构建。
- 改了会被缓存的 DTO（如授权快照 `AuthorizationDto`）要同时升级 `RedisKeys.AUTHZ_SCHEMA`，否则旧缓存反序列化后新字段是默认值。

## 3. AI 服务

```bash
cd ai-service
python -m venv .venv
.venv/bin/python -m pip install -r requirements.txt     # Windows：.venv\Scripts\python
cp .env.example .env
.venv/bin/python -m uvicorn app.main:app --reload --port 8000
```

大模型不在 `.env` 里配置：企业管理员在控制台「Agent 配置 → 模型服务」接入自己的接口，AI 服务按提问人所属企业拉取。没有接入时是离线模式：本地哈希向量、从检索片段抽取回答，其余流程照常可用。

## 4. 前端

```bash
cd frontend && npm install && npm run dev
```

打开 <http://localhost:5173>，开发服务器把 `/api` 代理到网关 `8090`。

## 配置

Java 的连接参数、连接池、熔断、额度等都在 Nacos（开发环境命名空间 `zhiwei-dev`，`./start.sh --dev` 时已导入），`application.yml` 只剩端口、服务名、Nacos 连接、路由与 MyBatis 映射。

- 改参数：Nacos 控制台 → 命名空间"开发环境" → 配置管理；仓库里的初始配置在 `deploy/nacos/<环境>/`，改后 `FORCE=1 sh deploy/nacos/import.sh dev` 覆盖，新增配置项三套环境一起加，`python deploy/nacos/check.py` 查漂移。
- AI 服务在宿主机运行时 `.env` 里 `NACOS_CONFIG_ENABLED=true` 才读 Nacos，`.env` 里写了的优先。
- 宿主机上用到的环境变量：

| 变量 | 默认值 | 使用方 |
| --- | --- | --- |
| `MYSQL_HOST` / `MYSQL_PORT` / `MYSQL_USER` / `MYSQL_PASSWORD` | `127.0.0.1` / `3307` / `root` / `zhiwei123` | Java |
| `REDIS_HOST` / `REDIS_PORT` / `REDIS_PASSWORD` | `127.0.0.1` / `6379` / `zhiwei123` | Java |
| `RABBITMQ_HOST` / `RABBITMQ_PORT` | `127.0.0.1` / `5672` | Java |
| `RABBITMQ_URL` | `amqp://zhiwei:zhiwei123@127.0.0.1:5672/` | Python |
| `NACOS_ADDR` | `127.0.0.1:8848` | Java |
| `ES_URIS` | `http://127.0.0.1:9200` | Java |
| `MINIO_ENDPOINT` / `MINIO_ACCESS_KEY` / `MINIO_SECRET_KEY` / `MINIO_BUCKET` | `http://127.0.0.1:9020` / `zhiwei` / `zhiwei123456` / `zhiwei` | Java |
| `JWT_SECRET` | 本地默认值 | Java，至少 32 字节，各服务一致 |
| `INTERNAL_TOKEN` | `zhiwei-internal-dev-token` | Java / Python，两侧一致 |
| `AI_SERVICE_URL` | `http://127.0.0.1:8000` | Java |
| `JAVA_KNOWLEDGE_URL` / `JAVA_CHAT_URL` | `http://127.0.0.1:8082` / `8083` | Python |
| `VECTOR_STORE` | `milvus` | Python，`local` 用本地 JSON 索引（离线 / 单测） |
| `MILVUS_URI` / `MILVUS_TOKEN` | `http://127.0.0.1:19530` / 空 | Python |
| `APP_TIMEZONE` | `Asia/Shanghai` | Java，账期与定时任务按它算，各服务一致 |

完整配置项、三套环境的区别、改后要不要重启见 [运维手册 §9](operations-manual.md#9-配置项与环境变量)。

**链路追踪**：`docker compose --profile trace up -d` 启动 SkyWalking，宿主机上的 Java 进程加 `-javaagent:/path/to/skywalking-agent.jar -Dskywalking.agent.service_name=<服务名>`；不挂 agent 时日志的 `trace` 用网关生成的 requestId。

**接口文档**：各服务直连 `http://localhost:{8081,8082,8083,8085}/swagger-ui.html`，分 `public` / `internal` 两组，内部接口要填 `X-Internal-Token`。

## 写代码时的约定

- 有并发写入者的行不要 `updateById` 整行写回：只更新改动的列，状态流转用 XML 条件更新（CAS）并检查影响行数。
- 事务里的外部操作（MinIO、ES、远程调用、缓存失效）用 `AfterCommit.run` 放到提交之后。
- 同类内部调用 `@Transactional` 方法不生效，需要事务时用 `TransactionTemplate`。
- 列表筛选放在后端，不要在分页结果上再做前端过滤。
- 不要用 `ON DUPLICATE KEY UPDATE` 的返回值判断"是否新插入"（冲突时驱动也返回 1），用普通 `INSERT` 捕获 `DuplicateKeyException`。
- 消费者不要捕获异常后吞掉（等于确认并丢弃消息）：抛出后本地退避重试 4 次，仍失败进 `agent.consumer.failed` 待重放；要去重用 `ConsumerIdempotency.runOnce`。
- SQL：简单查询用 Lambda 条件构造器，复杂的写 XML，不用 `@Select` / `@Update` 注解。

## 测试

| 范围 | 命令 | 数量 |
| --- | --- | --- |
| Java | `cd backend && mvn test` | 178 |
| Python | `cd ai-service && .venv/bin/python -m pytest -q` | 235 |
| 前端 | `cd frontend && npm test`；`npm run build` 做严格类型检查 | 27 |
| 端到端 | `./start.sh --ports` 后 `bash scripts/run_e2e.sh` | 8 套 211 项 |
| 演示数据 | `python scripts/verify_demo.py` | 37 项 |
| 检索 / 切片评测 | `python -m tests.retrieval_eval`、`python -m tests.chunk_eval` | 打印对比表，达标线写在单测里 |
| 压测 | `python scripts/load/run_load.py`（需 `--ports --monitor`，跑前备份） | 见 [压测报告](load-test.md) |
| 数据指纹 | `python scripts/data_fingerprint.py out.json` | 容器重建 / 备份恢复前后对比 |
| README 截图 | `python scripts/readme_screenshots.py [--chrome <浏览器路径>]` | 用演示数据重新生成 `docs/images/`，接入的模型地址和密钥会换成示例值 |

- 端到端测试会开通 `acme`、`partner` 两个测试企业：跑前 `bash scripts/backup.sh --all`，跑完按 [运维手册 §12.3](operations-manual.md#123-备份与恢复) 恢复。
- Python 测试和评测依赖 jieba 分词：没装时分词退化，评测数字会低得多。宿主机环境不全时在 AI 服务容器里跑（把 `app`、`tests`、`pytest.ini` 拷进容器，Milvus 用 `MILVUS_URI=http://milvus:19530`）。
- Milvus 相关用例连不上 Milvus 时整组跳过。

## 目录结构

```text
backend/       Java 多模块：zhiwei-common*（公共）、zhiwei-api（跨服务 DTO 与 Feign）、gateway、user、knowledge、chat、admin
ai-service/    FastAPI：app/api（接口）、app/services（抽取、切块、向量、检索、Agent、工具）、app/workers（MQ 消费）、tests
frontend/      React + TypeScript：src/pages/user、src/pages/admin、src/components、src/styles
deploy/        SQL、Nacos、Nginx、Milvus、监控、Helm、演示语料、镜像
scripts/       演示数据、端到端测试、数据校验、压测、备份
docs/          文档
```
