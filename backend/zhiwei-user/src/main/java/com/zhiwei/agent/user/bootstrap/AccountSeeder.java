package com.zhiwei.agent.user.bootstrap;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.zhiwei.agent.common.context.TenantContext;
import com.zhiwei.agent.user.entity.SysDept;
import com.zhiwei.agent.user.entity.SysRole;
import com.zhiwei.agent.user.entity.SysUser;
import com.zhiwei.agent.user.mapper.SysDeptMapper;
import com.zhiwei.agent.user.mapper.SysUserMapper;
import com.zhiwei.agent.user.service.AccountProvisioner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 首次启动时创建平台超级管理员（幂等：账号已存在就跳过）。
 * <p>
 * 这是真实部署唯一需要的账号：平台租户、部门、角色由 003-tenant-rbac.sql 初始化，
 * 账号密码要 BCrypt 加密，只能在应用里创建。入驻企业由超管在"租户管理"里开通；
 * 演示用的企业、员工与业务数据由 {@code scripts/seed_demo.py} 通过公开接口生成，不在这里写死。
 * <p>
 * 生产环境首次启动前用 {@code SEED_ADMIN_PASSWORD} 设置强密码，登录后立即修改；
 * 账号创建后可设置 {@code SEED_ENABLED=false} 关闭这一步。
 */
@Component
@Order(10)
public class AccountSeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(AccountSeeder.class);
    private static final long PLATFORM_TENANT = 1L;
    private static final long PLATFORM_ROOT_DEPT = 1001L;
    private static final String ADMIN_USERNAME = "admin";

    private final SysUserMapper userMapper;
    private final SysDeptMapper deptMapper;
    private final AccountProvisioner provisioner;
    private final boolean enabled;
    private final String adminPassword;

    public AccountSeeder(SysUserMapper userMapper, SysDeptMapper deptMapper, AccountProvisioner provisioner,
                         @Value("${agent.seed.enabled:true}") boolean enabled,
                         @Value("${agent.seed.admin-password:Admin@123456}") String adminPassword) {
        this.userMapper = userMapper;
        this.deptMapper = deptMapper;
        this.provisioner = provisioner;
        this.enabled = enabled;
        this.adminPassword = adminPassword;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!enabled) {
            return;
        }
        TenantContext.runAs(PLATFORM_TENANT, () -> {
            boolean exists = userMapper.exists(Wrappers.<SysUser>lambdaQuery().eq(SysUser::getUsername, ADMIN_USERNAME));
            if (exists) {
                return;
            }
            Long dept = deptMapper.selectById(PLATFORM_ROOT_DEPT) == null ? null : PLATFORM_ROOT_DEPT;
            SysUser admin = provisioner.create(new AccountProvisioner.NewAccount(PLATFORM_TENANT, dept, ADMIN_USERNAME,
                    "平台管理员", null, adminPassword,
                    List.of(provisioner.roleIdOf(PLATFORM_TENANT, SysRole.TENANT_ADMIN))));
            if (dept != null) {
                deptMapper.update(null, Wrappers.<SysDept>lambdaUpdate()
                        .set(SysDept::getLeaderId, admin.getId())
                        .eq(SysDept::getId, dept));
            }
            log.warn("seeded platform super admin '{}' (change the password after first login)", ADMIN_USERNAME);
        });
    }
}
