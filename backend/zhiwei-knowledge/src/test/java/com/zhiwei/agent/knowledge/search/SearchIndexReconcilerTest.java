package com.zhiwei.agent.knowledge.search;

import com.zhiwei.agent.common.context.TenantContext;
import com.zhiwei.agent.common.redis.lock.DistributedLock;
import com.zhiwei.agent.knowledge.mapper.KbDocumentMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 全文索引对账：只删终态（已删除 / 已被取代 / 不存在）的残留；ES 或 MySQL 出错整轮放弃、不误删；
 * 跨租户判断；分布式锁被占用时跳过。
 */
class SearchIndexReconcilerTest {

    private DocumentSearchService search;
    private KbDocumentMapper mapper;
    private ValueOperations<String, String> values;
    private SearchIndexReconciler reconciler;
    /** 模拟 ES 里的条目，按页交给对账。 */
    private List<List<String>> pages;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        search = mock(DocumentSearchService.class);
        mapper = mock(KbDocumentMapper.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);
        reconciler = new SearchIndexReconciler(search, mapper, new DistributedLock(redis), new SimpleMeterRegistry());
        pages = new ArrayList<>();
        when(search.scanIds(anyInt(), any())).thenAnswer(inv -> {
            Consumer<List<String>> handler = inv.getArgument(1);
            long total = 0;
            for (List<String> page : pages) {
                handler.accept(page);
                total += page.size();
            }
            return total;
        });
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void removesOnlyDocumentsThatAreNoLongerLive() {
        pages.add(List.of("1", "2", "3"));
        pages.add(List.of("4"));
        // 1、3 在用（含解析失败等非终态，由 selectLiveIds 判断）；2、4 已删除 / 已被取代 / 不存在
        when(mapper.selectLiveIds(List.of(1L, 2L, 3L))).thenReturn(List.of(1L, 3L));
        when(mapper.selectLiveIds(List.of(4L))).thenReturn(List.of());

        SearchIndexReconciler.ReconcileResult result = reconciler.reconcile();

        assertThat(result.skipped()).isFalse();
        assertThat(result.checked()).isEqualTo(4);
        assertThat(result.removed()).isEqualTo(2);
        verify(search).delete(2L);
        verify(search).delete(4L);
        verify(search, never()).delete(1L);
        verify(search, never()).delete(3L);
        // 删过东西就刷新索引，紧接着再对账不会把同一批条目重复删除
        verify(search).refresh();
    }

    @Test
    void mysqlFailureAbortsTheRoundWithoutDeleting() {
        pages.add(List.of("1", "2"));
        when(mapper.selectLiveIds(any())).thenThrow(new IllegalStateException("MySQL 不可用"));

        // 查询失败绝不能当成"文档不存在"
        assertThatThrownBy(() -> reconciler.reconcile()).isInstanceOf(IllegalStateException.class);
        verify(search, never()).delete(anyLong());
    }

    @Test
    void esFailureMidwayStopsAtThatPage() {
        pages.add(List.of("1"));
        pages.add(List.of("2"));
        when(mapper.selectLiveIds(any())).thenReturn(List.of());
        doThrow(new IllegalStateException("ES 不可用")).when(search).delete(1L);

        assertThatThrownBy(() -> reconciler.reconcile()).isInstanceOf(IllegalStateException.class);
        // 第一页删除失败即终止，后面的页不再处理
        verify(mapper, times(1)).selectLiveIds(any());
        verify(search, never()).delete(2L);
    }

    @Test
    void liveCheckIgnoresTenantSoOtherTenantsDocumentsAreNotMisjudged() {
        pages.add(List.of("1"));
        TenantContext.set(9L);
        List<Boolean> ignored = new ArrayList<>();
        doAnswer(inv -> {
            ignored.add(TenantContext.isIgnored());
            return List.of(1L);
        }).when(mapper).selectLiveIds(any());

        reconciler.reconcile();

        assertThat(ignored).containsExactly(true);
        verify(search, never()).delete(anyLong());
    }

    @Test
    void foreignEntriesAreLeftAlone() {
        pages.add(List.of("abc", "5"));
        when(mapper.selectLiveIds(List.of(5L))).thenReturn(List.of(5L));

        SearchIndexReconciler.ReconcileResult result = reconciler.reconcile();

        assertThat(result.removed()).isZero();
        verify(search, never()).delete(anyLong());
        // 没删东西不刷新，每小时的对账不给 ES 平白增加一次刷新
        verify(search, never()).refresh();
    }

    @Test
    void skipsWhenAnotherInstanceHoldsTheLock() {
        when(values.setIfAbsent(eq("zw:lock:" + SearchIndexReconciler.LOCK), anyString(), any(Duration.class)))
                .thenReturn(false);

        SearchIndexReconciler.ReconcileResult result = reconciler.reconcile();

        assertThat(result.skipped()).isTrue();
        verify(search, never()).scanIds(anyInt(), any());
    }

    @Test
    void scheduledRunSwallowsFailures() {
        when(search.scanIds(anyInt(), any())).thenThrow(new IllegalStateException("ES 不可用"));

        reconciler.scheduled();

        verify(search, never()).delete(anyLong());
    }
}
