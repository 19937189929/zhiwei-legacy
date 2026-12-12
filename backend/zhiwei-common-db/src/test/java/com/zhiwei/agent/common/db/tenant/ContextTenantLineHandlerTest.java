package com.zhiwei.agent.common.db.tenant;

import com.baomidou.mybatisplus.extension.plugins.inner.TenantLineInnerInterceptor;
import com.zhiwei.agent.common.context.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证租户拦截器对各种 SQL 的改写结果：XML 中手写的 JOIN / 子查询 / 聚合同样会被加上租户条件，
 * 平台表不受影响，系统上下文与 ignore 代码块不改写。
 */
class ContextTenantLineHandlerTest {

    private final TenantLineInnerInterceptor interceptor =
            new TenantLineInnerInterceptor(new ContextTenantLineHandler());

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private String rewrite(String sql) {
        return interceptor.parserSingle(sql, null);
    }

    @Test
    void appendsTenantConditionToSimpleSelect() {
        TenantContext.set(2L);
        String sql = rewrite("SELECT id FROM sys_user WHERE username = ?");
        assertThat(sql).contains("tenant_id = 2");
    }

    @Test
    void rewritesEveryTenantTableInJoin() {
        TenantContext.set(2L);
        String sql = rewrite("SELECT kb.id, COUNT(d.id) FROM knowledge_base kb "
                + "LEFT JOIN kb_document d ON d.kb_id = kb.id AND d.deleted = 0 "
                + "WHERE kb.deleted = 0 GROUP BY kb.id");
        assertThat(sql).contains("kb.tenant_id = 2").contains("d.tenant_id = 2");
    }

    @Test
    void leavesPlatformTablesUntouched() {
        TenantContext.set(2L);
        String sql = rewrite("SELECT m.perm FROM sys_menu m JOIN sys_role_menu rm ON rm.menu_id = m.id "
                + "JOIN sys_role r ON r.id = rm.role_id WHERE r.status = 1");
        assertThat(sql).doesNotContain("m.tenant_id").doesNotContain("rm.tenant_id").contains("r.tenant_id = 2");
    }

    @Test
    void fillsTenantColumnOnInsert() {
        TenantContext.set(3L);
        String sql = rewrite("INSERT INTO sys_notification (id, user_id, title) VALUES (1, 2, 'x')");
        assertThat(sql).contains("tenant_id").contains("3)");
    }

    @Test
    void keepsExplicitTenantColumnOnInsert() {
        TenantContext.set(3L);
        String sql = rewrite("INSERT INTO sys_notification (id, tenant_id, user_id) VALUES (1, 5, 2)");
        assertThat(sql).doesNotContain(", 3");
    }

    @Test
    void systemContextIsNotRewritten() {
        String original = "UPDATE kb_document SET cite_count = cite_count + 1 WHERE id = ?";
        assertThat(rewrite(original)).doesNotContain("tenant_id");
    }

    @Test
    void ignoreBlockIsNotRewritten() {
        TenantContext.set(2L);
        String sql = TenantContext.ignore(() -> rewrite("SELECT COUNT(*) FROM sys_user"));
        assertThat(sql).doesNotContain("tenant_id");
        // ignore 结束后恢复改写
        assertThat(rewrite("SELECT COUNT(*) FROM sys_user")).contains("tenant_id = 2");
    }

    @Test
    void callAsRestoresPreviousTenant() {
        TenantContext.set(2L);
        String inner = TenantContext.callAs(7L, () -> rewrite("SELECT id FROM sys_role"));
        assertThat(inner).contains("tenant_id = 7");
        assertThat(TenantContext.get()).isEqualTo(2L);
    }
}
