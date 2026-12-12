package com.zhiwei.agent.knowledge.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zhiwei.agent.knowledge.dto.KnowledgeBaseRow;
import com.zhiwei.agent.knowledge.dto.UserBaseRow;
import com.zhiwei.agent.knowledge.entity.KnowledgeBase;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * knowledge_base 表的数据访问。按 ID 查询、全量 ID 等单表操作在 Service 里用 Lambda 条件构造器；
 * 原子计数、"我能看到的知识库"（可见性规则 + 关联部门 / 创建者名称）、带文档统计的概况写在 KnowledgeBaseMapper.xml。
 * <p>
 * 可见性参数说明（三个查询共用）：
 * <ul>
 *   <li>userId：读者；自己创建的始终可见；</li>
 *   <li>pathIds：读者的部门路径（根 → 本部门），可见性为 DEPT 的库所属部门在其中即可见；</li>
 *   <li>tab：all 全部 / mine 我创建的 / shared 别人共享给我的。</li>
 * </ul>
 */
@Mapper
public interface KnowledgeBaseMapper extends BaseMapper<KnowledgeBase> {

    /**
     * 原子增减文档计数，避免并发上传时覆盖写。GREATEST(0, ...) 防止重复删除把计数减成负数。
     *
     * @param delta 变化量，上传 +1，删除 -1
     * @return 受影响行数，知识库不存在或已删除时为 0
     */
    int changeDocumentCount(@Param("id") Long id, @Param("delta") int delta);

    /** 工作台知识库列表：自己创建的 + 按可见性共享给自己的，带所属部门与创建者名称。 */
    List<KnowledgeBaseRow> selectReadable(@Param("userId") Long userId,
                                          @Param("pathIds") List<Long> pathIds,
                                          @Param("tab") String tab);

    /** 同上，只取 ID，用于把全文检索限定在可读范围内。 */
    List<Long> selectReadableIds(@Param("userId") Long userId, @Param("pathIds") List<Long> pathIds);

    /**
     * 可读知识库及其可检索 / 失败文档数，Agent 的 list_knowledge_bases 工具使用。
     * 一条 LEFT JOIN + 条件聚合完成，避免"每个知识库再查一次文档数"的 N+1。
     */
    List<UserBaseRow> selectWithReadyCount(@Param("userId") Long userId, @Param("pathIds") List<Long> pathIds);

    /** 锁住知识库行（事务内），不存在或已删除时返回 null。 */
    Long lockForUpdate(@Param("id") Long id);
}
