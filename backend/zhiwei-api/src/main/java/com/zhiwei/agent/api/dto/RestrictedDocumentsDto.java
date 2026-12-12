package com.zhiwei.agent.api.dto;

import java.util.List;

/**
 * 某个用户在某个知识库里的密级边界，对话服务在发起问答前获取。
 *
 * @param excluded     该用户看不到的文档（密级高于他的可见密级且不是他上传的）——问答检索必须排除
 * @param confidential 他能看到、但属于机密级（3）的文档——回答引用了它们时写一条审计
 */
public record RestrictedDocumentsDto(List<String> excluded, List<String> confidential) {

    public static RestrictedDocumentsDto none() {
        return new RestrictedDocumentsDto(List.of(), List.of());
    }
}
