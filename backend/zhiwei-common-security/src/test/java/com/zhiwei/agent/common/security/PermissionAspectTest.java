package com.zhiwei.agent.common.security;

import com.zhiwei.agent.api.dto.AuthorizationDto;
import com.zhiwei.agent.common.exception.BizException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PermissionAspectTest {

    private static AuthorizationDto snapshot(boolean superAdmin, String... permissions) {
        return new AuthorizationDto(1L, 2L, 2004L, superAdmin, List.of("MEMBER"), Set.of(permissions),
                "SELF", false, List.of(), List.of(2001L, 2003L, 2004L), List.of("示例科技"), 2, 0L);
    }

    @RequirePermission({"a:view", "a:edit"})
    void both() {
    }

    @RequirePermission(value = {"a:view", "a:edit"}, logical = RequirePermission.Logical.OR)
    void either() {
    }

    private static RequirePermission annotation(String method) throws NoSuchMethodException {
        return PermissionAspectTest.class.getDeclaredMethod(method).getAnnotation(RequirePermission.class);
    }

    @Test
    void andRequiresEveryPermission() throws Exception {
        assertThatThrownBy(() -> PermissionAspect.verify(snapshot(false, "a:view"), annotation("both")))
                .isInstanceOf(BizException.class).hasMessageContaining("a:edit");
        assertThatCode(() -> PermissionAspect.verify(snapshot(false, "a:view", "a:edit"), annotation("both")))
                .doesNotThrowAnyException();
    }

    @Test
    void orRequiresAnyPermission() throws Exception {
        assertThatCode(() -> PermissionAspect.verify(snapshot(false, "a:edit"), annotation("either")))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> PermissionAspect.verify(snapshot(false, "b:view"), annotation("either")))
                .isInstanceOf(BizException.class);
    }

    @Test
    void superAdminBypassesChecks() throws Exception {
        assertThatCode(() -> PermissionAspect.verify(snapshot(true), annotation("both")))
                .doesNotThrowAnyException();
    }

    @Test
    void dataScopeCoversOwnRecordsAndListedDepts() {
        DataScopeFilter scope = DataScopeFilter.of(9L, List.of(2003L, 2004L));
        org.assertj.core.api.Assertions.assertThat(scope.covers(2005L, 9L)).isTrue();
        org.assertj.core.api.Assertions.assertThat(scope.covers(2004L, 1L)).isTrue();
        org.assertj.core.api.Assertions.assertThat(scope.covers(2002L, 1L)).isFalse();
        org.assertj.core.api.Assertions.assertThat(DataScopeFilter.unrestricted().coversDept(1L)).isTrue();
    }
}
