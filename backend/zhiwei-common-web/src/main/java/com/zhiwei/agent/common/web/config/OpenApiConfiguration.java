package com.zhiwei.agent.common.web.config;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Contact;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springdoc.core.models.GroupedOpenApi;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * Swagger / OpenAPI 约定。
 * <p>
 * 每个服务按 controller 包划分两个文档组：
 * public  —— 供前端调用，需要 Bearer Token；
 * internal —— 供服务间调用，需要 X-Internal-Token，默认不展示给前端同学。
 * 生产环境通过 springdoc.api-docs.enabled=false 关闭。
 */
@AutoConfiguration
public class OpenApiConfiguration {

    /** 服务名，用作文档标题，区分不同服务的 Swagger 页面。 */
    @Value("${spring.application.name:zhiwei-service}")
    private String appName;


    /**
     * 文档元信息与两种认证方式。
     * 声明 bearerAuth 后，Swagger UI 右上角会出现 Authorize 按钮，填入 JWT 即可调试需要登录的接口；
     * 默认所有接口都要求 bearerAuth，internal 分组再追加 internalToken。
     */
    @Bean
    public OpenAPI serviceOpenApi() {
        return new OpenAPI()
                .info(new Info()
                        .title(appName + " API")
                        .description("知微智能体平台 - " + appName)
                        .version("1.0.0")
                        .contact(new Contact().name("zhiwei")))
                .components(new Components()
                        .addSecuritySchemes("bearerAuth", new SecurityScheme()
                                .type(SecurityScheme.Type.HTTP)
                                .scheme("bearer")
                                .bearerFormat("JWT"))
                        .addSecuritySchemes("internalToken", new SecurityScheme()
                                .type(SecurityScheme.Type.APIKEY)
                                .in(SecurityScheme.In.HEADER)
                                .name("X-Internal-Token")))
                .addSecurityItem(new SecurityRequirement().addList("bearerAuth"));
    }

    /** public 分组：/api/** 下面的前端接口。 */
    @Bean
    public GroupedOpenApi publicApi() {
        return GroupedOpenApi.builder()
                .group("public")
                .pathsToMatch("/api/**")
                .build();
    }

    /** internal 分组：/internal/** 下面的服务间接口，调试时需要填 X-Internal-Token。 */
    @Bean
    public GroupedOpenApi internalApi() {
        return GroupedOpenApi.builder()
                .group("internal")
                .pathsToMatch("/internal/**")
                .addOpenApiCustomizer(openApi -> openApi.addSecurityItem(
                        new SecurityRequirement().addList("internalToken")))
                .build();
    }
}
