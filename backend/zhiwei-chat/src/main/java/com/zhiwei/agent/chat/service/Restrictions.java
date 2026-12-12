package com.zhiwei.agent.chat.service;

import com.zhiwei.agent.chat.dto.Citation;
import com.zhiwei.agent.chat.entity.Conversation;

import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * 本轮问答的检索边界（范围 + 密级），由知识服务按"这个人能看到什么"算出。
 * 绑定了知识库的会话只检索那个库；没有绑定的检索他可读的全部知识库。
 *
 * @param kbAvailable  能否检索知识库（知识服务不可用时为 false，退化为不检索，宁可少答也不越权）
 * @param scope        交给 Python 检索的知识库：绑定时只有那一个，未绑定时是全部可读的库
 * @param excluded     看不到的文档：交给 Python 检索时排除，回来的引用再过滤一次
 * @param confidential 能看到的机密文档：被引用时写审计
 */
record Restrictions(boolean kbAvailable, List<String> scope, Set<String> excluded, Set<String> confidential) {

    /** 没有可检索的知识库（未绑定，且一个可读的库都没有）。 */
    static final Restrictions NONE = new Restrictions(true, List.of(), Set.of(), Set.of());

    /** 知识服务不可用：本轮不检索知识库。 */
    static final Restrictions KB_UNAVAILABLE = new Restrictions(false, List.of(), Set.of(), Set.of());

    Restrictions {
        scope = List.copyOf(scope);
        excluded = Set.copyOf(excluded);
        confidential = Set.copyOf(confidential);
    }

    /** 交给 Python 检索的知识库；知识服务不可用时为空。 */
    List<String> knowledgeBaseIds() {
        return kbAvailable ? scope : List.of();
    }

    /** 本轮是否会检索会话绑定的知识库。 */
    boolean searches(Conversation conversation) {
        return kbAvailable && conversation.getKbId() != null;
    }

    /** 会话绑定的知识库 ID（Python 用它限定文档查询、上报知识缺口）；没有绑定或不检索时为 null。 */
    String knowledgeBaseIdFor(Conversation conversation) {
        return searches(conversation) ? String.valueOf(conversation.getKbId()) : null;
    }

    /** 纵深防御：Python 已按排除列表检索，引用回来时再过滤一次，越权的引用不会到达前端，也不会落库。 */
    boolean allows(Citation citation) {
        return citation.documentId() == null || !excluded.contains(citation.documentId());
    }

    List<String> confidentialAmong(Collection<String> documentIds) {
        return documentIds.stream().filter(confidential::contains).toList();
    }
}
