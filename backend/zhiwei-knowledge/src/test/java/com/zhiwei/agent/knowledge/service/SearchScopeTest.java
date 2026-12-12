package com.zhiwei.agent.knowledge.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.zhiwei.agent.api.dto.AuthorizationDto;
import com.zhiwei.agent.api.dto.SearchScopeDto;
import com.zhiwei.agent.knowledge.entity.KbDocument;
import com.zhiwei.agent.knowledge.mapper.KbDocumentMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 没有绑定知识库的会话的检索范围：可读的全部知识库，排除 / 审计规则与单个库的检索边界一致。
 */
class SearchScopeTest {

    private static final long ME = 10L;
    /** 可见密级 2（内部）的普通员工 */
    private static final AuthorizationDto WHO = new AuthorizationDto(ME, 2L, 2003L, false, List.of("EMPLOYEE"),
            Set.of(), "SELF", false, List.of(), List.of(2003L, 2000L), List.of(), 2, 0);

    private KbDocumentMapper mapper;
    private KnowledgeBaseService bases;
    private DocumentSecurityService service;

    @BeforeAll
    static void initTableInfo() {
        // Lambda 条件构造器要读实体的表信息，单测里没有 MyBatis 启动流程，手动注册一次
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), KbDocument.class);
    }

    @BeforeEach
    void setUp() {
        mapper = mock(KbDocumentMapper.class);
        bases = mock(KnowledgeBaseService.class);
        service = new DocumentSecurityService(mapper, null, bases, null, null, null, null);
    }

    @Test
    void noReadableBaseMeansNothingToSearch() {
        when(bases.readableIds(WHO)).thenReturn(List.of());

        SearchScopeDto scope = service.searchScope(WHO);

        assertThat(scope.knowledgeBaseIds()).isEmpty();
        assertThat(scope.excluded()).isEmpty();
        // 没有可读的库就不查文档表
        verify(mapper, never()).selectList(any());
    }

    @Test
    void appliesTheSameRulesAcrossAllReadableBases() {
        when(bases.readableIds(WHO)).thenReturn(List.of(1L, 2L));
        when(mapper.selectList(any())).thenReturn(List.of(
                doc(101L, 99L, 3, "READY", null),                          // 别人的机密：看不到
                doc(102L, ME, 3, "READY", null),                           // 自己上传的机密：能看到，引用要审计
                doc(103L, 99L, 1, "READY", LocalDateTime.now().minusDays(1)), // 已过期：不能用于回答
                doc(104L, 99L, 1, "PROCESSING", null)));                   // 还没解析完

        SearchScopeDto scope = service.searchScope(WHO);

        assertThat(scope.knowledgeBaseIds()).containsExactly("1", "2");
        assertThat(scope.excluded()).containsExactlyInAnyOrder("101", "103", "104");
        assertThat(scope.confidential()).containsExactly("102");
    }

    private static KbDocument doc(long id, long owner, int level, String status, LocalDateTime expireAt) {
        KbDocument doc = new KbDocument();
        doc.setId(id);
        doc.setOwnerId(owner);
        doc.setSecurityLevel(level);
        doc.setStatus(status);
        doc.setExpireAt(expireAt);
        return doc;
    }
}
