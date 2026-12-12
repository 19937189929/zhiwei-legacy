package com.zhiwei.agent.api.dto;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;

/**
 * 存储额度预占 / 释放请求，知识服务 -> 账号服务。
 * <p>
 * 上传时按文件实际字节数预占，删除文档时按同样的大小释放；
 * 预占在账号服务里是一条带条件的 UPDATE，超出上限直接失败，不用先查再改，避免并发超卖。
 *
 * @param userId 用户 ID，字符串形式
 * @param bytes  字节数，必须大于 0
 */
public record StorageQuotaRequest(
        @NotBlank String userId,
        @Min(value = 1, message = "字节数必须大于 0") long bytes) {
}
