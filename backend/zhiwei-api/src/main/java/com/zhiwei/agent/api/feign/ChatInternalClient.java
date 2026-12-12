package com.zhiwei.agent.api.feign;

import com.zhiwei.agent.api.dto.ChatStatsDto;
import com.zhiwei.agent.api.dto.FeedbackDto;
import com.zhiwei.agent.api.dto.FeedbackHandleRequest;
import com.zhiwei.agent.api.dto.UsageRowDto;
import com.zhiwei.agent.api.dto.UserUsageDto;
import com.zhiwei.agent.common.api.ApiResult;
import com.zhiwei.agent.common.api.PageResult;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.List;

/**
 * 对话服务的内部契约。
 * 用户用量接口同时供运营看板和 Python Agent 的 workspace_usage 工具使用。
 */
@FeignClient(name = "zhiwei-chat", path = "/internal/chat", configuration = InternalFeignConfig.class,
        fallbackFactory = DegradeFallbackFactory.ChatFallback.class)
public interface ChatInternalClient {

    /** 对话域统计与近 days 天曲线。 */
    @GetMapping("/stats")
    ApiResult<ChatStatsDto> stats(@RequestParam(value = "days", defaultValue = "14") int days);

    /** 反馈分页。 */
    @GetMapping("/feedback")
    ApiResult<PageResult<FeedbackDto>> pageFeedback(@RequestParam("page") long page,
                                                    @RequestParam("size") long size,
                                                    @RequestParam(value = "handled", required = false) Boolean handled);

    /** 标记反馈已处理；处理人由 InternalFeignConfig 透传的用户头确定。 */
    @PutMapping("/feedback/{id}")
    ApiResult<Void> handleFeedback(@PathVariable("id") Long id, @RequestBody FeedbackHandleRequest request);

    /** 单个用户近 days 天的用量。 */
    @GetMapping("/usage/{userId}")
    ApiResult<UserUsageDto> userUsage(@PathVariable("userId") Long userId,
                                      @RequestParam(value = "days", defaultValue = "7") int days);

    /** 起止日期内按天、按用户的用量明细，日期格式 yyyy-MM-dd。 */
    @GetMapping("/usage/rows")
    ApiResult<List<UsageRowDto>> usageRows(@RequestParam("start") String start,
                                           @RequestParam("end") String end);
}
