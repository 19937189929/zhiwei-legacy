package com.zhiwei.agent.common.api;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Data;

/**
 * 通用分页参数。size 上限 100，防止调用方一次性拉全表拖垮数据库。
 * <p>
 * 由各服务 Controller 以查询参数形式绑定（?page=1&size=10），配合 {@code @Valid} 触发校验。
 * MyBatis-Plus 分页插件另有 maxLimit=100 兜底，两处上限保持一致。
 */
@Data
public class PageQuery {

    /** 页码，从 1 开始；缺省为 1。 */
    @Min(value = 1, message = "页码从 1 开始")
    private long page = 1;

    /** 每页条数，取值 1-100；缺省为 10。 */
    @Min(value = 1, message = "每页至少 1 条")
    @Max(value = 100, message = "每页最多 100 条")
    private long size = 10;

    /**
     * 当前页第一条记录的偏移量，用于手写 SQL 的 LIMIT offset, size。
     *
     * @return (page - 1) * size
     */
    public long offset() {
        return (page - 1) * size;
    }
}
