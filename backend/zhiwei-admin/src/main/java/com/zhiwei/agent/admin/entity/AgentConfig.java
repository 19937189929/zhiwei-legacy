package com.zhiwei.agent.admin.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * Agent 配置版本。
 * <p>
 * 每次保存新增一行并递增 version，读取时取 version 最大的一条。
 * 这样既保留了操作轨迹，也避免了"覆盖式修改"导致无法回滚。
 */
@Data
@TableName("agent_config")
public class AgentConfig {

    /** 主键，雪花 ID。 */
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    /** 所属企业。每家企业一套版本化配置；agent_config 在租户拦截器的白名单里。 */
    private Long tenantId;
    /** 企业内的版本号，每次保存 +1；从未保存过的企业使用内置默认配置（version 0，不落库）。生效配置取企业内 version 最大的一行。 */
    private Integer version;
    /** 系统提示词，最多 8000 字，Python 拼在每次对话的最前面。 */
    private String systemPrompt;
    /** 对话模型名；offline-default 是占位值，表示还没有填写（视为未接入，离线模式）。 */
    private String model;
    /** OpenAI 兼容接口地址（含 /v1），可以是官方地址或中转站；null 表示未接入（离线模式）。 */
    private String llmBaseUrl;
    /** API 密钥密文（见 SecretCipher），从不以明文出现在库里；null 表示未接入（离线模式）。 */
    private String llmApiKey;
    /** 对话接口协议：chat（Chat Completions）或 responses（OpenAI Responses，Codex 用的接口）。 */
    private String llmWireApi;
    /** 向量模型名；null 表示使用内置离线向量。 */
    private String embeddingModel;
    /** 向量接口地址；null 表示和对话用同一个服务（同一地址、同一密钥）。 */
    private String embeddingBaseUrl;
    /** 向量接口密钥密文；只在单独填写了向量地址时使用，可以为 null（如本机 Ollama 不需要密钥）。 */
    private String embeddingApiKey;
    /** 采样温度 0~2，越大回答越发散。用 BigDecimal 对应 DECIMAL(3,2)，避免浮点误差。 */
    private BigDecimal temperature;
    /** 核采样阈值 0~1。 */
    private BigDecimal topP;
    /** 单轮回答内最多的工具调用步数，1~10，防止 Agent 陷入循环调用。 */
    private Integer maxSteps;
    /** 知识检索返回的片段数，1~20。 */
    private Integer topK;
    /** 启用的工具名，逗号分隔，如 knowledge_search,workspace_usage。 */
    private String enabledTools;
    /** 保存该版本的管理员 ID；系统初始化的默认配置为 null。 */
    private Long updatedBy;
    /** 该版本的保存时间。没有继承 BaseEntity，由 Service 手动设置。 */
    private LocalDateTime createdAt;
}
