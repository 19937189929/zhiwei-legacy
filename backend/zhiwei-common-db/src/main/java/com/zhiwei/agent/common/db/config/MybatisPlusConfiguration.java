package com.zhiwei.agent.common.db.config;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.BlockAttackInnerInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.OptimisticLockerInnerInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.TenantLineInnerInterceptor;
import com.zhiwei.agent.common.db.tenant.ContextTenantLineHandler;
import com.zhiwei.agent.common.db.handler.AuditMetaObjectHandler;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.context.annotation.Bean;

/**
 * MyBatis-Plus 插件链。
 * <p>
 * 顺序有意义：多租户 -> 分页 -> 乐观锁 -> 防全表更新。
 * 多租户必须在分页之前：先给原 SQL 加上 tenant_id 条件，分页插件生成的 COUNT 语句才会带着它。BlockAttack 必须放在最后，
 * 它检查的是最终 SQL，若放在分页前会对某些改写后的分页语句误判。
 */
@AutoConfiguration
@ConditionalOnClass(MybatisPlusInterceptor.class)
public class MybatisPlusConfiguration {

    /**
     * 拦截器链。
     * <p>
     * 多租户：给带 tenant_id 的表的 SELECT / UPDATE / DELETE 追加 {@code tenant_id = 当前租户}，INSERT 自动补列；
     * 基于 JSqlParser 改写最终 SQL，所以 XML 里手写的 JOIN / 子查询同样生效（每张租户表都会带上条件）。
     * 分页：单页最多 100 条（setMaxLimit），防止前端传 size=100000 拖垮数据库；
     * overflow=false 表示页码超出范围时返回空列表，而不是自动跳回第一页。
     * 乐观锁：实体字段加 @Version 才生效，目前没有实体使用，保留以便后续加并发控制。
     * 防全表操作：拦截没有 WHERE 条件的 UPDATE / DELETE，避免误操作清空整张表。
     */
    @Bean
    public MybatisPlusInterceptor mybatisPlusInterceptor() {
        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
        interceptor.addInnerInterceptor(new TenantLineInnerInterceptor(new ContextTenantLineHandler()));

        PaginationInnerInterceptor pagination = new PaginationInnerInterceptor(DbType.MYSQL);
        pagination.setMaxLimit(100L);
        pagination.setOverflow(false);
        interceptor.addInnerInterceptor(pagination);

        interceptor.addInnerInterceptor(new OptimisticLockerInnerInterceptor());
        interceptor.addInnerInterceptor(new BlockAttackInnerInterceptor());
        return interceptor;
    }

    /** 自动填充 created_at / updated_at。 */
    @Bean
    public AuditMetaObjectHandler auditMetaObjectHandler() {
        return new AuditMetaObjectHandler();
    }
}
