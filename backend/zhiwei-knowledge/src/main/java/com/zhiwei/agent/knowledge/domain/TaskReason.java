package com.zhiwei.agent.knowledge.domain;

/**
 * 修订任务的来源。每种来源自己决定任务标题怎么写（多态），新增一种来源不用改任何 switch。
 */
public enum TaskReason {

    /** 被引用多、所在回答差评率高：需要修订内容。 */
    NEGATIVE_FEEDBACK {
        @Override
        public String titleFor(String subject) {
            return "修订《" + subject + "》：引用它的回答差评率偏高";
        }
    },

    /** 即将过期：到期前提醒更新。 */
    EXPIRING {
        @Override
        public String titleFor(String subject) {
            return "更新《" + subject + "》：即将过期";
        }
    },

    /** 已过期：不再用于回答，需要上传新版本或延长有效期。 */
    EXPIRED {
        @Override
        public String titleFor(String subject) {
            return "更新《" + subject + "》：已过期，不再用于回答";
        }
    },

    /** 知识缺口：用户反复问到、知识库里却没有资料，需要补充新文档。subject 是用户的问题。 */
    KNOWLEDGE_GAP {
        @Override
        public String titleFor(String subject) {
            return "补充资料：" + subject;
        }
    };

    /** 任务标题。subject 是文档标题；知识缺口任务是用户的问题。 */
    public abstract String titleFor(String subject);
}
