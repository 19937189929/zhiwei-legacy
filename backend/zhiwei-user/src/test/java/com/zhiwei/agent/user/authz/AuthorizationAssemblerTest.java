package com.zhiwei.agent.user.authz;

import com.zhiwei.agent.api.dto.AuthorizationDto;
import com.zhiwei.agent.user.entity.SysDept;
import com.zhiwei.agent.user.entity.SysRole;
import com.zhiwei.agent.user.entity.SysTenant;
import com.zhiwei.agent.user.entity.SysUser;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 授权快照计算规则：角色启停、数据范围并集、DEPT_AND_CHILD 子树展开、CUSTOM 部门、超级管理员。
 * 示例组织：示例科技(2001) ─ 研发中心(2003) ─ 前端组(2004) / 后端组(2005)。
 */
class AuthorizationAssemblerTest {

    private static final Map<Long, List<Long>> SUBTREES = Map.of(
            2003L, List.of(2003L, 2004L, 2005L),
            2004L, List.of(2004L));

    @Test
    void deptManagerSeesWholeSubtree() {
        AuthorizationDto dto = assemble(user(2003L), tenant(2L), List.of(role(1L, "DEPT_MANAGER", "DEPT_AND_CHILD", 1)));

        assertThat(dto.allData()).isFalse();
        assertThat(dto.scopeDeptIds()).containsExactlyInAnyOrder(2003L, 2004L, 2005L);
        assertThat(dto.dataScope()).isEqualTo("DEPT_AND_CHILD");
        assertThat(dto.superAdmin()).isFalse();
    }

    @Test
    void multipleRolesTakeUnionAndAllWins() {
        AuthorizationDto dto = assemble(user(2004L), tenant(2L), List.of(
                role(1L, "MEMBER", "SELF", 1),
                role(2L, "KNOWLEDGE_ADMIN", "ALL", 1)));

        assertThat(dto.allData()).isTrue();
        assertThat(dto.scopeDeptIds()).isEmpty();
        assertThat(dto.dataScope()).isEqualTo("ALL");
        assertThat(dto.roles()).containsExactly("MEMBER", "KNOWLEDGE_ADMIN");
    }

    @Test
    void disabledRoleIsIgnored() {
        AuthorizationDto dto = assemble(user(2004L), tenant(2L), List.of(
                role(1L, "MEMBER", "SELF", 1),
                role(2L, "AUDITOR", "ALL", 0)));

        assertThat(dto.allData()).isFalse();
        assertThat(dto.roles()).containsExactly("MEMBER");
        assertThat(dto.dataScope()).isEqualTo("SELF");
    }

    @Test
    void customScopeUsesCheckedDeptsPlusOwnDept() {
        AuthorizationDto dto = AuthorizationAssembler.assemble(user(2004L), tenant(2L), List.of(
                        role(7L, "AUDITOR", "CUSTOM", 1),
                        role(8L, "LEAD", "DEPT", 1)),
                List.of("console:log:view"), SUBTREES::get, Map.of(7L, List.of(2002L, 2006L)), List.of());

        assertThat(dto.scopeDeptIds()).containsExactlyInAnyOrder(2002L, 2006L, 2004L);
        assertThat(dto.dataScope()).isEqualTo("CUSTOM");
    }

    @Test
    void platformTenantAdminIsSuperAdmin() {
        AuthorizationDto dto = assemble(user(1001L), tenant(1L), List.of(role(101L, "TENANT_ADMIN", "ALL", 1)));
        assertThat(dto.superAdmin()).isTrue();
        assertThat(dto.has("platform:tenant:create")).isTrue();

        AuthorizationDto acmeAdmin = assemble(user(2001L), tenant(2L), List.of(role(201L, "TENANT_ADMIN", "ALL", 1)));
        assertThat(acmeAdmin.superAdmin()).isFalse();
        assertThat(acmeAdmin.has("platform:tenant:create")).isFalse();
    }

    @Test
    void pathIdsComeFromAncestors() {
        SysDept dept = new SysDept();
        dept.setId(2004L);
        dept.setAncestors("0,2001,2003");
        assertThat(AuthorizationAssembler.pathIdsOf(dept)).containsExactly(2001L, 2003L, 2004L);
    }

    private static AuthorizationDto assemble(SysUser user, SysTenant tenant, List<SysRole> roles) {
        return AuthorizationAssembler.assemble(user, tenant, roles, Set.of("knowledge:base:view"),
                SUBTREES::get, Map.of(), List.of());
    }

    private static SysUser user(Long deptId) {
        SysUser user = new SysUser();
        user.setId(9L);
        user.setTenantId(2L);
        user.setDeptId(deptId);
        return user;
    }

    private static SysTenant tenant(Long id) {
        SysTenant tenant = new SysTenant();
        tenant.setId(id);
        return tenant;
    }

    private static SysRole role(Long id, String code, String scope, int status) {
        SysRole role = new SysRole();
        role.setId(id);
        role.setCode(code);
        role.setDataScope(scope);
        role.setStatus(status);
        return role;
    }
}
