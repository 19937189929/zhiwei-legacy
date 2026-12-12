package com.zhiwei.agent.chat.service;

import com.zhiwei.agent.api.dto.UserUsageDto;
import com.zhiwei.agent.api.feign.UserInternalClient;
import com.zhiwei.agent.chat.dto.UsageOverview;
import com.zhiwei.agent.chat.dto.UsagePointView;
import com.zhiwei.agent.chat.mapper.ChatMessageMapper;
import com.zhiwei.agent.chat.mapper.ConversationMapper;
import com.zhiwei.agent.chat.mapper.FeedbackMapper;
import com.zhiwei.agent.chat.mapper.UsageDailyMapper;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class UsageServiceTest {

    private final UsageDailyMapper usageMapper = mock(UsageDailyMapper.class);
    private final UserInternalClient userClient = mock(UserInternalClient.class);
    private final UsageService service = new UsageService(usageMapper, mock(ConversationMapper.class),
            mock(ChatMessageMapper.class), mock(FeedbackMapper.class), userClient);

    @Test
    void overviewFillsMissingDaysWithZeroAndSumsTotals() {
        LocalDate today = LocalDate.now();
        when(usageMapper.sumByUserAndDate(eq(7L), any())).thenReturn(List.of(
                new UsageDailyMapper.UsageRow(today, 7L, 2L, 100L, 50L),
                new UsageDailyMapper.UsageRow(today.minusDays(2), 7L, 1L, 10L, 5L)));

        UsageOverview overview = service.overview(7L, 3);

        assertThat(overview.points()).extracting(UsagePointView::date)
                .containsExactly(today.minusDays(2).toString(), today.minusDays(1).toString(), today.toString());
        assertThat(overview.points()).extracting(UsagePointView::messages).containsExactly(1L, 0L, 2L);
        assertThat(overview.messages()).isEqualTo(3);
        assertThat(overview.tokensIn()).isEqualTo(110);
        assertThat(overview.tokensOut()).isEqualTo(55);
    }

    @Test
    void windowIsClampedToNinetyDays() {
        when(usageMapper.sumByUserAndDate(eq(7L), any())).thenReturn(List.of());

        assertThat(service.overview(7L, 365).points()).hasSize(90);
        assertThat(service.overview(7L, 0).points()).hasSize(1);
    }

    @Test
    void userUsageStillReturnsUsageWhenQuotaServiceFails() {
        when(usageMapper.sumByUserAndDate(eq(7L), any())).thenReturn(List.of());
        when(userClient.getQuota(7L)).thenThrow(new IllegalStateException("user service down"));

        UserUsageDto usage = service.userUsage(7L, 7);

        assertThat(usage.recent()).hasSize(7);
        assertThat(usage.quotaLimit()).isNull();
    }
}
