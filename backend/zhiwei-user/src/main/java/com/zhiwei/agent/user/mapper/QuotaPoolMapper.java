package com.zhiwei.agent.user.mapper;

import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import com.zhiwei.agent.user.mapper.row.IdCount;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.Collection;
import java.util.List;

/**
 * 部门 / 企业月度用量的累加与读取（QuotaPoolMapper.xml）。
 * 累加用 INSERT ... ON DUPLICATE KEY UPDATE：当月第一次用量自动建行，之后原子累加，没有"先查再写"的并发问题。
 */
@Mapper
public interface QuotaPoolMapper {

    /** 给部门路径上的每一级部门累加用量（一条多行 INSERT）。 */
    int addDeptUsage(@Param("tenantId") Long tenantId, @Param("deptIds") Collection<Long> deptIds,
                     @Param("period") String period, @Param("tokens") long tokens);

    int addTenantUsage(@Param("tenantId") Long tenantId, @Param("period") String period, @Param("tokens") long tokens);

    /** 指定部门的当月用量（没有记录的部门不返回）。id = deptId，cnt = used_tokens。 */
    List<IdCount> selectDeptUsage(@Param("deptIds") Collection<Long> deptIds, @Param("period") String period);

    /** 当前租户全部部门的当月用量。 */
    List<IdCount> selectTenantDeptUsage(@Param("period") String period);

    /** 企业当月用量；没有记录返回 0。结算在系统上下文里调用，所以显式带租户并关闭拦截。 */
    @InterceptorIgnore(tenantLine = "true")
    long selectTenantUsage(@Param("tenantId") Long tenantId, @Param("period") String period);

    /** 写入结算记录；这条消息已经结算过时抛 DuplicateKeyException。 */
    int insertSettlement(@Param("messageId") Long messageId, @Param("tenantId") Long tenantId,
                         @Param("userId") Long userId, @Param("reservationId") String reservationId,
                         @Param("tokens") long tokens, @Param("period") String period);
}
