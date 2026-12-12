package com.zhiwei.agent.chat.dto;

/**
 * 引用片段，由 Python 的 citations 事件给出，Java 原样转发并以 JSON 数组存入 chat_message.citations。
 * snippet 是原文摘录，前端展示时不要用 v-html / dangerouslySetInnerHTML。
 *
 * @param documentId 来源文档 ID（kb_document.id）
 * @param title      来源文档标题
 * @param snippet    命中片段的纯文本摘录，最多约 280 字
 * @param score      相关度分：开启重排时是重排分，否则是检索融合分（RRF）；只用于排序与相对比较，没有固定上限
 */
public record Citation(
        String documentId,
        String title,
        String snippet,
        double score) {
}
