package com.zhiwei.agent.api.feign;

import com.zhiwei.agent.api.dto.StorageQuotaRequest;
import com.zhiwei.agent.common.api.ApiResult;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

/**
 * 账号服务的存储额度契约，供知识服务在上传 / 删除文档时调用。
 * <p>
 * 单独一个 Feign 客户端（而不是塞进 {@link UserInternalClient}）的原因：
 * 调用方只有知识服务，单独声明可以让依赖关系更清楚，修改额度接口时也不会影响对话服务、运营后台的客户端。
 * {@code contextId} 必须显式指定，同一个服务名下的多个 Feign 客户端需要唯一标识。
 */
@FeignClient(name = "zhiwei-user", contextId = "accountStorageClient", path = "/internal/users",
        configuration = InternalFeignConfig.class,
        fallbackFactory = DegradeFallbackFactory.AccountStorageFallback.class)
public interface AccountStorageClient {

    /**
     * 预占存储额度。
     *
     * @throws com.zhiwei.agent.common.exception.BizException 通过 Results.call 转换后，
     *         额度不足为 STORAGE_EXCEEDED（413）
     */
    @PostMapping("/{id}/storage/reserve")
    ApiResult<Void> reserveStorage(@PathVariable("id") Long userId, @RequestBody StorageQuotaRequest request);

    /** 释放存储额度，删除文档时调用。 */
    @PostMapping("/{id}/storage/release")
    ApiResult<Void> releaseStorage(@PathVariable("id") Long userId, @RequestBody StorageQuotaRequest request);
}
