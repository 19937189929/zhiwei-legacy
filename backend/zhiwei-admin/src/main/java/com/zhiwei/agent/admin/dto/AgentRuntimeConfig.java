package com.zhiwei.agent.admin.dto;

import java.util.List;

/**
 * AI 服务拉取的企业运行配置，对应 ai-service 中 schemas/chat.py 的 AgentConfigPayload，JSON 字段为驼峰形式。
 *
 * @param tenantId       企业 ID
 * @param version        企业内的配置版本，0 表示内置默认配置（还没有保存过）
 * @param llmBaseUrl     接口地址；空串表示未接入（离线模式）
 * @param llmApiKey      API 密钥<b>密文</b>，AI 服务调用模型接口前才解密；空串表示未接入
 * @param embeddingModel 向量模型；空串表示使用内置离线向量
 * @param llmWireApi     对话接口协议 chat / responses
 * @param embeddingBaseUrl 向量接口地址；空串表示和对话用同一个服务
 * @param embeddingApiKey  向量接口密钥<b>密文</b>；空串表示没有单独的向量密钥
 */
public record AgentRuntimeConfig(String tenantId, int version, String systemPrompt, String model, double temperature,
                                 double topP, int maxSteps, int topK, List<String> enabledTools,
                                 String llmBaseUrl, String llmApiKey, String embeddingModel,
                                 String llmWireApi, String embeddingBaseUrl, String embeddingApiKey) {
}
