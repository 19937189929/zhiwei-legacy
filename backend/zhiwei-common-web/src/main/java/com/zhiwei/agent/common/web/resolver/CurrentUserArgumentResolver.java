package com.zhiwei.agent.common.web.resolver;

import com.zhiwei.agent.common.context.UserContext;
import com.zhiwei.agent.common.jwt.LoginUser;
import com.zhiwei.agent.common.web.annotation.CurrentUser;
import org.springframework.core.MethodParameter;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

/**
 * 解析 {@link CurrentUser} 参数。未登录直接抛 401，不返回 null，避免 Controller 到处判空。
 */
public class CurrentUserArgumentResolver implements HandlerMethodArgumentResolver {

    /** 只处理同时满足"有 @CurrentUser 注解"和"类型是 LoginUser"的参数。 */
    @Override
    public boolean supportsParameter(MethodParameter parameter) {
        return parameter.hasParameterAnnotation(CurrentUser.class)
                && LoginUser.class.isAssignableFrom(parameter.getParameterType());
    }

    /** 从 UserContext 取当前用户，取不到时 require() 抛 401。 */
    @Override
    public Object resolveArgument(MethodParameter parameter, ModelAndViewContainer mavContainer,
                                  NativeWebRequest webRequest, WebDataBinderFactory binderFactory) {
        return UserContext.require();
    }
}
