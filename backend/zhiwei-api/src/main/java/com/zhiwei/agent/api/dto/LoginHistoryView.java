package com.zhiwei.agent.api.dto;

import java.time.LocalDateTime;

/**
 * 登录记录视图。成功与失败都返回，供用户自查异常登录，也供运营看板排查爆破。
 * id 用字符串是项目统一约定：雪花 ID 超出 JavaScript Number 的安全整数范围。
 *
 * @param id        记录 ID，字符串形式
 * @param success   是否成功
 * @param reason    失败原因；成功时为 null
 * @param ip        客户端 IP
 * @param createdAt 发生时间
 */
public record LoginHistoryView(
        String id,
        boolean success,
        String reason,
        String ip,
        LocalDateTime createdAt) {
}
