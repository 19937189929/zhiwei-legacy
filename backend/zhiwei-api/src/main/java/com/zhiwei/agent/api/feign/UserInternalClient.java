package com.zhiwei.agent.api.feign;

import com.zhiwei.agent.api.dto.AuthorizationDto;
import com.zhiwei.agent.api.dto.LoginHistoryView;
import com.zhiwei.agent.api.dto.QuotaDeductRequest;
import com.zhiwei.agent.api.dto.QuotaReleaseRequest;
import com.zhiwei.agent.api.dto.QuotaReservationDto;
import com.zhiwei.agent.api.dto.QuotaReserveRequest;
import com.zhiwei.agent.api.dto.QuotaSettleRequest;
import com.zhiwei.agent.api.dto.UserQuotaDto;
import com.zhiwei.agent.api.dto.UserStatsDto;
import com.zhiwei.agent.api.dto.UserSummaryDto;
import com.zhiwei.agent.common.api.ApiResult;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.List;

/**
 * 账号服务的内部契约。调用方必须持有内部令牌，网关会拒绝来自公网的 /internal 请求。
 */
@FeignClient(name = "zhiwei-user", path = "/internal", configuration = InternalFeignConfig.class,
        fallbackFactory = DegradeFallbackFactory.UserFallback.class)
public interface UserInternalClient {

    /** 单个用户概要，含按本月口径换算的额度。 */
    @GetMapping("/users/{id}")
    ApiResult<UserSummaryDto> getUser(@PathVariable("id") Long id);

    /** 额度快照，对话服务提问前检查余额。 */
    @GetMapping("/users/quota/{id}")
    ApiResult<UserQuotaDto> getQuota(@PathVariable("id") Long id);

    /** 按实际消耗记账，不受上限约束，返回记账后的额度快照。 */
    @PostMapping("/users/quota/deduct")
    ApiResult<UserQuotaDto> deductQuota(@RequestBody QuotaDeductRequest request);



    /** 用户域统计。 */
    @GetMapping("/users/stats")
    ApiResult<UserStatsDto> stats();

    /** 预占 Token 额度。对话开始前调用，避免并发提问各自看到相同余额后一起超支。 */
    @PostMapping("/users/quota/reserve")
    ApiResult<QuotaReservationDto> reserveQuota(@RequestBody QuotaReserveRequest request);

    /** 结算预占并按实际消耗记账。 */
    @PostMapping("/users/quota/settle")
    ApiResult<Void> settleQuota(@RequestBody QuotaSettleRequest request);

    /** 释放预占，不记账。流式回答失败或用户取消时调用。 */
    @PostMapping("/users/quota/release")
    ApiResult<Void> releaseQuota(@RequestBody QuotaReleaseRequest request);

    /** 指定用户最近的登录审计记录，运营看板排查异常登录使用。 */
    @GetMapping("/users/{id}/login-history")
    ApiResult<List<LoginHistoryView>> loginHistory(@PathVariable("id") Long id,
                                                   @RequestParam("limit") int limit);

    /**
     * 上级负责人：用户所在部门的负责人；用户本人就是负责人时，沿部门树往上找上一级的负责人。没有返回 null。
     * 修订任务超期时据此升级通知。
     */
    @GetMapping("/users/{id}/leader")
    ApiResult<String> leaderOf(@PathVariable("id") Long id);

    /** 用户授权快照（权限码 + 数据范围），各服务的 @RequirePermission 与数据权限都基于它。 */
    @GetMapping("/users/{id}/authorization")
    ApiResult<AuthorizationDto> authorization(@PathVariable("id") Long id);
}
