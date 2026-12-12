package com.zhiwei.agent.knowledge;

import com.zhiwei.agent.common.config.AppTimeZone;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.openfeign.EnableFeignClients;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 知识服务（zhiwei-knowledge）启动类，默认端口 8082。
 * <p>
 * 负责知识库与文档的元数据（MySQL）、原始文件与解析全文的落盘、ES 全文索引，
 * 以及文档解析任务的调度：上传后向 RabbitMQ 投递 ingest.task，由 Python ai-service 解析、切块、向量化，
 * 结果经 /internal/knowledge/documents/{id}/ingest-result 回调本服务。
 * 另外两个消费端职责：引用统计（累计文档被引用 / 被差评次数，定时刷库）与知识库删除事件发布。
 * 对外接口经网关以 /api/knowledge/** 暴露；/internal/knowledge/** 供 Python 与运营后台（zhiwei-admin，Feign）调用。
 */
@EnableFeignClients(basePackages = "com.zhiwei.agent.api.feign")
@EnableScheduling
@MapperScan("com.zhiwei.agent.knowledge.mapper")
@SpringBootApplication
public class KnowledgeApplication {

    public static void main(String[] args) {
        AppTimeZone.init();
        SpringApplication.run(KnowledgeApplication.class, args);
    }
}
