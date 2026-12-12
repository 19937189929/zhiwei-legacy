package com.zhiwei.agent.chat.controller;

import com.zhiwei.agent.common.security.RequirePermission;
import com.zhiwei.agent.chat.dto.ConversationDetail;
import com.zhiwei.agent.chat.dto.ConversationView;
import com.zhiwei.agent.chat.dto.CreateConversationRequest;
import com.zhiwei.agent.chat.service.ConversationService;
import com.zhiwei.agent.common.api.ApiResult;
import com.zhiwei.agent.common.api.PageQuery;
import com.zhiwei.agent.common.api.PageResult;
import com.zhiwei.agent.common.jwt.LoginUser;
import com.zhiwei.agent.common.web.annotation.CurrentUser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 会话管理接口（用户端），需要登录，只能操作自己的会话。
 * 发送消息不在这里，走 {@link ChatController} 的流式接口。
 */
@Tag(name = "会话")
@RestController
@RequestMapping("/api/conversations")
public class ConversationController {

    private final ConversationService conversationService;

    public ConversationController(ConversationService conversationService) {
        this.conversationService = conversationService;
    }

    /** 会话分页，按最后消息时间倒序；keyword 按标题模糊匹配。 */
    @Operation(summary = "会话分页")
    @GetMapping
    @RequirePermission("chat:conversation:view")
    public ApiResult<PageResult<ConversationView>> page(@CurrentUser LoginUser user,
                                                        @Valid PageQuery query,
                                                        @RequestParam(value = "keyword", required = false) String keyword) {
        return ApiResult.ok(conversationService.page(user.id(), query.getPage(), query.getSize(), keyword));
    }

    /** 显式创建空会话，可绑定知识库（会校验归属）。 */
    @Operation(summary = "创建会话")
    @PostMapping
    @RequirePermission("chat:message:send")
    public ApiResult<ConversationView> create(@CurrentUser LoginUser user,
                                              @Valid @RequestBody CreateConversationRequest request) {
        return ApiResult.ok(conversationService.toView(conversationService.create(user.id(), request)));
    }

    /** 会话详情与最近 100 条消息，消息带上当前用户的评价。 */
    @Operation(summary = "会话详情与消息")
    @GetMapping("/{id}")
    @RequirePermission("chat:conversation:view")
    public ApiResult<ConversationDetail> detail(@CurrentUser LoginUser user, @PathVariable("id") Long id) {
        return ApiResult.ok(conversationService.detail(user.id(), id));
    }

    /** 重命名，标题通过查询参数 title 传入，超过 80 字会截断。 */
    @Operation(summary = "重命名会话")
    @PutMapping("/{id}")
    @RequirePermission("chat:conversation:view")
    public ApiResult<Void> rename(@CurrentUser LoginUser user, @PathVariable("id") Long id,
                                  @RequestParam("title") String title) {
        conversationService.rename(user.id(), id, title);
        return ApiResult.ok();
    }

    /** 逻辑删除会话；消息、反馈、用量记录保留。 */
    @Operation(summary = "删除会话")
    @DeleteMapping("/{id}")
    @RequirePermission("chat:conversation:delete")
    public ApiResult<Void> delete(@CurrentUser LoginUser user, @PathVariable("id") Long id) {
        conversationService.delete(user.id(), id);
        return ApiResult.ok();
    }
}
