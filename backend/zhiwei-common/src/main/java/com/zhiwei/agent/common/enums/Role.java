package com.zhiwei.agent.common.enums;

/**
 * 账号类型：普通用户与管理员，只用于兼容与展示。
 * 实际权限走 RBAC：角色（sys_role）关联菜单 / 按钮权限、数据范围与可见密级，接口用 {@code @RequirePermission} 校验，
 * 依据是账号服务计算的授权快照，不看这个枚举。
 * <p>
 * 以枚举名字符串存入 sys_user.role，并写入 JWT 的 role claim 与 X-User-Role 请求头。
 */
public enum Role {
    /** 普通用户：管理自己的知识库、文档与对话。 */
    USER,
    /** 运营管理员：额外可访问 /api/admin/**（用户管理、看板、Agent 配置、反馈处理）。 */
    ADMIN;

    /**
     * 宽松解析角色名，忽略大小写。
     *
     * @param value 角色名，可为 null
     * @return 对应角色；null 或无法识别时按最小权限回退为 {@link #USER}
     */
    public static Role of(String value) {
        if (value == null) {
            return USER;
        }
        for (Role role : values()) {
            if (role.name().equalsIgnoreCase(value)) {
                return role;
            }
        }
        return USER;
    }
}
