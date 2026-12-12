package com.zhiwei.agent.user.controller;

import com.zhiwei.agent.api.dto.AuthorizationDto;
import com.zhiwei.agent.common.api.ApiResult;
import com.zhiwei.agent.common.api.PageResult;
import com.zhiwei.agent.common.context.TenantContext;
import com.zhiwei.agent.common.security.AuthorizationService;
import com.zhiwei.agent.common.security.RequirePermission;
import com.zhiwei.agent.user.audit.Audited;
import com.zhiwei.agent.common.security.RequirePermission.Logical;
import com.zhiwei.agent.user.dto.SystemDtos.DeptNode;
import com.zhiwei.agent.user.dto.SystemDtos.DeptRequest;
import com.zhiwei.agent.user.dto.SystemDtos.IdView;
import com.zhiwei.agent.user.dto.SystemDtos.MeView;
import com.zhiwei.agent.user.dto.SystemDtos.MenuIdsRequest;
import com.zhiwei.agent.user.dto.SystemDtos.MenuNode;
import com.zhiwei.agent.user.dto.SystemDtos.MenuUpdateRequest;
import com.zhiwei.agent.user.dto.SystemDtos.PasswordRequest;
import com.zhiwei.agent.user.dto.SystemDtos.QuotaRequest;
import com.zhiwei.agent.user.dto.SystemDtos.RoleDetail;
import com.zhiwei.agent.user.dto.SystemDtos.RoleIdsRequest;
import com.zhiwei.agent.user.dto.SystemDtos.RoleRequest;
import com.zhiwei.agent.user.dto.SystemDtos.RoleView;
import com.zhiwei.agent.user.dto.SystemDtos.StatusRequest;
import com.zhiwei.agent.user.dto.SystemDtos.TenantCreateRequest;
import com.zhiwei.agent.user.dto.SystemDtos.TenantUpdateRequest;
import com.zhiwei.agent.user.dto.SystemDtos.TenantView;
import com.zhiwei.agent.user.dto.SystemDtos.UserCreateRequest;
import com.zhiwei.agent.user.dto.SystemDtos.UserEditRequest;
import com.zhiwei.agent.user.dto.SystemDtos.UserView;
import com.zhiwei.agent.user.service.AuthMeService;
import com.zhiwei.agent.user.service.DeptService;
import com.zhiwei.agent.user.service.MenuService;
import com.zhiwei.agent.user.service.RoleService;
import com.zhiwei.agent.user.service.SystemUserService;
import com.zhiwei.agent.user.service.TenantService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 系统管理接口（/api/system/**）。功能权限全部由 {@link RequirePermission} 声明，权限码与 sys_menu.perm 一一对应；
 * 数据权限与防越权规则在各 Service 里。网关只负责认证，不判断这里的任何权限。
 * 所有写操作标注 {@link Audited}：成功后经事务消息表发出审计事件，由运营服务写入审计日志。
 */
@Tag(name = "系统管理")
@RestController
@RequestMapping("/api/system")
public class SystemController {

    private final AuthMeService authMeService;
    private final DeptService deptService;
    private final RoleService roleService;
    private final MenuService menuService;
    private final SystemUserService userService;
    private final TenantService tenantService;
    private final AuthorizationService authorizationService;

    public SystemController(AuthMeService authMeService, DeptService deptService, RoleService roleService,
                            MenuService menuService, SystemUserService userService,
                            TenantService tenantService, AuthorizationService authorizationService) {
        this.authMeService = authMeService;
        this.deptService = deptService;
        this.roleService = roleService;
        this.menuService = menuService;
        this.userService = userService;
        this.tenantService = tenantService;
        this.authorizationService = authorizationService;
    }

    // ------------------------------------------------------------------ 当前用户

    @Operation(summary = "当前用户的租户、部门、角色、权限码与导航菜单")
    @GetMapping("/auth/me")
    public ApiResult<MeView> me() {
        return ApiResult.ok(authMeService.me());
    }

    // ------------------------------------------------------------------ 部门

    /** 用户管理页也需要部门树做筛选，所以拥有用户查看权限也可以读。 */
    @Operation(summary = "部门树")
    @GetMapping("/depts")
    @RequirePermission(value = {"system:dept:view", "system:user:view"}, logical = Logical.OR)
    public ApiResult<List<DeptNode>> depts() {
        return ApiResult.ok(deptService.tree());
    }

    @Operation(summary = "新增部门")
    @PostMapping("/depts")
    @RequirePermission("system:dept:create")
    @Audited("新增部门")
    public ApiResult<IdView> createDept(@Valid @RequestBody DeptRequest request) {
        return ApiResult.ok(deptService.create(request));
    }

    @Operation(summary = "修改部门（含移动）")
    @PutMapping("/depts/{id}")
    @RequirePermission("system:dept:edit")
    @Audited("修改部门")
    public ApiResult<Void> updateDept(@PathVariable("id") Long id, @Valid @RequestBody DeptRequest request) {
        deptService.update(id, request);
        return ApiResult.ok();
    }

    @Operation(summary = "删除部门")
    @DeleteMapping("/depts/{id}")
    @RequirePermission("system:dept:delete")
    @Audited("删除部门")
    public ApiResult<Void> deleteDept(@PathVariable("id") Long id) {
        deptService.delete(id);
        return ApiResult.ok();
    }

    // ------------------------------------------------------------------ 角色

    @Operation(summary = "角色列表")
    @GetMapping("/roles")
    @RequirePermission(value = {"system:role:view", "system:user:view"}, logical = Logical.OR)
    public ApiResult<List<RoleView>> roles() {
        return ApiResult.ok(roleService.list());
    }

    @Operation(summary = "角色详情（含菜单与自定义部门）")
    @GetMapping("/roles/{id}")
    @RequirePermission("system:role:view")
    public ApiResult<RoleDetail> role(@PathVariable("id") Long id) {
        return ApiResult.ok(roleService.detail(id));
    }

    @Operation(summary = "新增角色")
    @PostMapping("/roles")
    @RequirePermission("system:role:create")
    @Audited("新增角色")
    public ApiResult<IdView> createRole(@Valid @RequestBody RoleRequest request) {
        return ApiResult.ok(roleService.create(request));
    }

    @Operation(summary = "修改角色")
    @PutMapping("/roles/{id}")
    @RequirePermission("system:role:edit")
    @Audited("修改角色")
    public ApiResult<Void> updateRole(@PathVariable("id") Long id, @Valid @RequestBody RoleRequest request) {
        roleService.update(id, request);
        return ApiResult.ok();
    }

    @Operation(summary = "删除角色")
    @DeleteMapping("/roles/{id}")
    @RequirePermission("system:role:delete")
    @Audited("删除角色")
    public ApiResult<Void> deleteRole(@PathVariable("id") Long id) {
        roleService.delete(id);
        return ApiResult.ok();
    }

    @Operation(summary = "分配角色菜单")
    @PutMapping("/roles/{id}/menus")
    @RequirePermission("system:role:assign-menu")
    @Audited("分配角色菜单")
    public ApiResult<Void> assignMenus(@PathVariable("id") Long id, @Valid @RequestBody MenuIdsRequest request) {
        roleService.assignMenus(id, request.menuIds());
        return ApiResult.ok();
    }

    // ------------------------------------------------------------------ 菜单

    /** 角色编辑需要菜单树，所以拥有角色查看权限也可以读。 */
    @Operation(summary = "菜单树（含按钮，本企业能使用的全部菜单）")
    @GetMapping("/menus")
    @RequirePermission(value = {"system:menu:view", "system:role:view"}, logical = Logical.OR)
    public ApiResult<List<MenuNode>> menus() {
        return ApiResult.ok(menuService.menuTree(tenantService.requireTenant(TenantContext.require())));
    }

    @Operation(summary = "修改菜单（平台）")
    @PutMapping("/menus/{id}")
    @RequirePermission("platform:menu:edit")
    @Audited("修改菜单")
    public ApiResult<Void> updateMenu(@PathVariable("id") Long id, @Valid @RequestBody MenuUpdateRequest request) {
        menuService.updateMenu(id, request);
        return ApiResult.ok();
    }

    // ------------------------------------------------------------------ 用户

    @Operation(summary = "成员分页（按数据范围过滤）")
    @GetMapping("/users")
    @RequirePermission("system:user:view")
    public ApiResult<PageResult<UserView>> users(@RequestParam(value = "page", defaultValue = "1") long page,
                                                 @RequestParam(value = "size", defaultValue = "20") long size,
                                                 @RequestParam(value = "keyword", required = false) String keyword,
                                                 @RequestParam(value = "deptId", required = false) Long deptId,
                                                 @RequestParam(value = "roleId", required = false) Long roleId,
                                                 @RequestParam(value = "status", required = false) Integer status) {
        return ApiResult.ok(userService.page(page, size, keyword, deptId, roleId, status));
    }

    @Operation(summary = "新增成员")
    @PostMapping("/users")
    @RequirePermission("system:user:create")
    @Audited("新增成员")
    public ApiResult<IdView> createUser(@Valid @RequestBody UserCreateRequest request) {
        return ApiResult.ok(userService.create(request));
    }

    @Operation(summary = "编辑成员")
    @PutMapping("/users/{id}")
    @RequirePermission("system:user:edit")
    @Audited("编辑成员")
    public ApiResult<Void> editUser(@PathVariable("id") Long id, @Valid @RequestBody UserEditRequest request) {
        userService.edit(id, request);
        return ApiResult.ok();
    }

    @Operation(summary = "分配角色")
    @PutMapping("/users/{id}/roles")
    @RequirePermission("system:user:assign-role")
    @Audited("分配成员角色")
    public ApiResult<Void> assignRoles(@PathVariable("id") Long id, @Valid @RequestBody RoleIdsRequest request) {
        userService.assignRoles(id, request.roleIds());
        return ApiResult.ok();
    }

    @Operation(summary = "调整额度")
    @PutMapping("/users/{id}/quota")
    @RequirePermission("system:user:quota")
    @Audited("调整成员额度")
    public ApiResult<Void> adjustQuota(@PathVariable("id") Long id, @Valid @RequestBody QuotaRequest request) {
        userService.adjustQuota(id, request);
        return ApiResult.ok();
    }

    @Operation(summary = "重置密码")
    @PutMapping("/users/{id}/password")
    @RequirePermission("system:user:reset-password")
    @Audited("重置成员密码")
    public ApiResult<Void> resetPassword(@PathVariable("id") Long id, @Valid @RequestBody PasswordRequest request) {
        userService.resetPassword(id, request.password());
        return ApiResult.ok();
    }

    // ------------------------------------------------------------------ 租户（平台）

    @Operation(summary = "租户分页")
    @GetMapping("/tenants")
    @RequirePermission("platform:tenant:view")
    public ApiResult<PageResult<TenantView>> tenants(@RequestParam(value = "page", defaultValue = "1") long page,
                                                     @RequestParam(value = "size", defaultValue = "20") long size,
                                                     @RequestParam(value = "keyword", required = false) String keyword) {
        return ApiResult.ok(tenantService.page(page, size, keyword));
    }

    @Operation(summary = "开通租户")
    @PostMapping("/tenants")
    @RequirePermission("platform:tenant:create")
    @Audited("开通租户")
    public ApiResult<IdView> createTenant(@Valid @RequestBody TenantCreateRequest request) {
        return ApiResult.ok(tenantService.create(request));
    }

    @Operation(summary = "修改租户")
    @PutMapping("/tenants/{id}")
    @RequirePermission("platform:tenant:edit")
    @Audited("修改租户")
    public ApiResult<Void> updateTenant(@PathVariable("id") Long id, @Valid @RequestBody TenantUpdateRequest request) {
        tenantService.update(id, request);
        return ApiResult.ok();
    }

    @Operation(summary = "启用 / 停用租户")
    @PutMapping("/tenants/{id}/status")
    @RequirePermission("platform:tenant:status")
    @Audited("启停租户")
    public ApiResult<Void> tenantStatus(@PathVariable("id") Long id, @Valid @RequestBody StatusRequest request) {
        tenantService.changeStatus(id, request.status());
        return ApiResult.ok();
    }
}
