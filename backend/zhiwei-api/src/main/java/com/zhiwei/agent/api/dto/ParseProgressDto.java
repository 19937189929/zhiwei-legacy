package com.zhiwei.agent.api.dto;

/**
 * 文档解析进度（只在排队 / 解析中时有值）。
 *
 * @param stage     阶段：download 下载原文、extract 提取文字、ocr 识别扫描页、chunk 切分、embed 生成向量、index 写入检索库
 * @param percent   整体进度 0~100
 * @param detail    给人看的说明，例如"识别文字 3/12 页"
 * @param updatedAt 最近一次上报的时间（epoch 毫秒），前端据此判断是否卡住
 */
public record ParseProgressDto(String stage, int percent, String detail, long updatedAt) {
}
