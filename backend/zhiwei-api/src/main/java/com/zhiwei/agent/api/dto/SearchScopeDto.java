package com.zhiwei.agent.api.dto;

import java.util.List;

/**
 * 没有绑定知识库的会话的检索范围：用户可读的全部知识库，以及其中他看不到 / 不能用于回答的文档。
 * 对话服务在发起问答前获取，规则与 {@link RestrictedDocumentsDto} 相同，只是范围从一个库扩大到全部可读的库。
 *
 * @param knowledgeBaseIds 可读的知识库（自己的、本部门及以下的、全公司公开的）；为空表示没有可检索的库
 * @param excluded         这些库里必须排除的文档：看不到的高密级文档、未就绪 / 已过期 / 已被取代的文档
 * @param confidential     能看到的机密文档：回答引用时写审计
 */
public record SearchScopeDto(List<String> knowledgeBaseIds, List<String> excluded, List<String> confidential) {
}
