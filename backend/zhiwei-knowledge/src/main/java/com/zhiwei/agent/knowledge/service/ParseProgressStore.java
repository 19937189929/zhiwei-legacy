package com.zhiwei.agent.knowledge.service;

import com.zhiwei.agent.api.dto.ParseProgressDto;
import com.zhiwei.agent.common.redis.RedisKeys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;

/**
 * 解析进度：AI 服务在每个阶段（下载、提取文字 / 逐页识别、切分、向量化、写入）上报，文档列表把它显示成进度条。
 * <p>
 * 只放 Redis 不进 MySQL：进度是高频、短命、丢了也无所谓的展示数据（一篇扫描件识别时每页上报一次），
 * 写库既没有必要也会和状态机的条件更新争行锁。每篇文档一个 HASH，15 分钟过期；解析回调到达（成功或失败）时删除。
 * Redis 不可用时上报和读取都静默降级，列表只是不显示进度。
 */
@Component
public class ParseProgressStore {

    private static final Logger log = LoggerFactory.getLogger(ParseProgressStore.class);
    private static final Duration TTL = Duration.ofMinutes(15);

    private final StringRedisTemplate redis;

    public ParseProgressStore(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /** 记录当前阶段；percent 夹到 0~100。 */
    public void record(Long documentId, String stage, int percent, String detail) {
        try {
            String key = RedisKeys.docParseProgress(documentId);
            Map<String, String> fields = new HashMap<>();
            fields.put("stage", stage);
            fields.put("percent", String.valueOf(Math.clamp(percent, 0, 100)));
            fields.put("detail", detail == null ? "" : detail);
            fields.put("at", String.valueOf(System.currentTimeMillis()));
            redis.opsForHash().putAll(key, fields);
            redis.expire(key, TTL);
        } catch (Exception e) {
            log.debug("record parse progress failed doc={}: {}", documentId, e.getMessage());
        }
    }

    /** 解析有了结果（成功、失败、进入自动重试）后清掉，列表改为显示状态与原因。 */
    public void clear(Long documentId) {
        try {
            redis.delete(RedisKeys.docParseProgress(documentId));
        } catch (Exception e) {
            log.debug("clear parse progress failed doc={}: {}", documentId, e.getMessage());
        }
    }

    /**
     * 批量读取；没有进度或 Redis 不可用的文档不在结果里。调用方只传还在排队 / 解析中的文档（通常只有几篇），
     * 逐个 HGETALL 足够，不值得为它写管道。
     */
    public Map<Long, ParseProgressDto> of(Collection<Long> documentIds) {
        Map<Long, ParseProgressDto> result = new HashMap<>();
        try {
            for (Long id : documentIds) {
                Map<Object, Object> row = redis.opsForHash().entries(RedisKeys.docParseProgress(id));
                if (!row.isEmpty()) {
                    result.put(id, toDto(row));
                }
            }
        } catch (Exception e) {
            log.debug("read parse progress failed: {}", e.getMessage());
        }
        return result;
    }

    private static ParseProgressDto toDto(Map<?, ?> row) {
        return new ParseProgressDto(
                String.valueOf(row.get("stage")),
                parseInt(row.get("percent")),
                row.get("detail") == null ? "" : String.valueOf(row.get("detail")),
                parseLong(row.get("at")));
    }

    private static int parseInt(Object value) {
        try {
            return Integer.parseInt(String.valueOf(value));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static long parseLong(Object value) {
        try {
            return Long.parseLong(String.valueOf(value));
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
