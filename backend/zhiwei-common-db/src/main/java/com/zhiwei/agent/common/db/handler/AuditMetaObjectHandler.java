package com.zhiwei.agent.common.db.handler;

import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import org.apache.ibatis.reflection.MetaObject;

import java.time.LocalDateTime;

/**
 * 审计字段填充。使用服务端时间，不接受客户端传入的创建/更新时间。
 */
public class AuditMetaObjectHandler implements MetaObjectHandler {

    /**
     * 插入时填充创建和修改时间。strictInsertFill 只在字段存在且当前值为 null 时填充，
     * 所以手动设置过 createdAt 的实体（如部分没有继承 BaseEntity 的表）不会被覆盖。
     */
    @Override
    public void insertFill(MetaObject metaObject) {
        LocalDateTime now = LocalDateTime.now();
        strictInsertFill(metaObject, "createdAt", LocalDateTime.class, now);
        strictInsertFill(metaObject, "updatedAt", LocalDateTime.class, now);
    }

    /**
     * 更新时刷新修改时间。strictUpdateFill 同样只在值为 null 时填充：
     * 先 selectById 再 updateById 的实体已经带着旧的 updatedAt，这时不会被刷新，实际修改时间依赖表上的 ON UPDATE CURRENT_TIMESTAMP。
     */
    @Override
    public void updateFill(MetaObject metaObject) {
        strictUpdateFill(metaObject, "updatedAt", LocalDateTime.class, LocalDateTime.now());
    }
}
