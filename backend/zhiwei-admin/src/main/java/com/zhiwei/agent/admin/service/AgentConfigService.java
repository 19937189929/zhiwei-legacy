package com.zhiwei.agent.admin.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.zhiwei.agent.admin.dto.AgentConfigRequest;
import com.zhiwei.agent.admin.dto.AgentConfigView;
import com.zhiwei.agent.admin.dto.AgentProviderTestRequest;
import com.zhiwei.agent.admin.dto.AgentRuntimeConfig;
import com.zhiwei.agent.admin.entity.AgentConfig;
import com.zhiwei.agent.admin.mapper.AgentConfigMapper;
import com.zhiwei.agent.common.crypto.SecretCipher;
import com.zhiwei.agent.common.config.InternalProperties;
import com.zhiwei.agent.common.constant.HeaderNames;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.exception.ErrorCode;
import com.zhiwei.agent.common.util.Texts;
import tools.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Agent 配置管理：每家企业一套版本化配置（提示词、检索与工具参数、自己接入的模型服务）。
 * <p>
 * 产品不提供、也不转售大模型：企业在自己的控制台填写接口地址、API 密钥和模型名，费用由企业和模型服务商直接结算；
 * 没有填写时该企业处于离线模式（抽取式回答 + 内置本地向量），仍然可以使用。
 * <p>
 * <b>AI 服务怎么拿到配置</b>：MySQL 是唯一事实来源。AI 服务按企业<b>拉取</b>（{@link #runtimeConfig}，内部接口），
 * 在内存里缓存几十秒，实例只持有正在提问的企业的配置，扩容也不需要补推。
 * <p>
 * <b>模型服务分两部分</b>：对话（地址、密钥、模型、接口协议）和向量（模型，可选单独的地址与密钥）。
 * 中转站常常不提供向量接口，向量可以单独接到阿里云百炼、硅基流动或本机 Ollama；向量地址为空表示和对话用同一个服务。
 * <p>
 * <b>保存后立即生效</b>：保存成功后并行通知全部 AI 实例丢弃这家企业的缓存（{@link #notifyAll}），下一次提问重新拉取。
 * 通知失败的实例最迟在缓存过期（默认 30 秒）后拿到新配置，所以通知只是加速，不影响最终一致。
 */
@Service
public class AgentConfigService {

    private static final Logger log = LoggerFactory.getLogger(AgentConfigService.class);
    /** 企业还没有保存过配置时使用的默认系统提示词。 */
    private static final String DEFAULT_PROMPT = """
            你是知微的文档问答助手。你的任务是基于检索到的资料和工具查询到的数据回答用户问题。

            规则：
            1. 只使用提供的资料和工具结果回答，不要编造不存在的事实。
            2. 每个结论后标注来源编号，例如 [1]、[2]，编号对应 citations 中的顺序。
            3. 用户问到自己的额度、用量、文档状态、会话、通知、登录记录时，先调用对应工具获取真实数据再回答。
            4. 如果资料不足以回答，明确说明"现有资料未覆盖"，并给出可以补充的方向。
            5. 回答使用简体中文，结构清晰，避免套话和重复。
            """;
    /** 模型名占位值：还没有填写对话模型。AI 服务视为未接入模型（离线模式）。 */
    public static final String MODEL_PLACEHOLDER = "offline-default";
    private static final BigDecimal DEFAULT_TEMPERATURE = new BigDecimal("0.30");
    private static final BigDecimal DEFAULT_TOP_P = new BigDecimal("0.90");
    private static final int DEFAULT_MAX_STEPS = 4;
    private static final int DEFAULT_TOP_K = 6;
    /**
     * 内置默认配置启用全部工具。工具清单与 Python 的工具注册表（app/services/tools.py）一致：
     * 1 个本地检索工具 + 8 个通过内部接口回调 Java 的数据工具。
     */
    public static final List<String> ALL_TOOLS = List.of(
            "knowledge_search", "document_lookup", "workspace_usage", "quota_status",
            "list_knowledge_bases", "document_status", "recent_conversations",
            "unread_notifications", "login_history");
    /** 保存时没有勾选任何工具，只保留知识检索，保证问答仍然可用。 */
    private static final String MINIMUM_TOOLS = "knowledge_search";
    /** 历史版本最多返回的条数。 */
    private static final int MAX_HISTORY = 50;
    /** 版本号冲突时的最大尝试次数。 */
    private static final int MAX_SAVE_ATTEMPTS = 3;
    /** 通知单个实例的超时。 */
    private static final Duration NOTIFY_TIMEOUT = Duration.ofSeconds(3);
    /** 连通性测试的超时：AI 服务并行测两种协议和向量接口，每项最多 30 秒。 */
    private static final Duration TEST_TIMEOUT = Duration.ofSeconds(60);
    /** 默认对话接口协议：Chat Completions，几乎所有服务商都支持。 */
    public static final String DEFAULT_WIRE_API = "chat";

    private final AgentConfigMapper configMapper;
    private final WebClient webClient;
    private final DiscoveryClient discoveryClient;
    private final ThreadPoolExecutor notifyExecutor;
    private final SecretCipher cipher;
    /** Python 在 Nacos 中的服务名。 */
    private final String aiServiceId;
    /** 调用 Python 内部接口时携带的 X-Internal-Token。 */
    private final String internalToken;

    public AgentConfigService(AgentConfigMapper configMapper,
                              WebClient.Builder builder,
                              DiscoveryClient discoveryClient,
                              ThreadPoolExecutor agentPushExecutor,
                              SecretCipher cipher,
                              @Value("${agent.ai.service-id:zhiwei-ai}") String aiServiceId,
                              InternalProperties internalProperties) {
        this.configMapper = configMapper;
        // 普通（非负载均衡）WebClient：每次请求写具体实例的 host:port，自己决定通知谁
        this.webClient = builder.build();
        this.discoveryClient = discoveryClient;
        this.notifyExecutor = agentPushExecutor;
        this.cipher = cipher;
        this.aiServiceId = aiServiceId;
        this.internalToken = internalProperties.getToken();
    }

    /** 企业当前生效的配置；还没有保存过时返回内置默认配置（version = 0，不落库）。 */
    public AgentConfigView current(Long tenantId) {
        AgentConfig config = latestConfig(tenantId);
        return toView(config == null ? defaultConfig(tenantId) : config, null, null);
    }

    /**
     * 保存为企业的新版本，并通知全部 AI 实例丢弃这家企业的缓存。可选参数为空时使用默认值；工具列表为空时只启用知识检索。
     * <p>
     * 版本号是"企业内最大版本 + 1"。同一企业两个管理员同时保存会算出相同的版本号，
     * 由 uk_agent_tenant_version 唯一索引拒绝后到的那次插入，这里捕获冲突后重新读取最大版本再试，最多 3 次。
     */
    public AgentConfigView save(Long tenantId, Long operatorId, AgentConfigRequest request) {
        AgentConfig config = new AgentConfig();
        config.setTenantId(tenantId);
        config.setSystemPrompt(request.systemPrompt().strip());
        config.setModel(request.model().strip());
        config.setTemperature(Objects.requireNonNullElse(request.temperature(), DEFAULT_TEMPERATURE));
        config.setTopP(Objects.requireNonNullElse(request.topP(), DEFAULT_TOP_P));
        config.setMaxSteps(Objects.requireNonNullElse(request.maxSteps(), DEFAULT_MAX_STEPS));
        config.setTopK(Objects.requireNonNullElse(request.topK(), DEFAULT_TOP_K));
        config.setLlmWireApi(Objects.requireNonNullElse(blankToNull(request.llmWireApi()), DEFAULT_WIRE_API));
        config.setEnabledTools(request.enabledTools() == null || request.enabledTools().isEmpty()
                ? MINIMUM_TOOLS : String.join(",", request.enabledTools()));
        applyProvider(config, request, latestConfig(tenantId));
        if (config.getLlmBaseUrl() != null && config.getLlmApiKey() != null && isPlaceholder(config.getModel())) {
            throw BizException.badRequest("已填写接口地址和 API 密钥，请同时填写对话模型名");
        }
        config.setUpdatedBy(operatorId);
        config.setCreatedAt(LocalDateTime.now());
        insertAsNextVersion(config);

        int[] notified = notifyAll(tenantId);
        return toView(config, notified[0], notified[1]);
    }

    /**
     * 模型服务：对话的地址、密钥，向量的模型、地址、密钥。对话地址或密钥为空时该企业是离线模式；
     * 向量模型为空时用内置离线向量。
     * 两个密钥都是"只写"的：页面上从不回显原文，提交空值表示保留上一版已保存的密文，clear* 才会清除。
     */
    private void applyProvider(AgentConfig config, AgentConfigRequest request, AgentConfig previous) {
        config.setLlmBaseUrl(blankToNull(request.llmBaseUrl()));
        config.setEmbeddingModel(blankToNull(request.embeddingModel()));
        config.setEmbeddingBaseUrl(blankToNull(request.embeddingBaseUrl()));
        config.setLlmApiKey(keepOrReplace(request.apiKey(), request.clearApiKey(),
                previous == null ? null : previous.getLlmApiKey()));
        config.setEmbeddingApiKey(keepOrReplace(request.embeddingApiKey(), request.clearEmbeddingApiKey(),
                previous == null ? null : previous.getEmbeddingApiKey()));
    }

    /** 只写密钥的取值规则：clear 优先；填了新值就加密保存；留空保留上一版的密文。 */
    private String keepOrReplace(String plain, Boolean clear, String previousCipher) {
        if (Boolean.TRUE.equals(clear)) {
            return null;
        }
        return Texts.isBlank(plain) ? previousCipher : cipher.encrypt(plain.strip());
    }

    /**
     * 连通性测试：用页面上填写的（尚未保存的）值真的调一次对话接口（两种协议都测，给出各自耗时）和向量接口。
     * 由 AI 服务执行——它和正式问答用同一套客户端代码，测通了就说明保存后能用。
     * 密钥留空时用本企业已保存的密文。只调用一个实例：各实例代码相同，测一个足够。
     */
    public JsonNode testProvider(Long tenantId, AgentProviderTestRequest request) {
        List<ServiceInstance> instances = discoveryClient.getInstances(aiServiceId);
        if (instances.isEmpty()) {
            throw new BizException(ErrorCode.SERVICE_UNAVAILABLE, "没有在线的 AI 服务实例，无法测试");
        }
        AgentConfig latest = latestConfig(tenantId);
        String keyCipher = keepOrReplace(request.apiKey(), false, latest == null ? null : latest.getLlmApiKey());
        String embeddingKeyCipher = keepOrReplace(request.embeddingApiKey(), false,
                latest == null ? null : latest.getEmbeddingApiKey());
        Map<String, Object> body = new HashMap<>();
        body.put("llmBaseUrl", Objects.requireNonNullElse(blankToNull(request.llmBaseUrl()), ""));
        body.put("llmApiKey", Objects.requireNonNullElse(keyCipher, ""));
        body.put("model", Objects.requireNonNullElse(blankToNull(request.model()), ""));
        body.put("embeddingModel", Objects.requireNonNullElse(blankToNull(request.embeddingModel()), ""));
        body.put("llmWireApi", Objects.requireNonNullElse(blankToNull(request.llmWireApi()), DEFAULT_WIRE_API));
        body.put("embeddingBaseUrl", Objects.requireNonNullElse(blankToNull(request.embeddingBaseUrl()), ""));
        body.put("embeddingApiKey", Objects.requireNonNullElse(embeddingKeyCipher, ""));
        ServiceInstance instance = instances.get(0);
        try {
            return webClient.post()
                    .uri(instance.getUri().resolve("/v1/config/test"))
                    .header(HeaderNames.INTERNAL_TOKEN, internalToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(body)
                    .retrieve()
                    .bodyToMono(JsonNode.class)
                    .block(TEST_TIMEOUT);
        } catch (Exception e) {
            log.warn("test model provider via {} failed: {}", address(instance), e.getMessage());
            throw new BizException(ErrorCode.UPSTREAM_ERROR, "AI 服务测试请求失败：" + e.getMessage());
        }
    }

    /** 企业最近若干个版本，按版本号倒序，limit 限制在 1~50。 */
    public List<AgentConfigView> history(Long tenantId, int limit) {
        return configMapper.selectPage(new Page<>(1, Math.clamp(limit, 1, MAX_HISTORY), false),
                        Wrappers.<AgentConfig>lambdaQuery()
                                .eq(AgentConfig::getTenantId, tenantId)
                                .orderByDesc(AgentConfig::getVersion))
                .getRecords().stream().map(c -> toView(c, null, null)).toList();
    }

    /**
     * AI 服务拉取企业运行配置（内部接口调用）。API 密钥返回的是密文，AI 服务在调用模型接口前才解密；
     * 企业还没有保存过配置时返回内置默认值（离线模式）。
     */
    public AgentRuntimeConfig runtimeConfig(Long tenantId) {
        AgentConfig config = latestConfig(tenantId);
        if (config == null) {
            config = defaultConfig(tenantId);
        }
        return new AgentRuntimeConfig(
                String.valueOf(tenantId),
                config.getVersion(),
                config.getSystemPrompt(),
                config.getModel(),
                config.getTemperature().doubleValue(),
                config.getTopP().doubleValue(),
                config.getMaxSteps(),
                config.getTopK(),
                splitTools(config.getEnabledTools()),
                Objects.requireNonNullElse(config.getLlmBaseUrl(), ""),
                Objects.requireNonNullElse(config.getLlmApiKey(), ""),
                Objects.requireNonNullElse(config.getEmbeddingModel(), ""),
                Objects.requireNonNullElse(config.getLlmWireApi(), DEFAULT_WIRE_API),
                Objects.requireNonNullElse(config.getEmbeddingBaseUrl(), ""),
                Objects.requireNonNullElse(config.getEmbeddingApiKey(), ""));
    }

    /**
     * 并行通知全部 AI 实例丢弃这家企业的配置缓存，返回 [成功数, 实例总数]。
     * <p>
     * 用 CompletableFuture 在独立线程池里并行：N 个实例的总耗时约等于最慢的那个，而不是 N 倍；
     * 每个实例有 3 秒超时，一个实例卡住不会拖住整个保存请求。
     */
    private int[] notifyAll(Long tenantId) {
        List<ServiceInstance> instances;
        try {
            instances = discoveryClient.getInstances(aiServiceId);
        } catch (Exception e) {
            log.warn("discover {} failed", aiServiceId, e);
            instances = List.of();
        }
        if (instances.isEmpty()) {
            return new int[]{0, 0};
        }
        Map<String, String> body = Map.of("tenantId", String.valueOf(tenantId));
        CompletableFuture<?>[] futures = instances.stream()
                .map(instance -> CompletableFuture.supplyAsync(() -> invalidate(instance, body), notifyExecutor)
                        .completeOnTimeout(false, NOTIFY_TIMEOUT.toSeconds() + 1, TimeUnit.SECONDS)
                        .exceptionally(e -> false))
                .toArray(CompletableFuture[]::new);
        CompletableFuture.allOf(futures).join();
        int ok = 0;
        for (CompletableFuture<?> future : futures) {
            if (Boolean.TRUE.equals(future.join())) {
                ok++;
            }
        }
        log.info("agent config of tenant {} saved, {}/{} ai instances notified", tenantId, ok, instances.size());
        return new int[]{ok, instances.size()};
    }

    /** 通知单个实例，任何异常都返回 false（该实例在缓存过期后自然拿到新配置）。 */
    private boolean invalidate(ServiceInstance instance, Map<String, String> body) {
        try {
            webClient.post()
                    .uri(instance.getUri().resolve("/v1/config/invalidate"))
                    .header(HeaderNames.INTERNAL_TOKEN, internalToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(body)
                    .retrieve()
                    .toBodilessEntity()
                    .block(NOTIFY_TIMEOUT);
            return true;
        } catch (Exception e) {
            log.warn("notify {} to reload agent config failed: {}", address(instance), e.getMessage());
            return false;
        }
    }

    private static String address(ServiceInstance instance) {
        return instance.getHost() + ":" + instance.getPort();
    }

    /**
     * 以"企业内最大版本 + 1"插入，版本号冲突时重试。
     * 每次重试都清空 id，让 MyBatis-Plus 重新生成主键，避免上一次失败时已经回填的 id 被复用。
     */
    private void insertAsNextVersion(AgentConfig config) {
        for (int attempt = 1; ; attempt++) {
            AgentConfig previous = latestConfig(config.getTenantId());
            config.setId(null);
            config.setVersion(previous == null ? 1 : previous.getVersion() + 1);
            try {
                configMapper.insert(config);
                return;
            } catch (DuplicateKeyException e) {
                if (attempt >= MAX_SAVE_ATTEMPTS) {
                    throw new BizException(ErrorCode.CONFLICT, "配置正在被其他管理员保存，请刷新后重试");
                }
            }
        }
    }

    /** 内置默认配置：未接入模型服务（离线模式）、全部工具启用。 */
    private static AgentConfig defaultConfig(Long tenantId) {
        AgentConfig config = new AgentConfig();
        config.setTenantId(tenantId);
        config.setVersion(0);
        config.setSystemPrompt(DEFAULT_PROMPT.strip());
        config.setModel(MODEL_PLACEHOLDER);
        config.setTemperature(DEFAULT_TEMPERATURE);
        config.setTopP(DEFAULT_TOP_P);
        config.setMaxSteps(DEFAULT_MAX_STEPS);
        config.setTopK(DEFAULT_TOP_K);
        config.setEnabledTools(String.join(",", ALL_TOOLS));
        config.setLlmWireApi(DEFAULT_WIRE_API);
        return config;
    }

    /**
     * @param notified 保存时通知成功的 AI 实例数；查询时为 null
     * @param total    保存时在线的 AI 实例数；查询时为 null
     */
    private AgentConfigView toView(AgentConfig config, Integer notified, Integer total) {
        KeyHint key = hint(config.getLlmApiKey());
        KeyHint embeddingKey = hint(config.getEmbeddingApiKey());
        boolean online = config.getLlmBaseUrl() != null && config.getLlmApiKey() != null && key.readable()
                && !isPlaceholder(config.getModel());
        return new AgentConfigView(
                Objects.requireNonNullElse(config.getVersion(), 0),
                config.getSystemPrompt(),
                config.getModel(),
                config.getTemperature(),
                config.getTopP(),
                Objects.requireNonNullElse(config.getMaxSteps(), DEFAULT_MAX_STEPS),
                Objects.requireNonNullElse(config.getTopK(), DEFAULT_TOP_K),
                splitTools(config.getEnabledTools()),
                config.getUpdatedBy(),
                config.getCreatedAt(),
                online,
                notified,
                total,
                config.getLlmBaseUrl(),
                config.getLlmApiKey() != null,
                key.text(),
                key.readable(),
                config.getEmbeddingModel(),
                Objects.requireNonNullElse(config.getLlmWireApi(), DEFAULT_WIRE_API),
                config.getEmbeddingBaseUrl(),
                config.getEmbeddingApiKey() != null,
                embeddingKey.text(),
                embeddingKey.readable());
    }

    /** 密钥掩码；INTERNAL_TOKEN 更换过时旧密文解不开（AI 服务同样解不开），提示重新填写。 */
    private KeyHint hint(String keyCipher) {
        if (keyCipher == null) {
            return new KeyHint("", true);
        }
        try {
            return new KeyHint(SecretCipher.mask(cipher.decrypt(keyCipher)), true);
        } catch (IllegalArgumentException e) {
            return new KeyHint("无法解密，请重新填写", false);
        }
    }

    private record KeyHint(String text, boolean readable) {
    }

    private static boolean isPlaceholder(String model) {
        return Texts.isBlank(model) || MODEL_PLACEHOLDER.equals(model.strip());
    }

    private static String blankToNull(String value) {
        return Texts.isBlank(value) ? null : value.strip();
    }

    /** 把逗号分隔的工具名拆成列表，去掉空白项。 */
    private static List<String> splitTools(String tools) {
        if (Texts.isBlank(tools)) {
            return List.of();
        }
        return Arrays.stream(tools.split(",")).map(String::strip).filter(s -> !s.isEmpty()).toList();
    }

    /** 企业版本号最大的一条配置；走 uk_agent_tenant_version 唯一索引倒序扫描，不需要排序。 */
    private AgentConfig latestConfig(Long tenantId) {
        return configMapper.selectOne(Wrappers.<AgentConfig>lambdaQuery()
                .eq(AgentConfig::getTenantId, tenantId)
                .orderByDesc(AgentConfig::getVersion)
                .last("LIMIT 1"));
    }
}
