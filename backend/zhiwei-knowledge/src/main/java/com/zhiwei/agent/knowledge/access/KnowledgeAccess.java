package com.zhiwei.agent.knowledge.access;

import com.zhiwei.agent.knowledge.entity.KbDocument;
import com.zhiwei.agent.api.dto.AuthorizationDto;
import com.zhiwei.agent.api.feign.UserInternalClient;
import com.zhiwei.agent.api.support.Results;
import com.zhiwei.agent.common.context.TenantContext;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.exception.ErrorCode;
import com.zhiwei.agent.common.security.AuthorizationService;
import com.zhiwei.agent.knowledge.entity.KnowledgeBase;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 知识库访问规则的唯一实现，所有知识库 / 文档接口（含下载、预签名、检索、Agent 工具）都经过这里。
 * <p>
 * 读（浏览文档、检索、绑定对话）= 创建者 ∪ 可见性规则 ∪ 数据范围覆盖其所属部门的管理者：
 * <ul>
 *   <li>TENANT：全公司可读；</li>
 *   <li>DEPT：所属部门及其下级部门的成员可读——判断方式是"知识库所属部门在读者的部门路径（根 → 本部门）上"；</li>
 *   <li>PRIVATE：只有创建者，以及数据范围覆盖该部门的管理者。</li>
 * </ul>
 * 写（改名、删除、上传 / 删除 / 重试文档、改可见性）= 创建者 ∪（拥有 knowledge:base:edit 且数据范围覆盖其所属部门）。
 * 普通成员数据范围是 SELF，不覆盖任何部门，所以只能写自己的库；部门负责人能管理本部门子树里的库；
 * 租户管理员、知识管理员数据范围是 ALL，可以管理全公司的库。
 * <p>
 * 跨租户由租户拦截器兜底：别的租户的知识库在 SQL 层面就查不到。
 */
@Component
public class KnowledgeAccess {

    /** 编辑别人知识库所需的权限码（同时也是编辑自己知识库的功能权限）。 */
    public static final String EDIT_PERMISSION = "knowledge:base:edit";
    /** 把知识库共享出去所需的权限码。 */
    public static final String SHARE_PERMISSION = "knowledge:base:share";

    private final AuthorizationService authorizationService;
    private final UserInternalClient userClient;

    public KnowledgeAccess(AuthorizationService authorizationService, UserInternalClient userClient) {
        this.authorizationService = authorizationService;
        this.userClient = userClient;
    }

    /** 当前登录用户的授权快照（用户端接口）。 */
    public AuthorizationDto current() {
        return authorizationService.current();
    }

    /**
     * 指定用户的授权快照（内部接口：Python 的 Agent 工具代表某个用户调用）。
     * 正常情况下 Python 会透传 X-Tenant-Id；旧版本没有透传时，从账号服务取快照并据此补上租户上下文，
     * 保证后续查询仍然限定在该用户的租户内。
     */
    public AuthorizationDto forUser(Long userId) {
        Long tenantId = TenantContext.get();
        if (tenantId != null) {
            return authorizationService.get(userId, tenantId);
        }
        AuthorizationDto dto = Results.call(() -> userClient.authorization(userId));
        if (dto == null) {
            throw new BizException(ErrorCode.UNAUTHORIZED, "账号不存在或已停用");
        }
        // 当前是请求线程，UserContextInterceptor 会在请求结束时清理
        TenantContext.set(dto.tenantId());
        return dto;
    }

    public void requireRead(KnowledgeBase base, AuthorizationDto who) {
        if (!canRead(base, who)) {
            throw BizException.forbidden("无权访问该知识库");
        }
    }

    public void requireWrite(KnowledgeBase base, AuthorizationDto who) {
        if (!canWrite(base, who)) {
            throw BizException.forbidden("只有创建者或有管理权限的人可以修改该知识库");
        }
    }

    /**
     * 文档级的密级判断（在知识库可读的前提下）：上传者始终能看到自己的文档，其他人要求密级不高于自己的可见密级。
     */
    public static boolean canReadDocument(KbDocument document, AuthorizationDto who) {
        return who.userId().equals(document.getOwnerId()) || who.canSeeLevel(document.getSecurityLevel());
    }

    public void requireReadDocument(KbDocument document, AuthorizationDto who) {
        if (!canReadDocument(document, who)) {
            throw BizException.forbidden("该文档的密级高于你的可见密级");
        }
    }

    public static boolean canRead(KnowledgeBase base, AuthorizationDto who) {
        if (isOwner(base, who) || coversDept(who, base.getDeptId())) {
            return true;
        }
        return base.visibilityPolicy().grantsRead(base, who);
    }

    public static boolean canWrite(KnowledgeBase base, AuthorizationDto who) {
        return isOwner(base, who) || (who.has(EDIT_PERMISSION) && coversDept(who, base.getDeptId()));
    }

    private static boolean isOwner(KnowledgeBase base, AuthorizationDto who) {
        return base.getOwnerId() != null && base.getOwnerId().equals(who.userId());
    }

    /** 数据范围是否覆盖该部门：超级管理员与 ALL 覆盖一切（含没有部门的库）。 */
    private static boolean coversDept(AuthorizationDto who, Long deptId) {
        if (who.superAdmin() || who.allData()) {
            return true;
        }
        List<Long> scope = who.scopeDeptIds();
        return deptId != null && scope != null && scope.contains(deptId);
    }
}
