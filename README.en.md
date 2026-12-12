<div align="center">

<img src="frontend/public/favicon.svg" width="72" alt="Zhiwei" />

# Zhiwei

**Turn scattered documents into knowledge you can question.**

Upload policies, manuals and reports, then chat with them and get answers where every statement cites its source.

[![License: MIT](https://img.shields.io/badge/License-MIT-2f7d6d.svg)](LICENSE)
![Java](https://img.shields.io/badge/Java-21-2f7d6d)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.0-2f7d6d)
![Python](https://img.shields.io/badge/Python-3.11%2B-2f7d6d)
![React](https://img.shields.io/badge/React-18-2f7d6d)

[简体中文](README.md) · English

</div>

![Chat with citations](docs/images/chat.png)

## Overview

Zhiwei (知微, "seeing the whole from the small") is a multi-tenant knowledge-base Q&A platform for companies. Employees upload documents and ask questions; every conclusion in an answer carries a citation number that opens the original passage. Company admins use a console to manage departments, roles, permissions, quotas and knowledge quality, and connect their own LLM — an official API, a domestic provider or a relay. The platform does not resell models.

Java microservices own accounts, organizations and permissions, knowledge bases, conversations and operations; a Python service handles document parsing, hybrid retrieval and agent reasoning. A company that has not connected a model runs in offline mode, and the whole flow still works end to end.

The UI and the detailed documentation are in Simplified Chinese.

## Features

**Workspace**

- Knowledge bases: upload PDF, DOCX, Markdown and TXT, parsed asynchronously with a progress bar; scanned pages go through OCR, encrypted PDFs can be re-parsed with their password; identical files in a knowledge base are stored and parsed once; full-text search uses the IK Chinese analyzer
- Streaming chat in Q&A, analysis and report modes, stoppable mid-answer. Without a selected knowledge base it searches every knowledge base the user can read. Answers cite sources sentence by sentence, with a side panel showing the passages and their relevance
- Feedback, usage and quota, login history, notifications, my tasks; personal access tokens for MCP clients

**Company console**

- Dashboard: users, documents, conversations, tokens and parsing status, aggregated across services in parallel
- Organization and permissions: department tree, roles, menu and button permissions, five data scopes, document security levels (public / internal / confidential); knowledge bases shared as private, department or company-wide
- Quotas: company → department → personal, unlimited by default
- Document operations: security level, versions, expiry, re-indexing one or all documents
- Knowledge operations: documents with a high downvote rate become revision tasks; questions the knowledge base cannot answer are grouped into knowledge gaps (questions answered by tools, such as quota or usage, do not count)
- Agent configuration: prompt, model service, generation parameters and tool switches, effective on save and versioned
- Feedback handling, asynchronous CSV usage export, operation and login audit; API keys are masked in audit logs
- Platform super admin: create, suspend and expire companies; maintain menus

**AI**

- Structure-aware chunking: PDFs are cleaned of headers, footers, tables of contents and broken lines; headings and numbering ("Chapter X", "Article X", "1.1") are recognized and pieces are cut only at section boundaries, each carrying its section path
- Hybrid retrieval: dense vectors and BM25 (jieba with a domain lexicon) in Milvus, fused with RRF and then reranked; documents a reader may not see are filtered out at recall time
- A Chinese lexicon (domain words, synonyms, relative years) shared by Python tokenization and Milvus BM25. On 43 held-out evaluation questions, plugging in a semantic embedding model (`qwen3-embedding:0.6b` via Ollama) raised Hit@3 from 79.1% to 93.0%
- Agent tools: a declarative registry of 9 tools (knowledge search, document lookup, usage, quota, knowledge base overview, document status, recent conversations, unread notifications, login history). Online it uses native function calling; offline it routes by intent
- Model service: any OpenAI-compatible API, with both the Chat Completions and the Responses protocol; the embedding service can be configured separately (Alibaba Cloud Bailian, a local Ollama, ...); keys are stored encrypted
- **MCP server**: Claude Desktop, Cursor and other assistants connect with a personal access token and search the knowledge bases under the user's own identity, with the same tenant, visibility and security-level rules as the web app

## Screenshots

<table>
  <tr>
    <td width="50%"><img src="docs/images/login.png" alt="Sign-in" /><p align="center">Sign-in</p></td>
    <td width="50%"><img src="docs/images/knowledge.png" alt="Knowledge base" /><p align="center">Knowledge base and parsing status</p></td>
  </tr>
  <tr>
    <td width="50%"><img src="docs/images/usage.png" alt="Usage" /><p align="center">Usage and quota</p></td>
    <td width="50%"><img src="docs/images/admin-dashboard.png" alt="Company overview" /><p align="center">Company console</p></td>
  </tr>
  <tr>
    <td width="50%"><img src="docs/images/admin-agent.png" alt="Agent configuration" /><p align="center">Agent configuration: chat and embedding services</p></td>
    <td width="50%"></td>
  </tr>
</table>

## Tech stack

| Layer | Choices |
| --- | --- |
| Backend | JDK 21 (virtual threads), Spring Boot 4.0, Spring Cloud 2025.1, Spring Cloud Alibaba 2025.1 (Nacos), Spring Cloud Gateway, OpenFeign, Jackson 3 |
| Data | MySQL 8, MyBatis-Plus 3.5, RabbitMQ, Elasticsearch 9 (IK analyzer), Redis 7, MinIO, Milvus 2.6 |
| Observability | SkyWalking, Prometheus + Grafana, end-to-end request IDs, springdoc (Swagger UI) |
| AI service | FastAPI, Pydantic v2, httpx, aio-pika, pymilvus, jieba, numpy, RapidOCR |
| Frontend | React 18, TypeScript, Vite, TanStack Query, Zustand, Radix UI, Framer Motion, Recharts |
| Deployment | Docker (8 images, amd64 / arm64), Docker Compose, Helm chart, one-command start script, GitHub Actions |

## Quick start

All you need is [Docker](https://www.docker.com/products/docker-desktop/) (Compose 2.24+) with at least 8 GB of memory (12 GB recommended). No JDK, Python or Node.js, and nothing to configure.

```bash
git clone https://github.com/19937189929/zhiwei.git
cd zhiwei
./start.sh            # Windows: double-click start.cmd
```

The script checks the environment, generates random secrets into `.env`, builds and starts every service, waits until all health checks pass, generates a demo dataset through the public APIs and prints the URL. The first run takes about 15–25 minutes; later starts take about 2 minutes. Add `--cn` to use mainland China mirrors during the build.

Open <http://localhost:8686>. The login page can fill in the demo accounts for you:

| Company | User | Role | Password |
| --- | --- | --- | --- |
| `zhiwei` | `admin` | Platform super admin (companies, menus) | `Admin@123456` |
| `yunfan` | `zhou_my` | Company admin | `Demo@123456` |
| `yunfan` | `lin_xf` | CTO, can see confidential documents | `Demo@123456` |
| `yunfan` | `chen_j` | Knowledge admin (company-wide) | `Demo@123456` |
| `yunfan` | `li_na` | Frontend engineer (regular member) | `Demo@123456` |
| `yunfan` | `deng_chao` | Intern (personal quota used up) | `Demo@123456` |
| `xinghe` | `gu_yan` | Admin of a second company (offline mode) | `Demo@123456` |

Each account sees different menus, buttons, members, knowledge bases and documents. See [demo data](docs/demo-data.md) (Chinese) for all accounts and suggested demo scenarios.

**Connect an LLM** (optional): nothing to set at deployment. A company admin opens **Agent 配置 → 模型服务** in the console, fills in an OpenAI-compatible endpoint (base URL, API key, chat model, protocol; the embedding service can point elsewhere), tests the connection and saves — it takes effect immediately, and the company pays its provider directly. Without a model, retrieval, citations and agent tools all work, and answers are sentences extracted from the sources.

| Command | What it does |
| --- | --- |
| `./start.sh` | Start, or rebuild and restart after pulling new code |
| `./start.sh --no-demo` | Skip demo data (only the platform admin, like a real installation) |
| `./start.sh stop` / `status` / `logs [service]` | Stop (data kept) / status / logs |
| `./start.sh reset` | Delete all data (asks for confirmation) |
| `./start.sh --ports` | Also map internal ports to `127.0.0.1` (consoles, Swagger, end-to-end tests) |
| `./start.sh --ops` | Open every ops UI: `--ports` + SkyWalking + Prometheus / Grafana + Attu / Kibana |
| `./start.sh --dev` | Only middleware in Docker; run Java / Python / frontend on the host (see [development](docs/development.md)) |
| `./start.sh --pull` | Pull prebuilt multi-arch images instead of compiling (set `ZHIWEI_IMAGE_PREFIX` in `.env`) |

On Windows use `start.cmd` or `.\start.ps1` with `-NoDemo`, `-Ports`, `-Ops`, `-Dev`, `-Cn`; subcommands are the same.

Only port **8686** (Nginx: frontend, API and document downloads) is exposed; change it with `ZHIWEI_PORT` in `.env`. Databases, caches and queues stay inside the container network. When deploying to a server, set `ZHIWEI_PUBLIC_URL` in `.env` to the address users open — see the [operations manual](docs/operations-manual.md) (Chinese). A Helm chart is in `deploy/helm/zhiwei`.

## Documentation

All documents are in Chinese: [operations manual](docs/operations-manual.md) · [development](docs/development.md) · [architecture](docs/architecture.md) · [core flows](docs/core-flows.md) · [multi-tenancy and permissions](docs/tenant-rbac-design.md) · [design decisions](docs/design-decisions.md) · [load test](docs/load-test.md) · [frontend design](docs/frontend-design.md) · [deployment](docs/deployment.md)

## Contributing

Issues and pull requests are welcome; see [CONTRIBUTING.md](CONTRIBUTING.md). Please report security issues privately as described in [SECURITY.md](SECURITY.md).

## License

[MIT](LICENSE). Third-party components and their licenses are listed in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
