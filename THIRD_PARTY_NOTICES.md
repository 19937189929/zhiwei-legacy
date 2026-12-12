# 第三方组件与许可证

知微本身以 [MIT](LICENSE) 许可发布。下面列出它依赖、打包或在部署时运行的主要第三方组件及其许可证，以便二次开发和再分发时核对。完整的依赖清单以各构建文件为准（`backend/**/pom.xml`、`ai-service/requirements*.txt`、`frontend/package.json`）。

## 打进知微镜像的依赖

这些组件会随知微的应用镜像一起分发。

| 组件 | 用途 | 许可证 |
| --- | --- | --- |
| Spring Boot、Spring Cloud、Spring Cloud Gateway、OpenFeign、Spring Data Elasticsearch | Java 服务框架 | Apache-2.0 |
| Spring Cloud Alibaba、Nacos 客户端 | 注册与配置中心客户端 | Apache-2.0 |
| MyBatis-Plus | 数据访问 | Apache-2.0 |
| Resilience4j | 熔断、舱壁 | Apache-2.0 |
| Jackson、jjwt、Micrometer、springdoc-openapi | JSON、JWT、指标、接口文档 | Apache-2.0 |
| Logback | 日志 | EPL-1.0 / LGPL-2.1 双许可 |
| Hibernate Validator | 参数校验 | Apache-2.0 |
| **MySQL Connector/J** | MySQL 驱动 | **GPL-2.0 + Universal FOSS Exception**（见下） |
| FastAPI、Pydantic、PyYAML、python-docx、jieba、mcp、onnxruntime、Pillow | AI 服务 | MIT / MIT-CMU |
| uvicorn、httpx、pypdf、shapely | AI 服务 | BSD-3-Clause |
| pypdfium2（含 PDFium） | PDF 渲染（OCR 前） | BSD-3-Clause / Apache-2.0 |
| numpy | 向量计算 | BSD-3-Clause 及其附带组件的宽松许可证 |
| aio-pika、pymilvus、prometheus-client、RapidOCR、OpenCV | MQ、向量库客户端、指标、OCR | Apache-2.0 |
| cryptography | 密钥加密 | Apache-2.0 或 BSD-3-Clause |
| React、React Router、TanStack Query、Zustand、Radix UI、Framer Motion、Recharts、cmdk、sonner、react-markdown | 前端 | MIT |
| lucide-react | 图标 | ISC |
| Bricolage Grotesque（`@fontsource-variable/bricolage-grotesque`） | 前端字体 | SIL OFL-1.1 |

**MySQL Connector/J**：许可证是 GPL-2.0，但带有 Oracle 的 [Universal FOSS Exception](https://oss.oracle.com/licenses/universal-foss-exception/)，允许它与 MIT 等开源许可证的程序一起分发。知微以 MIT 发布不受影响；如果你把二次开发的版本闭源分发，请自行评估，或换成 MariaDB Connector/J（LGPL-2.1）。

**Logback**：EPL-1.0 / LGPL-2.1 双许可，作为未修改的库动态链接使用，不影响知微的许可证。

## 知微发布的 Elasticsearch 镜像

`deploy/elasticsearch.Dockerfile` 在官方镜像上安装 IK 中文分词插件，镜像随知微的发布流程一起推送（`<registry>/elasticsearch:9.2.8-ik`）。

| 组件 | 许可证 |
| --- | --- |
| Elasticsearch 9.2 官方镜像 | Elastic License 2.0（镜像内 `LICENSE.txt`；Elastic 的源码另以 SSPL / AGPL-3.0 提供） |
| [IK Analysis for Elasticsearch](https://github.com/infinilabs/analysis-ik) | Apache-2.0 |

知微只把 Elasticsearch 当作独立运行的服务通过 HTTP 调用，没有修改或链接它的代码，Elasticsearch 的许可证不会影响知微。但分发这个镜像时，镜像里的 Elasticsearch 仍按它自己的许可证授权；Elastic License 2.0 不允许把 Elasticsearch 作为托管服务对外提供。需要更宽松的选项时，可以换用 OpenSearch（Apache-2.0，需要同步调整客户端与插件）。

## 部署时运行的中间件（不打进知微镜像）

`docker-compose.yml` 和 Helm Chart 直接拉取官方镜像，以独立服务运行，知微通过网络协议访问：

| 组件 | 许可证 |
| --- | --- |
| MySQL 8.0 社区版 | GPL-2.0 |
| Redis 7.4 | BSD-3-Clause（7.4 之后的版本改为 RSALv2 / SSPL，升级前请核对） |
| RabbitMQ 3.12 | MPL-2.0 |
| MinIO（Chainguard 构建） | AGPL-3.0 |
| Milvus 2.6、etcd 3.5 | Apache-2.0 |
| Nacos 2.3 | Apache-2.0 |
| SkyWalking 9.7、Prometheus、Attu | Apache-2.0 |
| Grafana 12 | AGPL-3.0 |
| Kibana 9.2 | 与 Elasticsearch 相同 |
| Nginx | BSD-2-Clause |

MinIO、Grafana 是 AGPL：按原样以独立服务运行不影响知微；修改了它们的源码并通过网络对外提供服务时，需要按 AGPL 公开修改。Grafana、Kibana、Attu 只在 `--monitor` / `--tools` 时启用，可以不部署。

## 只在开发时使用

| 组件 | 用途 | 许可证 |
| --- | --- | --- |
| PyMuPDF（fitz） | 生成长文档切片评测用的 PDF（`ai-service/tests/data/chunking/build.py`，需要时手动安装） | AGPL-3.0 |
| pytest、pytest-asyncio、Vitest、jsdom、TypeScript、Vite | 测试与构建 | MIT / Apache-2.0 |
| k6 | 压测（以容器运行） | AGPL-3.0 |

PyMuPDF 和 k6 不在任何运行时依赖里，也不进镜像：评测用的 PDF 已经生成好并提交在仓库里，运行和二次开发都不需要安装它们。

## 演示数据

`deploy/demo/corpus/` 下的公司、人物、制度、邮箱和数字都是为演示虚构的，与真实机构无关，随知微一起以 MIT 许可发布。
