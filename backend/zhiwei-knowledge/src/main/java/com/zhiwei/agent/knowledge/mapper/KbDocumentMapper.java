package com.zhiwei.agent.knowledge.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zhiwei.agent.knowledge.entity.KbDocument;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.List;

/**
 * kb_document 表的数据访问。单表的增删改查、简单计数走 BaseMapper + Lambda 条件构造器（自动带 deleted = 0 条件），
 * 复杂 SQL（聚合、条件原子更新、多条件 + 数据权限分页）写在 {@code resources/mapper/KbDocumentMapper.xml}。
 * <p>
 * 为什么复杂 SQL 不用注解：SQL 与 Java 混写时，改一个多表 / 窗口函数查询要重新编译整个模块，
 * DBA 也无法直接评审 SQL；XML 让数据访问层可以独立维护、格式化、做执行计划分析。
 * <p>
 * 注意：自定义 XML 语句不经过逻辑删除插件，所以每条查询都手写 {@code deleted = 0}。
 */
@Mapper
public interface KbDocumentMapper extends BaseMapper<KbDocument> {

    /** 全平台未删除文档的片段总数。 */
    long sumChunks();



    /**
     * 文档开始解析：只有仍是 PENDING 时才改成 PROCESSING。
     *
     * @return 1 状态已更新；0 文档不存在、已删除或不是 PENDING
     */
    int markProcessing(@Param("id") Long id);


    /**
     * 累加文档的引用质量指标。
     *
     * @param citeDelta   被引用次数增量，可为负（撤销）
     * @param negDelta    差评次数增量，可为负（撤销）
     * @param lastCitedAt 最近引用时间；为 null 表示不更新
     * @return 受影响行数
     */
    int addQualityStats(@Param("id") Long id,
                        @Param("citeDelta") int citeDelta,
                        @Param("negDelta") int negDelta,
                        @Param("lastCitedAt") LocalDateTime lastCitedAt);

    /** 引用质量榜：按被引用次数倒序，差评多的排在后面，运营据此找需要修订的文档。 */
    List<KbDocument> qualityRanking(@Param("limit") int limit);

    /**
     * 文档分页（用户端、运营端共用），条件全部可选：所有者、知识库（一个或一组）、状态、标题关键词、数据范围。
     * 第一个参数是 IPage，分页插件自动生成 COUNT 与 LIMIT。kbIds 不能是空集合（调用方先判断）。
     */
    com.baomidou.mybatisplus.core.metadata.IPage<KbDocument> pageDocuments(
            com.baomidou.mybatisplus.core.metadata.IPage<KbDocument> page,
            @Param("ownerId") Long ownerId,
            @Param("kbId") Long kbId,
            @Param("kbIds") java.util.List<Long> kbIds,
            @Param("status") String status,
            @Param("keyword") String keyword,
            @Param("scope") com.zhiwei.agent.common.security.DataScopeFilter scope,
            @Param("viewerId") Long viewerId,
            @Param("levelCap") Integer levelCap);

    /** 解析成功：未可检索、未被取代的文档才会被标记。返回 0 表示重复回调或状态已变化。 */
    int markReady(@Param("id") Long id, @Param("chunkCount") int chunkCount, @Param("charCount") int charCount);

    /** 全文索引写入失败，从 READY 回退为 FAILED。 */
    int markIndexFailed(@Param("id") Long id, @Param("error") String error);

    /** 解析失败一次（按失败次数 CAS）。返回 0 表示重复回调或状态已变化。 */
    int recordIngestFailure(@Param("id") Long id, @Param("expectedAttempts") int expectedAttempts,
                            @Param("error") String error, @Param("maxAttempts") int maxAttempts);

    /** 死信兜底置为失败。返回 0 表示已可检索 / 已被取代 / 已经失败。 */
    int markDeadLetter(@Param("id") Long id, @Param("error") String error, @Param("maxAttempts") int maxAttempts);

    /** 手动重试（按状态 CAS）。返回 0 表示状态已变化或仍在解析中。 */
    int resetForRetry(@Param("id") Long id, @Param("expectedStatus") String expectedStatus,
                      @Param("staleBefore") java.time.LocalDateTime staleBefore);

    /** 知识库内在用文档数（当前读，加锁），只能在已持有知识库行锁的事务里调用。 */
    long countLiveDocumentsForUpdate(@Param("kbId") Long kbId);

    /** 版本组内最大版本号（含已删除记录），没有记录时为 0。 */
    int selectMaxVersionNo(@Param("groupId") Long groupId);

    /** 给定 ID 中仍在用的文档（未删除、未被取代），检索库对账用。 */
    List<Long> selectLiveIds(@Param("ids") java.util.Collection<Long> ids);
}
