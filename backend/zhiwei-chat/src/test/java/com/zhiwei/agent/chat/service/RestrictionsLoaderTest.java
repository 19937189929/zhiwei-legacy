package com.zhiwei.agent.chat.service;

import com.zhiwei.agent.api.dto.RestrictedDocumentsDto;
import com.zhiwei.agent.api.dto.SearchScopeDto;
import com.zhiwei.agent.api.feign.KnowledgeInternalClient;
import com.zhiwei.agent.chat.entity.Conversation;
import com.zhiwei.agent.common.api.ApiResult;
import com.zhiwei.agent.common.enums.Role;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.exception.ErrorCode;
import com.zhiwei.agent.common.jwt.LoginUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 检索边界：绑定了知识库只检索那个库；没有绑定检索可读的全部知识库；知识服务不可用时不检索。
 */
class RestrictionsLoaderTest {

    private static final LoginUser USER = new LoginUser(10L, 2L, "zhou", "周", Role.USER);

    private KnowledgeInternalClient client;
    private RestrictionsLoader loader;

    @BeforeEach
    void setUp() {
        client = mock(KnowledgeInternalClient.class);
        loader = new RestrictionsLoader(client);
    }

    @Test
    void boundConversationSearchesOnlyItsKnowledgeBase() {
        when(client.restrictedDocuments(9L, 10L))
                .thenReturn(ApiResult.ok(new RestrictedDocumentsDto(List.of("secret"), List.of("conf"))));

        Restrictions r = loader.load(USER, conversation(9L));

        assertThat(r.knowledgeBaseIds()).containsExactly("9");
        assertThat(r.excluded()).containsExactly("secret");
        assertThat(r.knowledgeBaseIdFor(conversation(9L))).isEqualTo("9");
        verify(client, never()).searchScope(anyLong());
    }

    @Test
    void unboundConversationSearchesAllReadableKnowledgeBases() {
        when(client.searchScope(10L)).thenReturn(ApiResult.ok(
                new SearchScopeDto(List.of("1", "2"), List.of("secret"), List.of("conf"))));

        Restrictions r = loader.load(USER, conversation(null));

        assertThat(r.knowledgeBaseIds()).containsExactly("1", "2");
        assertThat(r.excluded()).containsExactly("secret");
        assertThat(r.confidentialAmong(List.of("conf", "pub"))).containsExactly("conf");
        // 没有绑定的会话不上报知识缺口、不限定文档查询的库
        assertThat(r.knowledgeBaseIdFor(conversation(null))).isNull();
        assertThat(r.searches(conversation(null))).isFalse();
    }

    @Test
    void knowledgeServiceDownMeansNoRetrieval() {
        when(client.searchScope(10L)).thenReturn(ApiResult.fail(ErrorCode.SERVICE_UNAVAILABLE.code(), "知识服务暂不可用"));

        Restrictions r = loader.load(USER, conversation(null));

        // 宁可少答也不越权：拿不到排除列表就不检索
        assertThat(r.knowledgeBaseIds()).isEmpty();
        assertThat(r.kbAvailable()).isFalse();
    }

    @Test
    void revokedSharingRejectsTheQuestion() {
        when(client.restrictedDocuments(9L, 10L)).thenReturn(ApiResult.fail(ErrorCode.FORBIDDEN.code(), "无权访问"));

        assertThatThrownBy(() -> loader.load(USER, conversation(9L)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("你已无权使用该会话绑定的知识库");
    }

    private static Conversation conversation(Long kbId) {
        Conversation conversation = new Conversation();
        conversation.setKbId(kbId);
        return conversation;
    }
}
