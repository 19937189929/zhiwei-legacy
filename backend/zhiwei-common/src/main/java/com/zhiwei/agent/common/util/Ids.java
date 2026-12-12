package com.zhiwei.agent.common.util;

import com.zhiwei.agent.common.exception.BizException;

/**
 * 主键转换工具。数据库使用 Long 雪花 ID，对外 JSON 一律用字符串，
 * 避免 JavaScript Number 精度丢失导致前端把 ID 改掉。
 */
public final class Ids {

    private Ids() {
    }

    /** Long 转字符串，null 安全。 */
    public static String str(Long id) {
        return id == null ? null : Long.toString(id);
    }

    /**
     * 解析必填的 ID，为空或不是数字时抛 400。
     *
     * @param fieldName 字段名，用于拼接错误提示
     */
    public static Long parse(String id, String fieldName) {
        if (id == null || id.isBlank()) {
            throw BizException.badRequest(fieldName + " 不能为空");
        }
        try {
            return Long.valueOf(id);
        } catch (NumberFormatException e) {
            throw BizException.badRequest(fieldName + " 格式不正确");
        }
    }

    /** 解析可选的 ID，为空或格式不对时返回 null，不抛异常。用于"传了就用，不传就新建"一类的参数。 */
    public static Long parseQuietly(String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(id);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
