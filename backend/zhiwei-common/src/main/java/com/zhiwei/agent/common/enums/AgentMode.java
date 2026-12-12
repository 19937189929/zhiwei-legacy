package com.zhiwei.agent.common.enums;

/**
 * 对话模式，决定了 Python 侧使用的提示词与是否启用工具。
 * <p>
 * 创建会话时确定并持久化到 chat_conversation.mode，每次提问随请求传给 ai-service。
 */
public enum AgentMode {
    /** 基于知识库的问答，回答要附引用 */
    QA,
    /** 分析型，允许使用统计、文档检索工具，输出结构化分析 */
    ANALYZE,
    /** 报告型，允许更长输出，前端按文档样式渲染 */
    REPORT;

    /**
     * 宽松解析前端传入的模式，忽略大小写。
     *
     * @param value 模式名，可为 null
     * @return 对应模式；null 或无法识别时回退为 {@link #QA}，不抛异常
     */
    public static AgentMode of(String value) {
        if (value == null) {
            return QA;
        }
        try {
            return AgentMode.valueOf(value.toUpperCase());
        } catch (IllegalArgumentException ignored) {
            return QA;
        }
    }
}
