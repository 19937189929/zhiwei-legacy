package com.zhiwei.agent.knowledge.controller;

import com.zhiwei.agent.knowledge.domain.TaskStatus;
import com.zhiwei.agent.common.api.ApiResult;
import com.zhiwei.agent.common.api.PageResult;
import com.zhiwei.agent.common.security.RequirePermission;
import com.zhiwei.agent.knowledge.lifecycle.KnowledgeGapService;
import com.zhiwei.agent.knowledge.lifecycle.RevisionTaskJobs;
import com.zhiwei.agent.knowledge.lifecycle.RevisionTaskService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 修订任务与知识缺口（/api/knowledge/tasks、/api/knowledge/gaps）。 */
@Tag(name = "知识运营")
@RestController
@RequestMapping("/api/knowledge")
public class LifecycleController {

    public record TransitionRequest(
            @NotBlank @Pattern(regexp = "IN_PROGRESS|DONE|CLOSED", message = "状态只能是 IN_PROGRESS / DONE / CLOSED")
            String status,
            @Size(max = 500) String resolution) {
    }

    private final RevisionTaskService taskService;
    private final RevisionTaskJobs jobs;
    private final KnowledgeGapService gapService;

    public LifecycleController(RevisionTaskService taskService, RevisionTaskJobs jobs, KnowledgeGapService gapService) {
        this.taskService = taskService;
        this.jobs = jobs;
        this.gapService = gapService;
    }

    @Operation(summary = "控制台：修订任务（按数据范围）")
    @GetMapping("/tasks")
    @RequirePermission("console:task:view")
    public ApiResult<PageResult<RevisionTaskService.TaskView>> tasks(
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "reason", required = false) String reason,
            @RequestParam(value = "page", defaultValue = "1") long page,
            @RequestParam(value = "size", defaultValue = "20") long size) {
        return ApiResult.ok(taskService.pageForConsole(status, reason, page, size));
    }

    @Operation(summary = "工作台：我的任务")
    @GetMapping("/tasks/mine")
    @RequirePermission("task:mine:view")
    public ApiResult<PageResult<RevisionTaskService.TaskView>> myTasks(
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "page", defaultValue = "1") long page,
            @RequestParam(value = "size", defaultValue = "20") long size) {
        return ApiResult.ok(taskService.pageMine(status, page, size));
    }

    /** 负责人处理自己的任务只需要"我的任务"；处理别人的任务在 Service 里另外要求"处理任务"权限与数据范围。 */
    @Operation(summary = "处理任务")
    @PutMapping("/tasks/{id}")
    @RequirePermission(value = {"task:mine:view", "console:task:handle"}, logical = RequirePermission.Logical.OR)
    public ApiResult<RevisionTaskService.TaskView> transition(@PathVariable("id") Long id,
                                                              @Valid @RequestBody TransitionRequest request) {
        return ApiResult.ok(taskService.transition(id, TaskStatus.parse(request.status()), request.resolution()));
    }

    @Operation(summary = "立即扫描一轮（差评率、到期、超期升级）")
    @PostMapping("/tasks/scan")
    @RequirePermission("console:task:handle")
    public ApiResult<Map<String, Integer>> scan() {
        return ApiResult.ok(jobs.scanAll());
    }

    @Operation(summary = "知识缺口（按数据范围）")
    @GetMapping("/gaps")
    @RequirePermission("console:gap:view")
    public ApiResult<PageResult<KnowledgeGapService.GapView>> gaps(
            @RequestParam(value = "kbId", required = false) Long kbId,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "page", defaultValue = "1") long page,
            @RequestParam(value = "size", defaultValue = "20") long size) {
        return ApiResult.ok(gapService.page(kbId, status, page, size));
    }

    @Operation(summary = "知识缺口转补充任务")
    @PostMapping("/gaps/{id}/task")
    @RequirePermission("console:gap:handle")
    public ApiResult<Map<String, String>> gapToTask(@PathVariable("id") Long id) {
        return ApiResult.ok(Map.of("taskId", gapService.toTask(id)));
    }

    @Operation(summary = "忽略知识缺口")
    @PutMapping("/gaps/{id}/ignore")
    @RequirePermission("console:gap:handle")
    public ApiResult<Void> ignoreGap(@PathVariable("id") Long id) {
        gapService.ignore(id);
        return ApiResult.ok();
    }
}
