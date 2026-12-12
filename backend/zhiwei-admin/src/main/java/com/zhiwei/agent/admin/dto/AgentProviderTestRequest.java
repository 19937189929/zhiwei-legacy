package com.zhiwei.agent.admin.dto;

import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * 模型服务连通性测试请求：用页面上正在编辑、尚未保存的值测试。字段都可以为空，为空时的取值规则与保存后一致。
 *
 * @param llmBaseUrl     接口地址；为空表示未接入
 * @param apiKey         API 密钥明文；为空时使用已保存的密钥
 * @param model          对话模型；为空或 offline-default 表示未填写
 * @param embeddingModel 向量模型；为空表示内置离线向量
 * @param llmWireApi     当前选择的对话接口协议；两种协议都会测，按这个标出当前选择
 * @param embeddingBaseUrl 向量接口地址；为空表示和对话用同一个服务
 * @param embeddingApiKey  向量接口密钥明文；为空时使用已保存的向量密钥
 */
public record AgentProviderTestRequest(
        @Size(max = 500) @Pattern(regexp = "^$|^https?://\\S+$", message = "接口地址需以 http:// 或 https:// 开头")
        String llmBaseUrl,
        @Size(max = 512) String apiKey,
        @Size(max = 80) String model,
        @Size(max = 100) String embeddingModel,
        @Pattern(regexp = "^$|^(chat|responses)$", message = "接口协议只能是 chat 或 responses") String llmWireApi,
        @Size(max = 500) @Pattern(regexp = "^$|^https?://\\S+$", message = "向量接口地址需以 http:// 或 https:// 开头")
        String embeddingBaseUrl,
        @Size(max = 512) String embeddingApiKey) {
}
