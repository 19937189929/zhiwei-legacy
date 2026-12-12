package com.zhiwei.agent.common.web.audit;

import com.zhiwei.agent.common.enums.Role;
import com.zhiwei.agent.common.jwt.LoginUser;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

class AuditParamsTest {

    private static final ObjectMapper MAPPER = JsonMapper.builder().build();

    record ProviderRequest(String model, String apiKey, String embeddingApiKey, Long monthlyTokenLimit) {
    }

    @Test
    void passwordsAreMasked() {
        String json = "{\"request\":{\"username\":\"bob\",\"password\":\"Secret@123\",\"adminPassword\":\"p\\\"q\"},\"id\":7}";

        String masked = AuditParams.mask(json);

        assertThat(masked).doesNotContain("Secret@123").doesNotContain("p\\\"q");
        assertThat(masked).contains("\"password\":\"******\"").contains("\"adminPassword\":\"******\"");
        assertThat(masked).contains("\"username\":\"bob\"").contains("\"id\":7");
    }

    @Test
    void apiKeysAreMaskedAndIdentityIsSkipped() {
        LoginUser admin = new LoginUser(1L, 2L, "zhou", "周", Role.ADMIN);
        ProviderRequest request = new ProviderRequest("gpt", "sk-live-123", "sk-emb-456", 5_000_000L);

        String detail = AuditParams.describe(new String[]{"admin", "request"}, new Object[]{admin, request}, MAPPER);

        assertThat(detail).doesNotContain("sk-live-123").doesNotContain("sk-emb-456");
        assertThat(detail).contains("\"apiKey\":\"******\"").contains("\"embeddingApiKey\":\"******\"");
        // 数字字段名里带 Token 也不打码；登录身份不进审计
        assertThat(detail).contains("\"monthlyTokenLimit\":5000000").contains("\"model\":\"gpt\"");
        assertThat(detail).doesNotContain("LoginUser").doesNotContain("\"admin\"");
    }
}
