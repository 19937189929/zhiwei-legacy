package com.zhiwei.agent.api.feign;

import com.zhiwei.agent.common.api.ApiResult;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.exception.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.openfeign.FallbackFactory;

import java.lang.reflect.Proxy;

/**
 * Feign 熔断降级的通用工厂。
 * <p>
 * 熔断器打开、调用超时、下游 5xx 时，Spring Cloud OpenFeign 不再抛异常，而是调用这里生成的降级实现。
 * 用动态代理一次性实现接口的全部方法，避免每个 Feign 客户端手写十几个降级方法。
 * <p>
 * 降级策略：
 * <ul>
 *   <li>原因是 {@link BizException}（下游业务拒绝，例如额度不足）：原样抛出，不是故障，不能被"降级"吞掉；</li>
 *   <li>其他原因：返回 {@code ApiResult.fail(50300, "xx 暂不可用")}。调用方统一经 {@code Results.call}
 *       转成 SERVICE_UNAVAILABLE 业务异常，再由各业务决定"失败"还是"降级继续"
 *       （例如存储额度预检查在账号服务不可用时放行、看板用零值占位）。</li>
 * </ul>
 * 返回值不是 ApiResult 的方法（目前没有）返回 null。
 *
 * @param <T> Feign 客户端接口类型
 */
public abstract class DegradeFallbackFactory<T> implements FallbackFactory<T> {

    private static final Logger log = LoggerFactory.getLogger(DegradeFallbackFactory.class);

    private final Class<T> type;
    private final String serviceName;

    protected DegradeFallbackFactory(Class<T> type, String serviceName) {
        this.type = type;
        this.serviceName = serviceName;
    }

    @Override
    @SuppressWarnings("unchecked")
    public T create(Throwable cause) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
            if (method.getDeclaringClass() == Object.class) {
                return method.invoke(this, args);
            }
            Throwable root = unwrap(cause);
            if (root instanceof BizException business) {
                throw business;
            }
            log.warn("feign degrade: {}#{} -> {}", serviceName, method.getName(),
                    root == null ? "unknown" : root.getClass().getSimpleName() + ": " + root.getMessage());
            if (ApiResult.class.isAssignableFrom(method.getReturnType())) {
                return ApiResult.fail(ErrorCode.SERVICE_UNAVAILABLE.code(),
                        serviceName + " 暂不可用，已触发熔断降级，请稍后再试");
            }
            return null;
        });
    }

    /** 熔断器会把原始异常包在 ExecutionException / CompletionException 等外壳里，取最内层的业务异常。 */
    private static Throwable unwrap(Throwable throwable) {
        Throwable current = throwable;
        while (current != null) {
            if (current instanceof BizException) {
                return current;
            }
            if (current.getCause() == null || current.getCause() == current) {
                return current;
            }
            current = current.getCause();
        }
        return null;
    }

    /** 账号服务降级。 */
    public static class UserFallback extends DegradeFallbackFactory<UserInternalClient> {
        public UserFallback() {
            super(UserInternalClient.class, "账号服务");
        }
    }

    /** 账号服务存储额度接口降级。 */
    public static class AccountStorageFallback extends DegradeFallbackFactory<AccountStorageClient> {
        public AccountStorageFallback() {
            super(AccountStorageClient.class, "账号服务");
        }
    }

    /** 知识服务降级。 */
    public static class KnowledgeFallback extends DegradeFallbackFactory<KnowledgeInternalClient> {
        public KnowledgeFallback() {
            super(KnowledgeInternalClient.class, "知识服务");
        }
    }

    /** 对话服务降级。 */
    public static class ChatFallback extends DegradeFallbackFactory<ChatInternalClient> {
        public ChatFallback() {
            super(ChatInternalClient.class, "对话服务");
        }
    }
}
