package com.zhiwei.agent.admin.controller;

import com.zhiwei.agent.common.security.RequirePermission;
import com.zhiwei.agent.api.dto.HotDocumentDto;
import com.zhiwei.agent.api.dto.QualityRow;
import com.zhiwei.agent.api.feign.KnowledgeInternalClient;
import com.zhiwei.agent.api.support.Results;
import com.zhiwei.agent.common.api.ApiResult;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 知识质量面板：把"用户反馈"与"文档引用"两条链路的数据集中展示给运营。
 * <p>
 * 数据来源是知识服务的两个内部接口：
 * <ul>
 *   <li>{@code /quality}：数据库里的累计指标，被引用多且差评率高的文档——提示运营去修订原文；</li>
 *   <li>{@code /documents/hot}：Redis 里的近 N 天热度榜——提示运营哪些资料最受关注。</li>
 * </ul>
 * 这是"反馈闭环"的最后一环：用户点踩 -> 引用事件 -> 文档差评计数 -> 运营看到问题文档 -> 修订原文。
 */
@Tag(name = "运营-知识质量")
@RestController
@RequestMapping("/api/admin/knowledge")
public class AdminKnowledgeController {

    private final KnowledgeInternalClient knowledgeClient;

    public AdminKnowledgeController(KnowledgeInternalClient knowledgeClient) {
        this.knowledgeClient = knowledgeClient;
    }

    /**
     * 文档引用质量榜。
     *
     * @param limit 返回条数，1~50
     */
    @Operation(summary = "文档引用质量榜")
    @GetMapping("/quality")
    @RequirePermission("console:document:view")
    public ApiResult<List<QualityRow>> quality(
            @RequestParam(value = "limit", defaultValue = "10") int limit) {
        return ApiResult.ok(Results.call(() -> knowledgeClient.quality(Math.clamp(limit, 1, 50))));
    }

    /**
     * 近 N 天被引用最多的文档。
     *
     * @param days  统计窗口，1~8 天
     * @param limit 返回条数
     */
    @Operation(summary = "近 N 天热门文档")
    @GetMapping("/hot")
    @RequirePermission("console:document:view")
    public ApiResult<List<HotDocumentDto>> hot(
            @RequestParam(value = "days", defaultValue = "7") int days,
            @RequestParam(value = "limit", defaultValue = "10") int limit) {
        return ApiResult.ok(Results.call(() ->
                knowledgeClient.hotDocuments(Math.clamp(days, 1, 8), Math.clamp(limit, 1, 50))));
    }
}
