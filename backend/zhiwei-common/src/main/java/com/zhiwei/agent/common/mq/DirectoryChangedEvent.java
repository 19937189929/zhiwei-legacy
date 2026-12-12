package com.zhiwei.agent.common.mq;

/**
 * 组织目录变更事件，账号服务 -> 其他服务。
 * <p>
 * 其他服务为了列表展示会冗余"创建者名称""部门名称"（例如 knowledge_base.owner_name / dept_name），
 * 而不是跨服务 JOIN 账号域的表——那样一旦按服务拆库就会失效。代价是名称会变：
 * 用户改昵称、部门改名时账号服务发出本事件，订阅方把冗余字段改掉，最终一致。
 * <p>
 * 经事务消息表投递（至少一次），按 (kind, id) 覆盖写，重复消费结果不变，天然幂等。
 *
 * @param tenantId 租户
 * @param kind     USER 或 DEPT
 * @param id       用户 ID 或部门 ID
 * @param name     新名称（用户为展示名：昵称，空则用户名）
 */
public record DirectoryChangedEvent(Long tenantId, String kind, Long id, String name) {

    public static final String USER = "USER";
    public static final String DEPT = "DEPT";

    public static DirectoryChangedEvent user(Long tenantId, Long userId, String displayName) {
        return new DirectoryChangedEvent(tenantId, USER, userId, displayName);
    }

    public static DirectoryChangedEvent dept(Long tenantId, Long deptId, String name) {
        return new DirectoryChangedEvent(tenantId, DEPT, deptId, name);
    }
}
