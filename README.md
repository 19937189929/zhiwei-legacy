<div align="center">

<img src="frontend/public/favicon.svg" width="72" alt="知微" />

# 知微

**把散落的文档变成可追问的知识。**

上传制度、手册与报告，通过对话检索原文，得到逐句标注出处的回答。

[![License: MIT](https://img.shields.io/badge/License-MIT-2f7d6d.svg)](LICENSE)
![Java](https://img.shields.io/badge/Java-21-2f7d6d)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.0-2f7d6d)
![Python](https://img.shields.io/badge/Python-3.11%2B-2f7d6d)
![React](https://img.shields.io/badge/React-18-2f7d6d)

简体中文 · [English](README.en.md)

</div>

![对话与引用](docs/images/chat.png)

## 简介

知微是多租户的企业知识库问答平台。员工上传资料、发起对话，回答中的每个结论都带引用编号，点开即可查看原文片段；企业管理员在控制台管理组织、角色与权限、额度和知识质量，并接入自己的大模型（官方、国内服务商或中转站均可，平台不转售模型）。

Java 微服务负责账号、组织权限、知识库、会话与运营；Python 服务负责文档解析、混合检索与 Agent 推理。企业没有接入大模型时以离线模式运行，整条链路照样可用。架构与关键设计见 [架构](docs/architecture.md) 和 [设计取舍](docs/design-decisions.md)。

## 功能

**用户工作台**

- 知识库：上传 PDF、DOCX、Markdown、TXT，异步解析并显示进度条；扫描件自动 OCR，加密 PDF 填写打开密码后重新解析；同一知识库内相同文件只存一份、只解析一次；全文搜索用 IK 中文分词
- 流式对话：问答 / 分析 / 报告三种模式，可中途停止；不选知识库时检索自己能读的全部知识库；回答逐句标注引用，侧栏查看原文片段与相关度
- 回答反馈、用量与额度、登录历史、站内通知、我的任务；个人访问令牌（MCP 接入）

**企业控制台**

- 看板：用户、文档、会话、Token 与解析状态，跨服务并行聚合
- 组织与权限：部门树、角色、菜单 / 按钮权限、五种数据范围；知识库按私有 / 部门 / 全公司共享
- 额度：企业总额度 → 部门额度 → 个人额度三级管控，默认不限
- 文档运维：密级、版本、有效期，单篇或全量重建索引
- 知识运营：差评率高的文档生成修订任务，知识库答不上的问题聚合为知识缺口（额度、用量这类由工具回答的问题不算）；近 7 天热门文档
- Agent 配置：提示词、模型服务、生成参数、工具开关，保存即生效并保留版本
- 反馈处理、用量 CSV 异步导出（MinIO + 预签名下载，每日限次）、操作审计、登录审计
- 平台超管：开通、停用企业，设置到期时间，维护菜单

**AI 能力**

- 结构感知切分：PDF 先清洗页眉页脚、目录和折行，识别标题样式与"第X章 / 第X条 / 1.1"这类编号，切点只落在节的边界上，每片带章节路径（长文档评测 Hit@3 82.5% → 85%，页眉残留与跨章混杂清零）
- 混合检索：Milvus 稠密向量与内置 BM25（jieba 中文分词）两路召回，RRF 融合后**重排序（Rerank）**；读者看不到的密级文档在召回阶段即被过滤
- 重排默认用离线的句子级重排，配置后切换到 bge-reranker 等 cross-encoder 模型；42 道演示问题上 Hit@1 从 54.8% 提升到 83.3%，另 43 道不参与调词的验收题上从 44.2% 到 67.4%；接上语义向量（qwen3-embedding:0.6b）后验收题 Hit@3 从 79.1% 到 93.0%
- 中文检索词表：领域词典（"幂等""法务"不被切碎）、同义词与相对年份（"营收"→"营业收入"、"去年"→"2025"）同步到 Python 分词与 Milvus BM25
- Agent 工具调用：9 个工具的声明式注册表（知识检索、文档查找、用量、额度、知识库概况、文档状态、最近会话、未读通知、登录记录），在线走原生函数调用（资料和工具一起交给模型，够用就一次调用直接回答），离线走意图路由，一问可调用多个工具
- 模型服务：兼容任意 OpenAI 接口格式（OpenAI、DeepSeek、通义千问、中转站等），支持 Chat Completions 与 Responses 两种协议；向量服务可单独接（阿里云百炼、本机 Ollama 等）；测试连接对比两种协议的耗时，保存即生效，密钥加密存储
- **MCP Server**：Claude Desktop、Cursor 等 AI 助手用个人访问令牌接入，以用户自己的身份和权限检索知识库（与网页端同一套租户、可见性、密级规则）

## 界面

<table>
  <tr>
    <td width="50%"><img src="docs/images/login.png" alt="登录页" /><p align="center">登录页</p></td>
    <td width="50%"><img src="docs/images/knowledge.png" alt="知识库" /><p align="center">知识库与文档解析状态</p></td>
  </tr>
  <tr>
    <td width="50%"><img src="docs/images/usage.png" alt="用量分析" /><p align="center">用量与额度</p></td>
    <td width="50%"><img src="docs/images/admin-dashboard.png" alt="企业概览" /><p align="center">企业控制台 · 概览</p></td>
  </tr>
  <tr>
    <td width="50%"><img src="docs/images/admin-agent.png" alt="Agent 配置" /><p align="center">Agent 配置：对话与向量分开接入</p></td>
    <td width="50%"></td>
  </tr>
</table>

## 架构

```mermaid
flowchart LR
    Web[浏览器] --> Nginx[Nginx<br/>静态资源 / 限流]
    Nginx --> GW[Gateway]
    Nginx -- /mcp --> AI
    GW --> User[账号服务]
    GW --> Know[知识服务]
    GW --> Chat[对话服务]
    GW --> Admin[运营服务]
    Chat -- SSE --> AI[AI 服务<br/>FastAPI]
    Know -- RabbitMQ --> AI
    AI -- 解析回调 / 工具 --> Know
    AI --> Milvus[(Milvus)]
    User & Know & Chat & Admin --> DB[(MySQL)]
    User & Know & Chat & Admin & GW --> Redis[(Redis)]
    Know & Admin --> MinIO[(MinIO)]
    Know --> ES[(Elasticsearch)]
    GW & User & Know & Chat & Admin & AI -.注册发现 / 配置.-> Nacos[(Nacos)]
```

服务划分、信任链、消息拓扑与数据表见 [架构文档](docs/architecture.md)。

## 技术栈

| 层 | 选型 |
| --- | --- |
| 后端 | JDK 21（虚拟线程）、Spring Boot 4.0、Spring Cloud 2025.1、Spring Cloud Alibaba 2025.1（Nacos）、Spring Cloud Gateway、OpenFeign、Jackson 3 |
| 数据 | MySQL 8、MyBatis-Plus 3.5（复杂 SQL 写在 XML）、RabbitMQ、Elasticsearch 9（IK 中文分词）、Redis 7、MinIO、Milvus 2.6 |
| 观测 | SkyWalking、Prometheus + Grafana、requestId 全链路透传、springdoc（Swagger UI） |
| AI 服务 | FastAPI、Pydantic v2、httpx、aio-pika、pymilvus、jieba、numpy、RapidOCR |
| 前端 | React 18、TypeScript、Vite、TanStack Query、Zustand、Radix UI、Framer Motion、Recharts |
| 部署 | Docker（8 个镜像、amd64 / arm64、业务服务非 root 运行）、Docker Compose、Helm Chart、一键启动脚本、GitHub Actions |

## 快速开始

只需要 [Docker](https://www.docker.com/products/docker-desktop/)（Compose 2.24+），可用内存 8 GB 以上（推荐 12 GB），不需要安装 JDK、Python、Node.js，也不需要改配置。

```bash
git clone https://github.com/19937189929/zhiwei.git
cd zhiwei
./start.sh            # Windows：双击 start.cmd
```

脚本会检查环境、生成随机密钥、构建并启动全部服务、生成演示数据，最后打印访问地址。首次约 15~25 分钟（拉取镜像 + 编译 + 演示数据），之后约 2 分钟。国内网络加 `--cn` 使用镜像源加速构建。

打开 <http://localhost:8686>，登录页可一键填入演示账号：

| 企业编码 | 账号 | 身份 | 密码 |
| --- | --- | --- | --- |
| `zhiwei` | `admin` | 平台超级管理员（开通 / 停用企业、菜单） | `Admin@123456` |
| `yunfan` | `zhou_my` | 云帆智造 · 企业管理员 | `Demo@123456` |
| `yunfan` | `lin_xf` | 研发中心负责人（CTO，可见机密文档） | `Demo@123456` |
| `yunfan` | `chen_j` | 知识管理员（全公司范围） | `Demo@123456` |
| `yunfan` | `li_na` | 前端工程师（普通成员） | `Demo@123456` |
| `yunfan` | `deng_chao` | 前端实习生（个人额度已用完） | `Demo@123456` |
| `xinghe` | `gu_yan` | 星河咨询 · 企业管理员（未接入大模型，离线模式） | `Demo@123456` |

不同账号看到的菜单、按钮、成员、知识库和文档都不一样，详见 [演示数据说明](docs/demo-data.md)。

**接入大模型**（可选）：部署时不用配置。企业管理员登录后在控制台「Agent 配置 → 模型服务」填写自己的 OpenAI 兼容接口（接口地址、API 密钥、对话模型、接口协议；向量服务可以和对话分开配置），测试连接后保存即生效，费用由企业和模型服务商直接结算。没有接入的企业以离线模式运行：检索、引用、Agent 工具都可用，回答是从原文抽取的句子。详见 [运维手册 §10](docs/operations-manual.md)。

### 常用命令

| 命令 | 作用 |
| --- | --- |
| `./start.sh` | 启动 / 更新代码后重新构建并启动 |
| `./start.sh --no-demo` | 不生成演示数据（只有平台超管，和真实上线一样） |
| `./start.sh stop` | 停止，保留数据 |
| `./start.sh status` / `logs [服务名]` | 查看状态 / 日志 |
| `./start.sh reset` | 删除全部数据（再次确认后执行） |
| `./start.sh --ports` | 额外把内部端口映射到 `127.0.0.1`（RabbitMQ / Nacos / MinIO 控制台、Swagger、跑测试） |
| `./start.sh --ops` | 打开全部运维界面：`--ports` + SkyWalking（`--trace`）+ Prometheus / Grafana（`--monitor`）+ Attu / Kibana（`--tools`） |
| `./start.sh ui` | 列出所有运维界面的地址、账号密码与是否已开启 |
| `./start.sh --dev` | 只启动中间件，Java / Python / 前端在本机运行（见 [本地开发](docs/development.md)） |
| `./start.sh --pull` | 拉取预构建镜像，不在本机编译（在 `.env` 设置 `ZHIWEI_IMAGE_PREFIX`） |

Windows 上用 `start.cmd` 或 `.\start.ps1`，参数写法为 `-NoDemo`、`-Ports`、`-Ops`、`-Cn` 等，子命令相同。

### 端口

默认只对外开放 **8686**（Nginx：前端、接口、文档下载都走这一个端口），用 `.env` 的 `ZHIWEI_PORT` 修改。数据库、缓存、消息队列只在容器网络内可达，不会和本机已有的 MySQL、Redis 冲突；需要中间件管理界面时用 `./start.sh --ops`（只绑定 127.0.0.1），地址见 [运维手册 §12.1](docs/operations-manual.md#121-运维界面与健康检查)。部署到服务器时把 `.env` 的 `ZHIWEI_PUBLIC_URL` 改成服务器地址，见 [使用与运维手册](docs/operations-manual.md)。

### 常见问题

| 现象 | 处理 |
| --- | --- |
| 提示 Docker 内存不足 | Docker Desktop → Settings → Resources → Memory 调到 8 GB 以上 |
| 8686 端口被占用 | `.env` 里改 `ZHIWEI_PORT=8787`，重新 `./start.sh` |
| 构建时下载很慢 / 超时 | `./start.sh --cn`；Docker 镜像拉取慢需要在 Docker Desktop 里配置 registry mirror |
| 某个服务一直不健康 | `./start.sh logs <服务名>` 查看原因；`./start.sh status` 看整体状态 |
| 想重新体验一次全新部署 | `./start.sh reset` 后再 `./start.sh` |

## 文档

| 文档 | 内容 |
| --- | --- |
| [演示数据说明](docs/demo-data.md) | 演示企业、组织与账号、知识库与文档清单、演示路线 |
| [使用与运维手册](docs/operations-manual.md) | 镜像构建与部署、数据卷、Nginx、端口与配置项、HTTPS、扩容、排障；工作台与控制台使用说明 |
| [本地开发](docs/development.md) | 启动步骤、配置项、接口文档、测试、目录结构 |
| [架构](docs/architecture.md) | 服务职责、信任链、接口路由、SSE 事件、数据表、消息拓扑与定时任务 |
| [核心流程](docs/core-flows.md) | 文档解析、带引用的回答、Agent 决策、混合检索 |
| [多租户与权限设计](docs/tenant-rbac-design.md) | 租户隔离、菜单与权限码、内置角色、数据范围、接口契约 |
| [设计取舍](docs/design-decisions.md) | 关键技术选择及其代价、已知限制 |
| [压测报告](docs/load-test.md) | 读接口 / 登录 / 流式问答的逐级压测数据，网关舱壁与登录事务两个问题的根因与修复，扩容建议 |
| [前端设计](docs/frontend-design.md) | 视觉体系、动效、交互与流式对话实现 |
| [部署](docs/deployment.md) | 上线检查清单、数据持久化、备份与恢复 |

## 后续计划

- [ ] 知识库内容的细粒度（段落级）权限
- [ ] 差评按句子归因到引用文档（目前记到回答引用的全部文档）
- [ ] 用企业接入的多模态模型还原扫描件的版面与表格
- [ ] 知识缺口的语义聚类
- [ ] 父子块检索与管理端切片预览
- [ ] 告警接 Alertmanager，推送到钉钉 / 企业微信

## 参与贡献

欢迎提交 Issue 与 Pull Request，开发约定与提交前检查见 [贡献指南](CONTRIBUTING.md)；安全问题请按 [安全说明](SECURITY.md) 私下报告。

## 许可证

[MIT](LICENSE)。用到的第三方组件及其许可证见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
