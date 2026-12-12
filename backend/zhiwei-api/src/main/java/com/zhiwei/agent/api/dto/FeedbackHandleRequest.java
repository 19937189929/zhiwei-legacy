package com.zhiwei.agent.api.dto;

import jakarta.validation.constraints.Size;

/**
 * 反馈处置请求。
 *
 * @param note 处理备注，可为空，最多 500 字
 */
public record FeedbackHandleRequest(
        @Size(max = 500, message = "处理备注最多 500 字") String note) {
}
