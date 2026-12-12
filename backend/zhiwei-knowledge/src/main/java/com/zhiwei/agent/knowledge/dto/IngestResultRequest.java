package com.zhiwei.agent.knowledge.dto;

import com.zhiwei.agent.common.enums.DocumentStatus;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

/**
 * Python 解析完成后的回调载荷，由 ai-service 的 {@code JavaClient.report_ingest} 发送到
 * {@code POST /internal/knowledge/documents/{id}/ingest-result}。
 * fullText 用于写入 ES 和落侧车文件，服务端会做长度上限校验，防止异常大报文打爆内存。
 *
 * @param status       解析结果：{@code READY} 成功；其他值（Python 固定发 {@code FAILED}）一律按失败处理并进入重试
 * @param chunkCount   切出的片段数，成功时写入 kb_document.chunk_count；失败时为 0
 * @param charCount    Python 统计的全文字符数。仅作参考，Java 以截断后实际落盘的 fullText 长度为准
 * @param fullText     抽取出的全文，成功时落盘为 {@code {documentId}.txt} 并写入 ES；为空会被视为解析失败
 * @param errorMessage 失败原因，写入 kb_document.error_message（截断到 400 字）；成功时为 null
 * @param tokensUsed   解析阶段的估算 token 数（向量化消耗），当前只记录不计费，可为 null
 */
public record IngestResultRequest(
        @NotBlank String status,
        @PositiveOrZero Integer chunkCount,
        @PositiveOrZero Integer charCount,
        String fullText,
        @Size(max = 2000) String errorMessage,
        @PositiveOrZero Integer tokensUsed,
        Boolean retryable) {

    /**
     * 失败能否靠自动重试解决。AI 服务对"文件本身的问题"（没有文字、需要密码、密码不对、格式损坏）传 false，
     * 这类失败重试多少次结果都一样，直接置为失败、让用户处理，不再空等三轮。旧版本不传时按可重试处理。
     */
    public boolean shouldRetry() {
        return retryable == null || retryable;
    }

    /** 是否解析成功。只认 READY（忽略大小写），其他任何值都按失败处理。 */
    public boolean succeeded() {
        return DocumentStatus.READY.name().equalsIgnoreCase(status);
    }
}
