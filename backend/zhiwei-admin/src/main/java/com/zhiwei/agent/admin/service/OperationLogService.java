package com.zhiwei.agent.admin.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.zhiwei.agent.admin.entity.OperationLog;
import com.zhiwei.agent.admin.mapper.OperationLogMapper;
import com.zhiwei.agent.common.api.PageResult;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;

/**
 * 操作审计日志的写入与查询。写入由 AuditLogAspect 调用。
 */
@Service
public class OperationLogService {

    private final OperationLogMapper logMapper;

    public OperationLogService(OperationLogMapper logMapper) {
        this.logMapper = logMapper;
    }

    /**
     * 写一条审计记录。与业务操作不在同一事务里：业务已经成功后才调用，审计写入失败也不会回滚业务。
     */
    public void record(Long operatorId, String operatorName, String action,
                       String target, String detail, String ip) {
        OperationLog log = new OperationLog();
        log.setOperatorId(operatorId);
        log.setOperatorName(operatorName);
        log.setAction(action);
        log.setTarget(target);
        log.setDetail(detail);
        log.setIp(ip);
        log.setCreatedAt(LocalDateTime.now());
        logMapper.insert(log);
    }

    /**
     * 记录其他服务发来的审计事件。消费者运行在系统上下文，租户与时间都以事件为准。
     */
    public void recordEvent(com.zhiwei.agent.common.mq.OperationLogEvent event) {
        OperationLog log = new OperationLog();
        log.setTenantId(event.tenantId() == null ? 1L : event.tenantId());
        log.setOperatorId(event.operatorId());
        log.setOperatorName(event.operatorName());
        log.setAction(event.action());
        log.setTarget(event.target());
        log.setDetail(event.detail());
        log.setIp(event.ip());
        log.setCreatedAt(java.time.LocalDateTime.ofInstant(
                java.time.Instant.ofEpochMilli(event.occurredAt()), java.time.ZoneId.systemDefault()));
        logMapper.insert(log);
    }

    /** 审计日志分页，按时间倒序，命中 idx_oplog_created 索引。 */
    public PageResult<OperationLog> page(long page, long size) {
        var result = logMapper.selectPage(new Page<>(page, size), Wrappers.<OperationLog>lambdaQuery()
                .orderByDesc(OperationLog::getCreatedAt));
        return PageResult.of(result.getRecords(), result.getTotal(), page, size);
    }
}
