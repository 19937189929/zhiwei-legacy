package com.zhiwei.agent.user.mapper;

import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.zhiwei.agent.user.entity.SysTenant;
import com.zhiwei.agent.user.mapper.row.TenantRow;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * sys_tenant（平台表）。按编码 / ID 查询用 LambdaQueryWrapper；平台租户列表要统计各租户成员数，写在 XML。
 */
@Mapper
public interface SysTenantMapper extends BaseMapper<SysTenant> {

    /**
     * 租户分页。成员数要跨所有租户统计 sys_user，所以这条语句关闭租户拦截（平台功能，调用方已校验 platform 权限）。
     */
    @InterceptorIgnore(tenantLine = "true")
    IPage<TenantRow> pageTenants(IPage<TenantRow> page, @Param("keyword") String keyword);

    /** 锁住租户行（必须在事务里调用），返回 null 表示租户不存在。 */
    Long lockForUpdate(@Param("id") Long id);
}
