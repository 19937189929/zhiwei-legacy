package com.zhiwei.agent.common.web.audit;

import com.zhiwei.agent.common.jwt.LoginUser;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import org.springframework.validation.Errors;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 操作审计的参数摘要：参数名 → 参数值的 JSON，敏感字段打码。各服务的审计切面共用，规则只有一份。
 * <p>
 * 不能用 {@code Arrays.toString(args)}：record 的 toString 会把 API 密钥、密码原样写进审计表，
 * 登录身份 {@link LoginUser} 这类框架注入的参数也不是业务数据。
 */
public final class AuditParams {

    /**
     * 字段名以 Password / ApiKey / Secret / Token 结尾的字符串值打码（password、adminPassword、apiKey、
     * embeddingApiKey、accessToken……）。只匹配字符串值：monthlyTokenLimit 这类数字字段不受影响。
     */
    private static final Pattern SECRET = Pattern.compile(
            "(\"[A-Za-z]*(?:[Pp]assword|[Aa]pi[Kk]ey|[Ss]ecret|[Tt]oken)\"\\s*:\\s*)\"(?:[^\"\\\\]|\\\\.)*\"");

    private AuditParams() {
    }

    /**
     * @param names 参数名（编译时带 -parameters 才有，缺失时用 arg0、arg1）
     * @param args  参数值
     * @return 打过码的 JSON；无法序列化时返回说明文字，不抛异常
     */
    public static String describe(String[] names, Object[] args, ObjectMapper objectMapper) {
        Map<String, Object> params = new LinkedHashMap<>();
        for (int i = 0; i < args.length; i++) {
            if (!isBusinessData(args[i])) {
                continue;
            }
            params.put(names != null && i < names.length ? names[i] : "arg" + i, args[i]);
        }
        try {
            return mask(objectMapper.writeValueAsString(params));
        } catch (Exception e) {
            return "(参数无法序列化)";
        }
    }

    /** 敏感字段的值替换成 ******。 */
    public static String mask(String json) {
        return SECRET.matcher(json).replaceAll("$1\"******\"");
    }

    /** 登录身份、请求 / 响应对象、上传文件、校验结果不是业务参数：不记录，也避免序列化出大量无关内容。 */
    private static boolean isBusinessData(Object arg) {
        return !(arg instanceof LoginUser || arg instanceof ServletRequest || arg instanceof ServletResponse
                || arg instanceof MultipartFile || arg instanceof Errors || arg instanceof InputStream);
    }
}
