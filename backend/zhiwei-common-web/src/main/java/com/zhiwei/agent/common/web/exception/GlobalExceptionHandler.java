package com.zhiwei.agent.common.web.exception;

import com.zhiwei.agent.common.api.ApiResult;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.exception.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.BindException;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.time.DateTimeException;
import java.util.stream.Collectors;

/**
 * 全局异常出口。目标是：任何异常都返回统一的 JSON、合适的 HTTP 状态、可排查的日志。
 * <p>
 * 原则：
 * 1. 业务异常只记 warn，不打堆栈；
 * 2. 未知异常记 error + 堆栈，返回给用户的只有通用文案，避免泄露内部细节；
 * 3. 参数校验错误把具体字段告诉前端，这是少数可以原样回显异常的场合。
 * <p>
 * 客户端传错参数导致的框架异常（类型不匹配、日期格式错误等）都映射成 400，
 * 只有真正未预期的异常才落到最后的 Exception 处理，返回 500。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /** 业务异常：HTTP 状态和业务码都取自 ErrorCode，消息取异常自身的消息。 */
    @ExceptionHandler(BizException.class)
    public ResponseEntity<ApiResult<Void>> handleBiz(BizException e) {
        log.warn("business error: code={}, message={}", e.getErrorCode().code(), e.getMessage());
        return build(e.getErrorCode(), e.getMessage());
    }

    /** @Valid @RequestBody 校验失败。同一字段可能有多条重复提示，distinct 去重后用中文分号拼接。 */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResult<Void>> handleBodyValidation(MethodArgumentNotValidException e) {
        String message = e.getBindingResult().getFieldErrors().stream()
                .map(this::formatFieldError)
                .distinct()
                .collect(Collectors.joining("；"));
        return build(ErrorCode.BAD_REQUEST, message.isBlank() ? ErrorCode.BAD_REQUEST.defaultMessage() : message);
    }

    /** @Valid 修饰的查询参数对象（如 PageQuery）校验或绑定失败。 */
    @ExceptionHandler(BindException.class)
    public ResponseEntity<ApiResult<Void>> handleBind(BindException e) {
        String message = e.getFieldErrors().stream()
                .map(this::formatFieldError)
                .distinct()
                .collect(Collectors.joining("；"));
        return build(ErrorCode.BAD_REQUEST, message.isBlank() ? ErrorCode.BAD_REQUEST.defaultMessage() : message);
    }

    /** 方法参数上直接加约束注解（配合 @Validated）时的校验失败。 */
    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ApiResult<Void>> handleConstraint(ConstraintViolationException e) {
        String message = e.getConstraintViolations().stream()
                .map(this::formatViolation)
                .collect(Collectors.joining("；"));
        return build(ErrorCode.BAD_REQUEST, message);
    }

    /** 缺少必填查询参数，或请求体不是合法 JSON。具体原因只写日志，不回显给前端。 */
    @ExceptionHandler({MissingServletRequestParameterException.class, HttpMessageNotReadableException.class})
    public ResponseEntity<ApiResult<Void>> handleMalformed(Exception e) {
        log.warn("malformed request: {}", e.getMessage());
        return build(ErrorCode.BAD_REQUEST, ErrorCode.BAD_REQUEST.defaultMessage());
    }

    /** 路径或查询参数无法转换成目标类型，例如 /api/conversations/abc 中的 abc 不是数字。 */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiResult<Void>> handleTypeMismatch(MethodArgumentTypeMismatchException e) {
        return build(ErrorCode.BAD_REQUEST, "参数 " + e.getName() + " 格式不正确");
    }

    /**
     * 业务代码里 LocalDate.parse 等日期解析失败（DateTimeParseException 是它的子类）。
     * 日期都来自请求参数，所以按客户端错误处理。
     */
    @ExceptionHandler(DateTimeException.class)
    public ResponseEntity<ApiResult<Void>> handleDateTime(DateTimeException e) {
        log.warn("bad date parameter: {}", e.getMessage());
        return build(ErrorCode.BAD_REQUEST, "日期格式应为 yyyy-MM-dd");
    }

    /** 上传文件超过 spring.servlet.multipart 的大小限制，返回 413。 */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ApiResult<Void>> handleUploadTooLarge(MaxUploadSizeExceededException e) {
        return build(ErrorCode.PAYLOAD_TOO_LARGE, ErrorCode.PAYLOAD_TOO_LARGE.defaultMessage());
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ApiResult<Void>> handleMediaType(HttpMediaTypeNotSupportedException e) {
        return build(ErrorCode.UNSUPPORTED_FILE, "不支持的 Content-Type: " + e.getContentType());
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiResult<Void>> handleMethod(HttpRequestMethodNotSupportedException e) {
        return build(ErrorCode.BAD_REQUEST, "不支持的请求方法: " + e.getMethod());
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ApiResult<Void>> handleNoResource(NoResourceFoundException e) {
        return build(ErrorCode.NOT_FOUND, "接口不存在");
    }

    /** 参数非法。注意这里会把异常消息原样返回，抛出 IllegalArgumentException 时不要带内部细节。 */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiResult<Void>> handleIllegalArgument(IllegalArgumentException e) {
        log.warn("illegal argument: {}", e.getMessage());
        return build(ErrorCode.BAD_REQUEST, e.getMessage());
    }

    /** 兜底：记录完整堆栈，对外只返回通用文案。 */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResult<Void>> handleUnexpected(Exception e, HttpServletRequest request) {
        log.error("unhandled exception on {} {}", request.getMethod(), request.getRequestURI(), e);
        return build(ErrorCode.INTERNAL_ERROR, ErrorCode.INTERNAL_ERROR.defaultMessage());
    }

    private String formatFieldError(FieldError error) {
        return error.getField() + ": " + error.getDefaultMessage();
    }

    /** 属性路径形如 "page.arg0.size"，只取最后一段作为字段名。 */
    private String formatViolation(ConstraintViolation<?> violation) {
        String path = violation.getPropertyPath().toString();
        String field = path.contains(".") ? path.substring(path.lastIndexOf('.') + 1) : path;
        return field + ": " + violation.getMessage();
    }

    /** 统一组装响应：HTTP 状态取 ErrorCode.httpStatus，响应体中的 code 是业务码（如 42901）。 */
    private ResponseEntity<ApiResult<Void>> build(ErrorCode code, String message) {
        return ResponseEntity.status(HttpStatus.valueOf(code.httpStatus()))
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResult.fail(code.code(), message));
    }
}
