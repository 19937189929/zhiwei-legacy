package com.zhiwei.agent.common.api;

import java.util.List;

/**
 * 分页结果。total 与当前页数据一起返回，避免前端为了总数再发一次请求。
 * <p>
 * 各服务把 MyBatis-Plus 的 Page 转换成它再返回，避免把框架类型暴露到接口契约（Feign 两端共享该类型）。
 *
 * @param records 当前页数据，无数据时为空列表而不是 null
 * @param total   满足条件的总记录数
 * @param page    当前页码，从 1 开始，原样回显请求参数
 * @param size    每页条数，原样回显请求参数
 */
public record PageResult<T>(List<T> records, long total, long page, long size) {

    /** 由查询结果构造分页对象。 */
    public static <T> PageResult<T> of(List<T> records, long total, long page, long size) {
        return new PageResult<>(records, total, page, size);
    }

    /** 空页，用于提前判定无数据（如筛选条件不可能命中）时跳过查询。 */
    public static <T> PageResult<T> empty(long page, long size) {
        return new PageResult<>(List.of(), 0, page, size);
    }
}
