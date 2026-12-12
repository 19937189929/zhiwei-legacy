package com.zhiwei.agent.admin.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.zhiwei.agent.admin.dto.AgentConfigRequest;
import com.zhiwei.agent.admin.dto.AgentConfigView;
import com.zhiwei.agent.admin.dto.AgentRuntimeConfig;
import com.zhiwei.agent.admin.entity.AgentConfig;
import com.zhiwei.agent.admin.mapper.AgentConfigMapper;
import com.zhiwei.agent.common.crypto.SecretCipher;
import com.zhiwei.agent.common.config.InternalProperties;
import com.zhiwei.agent.common.exception.BizException;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.web.reactive.function.client.WebClient;

import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.ThreadPoolExecutor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 每家企业一套 Agent 配置：默认离线、按企业取版本、接入模型时必须填模型名、密钥只以密文交给 AI 服务。
 */
class AgentConfigServiceTest {

    private static final Long TENANT = 2001L;

    private AgentConfigMapper mapper;
    private DiscoveryClient discovery;
    private SecretCipher cipher;
    private AgentConfigService service;

    @BeforeAll
    static void initTableInfo() {
        // LambdaQueryWrapper 解析列名依赖实体的表信息缓存，单测里没有 MyBatis 启动过程，手动登记
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AgentConfig.class);
    }

    @BeforeEach
    void setUp() {
        mapper = mock(AgentConfigMapper.class);
        discovery = mock(DiscoveryClient.class);
        when(discovery.getInstances(any())).thenReturn(List.of());
        cipher = new SecretCipher(new InternalProperties().getToken());
        service = new AgentConfigService(mapper, WebClient.builder(), discovery, mock(ThreadPoolExecutor.class),
                cipher, "zhiwei-ai", new InternalProperties());
    }

    @Test
    void tenantWithoutSavedConfigGetsOfflineDefault() {
        AgentRuntimeConfig runtime = service.runtimeConfig(TENANT);

        assertThat(runtime.tenantId()).isEqualTo(String.valueOf(TENANT));
        assertThat(runtime.version()).isZero();
        assertThat(runtime.model()).isEqualTo(AgentConfigService.MODEL_PLACEHOLDER);
        assertThat(runtime.llmBaseUrl()).isEmpty();
        assertThat(runtime.llmApiKey()).isEmpty();
        assertThat(runtime.enabledTools()).containsExactlyElementsOf(AgentConfigService.ALL_TOOLS);
        assertThat(service.current(TENANT).online()).isFalse();
    }

    @Test
    void providerWithoutChatModelIsRejected() {
        assertThatThrownBy(() -> service.save(TENANT, 1L,
                request(AgentConfigService.MODEL_PLACEHOLDER, "https://relay.example.com/v1", "sk-test-123456")))
                .isInstanceOf(BizException.class).hasMessageContaining("对话模型");
        verify(mapper, never()).insert(any(AgentConfig.class));
    }

    @Test
    void saveCreatesNextVersionOfThisTenantWithEncryptedKey() {
        AgentConfig previous = new AgentConfig();
        previous.setTenantId(TENANT);
        previous.setVersion(3);
        when(mapper.selectOne(any())).thenReturn(previous);

        AgentConfigView view = service.save(TENANT, 7L, request("deepseek-chat", "https://api.deepseek.com/v1", "sk-abcdef123456"));

        ArgumentCaptor<AgentConfig> saved = ArgumentCaptor.forClass(AgentConfig.class);
        verify(mapper).insert(saved.capture());
        assertThat(saved.getValue().getTenantId()).isEqualTo(TENANT);
        assertThat(saved.getValue().getVersion()).isEqualTo(4);
        assertThat(saved.getValue().getLlmApiKey()).startsWith("v1:").doesNotContain("sk-abcdef123456");
        assertThat(cipher.decrypt(saved.getValue().getLlmApiKey())).isEqualTo("sk-abcdef123456");
        assertThat(view.online()).isTrue();
        assertThat(view.apiKeyHint()).isEqualTo("sk-…3456");
        // 没有在线的 AI 实例：保存仍然成功，实例上线后按需拉取
        assertThat(view.notifiedInstances()).isZero();
        assertThat(view.totalInstances()).isZero();
    }

    @Test
    void embeddingServiceIsSeparateAndItsKeyIsKeptLikeTheChatKey() {
        AgentConfig previous = new AgentConfig();
        previous.setTenantId(TENANT);
        previous.setVersion(1);
        previous.setLlmApiKey(cipher.encrypt("sk-chat-000001"));
        previous.setEmbeddingApiKey(cipher.encrypt("sk-embed-000002"));
        when(mapper.selectOne(any())).thenReturn(previous);

        // 对话走中转站 + Responses；向量单独走阿里云百炼，密钥留空 = 沿用已保存的向量密钥
        service.save(TENANT, 7L, new AgentConfigRequest("你是助手", "relay-model", null, null, null, null,
                List.of("knowledge_search"), "https://relay.example.com/v1", "", false, "text-embedding-v4",
                "responses", "https://dashscope.aliyuncs.com/compatible-mode/v1", "", false));

        ArgumentCaptor<AgentConfig> saved = ArgumentCaptor.forClass(AgentConfig.class);
        verify(mapper).insert(saved.capture());
        AgentConfig config = saved.getValue();
        assertThat(config.getLlmWireApi()).isEqualTo("responses");
        assertThat(cipher.decrypt(config.getLlmApiKey())).isEqualTo("sk-chat-000001");
        assertThat(cipher.decrypt(config.getEmbeddingApiKey())).isEqualTo("sk-embed-000002");
        assertThat(config.getEmbeddingBaseUrl()).isEqualTo("https://dashscope.aliyuncs.com/compatible-mode/v1");

        // AI 服务拿到的是密文和各自的地址
        when(mapper.selectOne(any())).thenReturn(config);
        AgentRuntimeConfig runtime = service.runtimeConfig(TENANT);
        assertThat(runtime.llmWireApi()).isEqualTo("responses");
        assertThat(runtime.embeddingBaseUrl()).startsWith("https://dashscope");
        assertThat(runtime.embeddingApiKey()).startsWith("v1:").doesNotContain("sk-embed");
        AgentConfigView view = service.current(TENANT);
        assertThat(view.embeddingApiKeySet()).isTrue();
        assertThat(view.embeddingApiKeyHint()).isEqualTo("sk-…0002");
    }

    @Test
    void wireApiDefaultsToChatAndEmbeddingKeyCanBeCleared() {
        AgentConfig previous = new AgentConfig();
        previous.setTenantId(TENANT);
        previous.setVersion(1);
        previous.setEmbeddingApiKey(cipher.encrypt("sk-embed-000002"));
        when(mapper.selectOne(any())).thenReturn(previous);

        // 本机 Ollama 不需要密钥：清掉之前保存的向量密钥
        service.save(TENANT, 7L, new AgentConfigRequest("你是助手", "deepseek-chat", null, null, null, null,
                List.of(), "https://api.deepseek.com/v1", "sk-abcdef123456", false, "bge-m3",
                null, "http://host.docker.internal:11434/v1", null, true));

        ArgumentCaptor<AgentConfig> saved = ArgumentCaptor.forClass(AgentConfig.class);
        verify(mapper).insert(saved.capture());
        assertThat(saved.getValue().getLlmWireApi()).isEqualTo("chat");
        assertThat(saved.getValue().getEmbeddingApiKey()).isNull();
        when(mapper.selectOne(any())).thenReturn(saved.getValue());
        assertThat(service.runtimeConfig(TENANT).llmWireApi()).isEqualTo("chat");
        assertThat(service.runtimeConfig(TENANT).embeddingApiKey()).isEmpty();
    }

    private static AgentConfigRequest request(String model, String baseUrl, String apiKey) {
        return new AgentConfigRequest("你是助手", model, new BigDecimal("0.30"), new BigDecimal("0.90"), 4, 6,
                List.of("knowledge_search"), baseUrl, apiKey, false, "", null, null, null, null);
    }
}
