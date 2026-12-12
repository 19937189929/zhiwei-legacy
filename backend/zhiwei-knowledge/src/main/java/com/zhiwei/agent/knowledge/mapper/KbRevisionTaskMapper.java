package com.zhiwei.agent.knowledge.mapper;

import com.zhiwei.agent.knowledge.domain.TaskStatus;
import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.zhiwei.agent.common.security.DataScopeFilter;
import com.zhiwei.agent.knowledge.entity.KbDocument;
import com.zhiwei.agent.knowledge.entity.KbRevisionTask;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.List;

/**
 * kb_revision_task。按负责人、按文档的简单查询与状态更新在 Service 里用 Lambda 条件构造器；
 * 控制台分页（关联知识库做数据权限）、跨租户的定时扫描、超期领取写在 KbRevisionTaskMapper.xml。
 */
@Mapper
public interface KbRevisionTaskMapper extends BaseMapper<KbRevisionTask> {

    /** 控制台任务分页：状态 / 原因可选，按任务所属知识库的部门做数据权限过滤。 */
    IPage<KbRevisionTask> pageForConsole(IPage<KbRevisionTask> page,
                                         @Param("status") String status,
                                         @Param("reason") String reason,
                                         @Param("scope") DataScopeFilter scope);

    /** 工作台：派给某人的任务，未完成的排在前面。 */
    IPage<KbRevisionTask> pageMine(IPage<KbRevisionTask> page,
                                   @Param("assigneeId") Long assigneeId,
                                   @Param("status") String status);

    /**
     * 差评率达到阈值、且没有未完成的同类任务的文档（全部租户，定时任务在系统上下文调用）。
     * 差评率 = neg_count / cite_count，只看被引用次数足够多的文档，避免一两次点踩就触发。
     */
    @InterceptorIgnore(tenantLine = "true")
    List<KbDocument> selectNegativeCandidates(@Param("minCites") int minCites, @Param("minRatioPercent") int minRatioPercent);

    /** 在 [now, before] 之间到期、且没有未完成的 EXPIRING 任务的文档（全部租户）。 */
    @InterceptorIgnore(tenantLine = "true")
    List<KbDocument> selectExpiringCandidates(@Param("now") LocalDateTime now, @Param("before") LocalDateTime before);

    /** 已过期、且没有未完成的 EXPIRED 任务的文档（全部租户）。 */
    @InterceptorIgnore(tenantLine = "true")
    List<KbDocument> selectExpiredCandidates(@Param("now") LocalDateTime now);

    /** 超期未完成、还没升级过的任务（全部租户）。 */
    @InterceptorIgnore(tenantLine = "true")
    List<KbRevisionTask> selectOverdue(@Param("now") LocalDateTime now);

    /** 标记已升级：带条件的原子更新，多实例下同一个任务只升级一次。 */
    @InterceptorIgnore(tenantLine = "true")
    int markEscalated(@Param("id") Long id);

    /** 状态流转（按当前状态 CAS），返回 0 表示状态已被别人改变。 */
    int transition(@Param("id") Long id, @Param("expected") TaskStatus expected, @Param("target") TaskStatus target,
                   @Param("resolution") String resolution);
}
