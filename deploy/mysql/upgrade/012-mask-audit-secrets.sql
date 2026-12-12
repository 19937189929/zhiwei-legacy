-- 知微 012：清除审计日志里的明文密钥
--   运营服务的审计切面原来用 Arrays.toString 记录参数，record 的 toString 会把"更新 Agent 配置"请求里的
--   API 密钥原样写进 sys_operation_log.detail（形如 apiKey=sk-…）。切面已改成 JSON + 打码（AuditParams），
--   这里把已经写进去的旧记录打码：字段名以 ApiKey / Password / Secret 结尾、值不是 true / false 的一律换成 ******。
--   clearApiKey=false 这类开关保留原值。
-- 可重复执行（打过码的记录不再匹配）。

SET NAMES utf8mb4;
USE zhiwei_agent;

UPDATE sys_operation_log
SET detail = REGEXP_REPLACE(detail, '([Aa]pi[Kk]ey|[Pp]assword|[Ss]ecret)=(?!true|false|\\*{6})[^\\],]+', '$1=******')
WHERE detail REGEXP '([Aa]pi[Kk]ey|[Pp]assword|[Ss]ecret)=(?!true|false|\\*{6})[^\\],]+';
