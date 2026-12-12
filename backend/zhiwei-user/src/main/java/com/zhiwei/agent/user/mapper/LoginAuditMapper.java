package com.zhiwei.agent.user.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zhiwei.agent.user.entity.LoginAudit;
import org.apache.ibatis.annotations.Mapper;

/** sys_audit_login。只有插入与按用户倒序取最近 N 条，在 LoginAuditService 里用 Lambda 条件构造器。 */
@Mapper
public interface LoginAuditMapper extends BaseMapper<LoginAudit> {
}
