package com.zhiwei.agent.common.enums;

/**
 * 助手消息状态。流式输出过程中先落库为 STREAMING，结束后更新为 DONE；
 * 客户端中断或上游异常则标记 FAILED，便于后台统计失败率。
 * <p>
 * 以枚举名字符串存入 chat_message.status。用户消息落库即为 DONE。
 */
public enum MessageStatus {
    /** 生成中：助手消息占位行已插入，内容尚未写入。 */
    STREAMING,
    /** 已完成：内容、Token 用量、引用已落库，并已计入用量与配额。 */
    DONE,
    /** 失败：客户端断开、生成超时、上游报错或生成内容为空；不计入用量与配额。 */
    FAILED
}
