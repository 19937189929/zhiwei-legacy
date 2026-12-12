package com.zhiwei.agent.knowledge.service;

import com.zhiwei.agent.common.mq.MqConstants;
import com.zhiwei.agent.knowledge.dto.IngestResultRequest;
import com.zhiwei.agent.knowledge.entity.KbDocument;
import com.zhiwei.agent.knowledge.mapper.KbDocumentMapper;
import com.zhiwei.agent.knowledge.mq.KnowledgeEventPublisher;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 解析失败的处理：文件本身的问题（没有文字、需要密码）直接置为失败，临时故障才按 30 秒间隔自动重试；
 * 需要打开密码的 PDF 在列表里被标出来，前端据此在重新解析时要求填写密码。
 */
class IngestFailureTest {

    private KbDocumentMapper mapper;
    private KnowledgeEventPublisher publisher;
    private DocumentIngestService service;

    @BeforeEach
    void setUp() {
        mapper = mock(KbDocumentMapper.class);
        publisher = mock(KnowledgeEventPublisher.class);
        // 失败路径只用到 mapper、知识库缓存、发布器与进度；其余协作者传 null（DocumentLookup 等无法被 Mockito 内联改写）
        service = new DocumentIngestService(mapper, null, mock(KnowledgeBaseService.class),
                null, null, null, publisher, null, new ParseProgressStore(mock(StringRedisTemplate.class)), 2_000_000);
        when(mapper.recordIngestFailure(any(), anyInt(), anyString(), anyInt())).thenReturn(1);
    }

    @Test
    void permanentFailureIsFinalAtOnce() {
        when(mapper.selectById(7L)).thenReturn(document(0));

        service.handleResult(7L, failed("PDF 设置了打开密码，请在“重新解析”时填写密码", false));

        // 上限传成本次的次数（1），SQL 里 attempts + 1 >= 1 直接落 FAILED，也不投递重试消息
        verify(mapper).recordIngestFailure(eq(7L), eq(0), anyString(), eq(1));
        verify(publisher, never()).scheduleRetry(any(), anyInt());
    }

    @Test
    void transientFailureStillRetries() {
        when(mapper.selectById(7L)).thenReturn(document(0));

        service.handleResult(7L, failed("下载原文超时", null));

        verify(mapper).recordIngestFailure(eq(7L), eq(0), anyString(), eq(MqConstants.MAX_INGEST_ATTEMPTS));
        verify(publisher).scheduleRetry(any(), eq(1));
    }

    @Test
    void passwordFailureIsFlaggedOnlyForFailedPdf() {
        KbDocument doc = document(1);
        doc.setStatus("FAILED");
        doc.setErrorMessage("PDF 打开密码不正确，请重新填写");
        assertThat(doc.needsPassword()).isTrue();
        doc.setFileType("docx");
        assertThat(doc.needsPassword()).isFalse();
        doc.setFileType("pdf");
        doc.setErrorMessage("未提取到文本");
        assertThat(doc.needsPassword()).isFalse();
    }

    private static KbDocument document(int attempts) {
        KbDocument doc = new KbDocument();
        doc.setId(7L);
        doc.setKbId(1L);
        doc.setTenantId(2L);
        doc.setOwnerId(3L);
        doc.setTitle("董事会材料");
        doc.setFileType("pdf");
        doc.setStatus("PROCESSING");
        doc.setAttempts(attempts);
        return doc;
    }

    private static IngestResultRequest failed(String error, Boolean retryable) {
        return new IngestResultRequest("FAILED", 0, 0, "", error, 0, retryable);
    }
}
