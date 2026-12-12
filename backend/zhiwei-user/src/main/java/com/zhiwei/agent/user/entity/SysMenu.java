package com.zhiwei.agent.user.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 菜单与按钮权限，对应表 sys_menu。平台统一定义（种子脚本维护固定编号），没有逻辑删除列。
 * <p>
 * 三级结构：目录 D / 菜单 M / 按钮 B；perm 是权限码，与各服务 {@code @RequirePermission} 的取值一一对应。
 */
@Data
@TableName("sys_menu")
public class SysMenu {

    public static final String TYPE_DIR = "D";
    public static final String TYPE_MENU = "M";
    public static final String TYPE_BUTTON = "B";
    /** 平台管理菜单的 scope：只有平台运营方租户能用。 */
    public static final String SCOPE_PLATFORM = "PLATFORM";

    /** 主键，固定编号（如 103 知识库、10301 新建知识库），便于脚本维护。 */
    @TableId(type = IdType.INPUT)
    private Long id;
    /** 父菜单，0 为顶级。 */
    private Long parentId;
    /** 名称。 */
    private String name;
    /** D 目录 / M 菜单 / B 按钮。 */
    private String type;
    /** 前端路由，按钮为空。 */
    private String path;
    /** 图标名（lucide）。 */
    private String icon;
    /** 权限码，目录可为空。 */
    private String perm;
    /** WORKSPACE 工作台 / CONSOLE 控制台 / PLATFORM 平台。 */
    private String scope;
    /** 同级排序。 */
    private Integer sort;
    /** 是否在导航中显示。 */
    private Integer visible;
    /** 1 启用 0 停用；停用后任何角色都不再拥有该权限。 */
    private Integer status;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public boolean isEnabled() {
        return status != null && status == 1;
    }
}
