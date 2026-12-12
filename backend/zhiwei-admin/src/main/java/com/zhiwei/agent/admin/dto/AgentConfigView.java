package com.zhiwei.agent.admin.dto;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/**
 * Agent 配置视图，字段含义见 {@link com.zhiwei.agent.admin.entity.AgentConfig}。
 *
 * @param version      版本号，0 表示内置默认配置
 * @param systemPrompt 系统提示词
 * @param model        模型名称
 * @param temperature  采样温度
 * @param topP         核采样阈值
 * @param maxSteps     最多工具调用步数
 * @param topK         检索片段数
 * @param enabledTools 启用的工具名列表
 * @param updatedBy    保存该版本的管理员 ID，默认配置为 null
 * @param createdAt    保存时间
 * @param online            是否已接入模型服务（接口地址、密钥、对话模型都已填写且密钥可解密）；否则为离线模式
 * @param notifiedInstances 保存时已通知立即生效的 AI 实例数；查询时为 null
 * @param totalInstances    保存时在线的 AI 实例数；查询时为 null。未通知到的实例最迟在缓存过期（30 秒）后生效
 * @param llmBaseUrl        接口地址；null 表示未接入（离线模式）
 * @param apiKeySet         是否保存了 API 密钥
 * @param apiKeyHint        密钥掩码，如 sk-…a1b2；密钥无法解密（INTERNAL_TOKEN 已更换）时为提示文字
 * @param apiKeyReadable    已保存的密钥能否解密；false 时需要重新填写
 * @param embeddingModel    向量模型；null 表示使用内置离线向量
 * @param llmWireApi        对话接口协议 chat / responses
 * @param embeddingBaseUrl  向量接口地址；null 表示和对话用同一个服务
 * @param embeddingApiKeySet      是否保存了单独的向量密钥
 * @param embeddingApiKeyHint     向量密钥掩码，或无法解密时的提示文字
 * @param embeddingApiKeyReadable 已保存的向量密钥能否解密
 */
public record AgentConfigView(
        int version,
        String systemPrompt,
        String model,
        BigDecimal temperature,
        BigDecimal topP,
        int maxSteps,
        int topK,
        List<String> enabledTools,
        Long updatedBy,
        LocalDateTime createdAt,
        boolean online,
        Integer notifiedInstances,
        Integer totalInstances,
        String llmBaseUrl,
        boolean apiKeySet,
        String apiKeyHint,
        boolean apiKeyReadable,
        String embeddingModel,
        String llmWireApi,
        String embeddingBaseUrl,
        boolean embeddingApiKeySet,
        String embeddingApiKeyHint,
        boolean embeddingApiKeyReadable) {
}
