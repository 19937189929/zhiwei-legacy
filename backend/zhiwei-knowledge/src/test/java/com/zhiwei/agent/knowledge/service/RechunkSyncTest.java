package com.zhiwei.agent.knowledge.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.knowledge.entity.KbDocument;
import com.zhiwei.agent.knowledge.mapper.KbDocumentMapper;
import com.zhiwei.agent.knowledge.search.DocumentSearchService;
import com.zhiwei.agent.knowledge.storage.StorageService;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 重新切片后的同步：只带片段数时只改数据库；带了清洗后的全文时一并重写落盘全文和 ES 索引，
 * ES 写失败不影响片段数（全文已落盘，可以再重建索引）。
 */
class RechunkSyncTest {

    private KbDocumentMapper mapper;
    private StorageService storage;
    private DocumentSearchService search;
    private DocumentIngestService service;

    @BeforeAll
    static void initTableInfo() {
        // Lambda 条件构造器要读实体的表信息，单测里没有 MyBatis 启动流程，手动注册一次
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), KbDocument.class);
    }

    @BeforeEach
    void setUp() {
        mapper = mock(KbDocumentMapper.class);
        storage = mock(StorageService.class);
        search = mock(DocumentSearchService.class);
        service = new DocumentIngestService(mapper, null, mock(KnowledgeBaseService.class), null, storage, search,
                null, null, new ParseProgressStore(mock(StringRedisTemplate.class)), 10);
        when(mapper.update(isNull(), any())).thenReturn(1);
        when(mapper.selectById(7L)).thenReturn(new KbDocument());
    }

    @Test
    void countOnlyDoesNotTouchStorageOrIndex() {
        service.updateChunkCount(7L, 5, null);

        verify(mapper).update(isNull(), any());
        verify(storage, never()).writeExtracted(anyLong(), anyString());
        verify(search, never()).index(any(), anyString());
    }

    @Test
    void fullTextIsStoredTruncatedAndReindexed() {
        service.updateChunkCount(7L, 5, "  第一条 目的。为规范报销行为制定本制度。  ");

        // 去掉首尾空白后截到 max-content-chars（这里是 10）
        verify(storage).writeExtracted(7L, "第一条 目的。为规范");
        verify(search).index(any(), eq("第一条 目的。为规范"));
    }

    @Test
    void indexFailureKeepsTheUpdate() {
        doThrow(new IllegalStateException("es down")).when(search).index(any(), anyString());

        service.updateChunkCount(7L, 5, "全文");

        verify(storage).writeExtracted(7L, "全文");
    }

    @Test
    void notReadyDocumentIsRejectedBeforeWritingAnything() {
        when(mapper.update(isNull(), any())).thenReturn(0);

        assertThatThrownBy(() -> service.updateChunkCount(7L, 5, "全文")).isInstanceOf(BizException.class);
        verify(storage, never()).writeExtracted(anyLong(), anyString());
    }
}
