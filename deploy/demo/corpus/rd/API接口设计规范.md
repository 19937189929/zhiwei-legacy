# API 接口设计规范

文件编号：YF-RD-005　　版本：V2.0

## 1. 风格

对外接口采用 RESTful 风格。URL 使用名词复数和小写短横线，如 `/api/devices/{id}/alarm-rules`；动作用 HTTP 方法表达：GET 查询、POST 新建、PUT 整体修改、PATCH 部分修改、DELETE 删除。

## 2. 版本

对外开放接口在路径中带版本号：`/open/v1/...`。不兼容的变更必须升级版本，旧版本至少保留 6 个月并提前 3 个月通知客户。

## 3. 统一响应

```json
{ "code": 0, "message": "ok", "data": {}, "traceId": "c1f0e8..." }
```

`code` 为 0 表示成功；业务错误码为 5 位数字，前 3 位对应 HTTP 状态码（如 40300 无权限、42900 限流）。`traceId` 用于排查问题，客户反馈问题时须提供。

## 4. 分页

请求参数 `page`（从 1 开始）、`size`（默认 20，最大 100）；返回 `records`、`total`、`page`、`size`。大数据量导出不使用分页接口，改用异步导出。

## 5. 鉴权

开放接口使用 AppKey + AppSecret 签名鉴权：请求头携带 `X-App-Key`、`X-Timestamp`、`X-Signature`，签名算法为 HMAC-SHA256，时间戳与服务器相差超过 5 分钟的请求被拒绝，防止重放。

## 6. 限流

每个 AppKey 默认每秒 50 次请求，超过返回 HTTP 429 并携带 `Retry-After` 头。客户可申请提高限额。

## 7. 幂等

创建类接口支持请求头 `Idempotency-Key`，同一个 Key 在 24 小时内重复请求返回第一次的结果，不会重复创建。
