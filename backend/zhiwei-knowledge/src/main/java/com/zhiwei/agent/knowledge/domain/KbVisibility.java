package com.zhiwei.agent.knowledge.domain;

import com.zhiwei.agent.api.dto.AuthorizationDto;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.knowledge.entity.KnowledgeBase;

import java.util.Locale;

/**
 * 知识库可见性。每种可见性自己决定"是否向某个读者授予读权限"（多态），
 * 新增一种可见性只需要加一个常量，不用到处改 switch。
 * <p>
 * 这里只回答"可见性本身是否授权"；创建者和数据范围覆盖其部门的管理者总是可读，由 KnowledgeAccess 先判断。
 */
public enum KbVisibility {

    /** 仅创建者（以及数据范围覆盖其部门的管理者）。 */
    PRIVATE {
        @Override
        public boolean grantsRead(KnowledgeBase base, AuthorizationDto reader) {
            return false;
        }
    },

    /** 所属部门及其下级部门的成员：知识库所属部门在读者的部门路径（根 → 本部门）上。 */
    DEPT {
        @Override
        public boolean grantsRead(KnowledgeBase base, AuthorizationDto reader) {
            return base.getDeptId() != null && reader.deptPathIds() != null
                    && reader.deptPathIds().contains(base.getDeptId());
        }
    },

    /** 全公司（跨租户由租户拦截器兜底，别的企业在 SQL 层面就查不到）。 */
    TENANT {
        @Override
        public boolean grantsRead(KnowledgeBase base, AuthorizationDto reader) {
            return true;
        }
    };

    public abstract boolean grantsRead(KnowledgeBase base, AuthorizationDto reader);

    /** 数据库值转枚举：空值视为私有（最小权限）。 */
    public static KbVisibility of(String value) {
        if (value == null || value.isBlank()) {
            return PRIVATE;
        }
        try {
            return valueOf(value.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw BizException.badRequest("可见性只能是 PRIVATE / DEPT / TENANT");
        }
    }
}
