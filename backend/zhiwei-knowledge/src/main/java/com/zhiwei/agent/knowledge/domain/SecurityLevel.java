package com.zhiwei.agent.knowledge.domain;

import com.zhiwei.agent.api.dto.AuthorizationDto;
import com.zhiwei.agent.common.exception.BizException;

/**
 * 文档密级。数据库里存的是数字（1 / 2 / 3），业务代码一律经过这个枚举，不直接比较魔法数字。
 */
public enum SecurityLevel {

    PUBLIC(1, "公开"),
    INTERNAL(2, "内部"),
    /** 机密：只有上传者和可见机密的角色能看到，访问与被引用都写审计。 */
    CONFIDENTIAL(3, "机密");

    /** 上传时未指定密级时的默认值。 */
    public static final SecurityLevel DEFAULT = INTERNAL;

    private final int code;
    private final String label;

    SecurityLevel(int code, String label) {
        this.code = code;
        this.label = label;
    }

    public int code() {
        return code;
    }

    public String label() {
        return label;
    }

    public boolean isConfidential() {
        return this == CONFIDENTIAL;
    }

    /** 数据库值转枚举：空值按默认密级处理。 */
    public static SecurityLevel of(Integer code) {
        if (code == null) {
            return DEFAULT;
        }
        for (SecurityLevel level : values()) {
            if (level.code == code) {
                return level;
            }
        }
        throw BizException.badRequest("密级只能是 1 公开 / 2 内部 / 3 机密");
    }

    /**
     * 要求操作人能把文档设为这个密级：不能高于自己的可见密级。
     * 否则设完自己就看不到了，也等于在给自己看不到的级别做决定。
     */
    public void requireAssignableBy(AuthorizationDto who) {
        if (!who.canSeeLevel(code)) {
            throw BizException.forbidden("不能设置高于自己可见密级的文档密级");
        }
    }
}
