package com.zhiwei.agent.admin.dto;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.util.List;

/**
 * Agent 配置保存请求。enabledTools 用列表而不是逗号串，前端好处理，落库时再拼接。
 *
 * @param systemPrompt 系统提示词，最多 8000 字
 * @param model        模型名称，最多 80 字符
 * @param temperature  采样温度 0~2，为空用 0.3
 * @param topP         核采样阈值 0~1，为空用 0.9
 * @param maxSteps     最多工具调用步数 1~10，为空用 4
 * @param topK         检索片段数 1~20，为空用 6
 * @param enabledTools 启用的工具名；为空时只启用 knowledge_search。未知的工具名不在这里校验，Python 会忽略它
 * @param llmBaseUrl   OpenAI 兼容接口地址（含 /v1，可以是中转站）；为空表示未接入（离线模式）
 * @param apiKey       API 密钥明文，只在这一次请求里出现，保存时立即加密；为空表示保留当前已保存的密钥
 * @param clearApiKey  为 true 时清除已保存的密钥，优先于 apiKey
 * @param embeddingModel 向量模型名；为空表示使用内置离线向量
 * @param llmWireApi   对话接口协议 chat / responses，为空用 chat
 * @param embeddingBaseUrl 向量接口地址；为空表示和对话用同一个服务
 * @param embeddingApiKey  向量接口密钥明文；为空表示保留已保存的向量密钥
 * @param clearEmbeddingApiKey 为 true 时清除已保存的向量密钥，优先于 embeddingApiKey
 */
public record AgentConfigRequest(
        @NotBlank(message = "系统提示词不能为空")
        @Size(max = 8000, message = "提示词最多 8000 字")
        String systemPrompt,

        @NotBlank(message = "模型不能为空")
        @Size(max = 80)
        String model,

        @DecimalMin(value = "0.0") @DecimalMax(value = "2.0") BigDecimal temperature,
        @DecimalMin(value = "0.0") @DecimalMax(value = "1.0") BigDecimal topP,

        @Min(1) @Max(10) Integer maxSteps,
        @Min(1) @Max(20) Integer topK,

        List<String> enabledTools,

        @Size(max = 500, message = "接口地址最多 500 字符")
        @Pattern(regexp = "^$|^https?://\\S+$", message = "接口地址需以 http:// 或 https:// 开头")
        String llmBaseUrl,

        @Size(max = 512, message = "API 密钥过长")
        String apiKey,

        Boolean clearApiKey,

        @Size(max = 100, message = "向量模型名最多 100 字符")
        String embeddingModel,

        @Pattern(regexp = "^$|^(chat|responses)$", message = "接口协议只能是 chat 或 responses")
        String llmWireApi,

        @Size(max = 500, message = "向量接口地址最多 500 字符")
        @Pattern(regexp = "^$|^https?://\\S+$", message = "向量接口地址需以 http:// 或 https:// 开头")
        String embeddingBaseUrl,

        @Size(max = 512, message = "向量接口密钥过长")
        String embeddingApiKey,

        Boolean clearEmbeddingApiKey) {
}
