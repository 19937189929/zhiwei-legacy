package com.zhiwei.agent.chat.service;

import com.zhiwei.agent.api.dto.RestrictedDocumentsDto;
import com.zhiwei.agent.api.dto.SearchScopeDto;
import com.zhiwei.agent.api.feign.KnowledgeInternalClient;
import com.zhiwei.agent.api.support.Results;
import com.zhiwei.agent.chat.entity.Conversation;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.exception.ErrorCode;
import com.zhiwei.agent.common.jwt.LoginUser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

/** 提问前向知识服务查询本轮的检索边界。 */
@Component
public class RestrictionsLoader {

    private static final Logger log = LoggerFactory.getLogger(RestrictionsLoader.class);

    private final KnowledgeInternalClient knowledgeClient;

    public RestrictionsLoader(KnowledgeInternalClient knowledgeClient) {
        this.knowledgeClient = knowledgeClient;
    }

    /**
     * 绑定了知识库：知识服务返回 403/404（共享已收回、库已删除）直接拒绝提问。
     * 没有绑定：检索他可读的全部知识库。
     * 知识服务不可用时都退化为不检索知识库，宁可少答也不越权。
     */
    Restrictions load(LoginUser user, Conversation conversation) {
        if (conversation.getKbId() == null) {
            return loadAll(user);
        }
        try {
            RestrictedDocumentsDto dto = Results.call(() -> knowledgeClient.restrictedDocuments(
                    conversation.getKbId(), user.id()));
            return new Restrictions(true, List.of(String.valueOf(conversation.getKbId())),
                    Set.copyOf(dto.excluded()), Set.copyOf(dto.confidential()));
        } catch (BizException e) {
            if (e.getErrorCode() == ErrorCode.FORBIDDEN || e.getErrorCode() == ErrorCode.NOT_FOUND) {
                throw new BizException(e.getErrorCode(), "你已无权使用该会话绑定的知识库：" + e.getMessage());
            }
            log.warn("load restricted documents degraded, answer without knowledge base: {}", e.getMessage());
            return Restrictions.KB_UNAVAILABLE;
        }
    }

    private Restrictions loadAll(LoginUser user) {
        try {
            SearchScopeDto dto = Results.call(() -> knowledgeClient.searchScope(user.id()));
            return new Restrictions(true, dto.knowledgeBaseIds(), Set.copyOf(dto.excluded()),
                    Set.copyOf(dto.confidential()));
        } catch (BizException e) {
            log.warn("load search scope degraded, answer without knowledge base: {}", e.getMessage());
            return Restrictions.KB_UNAVAILABLE;
        }
    }
}
