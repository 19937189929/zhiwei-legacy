package com.zhiwei.agent.admin.dto;

import jakarta.validation.constraints.Pattern;

/**
 * 创建导出任务请求，日期格式 yyyy-MM-dd，均可为空。
 * 这里只校验格式，2 月 30 日这类不存在的日期由 LocalDate.parse 拦截。
 *
 * @param start 开始日期（含），为空时取结束日期前 29 天
 * @param end   结束日期（含），为空时取今天
 */
public record CreateExportRequest(
        @Pattern(regexp = "^$|^\\d{4}-\\d{2}-\\d{2}$", message = "开始日期格式应为 yyyy-MM-dd") String start,
        @Pattern(regexp = "^$|^\\d{4}-\\d{2}-\\d{2}$", message = "结束日期格式应为 yyyy-MM-dd") String end) {
}
