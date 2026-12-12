package com.zhiwei.agent.common.db.tenant;

import com.baomidou.mybatisplus.extension.plugins.handler.TenantLineHandler;
import com.zhiwei.agent.common.context.TenantContext;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.LongValue;

import java.util.Set;

/**
 * 行级租户隔离的规则：哪些表带 tenant_id、当前租户是谁、什么时候不追加条件。
 * <p>
 * 采用<b>白名单</b>而不是黑名单：只有列在 {@link #TENANT_TABLES} 里的表才会被改写。
 * 新增平台级表不会因为忘记登记而被错误地追加 tenant_id 条件导致 SQL 报错；
 * 反过来，新增租户级表必须在这里登记——表上的 tenant_id 没有默认值，漏登记的写入会直接失败，能在开发期暴露。
 * <p>
 * 不追加条件的两种情况：没有租户上下文（系统上下文：定时任务、MQ 消费者、启动任务）、
 * 处于 {@link TenantContext#ignore} 代码块内（平台级跨租户功能）。
 */
public class ContextTenantLineHandler implements TenantLineHandler {

    /** 带 tenant_id 的业务表。 */
    public static final Set<String> TENANT_TABLES = Set.of(
            "sys_user", "user_quota", "sys_notification", "sys_audit_login",
            "sys_dept", "sys_role",
            "knowledge_base", "kb_document",
            "chat_conversation", "chat_message", "chat_feedback", "chat_usage_daily",
            "sys_operation_log", "export_task", "sys_export_quota",
            "sys_dept_quota", "sys_dept_usage", "sys_tenant_usage", "agent_config",
            "kb_revision_task", "kb_gap_question");

    @Override
    public Expression getTenantId() {
        return new LongValue(TenantContext.require());
    }

    @Override
    public String getTenantIdColumn() {
        return "tenant_id";
    }

    /** 返回 true 表示这张表本次不追加租户条件。 */
    @Override
    public boolean ignoreTable(String tableName) {
        if (TenantContext.get() == null || TenantContext.isIgnored()) {
            return true;
        }
        return !TENANT_TABLES.contains(unquote(tableName).toLowerCase());
    }

    private static String unquote(String name) {
        return name.replace("`", "");
    }
}
