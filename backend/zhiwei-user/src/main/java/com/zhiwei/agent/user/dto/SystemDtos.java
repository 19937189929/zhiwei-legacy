package com.zhiwei.agent.user.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

/**
 * 系统管理（/api/system/**）的请求与视图。字段与 docs/tenant-rbac-design.md 第 10 节一一对应；
 * 所有 ID 一律以字符串输出，防止前端 JavaScript 丢失雪花 ID 的精度。
 */
public final class SystemDtos {

    private SystemDtos() {
    }

    // ================================================================== 视图

    /** 新建资源的返回值。 */
    public record IdView(String id) {
    }

    /** GET /api/system/auth/me。 */
    public record MeView(UserBrief user, TenantBrief tenant, List<String> deptChain, List<RoleBrief> roles,
                         boolean superAdmin, String dataScope, int maxSecurityLevel, Collection<String> permissions,
                         List<MenuNode> menus) {
    }

    public record UserBrief(String id, String username, String nickname, String email, String tenantId,
                            String deptId) {
    }

    public record TenantBrief(String id, String code, String name, LocalDateTime expireAt) {
    }

    public record RoleBrief(String id, String code, String name) {
    }

    public record MenuNode(String id, String parentId, String name, String type, String path, String icon,
                           String perm, String scope, int sort, int visible, int status, List<MenuNode> children) {
    }

    public record DeptNode(String id, String parentId, String name, int sort, String leaderId, String leaderName,
                           int status, long memberCount, List<DeptNode> children) {
    }

    public record RoleView(String id, String code, String name, String dataScope, int maxSecurityLevel,
                           boolean builtIn, int status, int sort, String remark, long userCount) {
    }

    public record RoleDetail(String id, String code, String name, String dataScope, int maxSecurityLevel,
                             boolean builtIn, int status,
                             int sort, String remark, long userCount, List<String> menuIds, List<String> deptIds) {
    }

    /** monthlyTokenLimit / storageLimitBytes 为 null 表示不限。 */
    public record UserView(String id, String username, String nickname, String email, String deptId,
                           String deptName, int status, List<RoleBrief> roles, Long monthlyTokenLimit,
                           long usedTokens, Long storageLimitBytes, long usedStorageBytes,
                           LocalDateTime lastLoginAt, LocalDateTime createdAt) {
    }

    public record TenantView(String id, String code, String name, int status, LocalDateTime expireAt, String contactName, String contactPhone, int allowRegister,
                             long userCount, LocalDateTime createdAt) {
    }

    /** 额度管理页：企业总池 + 部门树。selfDeptId 非空时表示操作人不能调整这个部门（自己所在部门）。 */
    public record QuotaOverview(String period, PoolView tenant, List<DeptQuotaNode> depts, String selfDeptId) {
    }

    /** 企业总池；unlimited 为 true（此时 limit 为 0）表示企业没有设置总额度。 */
    public record PoolView(long limit, long used, boolean unlimited, int percent) {
    }

    /** limit 为 null 表示没有单独限制；used 是本部门及全部下级部门本月用量之和。 */
    public record DeptQuotaNode(String id, String parentId, String name, Long limit, long used, Integer percent,
                                List<DeptQuotaNode> children) {
    }

    // ================================================================== 请求

    public record DeptRequest(
            @NotBlank(message = "上级部门不能为空") String parentId,
            @NotBlank(message = "部门名称不能为空") @Size(max = 64, message = "部门名称最多 64 个字符") String name,
            Integer sort,
            String leaderId,
            @Min(0) @Max(1) Integer status) {
    }

    public record RoleRequest(
            @NotBlank(message = "角色编码不能为空")
            @Pattern(regexp = "^[A-Za-z][A-Za-z0-9_]{1,31}$", message = "角色编码需为字母开头的 2-32 位字母、数字或下划线")
            String code,
            @NotBlank(message = "角色名称不能为空") @Size(max = 64) String name,
            @NotBlank(message = "数据范围不能为空") String dataScope,
            List<String> deptIds,
            @Min(value = 1, message = "密级只能是 1-3") @Max(value = 3, message = "密级只能是 1-3") Integer maxSecurityLevel,
            @Min(0) @Max(1) Integer status,
            Integer sort,
            @Size(max = 255) String remark) {
    }

    public record MenuIdsRequest(@NotNull(message = "menuIds 不能为空") List<String> menuIds) {
    }

    public record MenuUpdateRequest(
            @Size(min = 1, max = 64) String name,
            @Size(max = 64) String icon,
            Integer sort,
            @Min(0) @Max(1) Integer visible,
            @Min(0) @Max(1) Integer status) {
    }

    public record UserCreateRequest(
            @NotBlank(message = "用户名不能为空")
            @Pattern(regexp = "^[a-zA-Z0-9_]{3,32}$", message = "用户名需为 3-32 位字母、数字或下划线")
            String username,
            @Size(max = 20, message = "昵称最多 20 个字符") String nickname,
            @Email(message = "邮箱格式不正确") @Size(max = 128) String email,
            @NotBlank(message = "初始密码不能为空") @Size(min = 8, max = 64, message = "密码长度需在 8-64 位之间")
            String password,
            @NotBlank(message = "所属部门不能为空") String deptId,
            List<String> roleIds) {
    }

    public record UserEditRequest(
            @Size(min = 1, max = 20) String nickname,
            @Email(message = "邮箱格式不正确") @Size(max = 128) String email,
            String deptId,
            @Min(0) @Max(1) Integer status) {
    }

    public record RoleIdsRequest(@NotNull(message = "roleIds 不能为空") List<String> roleIds) {
    }

    /**
     * 调整个人额度，两项都按整体覆盖：null 表示不限；Token 上限为 0 表示暂停该成员提问。
     */
    public record QuotaRequest(@Min(0) Long monthlyTokenLimit, @Min(0) Long storageLimitBytes) {
    }

    public record PasswordRequest(
            @NotBlank @Size(min = 8, max = 64, message = "密码长度需在 8-64 位之间") String password) {
    }

    public record TenantCreateRequest(
            @NotBlank @Pattern(regexp = "^[a-z][a-z0-9_-]{1,31}$", message = "企业编码需为小写字母开头的 2-32 位字母、数字、下划线或短横线")
            String code,
            @NotBlank @Size(max = 100) String name,
            LocalDateTime expireAt,
            @Size(max = 64) String contactName,
            @Size(max = 32) String contactPhone,
            @NotBlank @Pattern(regexp = "^[a-zA-Z0-9_]{3,32}$", message = "管理员用户名需为 3-32 位字母、数字或下划线")
            String adminUsername,
            @NotBlank @Size(min = 8, max = 64, message = "管理员密码长度需在 8-64 位之间") String adminPassword,
            @Size(max = 20) String adminNickname) {
    }

    public record TenantUpdateRequest(
            @Size(min = 1, max = 100) String name,
            LocalDateTime expireAt,
            @Size(max = 64) String contactName,
            @Size(max = 32) String contactPhone,
            @Min(0) @Max(1) Integer allowRegister) {
    }

    /** 企业每月总额度；null 表示不限。 */
    public record TenantPoolRequest(@Min(value = 1, message = "总额度至少为 1，不限请留空") Long monthlyLimit) {
    }

    /** monthlyLimit 为 null 表示取消该部门的单独限制。 */
    public record DeptLimitRequest(@Min(0) Long monthlyLimit) {
    }

    public record StatusRequest(@NotNull @Min(0) @Max(1) Integer status) {
    }
}
