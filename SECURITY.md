# 安全说明

## 默认配置的安全边界

- 一键启动脚本首次运行时为数据库、缓存、消息队列、对象存储生成随机密码，为 JWT 与服务间调用生成随机密钥（写在 `.env`，不会进仓库）。手动部署时请自行修改 `.env.example` 中的默认值。
- 默认只对外暴露 Nginx 一个端口。中间件与业务服务只在容器网络内可达；`docker-compose.ports.yml` 映射的调试端口只绑定 `127.0.0.1`。业务服务信任网关写入的 `X-User-*` 请求头，**不要把业务服务端口暴露到公网**。
- 平台超管 `admin` 的初始密码来自 `ADMIN_PASSWORD`（默认 `Admin@123456`），首次登录后请立即修改。
- 演示数据（`scripts/seed_demo.py`）使用统一的演示密码 `Demo@123456`，**生产环境不要执行**。
- 对公网提供服务时请在 Nginx 前配置 HTTPS（见 [运维手册 §7.5](docs/operations-manual.md#75-启用-https)），并设置 `AGENT_AUTH_COOKIESECURE=true`。

## 报告漏洞

发现安全问题请不要提交公开的 Issue，通过仓库的 Security Advisories（"Report a vulnerability"）私下报告，写清影响范围与复现步骤。我们会在确认后尽快修复并致谢。
