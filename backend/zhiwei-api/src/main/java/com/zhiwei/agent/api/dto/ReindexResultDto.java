package com.zhiwei.agent.api.dto;

/**
 * 索引重建结果。运营后台触发全量重建后展示成功/失败数量与耗时。
 * 重建指用落盘的全文重写 ES 全文索引，只处理 READY 文档，不会重新解析文件，也不涉及 Python 的向量索引。
 * 字段与知识服务的 DocumentService.ReindexResult 一一对应。
 *
 * @param total     参与重建的文档数（READY 状态）
 * @param succeeded 成功写入 ES 的数量
 * @param failed    失败数量；超时未完成的既不计成功也不计失败
 * @param elapsedMs 本次调用耗时（毫秒）
 */
public record ReindexResultDto(int total, int succeeded, int failed, long elapsedMs) {
}
