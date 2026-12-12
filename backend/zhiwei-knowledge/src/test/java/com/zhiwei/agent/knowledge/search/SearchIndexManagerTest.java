package com.zhiwei.agent.knowledge.search;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 是否需要迁移索引：分词器与选定的不一致、或 ID 字段不是 keyword，都要迁移。
 */
class SearchIndexManagerTest {

    private static Map<String, Object> mapping(String analyzer, String idType) {
        return Map.of(
                "title", Map.of("type", "text", "analyzer", analyzer),
                "content", Map.of("type", "text", "analyzer", analyzer),
                "kbId", Map.of("type", idType),
                "ownerId", Map.of("type", idType));
    }

    @Test
    void matchingIkMappingNeedsNoMigration() {
        assertThat(SearchIndexManager.mappingUpToDate(mapping("ik_max_word", "keyword"), "ik_max_word")).isTrue();
    }

    @Test
    void standardIndexIsMigratedOnceIkIsInstalled() {
        assertThat(SearchIndexManager.mappingUpToDate(mapping("standard", "keyword"), "ik_max_word")).isFalse();
        // 没装 IK 时 standard 就是期望值，不反复迁移
        assertThat(SearchIndexManager.mappingUpToDate(mapping("standard", "keyword"), "standard")).isTrue();
    }

    @Test
    void autoInferredIndexIsMigrated() {
        // 早期由 ES 按第一条数据自动推断：text 字段没有 analyzer，ID 也被映射成 text
        Map<String, Object> inferred = Map.of(
                "title", Map.of("type", "text"),
                "content", Map.of("type", "text"),
                "kbId", Map.of("type", "text"),
                "ownerId", Map.of("type", "text"));
        assertThat(SearchIndexManager.mappingUpToDate(inferred, "standard")).isFalse();
        assertThat(SearchIndexManager.mappingUpToDate(mapping("ik_max_word", "text"), "ik_max_word")).isFalse();
        assertThat(SearchIndexManager.mappingUpToDate(Map.of(), "ik_max_word")).isFalse();
    }
}
