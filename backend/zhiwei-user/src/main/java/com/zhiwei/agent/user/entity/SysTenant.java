package com.zhiwei.agent.user.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.zhiwei.agent.common.db.entity.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

/**
 * 租户（企业），对应表 sys_tenant。平台级表，不带 tenant_id，不受租户拦截器影响。
 * <p>
 * 租户 1 是平台运营方（编码 zhiwei），永远不能停用，也是唯一能使用「平台管理」菜单的租户。
 * "可用" = status = 1 且（expire_at 为空或晚于当前时间），判断集中在 {@link #isActive(LocalDateTime)}。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("sys_tenant")
public class SysTenant extends BaseEntity {

    /** 平台运营方租户 ID。 */
    public static final long PLATFORM_ID = 1L;

    /** 租户编码，登录时输入，全局唯一。 */
    private String code;
    /** 企业名称。 */
    private String name;
    /** 企业每月 Token 总池（企业内部管控，由企业管理员设置）；null 表示不限。 */
    private Long monthlyTokenPool;
    /** 1 正常，0 停用。 */
    private Integer status;
    /** 到期时间，null 表示长期有效。 */
    private LocalDateTime expireAt;
    /** 联系人。 */
    private String contactName;
    /** 联系电话。 */
    private String contactPhone;
    /** 是否允许自助注册加入该租户：1 允许，0 不允许。 */
    private Integer allowRegister;

    /**
     * 本租户能使用的菜单：平台运营方可以用全部菜单，其他企业可以用「平台管理」（scope = PLATFORM）以外的全部菜单。
     * 产品不按套餐收费，企业之间的功能没有差别；角色能分配的菜单、用户实际拥有的菜单都以此为上限。
     */
    public boolean canUse(SysMenu menu) {
        return isPlatform() || !SysMenu.SCOPE_PLATFORM.equals(menu.getScope());
    }

    /** 是否为平台运营方租户。 */
    public boolean isPlatform() {
        return getId() != null && getId() == PLATFORM_ID;
    }

    /**
     * 租户在给定时刻是否可用。平台租户始终可用：它被停用会让所有平台管理员无法登录，属于不可恢复的误操作。
     */
    public boolean isActive(LocalDateTime now) {
        if (isPlatform()) {
            return true;
        }
        return status != null && status == 1 && (expireAt == null || expireAt.isAfter(now));
    }
}
