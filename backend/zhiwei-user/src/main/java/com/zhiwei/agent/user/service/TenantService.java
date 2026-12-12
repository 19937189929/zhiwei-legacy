package com.zhiwei.agent.user.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.zhiwei.agent.common.api.PageResult;
import com.zhiwei.agent.common.context.TenantContext;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.exception.ErrorCode;
import com.zhiwei.agent.common.redis.RedisKeys;
import com.zhiwei.agent.common.redis.lock.DistributedLock;
import com.zhiwei.agent.user.authz.RoleTemplate;
import com.zhiwei.agent.user.dto.SystemDtos.IdView;
import com.zhiwei.agent.user.dto.SystemDtos.TenantCreateRequest;
import com.zhiwei.agent.user.dto.SystemDtos.TenantUpdateRequest;
import com.zhiwei.agent.user.dto.SystemDtos.TenantView;
import com.zhiwei.agent.user.entity.SysDept;
import com.zhiwei.agent.user.entity.SysMenu;
import com.zhiwei.agent.user.entity.SysRole;
import com.zhiwei.agent.user.entity.SysRoleMenu;
import com.zhiwei.agent.user.entity.SysTenant;
import com.zhiwei.agent.user.entity.SysUser;
import com.zhiwei.agent.user.mapper.SysDeptMapper;
import com.zhiwei.agent.user.mapper.SysRoleMapper;
import com.zhiwei.agent.user.mapper.SysRoleMenuMapper;
import com.zhiwei.agent.user.mapper.SysTenantMapper;
import com.zhiwei.agent.user.mapper.row.TenantRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 租户生命周期：登录时定位租户、停用 / 到期同步到 Redis、平台侧的租户管理与开通。
 * <p>
 * 停用的生效路径：sys_tenant.status = 0（或 expire_at 已过）→ 写 {@code zw:tenant:disabled:{id}} →
 * 网关在认证时与令牌吊销点一起 MGET，该租户所有已签发的令牌下一次请求就返回 403；登录、刷新令牌同样拒绝。
 * 到期没有人主动操作，所以启动时全量同步一次、之后每 10 分钟扫描一次。
 */
@Service
public class TenantService implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(TenantService.class);

    private final SysTenantMapper tenantMapper;
    private final SysDeptMapper deptMapper;
    private final SysRoleMapper roleMapper;
    private final SysRoleMenuMapper roleMenuMapper;
    private final MenuService menuService;
    private final AccountProvisioner provisioner;
    private final StringRedisTemplate redis;
    private final DistributedLock lock;

    public TenantService(SysTenantMapper tenantMapper, SysDeptMapper deptMapper, SysRoleMapper roleMapper,
                         SysRoleMenuMapper roleMenuMapper, MenuService menuService, AccountProvisioner provisioner,
                         StringRedisTemplate redis,
                         DistributedLock lock) {
        this.tenantMapper = tenantMapper;
        this.deptMapper = deptMapper;
        this.roleMapper = roleMapper;
        this.roleMenuMapper = roleMenuMapper;
        this.menuService = menuService;
        this.provisioner = provisioner;
        this.redis = redis;
        this.lock = lock;
    }

    // ------------------------------------------------------------------ 登录 / 刷新

    /**
     * 按编码定位租户并要求可用。编码缺省为平台租户 zhiwei。
     *
     * @throws BizException 编码不存在（401）；租户停用或到期（403 TENANT_DISABLED）
     */
    public SysTenant requireActiveByCode(String code) {
        String normalized = StringUtils.hasText(code) ? code.strip().toLowerCase(Locale.ROOT) : "zhiwei";
        SysTenant tenant = tenantMapper.selectOne(Wrappers.<SysTenant>lambdaQuery().eq(SysTenant::getCode, normalized));
        if (tenant == null) {
            throw new BizException(ErrorCode.UNAUTHORIZED, "企业编码不存在");
        }
        return requireActive(tenant);
    }

    /** 按 ID 取租户并要求可用（刷新令牌时用）。 */
    public SysTenant requireActive(Long tenantId) {
        SysTenant tenant = tenantMapper.selectById(tenantId);
        if (tenant == null) {
            throw new BizException(ErrorCode.TENANT_DISABLED);
        }
        return requireActive(tenant);
    }

    private SysTenant requireActive(SysTenant tenant) {
        if (!tenant.isActive(LocalDateTime.now())) {
            syncStatus(tenant);
            throw new BizException(ErrorCode.TENANT_DISABLED);
        }
        return tenant;
    }

    public SysTenant requireTenant(Long tenantId) {
        SysTenant tenant = tenantMapper.selectById(tenantId);
        if (tenant == null) {
            throw BizException.notFound("租户不存在");
        }
        return tenant;
    }

    // ------------------------------------------------------------------ 状态同步

    @Override
    public void run(ApplicationArguments args) {
        syncAll();
    }

    /** 每 10 分钟扫描一次到期租户。多实例部署时用分布式锁保证只有一个实例在做。 */
    @Scheduled(cron = "17 */10 * * * *")
    public void scheduledSync() {
        lock.tryLock("tenant-status-sync", Duration.ofMinutes(2)).ifPresent(handle -> {
            try (handle) {
                syncAll();
            }
        });
    }

    /** 全量同步：租户表很小（百级），每次全部扫描比维护增量状态简单可靠。 */
    public void syncAll() {
        try {
            List<SysTenant> tenants = tenantMapper.selectList(null);
            tenants.forEach(this::syncStatus);
            log.info("tenant status synced: {} tenants", tenants.size());
        } catch (Exception e) {
            log.warn("tenant status sync failed", e);
        }
    }

    /** 把单个租户的可用状态写进 Redis。Redis 失败只记日志：网关读不到标记时放行，登录与刷新仍会查库拒绝。 */
    public void syncStatus(SysTenant tenant) {
        try {
            String key = RedisKeys.tenantDisabled(tenant.getId());
            if (tenant.isActive(LocalDateTime.now())) {
                redis.delete(key);
            } else {
                redis.opsForValue().set(key, tenant.getStatus() != null && tenant.getStatus() == 0 ? "disabled" : "expired");
            }
        } catch (Exception e) {
            log.warn("sync tenant {} status to redis failed", tenant.getId(), e);
        }
    }

    // ------------------------------------------------------------------ 平台管理

    public PageResult<TenantView> page(long page, long size, String keyword) {
        var result = tenantMapper.pageTenants(new Page<>(page, size),
                StringUtils.hasText(keyword) ? keyword.strip() : null);
        return PageResult.of(result.getRecords().stream().map(TenantService::toView).toList(),
                result.getTotal(), page, size);
    }

    /**
     * 开通租户：租户 → 根部门 → 4 个内置角色（菜单 = 模板 ∩ 企业可用菜单）→ 初始管理员账号与额度，同一个事务。
     * 新企业的 Agent 配置不需要在这里初始化：运营服务在企业第一次保存之前返回内置默认值（未接入模型 = 离线模式）。
     * 新租户的数据全部在 {@code TenantContext.runAs(新租户)} 中写入，由拦截器补 tenant_id，不会写进操作人所在的平台租户。
     */
    @Transactional(rollbackFor = Exception.class)
    public IdView create(TenantCreateRequest request) {
        String code = request.code().strip().toLowerCase(Locale.ROOT);
        if (tenantMapper.exists(Wrappers.<SysTenant>lambdaQuery().eq(SysTenant::getCode, code))) {
            throw new BizException(ErrorCode.CONFLICT, "企业编码已被占用");
        }
        SysTenant tenant = new SysTenant();
        tenant.setCode(code);
        tenant.setName(request.name().strip());
        tenant.setStatus(1);
        tenant.setExpireAt(request.expireAt());
        tenant.setContactName(request.contactName());
        tenant.setContactPhone(request.contactPhone());
        tenant.setAllowRegister(0);
        tenantMapper.insert(tenant);

        TenantContext.runAs(tenant.getId(), () -> {
            SysDept root = new SysDept();
            root.setTenantId(tenant.getId());
            root.setParentId(0L);
            root.setAncestors("0");
            root.setName(tenant.getName());
            root.setSort(1);
            root.setStatus(1);
            deptMapper.insert(root);

            List<SysMenu> available = menuService.availableMenus(tenant).stream().filter(SysMenu::isEnabled).toList();
            Map<String, Long> roleIds = new HashMap<>();
            for (RoleTemplate template : RoleTemplate.values()) {
                SysRole role = new SysRole();
                role.setTenantId(tenant.getId());
                role.setCode(template.code());
                role.setName(template.label());
                role.setDataScope(template.dataScope().name());
                role.setMaxSecurityLevel(template.maxSecurityLevel());
                role.setBuiltIn(1);
                role.setStatus(1);
                role.setSort(template.sort());
                roleMapper.insert(role);
                roleIds.put(template.code(), role.getId());
                for (Long menuId : template.menuIdsWithin(available)) {
                    roleMenuMapper.insert(new SysRoleMenu(role.getId(), menuId));
                }
            }

            SysUser admin = provisioner.create(new AccountProvisioner.NewAccount(
                    tenant.getId(), root.getId(), request.adminUsername(),
                    StringUtils.hasText(request.adminNickname()) ? request.adminNickname() : "管理员",
                    null, request.adminPassword(), List.of(roleIds.get(SysRole.TENANT_ADMIN))));
            root.setLeaderId(admin.getId());
            deptMapper.updateById(root);
        });
        syncStatus(tenant);
        log.info("tenant opened: id={}, code={}", tenant.getId(), code);
        return new IdView(String.valueOf(tenant.getId()));
    }

    /** 修改租户资料（名称、有效期、联系人、是否允许自助注册）。 */
    @Transactional(rollbackFor = Exception.class)
    public void update(Long tenantId, TenantUpdateRequest request) {
        SysTenant tenant = requireTenant(tenantId);
        if (StringUtils.hasText(request.name())) {
            tenant.setName(request.name().strip());
        }
        // 到期时间按整体覆盖：前端清空日期表示长期有效
        tenant.setExpireAt(tenant.isPlatform() ? null : request.expireAt());
        tenant.setContactName(request.contactName());
        tenant.setContactPhone(request.contactPhone());
        if (request.allowRegister() != null) {
            tenant.setAllowRegister(request.allowRegister());
        }
        tenantMapper.update(tenant, Wrappers.<SysTenant>lambdaUpdate()
                .set(SysTenant::getExpireAt, tenant.getExpireAt())
                .eq(SysTenant::getId, tenantId));
        syncStatus(tenant);
    }

    /** 启用 / 停用租户。平台租户不能停用，否则所有人都会被锁在外面。 */
    public void changeStatus(Long tenantId, int status) {
        SysTenant tenant = requireTenant(tenantId);
        if (tenant.isPlatform() && status == 0) {
            throw BizException.forbidden("平台运营租户不能停用");
        }
        tenant.setStatus(status);
        tenantMapper.update(null, Wrappers.<SysTenant>lambdaUpdate()
                .set(SysTenant::getStatus, status)
                .eq(SysTenant::getId, tenantId));
        syncStatus(tenant);
        log.info("tenant {} status -> {}", tenantId, status);
    }

    private static TenantView toView(TenantRow row) {
        return new TenantView(String.valueOf(row.getId()), row.getCode(), row.getName(),
                row.getStatus() == null ? 0 : row.getStatus(), row.getExpireAt(), row.getContactName(),
                row.getContactPhone(), row.getAllowRegister() == null ? 0 : row.getAllowRegister(),
                row.getUserCount(), row.getCreatedAt());
    }
}
