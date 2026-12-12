package com.zhiwei.agent.knowledge.service;

import com.zhiwei.agent.api.dto.StorageQuotaRequest;
import com.zhiwei.agent.api.feign.AccountStorageClient;
import com.zhiwei.agent.api.feign.UserInternalClient;
import com.zhiwei.agent.api.support.Results;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.exception.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 存储额度网关：上传前预检、上传时原子预占、删除后释放，都是对账号服务的远程调用。
 * <p>
 * 降级策略集中在这里：只有"空间不足"是真正的拒绝；账号服务不可用时放行——存储额度是运营手段，
 * 不应该成为上传功能的单点故障，最终以删除时的释放为准。
 */
@Component
public class StorageQuotaGateway {

    private static final Logger log = LoggerFactory.getLogger(StorageQuotaGateway.class);

    private final UserInternalClient userClient;
    private final AccountStorageClient storageClient;

    public StorageQuotaGateway(UserInternalClient userClient, AccountStorageClient storageClient) {
        this.userClient = userClient;
        this.storageClient = storageClient;
    }

    /**
     * 上传前的廉价检查：读一次额度快照，剩余空间不够就直接拒绝，避免把文件传到对象存储再失败。
     * 这是"快失败"优化，不是并发安全的判定；真正的超卖防护是 {@link #reserve} 的原子预占。
     */
    public void precheck(Long userId, long bytes) {
        if (bytes <= 0) {
            return;
        }
        try {
            var quota = Results.call(() -> userClient.getQuota(userId));
            Long remaining = quota.storageRemaining();
            // null 表示不限
            if (remaining != null && remaining < bytes) {
                throw new BizException(ErrorCode.STORAGE_EXCEEDED, "存储空间不足，剩余 " + humanReadable(remaining));
            }
        } catch (BizException e) {
            if (e.getErrorCode() == ErrorCode.STORAGE_EXCEEDED) {
                throw e;
            }
            log.warn("precheck storage quota degraded user={}: {}", userId, e.getMessage());
        } catch (Exception e) {
            log.warn("precheck storage quota failed user={}, allow upload", userId, e);
        }
    }

    /** 原子预占；空间不足返回 false，账号服务不可用时放行（返回 true）。 */
    public boolean reserve(Long userId, long bytes) {
        try {
            Results.call(() -> storageClient.reserveStorage(userId, new StorageQuotaRequest(String.valueOf(userId), bytes)));
            return true;
        } catch (BizException e) {
            if (e.getErrorCode() == ErrorCode.STORAGE_EXCEEDED) {
                return false;
            }
            log.warn("reserve storage degraded user={} bytes={}: {}", userId, bytes, e.getMessage());
            return true;
        } catch (Exception e) {
            log.warn("reserve storage failed user={} bytes={}, allow upload", userId, bytes, e);
            return true;
        }
    }

    /** 释放额度，失败只记日志（宁可多释放，也不要把额度永久锁死）。 */
    public void releaseQuietly(Long userId, long bytes) {
        if (bytes <= 0 || userId == null) {
            return;
        }
        try {
            Results.call(() -> storageClient.releaseStorage(userId, new StorageQuotaRequest(String.valueOf(userId), bytes)));
        } catch (Exception e) {
            log.warn("release storage failed user={} bytes={}", userId, bytes, e);
        }
    }

    static String humanReadable(long bytes) {
        if (bytes >= 1024L * 1024) {
            return String.format("%.1fMB", bytes / 1024.0 / 1024.0);
        }
        if (bytes >= 1024) {
            return String.format("%.1fKB", bytes / 1024.0);
        }
        return bytes + "B";
    }
}
