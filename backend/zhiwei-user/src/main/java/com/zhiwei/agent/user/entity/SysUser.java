package com.zhiwei.agent.user.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.zhiwei.agent.common.db.entity.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

/**
 * 账号，对应表 sys_user。status=1 正常、0 停用。
 * 密码只存 BCrypt 摘要，任何接口都不返回。
 * id、created_at、updated_at、deleted 继承自 BaseEntity。
 * <p>
 * 细粒度权限来自 sys_user_role → sys_role → sys_role_menu；这里的 role 列只是粗粒度标记，
 * 与"是否拥有 TENANT_ADMIN 角色"保持同步，供 JWT 的 role claim 与旧接口兼容使用。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("sys_user")
public class SysUser extends BaseEntity {

    /** 所属租户。租户上下文存在时插入会自动补列；系统上下文（种子、开通租户）必须显式赋值。 */
    private Long tenantId;
    /** 所属部门，关联 sys_dept.id；数据权限按它判断"本部门及以下"。 */
    private Long deptId;
    /** 登录名，4~32 位字母、数字或下划线，租户内唯一（uk_user_tenant_username），注册后不可修改。 */
    private String username;
    /** 密码的 BCrypt 摘要（含盐和强度参数，60 个字符）。转视图时必须丢弃，见 UserViews。 */
    private String passwordHash;
    /** 昵称，最多 20 个字符；注册时未填写则取 username。网关会把它放进 X-User-Name 头透传给下游。 */
    private String nickname;
    /** 邮箱，可为空，目前只做展示，不参与登录。 */
    private String email;
    /** 头像 URL，可为空，为空时前端显示昵称首字。 */
    private String avatar;
    /** 粗粒度账号类型：ADMIN 当且仅当拥有 TENANT_ADMIN 角色，否则 USER。写入 JWT，仅用于展示与兼容。 */
    private String role;
    /** 账号状态：1 正常，0 停用。停用后不能登录，已签发的刷新令牌全部吊销。 */
    private Integer status;
    /** 最近一次登录成功时间，从未登录为 null；运营看板用它统计近 30 天活跃用户。 */
    private LocalDateTime lastLoginAt;
}
