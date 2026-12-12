package com.zhiwei.agent.knowledge.entity;

import com.zhiwei.agent.knowledge.domain.KbVisibility;
import com.baomidou.mybatisplus.annotation.TableName;
import com.zhiwei.agent.common.db.entity.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 知识库，映射表 knowledge_base。documentCount 是冗余计数，上传/删除时原子更新，避免列表页每条都 count 一次。
 * <p>
 * 一个知识库归属一个创建者，可以按部门或全公司共享（visibility），是文档的分组单位，也是对话时的检索范围（chat_conversation.kb_id 指向这里）。
 * 主键与审计字段、逻辑删除标记继承自 {@link BaseEntity}。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("knowledge_base")
public class KnowledgeBase extends BaseEntity {

    /** 可见性：仅创建者。 */
    public static final String PRIVATE = "PRIVATE";
    /** 可见性：所属部门及其下级部门的成员。 */
    public static final String DEPT = "DEPT";
    /** 可见性：全公司（本租户）。 */
    public static final String TENANT = "TENANT";

    /** 所属租户。有租户上下文时插入由拦截器自动补列。 */
    private Long tenantId;

    /** 所属部门，创建时取创建者部门；DEPT 可见性与数据权限都按它判断。 */
    private Long deptId;

    /** 可见性 PRIVATE / DEPT / TENANT。 */
    private String visibility;

    /**
     * 创建者展示名、所属部门名称：列表展示用的冗余字段，不跨服务 JOIN 账号域的表。
     * 用户改昵称 / 部门改名时由账号服务的 directory.changed 事件同步，最终一致。
     */
    private String ownerName;

    private String deptName;

    /** 创建者，对应 knowledge_base.owner_id，逻辑外键关联 sys_user.id；所有用户端接口都按它做归属校验。 */
    private Long ownerId;

    /** 知识库名称，对应 knowledge_base.name，接口层限制 1~60 字符（列宽 80）。 */
    private String name;

    /** 描述，对应 knowledge_base.description，最多 500 字符，可为空。 */
    private String description;

    /**
     * 未删除文档数，对应 knowledge_base.document_count。
     * 通过 {@code KnowledgeBaseMapper#changeDocumentCount} 原子增减，不为 0 时禁止删除知识库。
     */
    private Integer documentCount;

    /** 可见性策略（多态）：由它判断可见性本身是否向某个读者授予读权限。 */
    public KbVisibility visibilityPolicy() {
        return KbVisibility.of(visibility);
    }
}
