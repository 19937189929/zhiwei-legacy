package com.zhiwei.agent.knowledge.mapper;

import com.zhiwei.agent.knowledge.domain.GapStatus;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.zhiwei.agent.common.security.DataScopeFilter;
import com.zhiwei.agent.knowledge.entity.KbGapQuestion;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** kb_gap_question。聚合写入（ON DUPLICATE KEY）与按数据权限分页写在 KbGapQuestionMapper.xml。 */
@Mapper
public interface KbGapQuestionMapper extends BaseMapper<KbGapQuestion> {

    /**
     * 同一知识库同一指纹已存在就 +1 并刷新最近提问；已忽略的问题再次出现时重新打开。知识库已删除时不写。
     *
     * @return MySQL 影响行数：新增 1、累加 2、知识库已删除 0
     */
    int record(@Param("gap") KbGapQuestion gap);

    IPage<KbGapQuestion> pageForConsole(IPage<KbGapQuestion> page,
                                        @Param("kbId") Long kbId,
                                        @Param("status") String status,
                                        @Param("scope") DataScopeFilter scope);

    /** 状态流转（按当前状态 CAS），返回 0 表示已被处理。 */
    int changeStatus(@Param("id") Long id, @Param("expected") GapStatus expected, @Param("target") GapStatus target);
}
