package com.zhiwei.agent.common.enums;

/**
 * 消息角色。以枚举名字符串存入 chat_message.role。
 * <p>
 * 对外（前端视图、传给模型的历史消息）使用小写形式，与 OpenAI 风格的 user / assistant 保持一致，
 * 统一通过 {@link #apiValue()} 转换，不在业务代码里各自 toLowerCase。
 */
public enum MessageRole {
    /** 用户提问。 */
    USER,
    /** 助手回答。只有助手消息可以被评价，也只有它会记录 Token 与耗时。 */
    ASSISTANT;

    /** 对外使用的小写角色名。 */
    public String apiValue() {
        return name().toLowerCase();
    }

    /**
     * 把库里的角色名转成对外的小写形式；无法识别时原样转小写返回，不因历史脏数据报错。
     */
    public static String toApiValue(String stored) {
        for (MessageRole role : values()) {
            if (role.name().equals(stored)) {
                return role.apiValue();
            }
        }
        return stored == null ? null : stored.toLowerCase();
    }
}
