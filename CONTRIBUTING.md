# 贡献指南

## 提交 Issue

- **Bug**：写清复现步骤、期望结果与实际结果，附上相关服务的日志。接口响应体里的 `traceId`（也在响应头 `X-Request-Id` 中）就是请求 ID，可在各服务日志的 `trace=` 字段里串起同一次请求。
- **功能建议**：说明使用场景和要解决的问题。

## 开发环境

按 [本地开发](docs/development.md) 启动中间件和各个服务。只改 Python 或前端时可以只启动涉及的部分，端到端验证需要整套服务。

## 代码约定

**通用**

- 注释与文档使用简体中文，说明"为什么"，不复述代码。
- 不提交密钥、`.env`、`data/` 与构建产物，详见 `.gitignore`。

**Java**

- 状态、角色、类型用枚举（`common.enums` 或模块内 `enums` 包），不在业务代码里写字符串字面量。
- 请求体一律加 `@Valid`，格式校验写在 DTO 的约束注解上，Service 只处理业务规则。
- 业务错误抛 `BizException`，由全局异常处理统一转换为响应。
- 跨服务调用通过 `zhiwei-api` 中的 Feign 客户端和 `Results.call`，不跨库读表。
- import 分两组：项目与第三方包按字母排序，空一行后是 `java.*`；不用全限定类名代替 import。
- 新接口加 Swagger 的 `@Operation(summary = ...)`，Controller 有 `@Tag`。
- 表结构变更同时修改 `deploy/mysql/init/01-schema.sql`，并在 `deploy/mysql/upgrade/` 增加按编号排序、可重复执行的升级脚本。

**Python**

- 与 Java 的交互只经过 `app/services/java_client.py`。
- 新增配置项写进 `app/core/config.py` 并同步 `.env.example`。

**前端**

- 接口类型集中在 `src/lib/types.ts`，请求统一走 `src/lib/http.ts`。
- 颜色、间距等使用 `src/styles` 中的设计 token，不在组件里写死色值。

## 提交前检查

```bash
cd backend && mvn test
cd ai-service && .venv/bin/python -m pytest -q
cd frontend && npm test && npm run build
```

全部通过后再提交。GitHub Actions 会在 PR 上执行同样的检查，外加编排文件、Nacos 配置（三套环境结构一致）与 Helm Chart 校验。涉及完整链路的改动，再跑一次端到端测试：

```bash
./start.sh --ports
bash scripts/run_e2e.sh
```

## Pull Request

- 一个 PR 只做一件事，标题说明改了什么。
- 描述里写清动机、主要改动和验证方式；有界面变化时附截图。
- 涉及接口、配置或表结构的变化，同步更新 `docs/` 中对应的文档。

## 许可

提交的代码以 [MIT](LICENSE) 协议发布。
