package com.zhiwei.agent.chat.service;

import com.zhiwei.agent.common.enums.MessageStatus;
import com.zhiwei.agent.common.util.Texts;

/**
 * 一轮回答的最终结果。落库的消息状态和推给前端的结束事件（done / error）都以它为准，保证两边一致。
 * <p>
 * 原来落库时把"声称成功但没有内容"改成 FAILED，前端却仍收到 done：页面显示成功、刷新后变成失败，错误原因还是空的。
 *
 * @param status DONE 或 FAILED
 * @param error  失败原因（展示给用户、写入 error_message）；成功时为 null
 */
record AnswerOutcome(MessageStatus status, String error) {

    static final String EMPTY_ANSWER = "模型没有生成任何内容";
    private static final String DEFAULT_ERROR = "生成失败";

    /**
     * @param requested 流结束时的状态：Python 正常结束且没发过 error 为 DONE，其余为 FAILED
     * @param error     失败原因，可为空
     * @param content   已累积的回答全文
     */
    static AnswerOutcome of(MessageStatus requested, String error, String content) {
        if (requested == MessageStatus.DONE) {
            return Texts.isBlank(content) ? failed(EMPTY_ANSWER) : new AnswerOutcome(MessageStatus.DONE, null);
        }
        return failed(error);
    }

    static AnswerOutcome failed(String error) {
        return new AnswerOutcome(MessageStatus.FAILED, Texts.truncate(Texts.isBlank(error) ? DEFAULT_ERROR : error, 500));
    }

    boolean succeeded() {
        return status == MessageStatus.DONE;
    }
}
