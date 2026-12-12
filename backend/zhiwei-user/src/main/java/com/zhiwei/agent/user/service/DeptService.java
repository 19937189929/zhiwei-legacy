package com.zhiwei.agent.user.service;

import com.zhiwei.agent.user.mapper.SysDeptQuotaMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.zhiwei.agent.common.context.TenantContext;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.exception.ErrorCode;
import com.zhiwei.agent.common.security.AuthorizationService;
import com.zhiwei.agent.common.security.DataScopeFilter;
import com.zhiwei.agent.common.util.Ids;
import com.zhiwei.agent.user.dto.SystemDtos.DeptNode;
import com.zhiwei.agent.user.dto.SystemDtos.DeptRequest;
import com.zhiwei.agent.user.dto.SystemDtos.IdView;
import com.zhiwei.agent.user.entity.SysDept;
import com.zhiwei.agent.user.entity.SysUser;
import com.zhiwei.agent.user.mapper.SysDeptMapper;
import com.zhiwei.agent.user.mapper.SysUserMapper;
import com.zhiwei.agent.user.mapper.row.DeptRow;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 组织架构（部门树）。
 * <p>
 * 关键规则：
 * <ul>
 *   <li>只能在自己数据范围覆盖的部门下新增、修改、删除（部门负责人只能管理自己那棵子树）；</li>
 *   <li>移动部门时整棵子树的 ancestors 一起改写，且不能移到自己或自己的下级之下（否则形成环）；</li>
 *   <li>有下级部门或成员的部门不能删除；根部门不能删除、不能移动；</li>
 *   <li>任何改动都会改变"本部门及以下"的展开结果，所以让整个租户的授权快照失效。</li>
 * </ul>
 */
@Service
public class DeptService {

    private final SysDeptQuotaMapper deptQuotaMapper;
    private final SysDeptMapper deptMapper;
    private final SysUserMapper userMapper;
    private final AuthorizationService authorizationService;
    private final DirectoryEvents directoryEvents;

    public DeptService(SysDeptMapper deptMapper, SysUserMapper userMapper,
                       AuthorizationService authorizationService, DirectoryEvents directoryEvents,
                       SysDeptQuotaMapper deptQuotaMapper) {
        this.deptQuotaMapper = deptQuotaMapper;
        this.directoryEvents = directoryEvents;
        this.deptMapper = deptMapper;
        this.userMapper = userMapper;
        this.authorizationService = authorizationService;
    }

    /** 当前租户的整棵部门树。 */
    public List<DeptNode> tree() {
        List<DeptRow> rows = deptMapper.selectTreeRows();
        Map<Long, List<DeptRow>> byParent = rows.stream()
                .collect(Collectors.groupingBy(DeptRow::getParentId, LinkedHashMap::new, Collectors.toList()));
        return children(0L, byParent);
    }

    private static List<DeptNode> children(Long parentId, Map<Long, List<DeptRow>> byParent) {
        List<DeptNode> nodes = new ArrayList<>();
        for (DeptRow d : byParent.getOrDefault(parentId, List.of())) {
            nodes.add(new DeptNode(String.valueOf(d.getId()), String.valueOf(d.getParentId()), d.getName(),
                    d.getSort() == null ? 0 : d.getSort(),
                    d.getLeaderId() == null ? null : String.valueOf(d.getLeaderId()), d.getLeaderName(),
                    d.getStatus() == null ? 1 : d.getStatus(), d.getMemberCount(), children(d.getId(), byParent)));
        }
        return nodes;
    }

    @Transactional(rollbackFor = Exception.class)
    public IdView create(DeptRequest request) {
        SysDept parent = requireDept(Ids.parse(request.parentId(), "parentId"));
        requireInScope(parent.getId());
        SysDept dept = new SysDept();
        dept.setParentId(parent.getId());
        dept.setAncestors(childAncestors(parent));
        dept.setName(request.name().strip());
        dept.setSort(request.sort() == null ? 0 : request.sort());
        dept.setLeaderId(resolveLeader(request.leaderId()));
        dept.setStatus(request.status() == null ? 1 : request.status());
        deptMapper.insert(dept);
        authorizationService.bumpTenant(TenantContext.require());
        return new IdView(String.valueOf(dept.getId()));
    }

    @Transactional(rollbackFor = Exception.class)
    public void update(Long deptId, DeptRequest request) {
        SysDept dept = requireDept(deptId);
        requireInScope(deptId);
        Long newParentId = Ids.parse(request.parentId(), "parentId");
        boolean moved = !newParentId.equals(dept.getParentId());
        if (moved) {
            if (dept.getParentId() == 0L) {
                throw BizException.badRequest("根部门不能移动");
            }
            SysDept newParent = requireDept(newParentId);
            requireInScope(newParentId);
            if (isSelfOrDescendant(newParent, deptId)) {
                throw BizException.badRequest("不能把部门移动到它自己或它的下级部门之下");
            }
            String oldPrefix = dept.getAncestors() + "," + dept.getId();
            dept.setParentId(newParentId);
            dept.setAncestors(childAncestors(newParent));
            String newPrefix = dept.getAncestors() + "," + dept.getId();
            deptMapper.moveSubtree(TenantContext.require(), oldPrefix, newPrefix);
        }
        boolean renamed = !request.name().strip().equals(dept.getName());
        dept.setName(request.name().strip());
        if (request.sort() != null) {
            dept.setSort(request.sort());
        }
        if (request.status() != null) {
            dept.setStatus(request.status());
        }
        dept.setLeaderId(resolveLeader(request.leaderId()));
        // 置空让自动填充写入当前时间；带着查出来的旧值更新会让 ON UPDATE CURRENT_TIMESTAMP 失效
        dept.setUpdatedAt(null);
        // leader_id 允许清空，MyBatis-Plus 默认跳过 null 字段，所以单独用 set 写出
        deptMapper.update(dept, Wrappers.<SysDept>lambdaUpdate()
                .set(SysDept::getLeaderId, dept.getLeaderId())
                .eq(SysDept::getId, deptId));
        if (renamed) {
            directoryEvents.deptRenamed(dept);
        }
        authorizationService.bumpTenant(TenantContext.require());
    }

    @Transactional(rollbackFor = Exception.class)
    public void delete(Long deptId) {
        SysDept dept = requireDept(deptId);
        requireInScope(deptId);
        if (dept.getParentId() == 0L) {
            throw new BizException(ErrorCode.CONFLICT, "根部门不能删除");
        }
        if (deptMapper.exists(Wrappers.<SysDept>lambdaQuery().eq(SysDept::getParentId, deptId))) {
            throw new BizException(ErrorCode.CONFLICT, "请先删除或移走下级部门");
        }
        if (userMapper.exists(Wrappers.<SysUser>lambdaQuery().eq(SysUser::getDeptId, deptId))) {
            throw new BizException(ErrorCode.CONFLICT, "部门下还有成员，请先调整成员的部门");
        }
        deptMapper.deleteById(deptId);
        // 部门额度随部门删除：留着的话额度页与分配校验还会读到一个已不存在的部门
        deptQuotaMapper.deleteById(deptId);
        authorizationService.bumpTenant(TenantContext.require());
    }

    public SysDept requireDept(Long deptId) {
        SysDept dept = deptMapper.selectById(deptId);
        if (dept == null) {
            throw BizException.notFound("部门不存在");
        }
        return dept;
    }

    /**
     * 用户的上级负责人：所在部门的负责人；本人就是负责人（或部门没设负责人）时沿祖先路径往上找。
     * 运行在内部调用里，先在系统上下文查到用户，再在其租户内查部门。
     */
    public Long leaderOf(Long userId) {
        SysUser user = TenantContext.ignore(() -> userMapper.selectById(userId));
        if (user == null || user.getDeptId() == null) {
            return null;
        }
        return TenantContext.callAs(user.getTenantId(), () -> {
            SysDept dept = deptMapper.selectById(user.getDeptId());
            List<Long> path = com.zhiwei.agent.user.authz.AuthorizationAssembler.pathIdsOf(dept);
            // 从本部门往根部门找第一个不是本人的负责人
            for (int i = path.size() - 1; i >= 0; i--) {
                SysDept d = i == path.size() - 1 ? dept : deptMapper.selectById(path.get(i));
                if (d != null && d.getLeaderId() != null && !d.getLeaderId().equals(userId)) {
                    return d.getLeaderId();
                }
            }
            return null;
        });
    }

    /** 当前租户的根部门（自助注册的成员放在这里）。 */
    public SysDept rootDept() {
        return deptMapper.selectOne(Wrappers.<SysDept>lambdaQuery()
                .eq(SysDept::getParentId, 0L)
                .orderByAsc(SysDept::getId)
                .last("LIMIT 1"));
    }

    /** 要求操作人的数据范围覆盖该部门。 */
    public void requireInScope(Long deptId) {
        DataScopeFilter scope = authorizationService.dataScope();
        if (!scope.coversDept(deptId)) {
            throw BizException.forbidden("该部门不在你的管理范围内");
        }
    }

    /** 子部门的祖先路径 = 父部门的祖先路径 + 父部门 ID。 */
    static String childAncestors(SysDept parent) {
        return parent.getAncestors() + "," + parent.getId();
    }

    /** candidate 是否就是 deptId 或 deptId 的下级（看 candidate 的祖先路径里有没有 deptId）。 */
    static boolean isSelfOrDescendant(SysDept candidate, Long deptId) {
        if (candidate.getId().equals(deptId)) {
            return true;
        }
        for (String part : candidate.getAncestors().split(",")) {
            if (part.strip().equals(String.valueOf(deptId))) {
                return true;
            }
        }
        return false;
    }

    private Long resolveLeader(String leaderId) {
        if (!StringUtils.hasText(leaderId)) {
            return null;
        }
        Long id = Ids.parse(leaderId, "leaderId");
        if (userMapper.selectById(id) == null) {
            throw BizException.badRequest("负责人不存在");
        }
        return id;
    }
}
