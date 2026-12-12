package com.zhiwei.agent.common.config;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;

import java.util.ArrayList;
import java.util.List;

/**
 * 启动时检查 Nacos 配置是否完整导入，缺了就立刻启动失败并写明缺哪一份。
 * <p>
 * {@code spring.config.import} 里的 {@code nacos:xxx.yaml} 即使不加 optional，Spring Cloud Alibaba 在配置不存在时
 * 也只当作一份空配置，服务会带着残缺配置继续启动，最后报一个看不出原因的错（例如"DataSource 的 url 没有配置"）。
 * 所以每份 Nacos 配置都带一个完整性标记 {@code zhiwei.config-loaded.<Data ID 去掉扩展名>: true}，
 * 这里在全部配置导入之后（排在 ConfigDataEnvironmentPostProcessor 之后）逐个检查。
 * 带 {@code optional:} 前缀的导入允许缺失，不检查。
 * <p>
 * 注册：META-INF/spring.factories 的 {@code org.springframework.boot.EnvironmentPostProcessor}。
 */
public class NacosConfigPresenceCheck implements EnvironmentPostProcessor, Ordered {

    /** 完整性标记的前缀，后面接 Data ID 去掉 .yaml / .yml，如 zhiwei.config-loaded.zhiwei-common。 */
    public static final String MARKER_PREFIX = "zhiwei.config-loaded.";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        List<String> missing = missingDataIds(environment);
        if (missing.isEmpty()) {
            return;
        }
        String namespace = environment.getProperty("spring.cloud.nacos.config.namespace", "public");
        String group = environment.getProperty("spring.cloud.nacos.config.group", "DEFAULT_GROUP");
        String server = environment.getProperty("spring.cloud.nacos.server-addr", "");
        throw new IllegalStateException("Nacos 配置缺失：" + server + " 的命名空间 " + namespace + "（Group " + group
                + "）里没有 " + String.join("、", missing)
                + "，或者配置里缺少完整性标记 " + MARKER_PREFIX + "<Data ID>。"
                + "先执行 sh deploy/nacos/import.sh 导入（一键部署的 nacos-init 会自动做），"
                + "或检查环境变量 NACOS_NAMESPACE 是否填对");
    }

    /** 声明了导入、但环境里找不到对应完整性标记的 Data ID。 */
    static List<String> missingDataIds(ConfigurableEnvironment environment) {
        List<String> imports = Binder.get(environment)
                .bind("spring.config.import", Bindable.listOf(String.class))
                .orElse(List.of());
        List<String> missing = new ArrayList<>();
        for (String location : imports) {
            String dataId = requiredNacosDataId(location);
            if (dataId != null && !environment.containsProperty(marker(dataId))) {
                missing.add(dataId);
            }
        }
        return missing;
    }

    /** {@code nacos:zhiwei-common.yaml?group=X} -> {@code zhiwei-common.yaml}；optional 或非 Nacos 的导入返回 null。 */
    static String requiredNacosDataId(String location) {
        String value = location == null ? "" : location.strip();
        if (!value.startsWith("nacos:")) {
            return null;
        }
        String dataId = value.substring("nacos:".length());
        int query = dataId.indexOf('?');
        if (query >= 0) {
            dataId = dataId.substring(0, query);
        }
        return dataId.isBlank() ? null : dataId;
    }

    static String marker(String dataId) {
        return MARKER_PREFIX + dataId.replaceFirst("\\.(yaml|yml)$", "");
    }

    @Override
    public int getOrder() {
        // 必须在 ConfigDataEnvironmentPostProcessor（HIGHEST_PRECEDENCE + 10）导入完 Nacos 配置之后执行
        return Ordered.LOWEST_PRECEDENCE;
    }
}
