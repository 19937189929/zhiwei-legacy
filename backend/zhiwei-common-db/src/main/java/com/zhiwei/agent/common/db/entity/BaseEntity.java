package com.zhiwei.agent.common.db.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import tools.jackson.databind.annotation.JsonSerialize;
import tools.jackson.databind.ser.std.ToStringSerializer;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 所有业务表的公共字段。
 * <p>
 * ID 使用 MyBatis-Plus 雪花算法（ASSIGN_ID）：不依赖数据库自增，服务分库或数据迁移时不会互相踩号。
 * 逻辑删除 + 审计时间由框架统一处理，业务代码不要手动赋值。
 */
@Data
public abstract class BaseEntity {

    /** 主键，雪花 ID，插入时由 MyBatis-Plus 生成。JSON 序列化为字符串，防止前端精度丢失。 */
    @TableId(type = IdType.ASSIGN_ID)
    @JsonSerialize(using = ToStringSerializer.class)
    private Long id;

    /** 创建时间，插入时自动填充，之后不再改变。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;

    /** 最后修改时间，插入和通过 MyBatis-Plus 更新时自动填充；手写的 @Update SQL 不会触发填充，依赖数据库的 ON UPDATE。 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;

    /**
     * 逻辑删除标记：0 有效，1 已删除。
     * 加了 @TableLogic 后，deleteById 会变成 UPDATE ... SET deleted = 1，selectXxx 会自动追加 deleted = 0；
     * 手写的 @Select SQL 不会自动追加，需要自己写条件。
     */
    @TableLogic
    private Integer deleted;
}
