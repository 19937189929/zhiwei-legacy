package com.zhiwei.agent.common.enums;

/**
 * 角色的数据范围。一个用户有多个角色时取并集，任一为 ALL 即 ALL。
 * 无论哪种范围，本人创建的数据始终可见。
 */
public enum DataScope {
    /** 本租户全部数据。 */
    ALL,
    /** 本部门及所有下级部门。 */
    DEPT_AND_CHILD,
    /** 仅本部门。 */
    DEPT,
    /** 角色上勾选的部门（sys_role_dept）。 */
    CUSTOM,
    /** 仅本人。 */
    SELF;

    public static DataScope of(String value) {
        if (value == null) {
            return SELF;
        }
        for (DataScope scope : values()) {
            if (scope.name().equalsIgnoreCase(value)) {
                return scope;
            }
        }
        return SELF;
    }
}
