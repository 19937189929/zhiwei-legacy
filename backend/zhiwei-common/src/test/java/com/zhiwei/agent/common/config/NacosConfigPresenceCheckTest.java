package com.zhiwei.agent.common.config;

import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NacosConfigPresenceCheckTest {

    private static StandardEnvironment environment(Map<String, Object> properties) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test", new HashMap<>(properties)));
        return environment;
    }

    @Test
    void parsesRequiredNacosImports() {
        assertThat(NacosConfigPresenceCheck.requiredNacosDataId("nacos:zhiwei-common.yaml")).isEqualTo("zhiwei-common.yaml");
        assertThat(NacosConfigPresenceCheck.requiredNacosDataId(" nacos:a.yaml?group=G&refreshEnabled=false ")).isEqualTo("a.yaml");
        // optional 的允许缺失；不是 Nacos 的不管
        assertThat(NacosConfigPresenceCheck.requiredNacosDataId("optional:nacos:a.yaml")).isNull();
        assertThat(NacosConfigPresenceCheck.requiredNacosDataId("classpath:extra.yml")).isNull();
        assertThat(NacosConfigPresenceCheck.marker("zhiwei-service-common.yaml"))
                .isEqualTo("zhiwei.config-loaded.zhiwei-service-common");
    }

    @Test
    void passesWhenEveryImportedConfigCarriesItsMarker() {
        StandardEnvironment environment = environment(Map.of(
                "spring.config.import[0]", "nacos:zhiwei-common.yaml",
                "spring.config.import[1]", "nacos:zhiwei-user.yaml",
                "zhiwei.config-loaded.zhiwei-common", true,
                "zhiwei.config-loaded.zhiwei-user", true));

        new NacosConfigPresenceCheck().postProcessEnvironment(environment, null);

        assertThat(NacosConfigPresenceCheck.missingDataIds(environment)).isEmpty();
    }

    @Test
    void failsWithNamespaceAndMissingDataId() {
        StandardEnvironment environment = environment(Map.of(
                "spring.config.import[0]", "nacos:zhiwei-common.yaml",
                "spring.config.import[1]", "nacos:zhiwei-user.yaml",
                "spring.config.import[2]", "optional:nacos:zhiwei-extra.yaml",
                "spring.cloud.nacos.config.namespace", "zhiwei-test",
                "zhiwei.config-loaded.zhiwei-common", true));

        assertThatThrownBy(() -> new NacosConfigPresenceCheck().postProcessEnvironment(environment, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("zhiwei-test")
                .hasMessageContaining("zhiwei-user.yaml")
                .hasMessageNotContaining("zhiwei-common.yaml")
                .hasMessageNotContaining("zhiwei-extra.yaml");
    }

    @Test
    void ignoresServicesWithoutNacosImports() {
        StandardEnvironment environment = environment(Map.of("spring.application.name", "x"));
        new NacosConfigPresenceCheck().postProcessEnvironment(environment, null);
        assertThat(NacosConfigPresenceCheck.missingDataIds(environment)).isEmpty();
    }
}
