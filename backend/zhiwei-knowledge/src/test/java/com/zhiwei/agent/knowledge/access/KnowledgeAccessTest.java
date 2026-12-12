package com.zhiwei.agent.knowledge.access;

import com.zhiwei.agent.api.dto.AuthorizationDto;
import com.zhiwei.agent.knowledge.entity.KbDocument;
import com.zhiwei.agent.knowledge.entity.KnowledgeBase;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 知识库读写规则。示例组织：示例科技(2001) ─ 研发中心(2003) ─ 前端组(2004) / 后端组(2005)；人力资源部(2002)。
 */
class KnowledgeAccessTest {

    private static final Long ALICE = 11L;   // 前端组成员（MEMBER，数据范围 SELF）
    private static final Long BOB = 12L;     // 后端组成员
    private static final Long DEV_LEAD = 13L; // 研发中心负责人（DEPT_AND_CHILD）

    private static final AuthorizationDto alice = member(ALICE, 2004L, List.of(2001L, 2003L, 2004L));
    private static final AuthorizationDto bob = member(BOB, 2005L, List.of(2001L, 2003L, 2005L));
    private static final AuthorizationDto hr = member(14L, 2002L, List.of(2001L, 2002L));
    private static final AuthorizationDto devLead = new AuthorizationDto(DEV_LEAD, 2L, 2003L, false,
            List.of("DEPT_MANAGER"), Set.of("knowledge:base:view", "knowledge:base:edit"), "DEPT_AND_CHILD", false,
            List.of(2003L, 2004L, 2005L), List.of(2001L, 2003L), List.of(), 3, 0);
    private static final AuthorizationDto kbAdmin = new AuthorizationDto(15L, 2L, 2003L, false,
            List.of("KNOWLEDGE_ADMIN"), Set.of("knowledge:base:edit"), "ALL", true,
            List.of(), List.of(2001L, 2003L), List.of(), 3, 0);

    @Test
    void privateBaseOnlyForOwnerAndManagersCoveringItsDept() {
        KnowledgeBase base = base(ALICE, 2004L, KnowledgeBase.PRIVATE);
        assertThat(KnowledgeAccess.canRead(base, alice)).isTrue();
        assertThat(KnowledgeAccess.canRead(base, bob)).isFalse();
        // 研发中心负责人的数据范围覆盖前端组
        assertThat(KnowledgeAccess.canRead(base, devLead)).isTrue();
        assertThat(KnowledgeAccess.canRead(base, hr)).isFalse();
    }

    @Test
    void deptBaseVisibleToDeptAndItsChildrenOnly() {
        // 研发中心共享的库：前端组、后端组的人都能读；人力资源部不能
        KnowledgeBase base = base(DEV_LEAD, 2003L, KnowledgeBase.DEPT);
        assertThat(KnowledgeAccess.canRead(base, alice)).isTrue();
        assertThat(KnowledgeAccess.canRead(base, bob)).isTrue();
        assertThat(KnowledgeAccess.canRead(base, hr)).isFalse();

        // 前端组共享的库：后端组（兄弟部门）看不到
        KnowledgeBase frontend = base(ALICE, 2004L, KnowledgeBase.DEPT);
        assertThat(KnowledgeAccess.canRead(frontend, bob)).isFalse();
    }

    @Test
    void tenantBaseVisibleToEveryone() {
        KnowledgeBase base = base(ALICE, 2004L, KnowledgeBase.TENANT);
        assertThat(KnowledgeAccess.canRead(base, hr)).isTrue();
        assertThat(KnowledgeAccess.canRead(base, bob)).isTrue();
    }

    @Test
    void readingASharedBaseDoesNotGrantWriting() {
        KnowledgeBase base = base(ALICE, 2004L, KnowledgeBase.TENANT);
        assertThat(KnowledgeAccess.canWrite(base, alice)).isTrue();
        // 普通成员即使有 knowledge:base:edit 权限码，数据范围 SELF 也不覆盖别人的库
        assertThat(KnowledgeAccess.canWrite(base, bob)).isFalse();
        assertThat(KnowledgeAccess.canWrite(base, hr)).isFalse();
    }

    @Test
    void managersWriteWithinScopeAndKnowledgeAdminEverywhere() {
        KnowledgeBase frontend = base(ALICE, 2004L, KnowledgeBase.PRIVATE);
        KnowledgeBase hrBase = base(14L, 2002L, KnowledgeBase.PRIVATE);
        assertThat(KnowledgeAccess.canWrite(frontend, devLead)).isTrue();
        assertThat(KnowledgeAccess.canWrite(hrBase, devLead)).isFalse();
        assertThat(KnowledgeAccess.canWrite(hrBase, kbAdmin)).isTrue();
    }

    @Test
    void scopeWithoutEditPermissionCannotWrite() {
        AuthorizationDto viewerLead = new AuthorizationDto(DEV_LEAD, 2L, 2003L, false, List.of("AUDITOR"),
                Set.of("knowledge:base:view"), "DEPT_AND_CHILD", false, List.of(2003L, 2004L, 2005L),
                List.of(2001L, 2003L), List.of(), 3, 0);
        KnowledgeBase base = base(ALICE, 2004L, KnowledgeBase.PRIVATE);
        assertThat(KnowledgeAccess.canRead(base, viewerLead)).isTrue();
        assertThat(KnowledgeAccess.canWrite(base, viewerLead)).isFalse();
    }

    @Test
    void securityLevelHidesDocumentsAboveReaderLevelExceptOwnUploads() {
        KbDocument confidential = new KbDocument();
        confidential.setOwnerId(DEV_LEAD);
        confidential.setSecurityLevel(3);
        // alice 是普通成员，可见到"内部"(2)：看不到研发负责人上传的机密文档
        assertThat(KnowledgeAccess.canReadDocument(confidential, alice)).isFalse();
        // 知识管理员可见到机密
        assertThat(KnowledgeAccess.canReadDocument(confidential, kbAdmin)).isTrue();
        // 自己上传的始终可见（即使自己的可见密级更低）
        confidential.setOwnerId(ALICE);
        assertThat(KnowledgeAccess.canReadDocument(confidential, alice)).isTrue();
        KbDocument internal = new KbDocument();
        internal.setOwnerId(DEV_LEAD);
        internal.setSecurityLevel(2);
        assertThat(KnowledgeAccess.canReadDocument(internal, alice)).isTrue();
    }

    private static AuthorizationDto member(Long userId, Long deptId, List<Long> path) {
        return new AuthorizationDto(userId, 2L, deptId, false, List.of("MEMBER"),
                Set.of("knowledge:base:view", "knowledge:base:edit"), "SELF", false, List.of(), path, List.of(), 2, 0);
    }

    private static KnowledgeBase base(Long ownerId, Long deptId, String visibility) {
        KnowledgeBase base = new KnowledgeBase();
        base.setId(1L);
        base.setOwnerId(ownerId);
        base.setDeptId(deptId);
        base.setVisibility(visibility);
        return base;
    }
}
