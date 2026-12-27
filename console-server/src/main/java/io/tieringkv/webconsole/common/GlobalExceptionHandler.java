package io.tieringkv.webconsole.common;

import io.tieringkv.webconsole.observability.LogRateLimiter;
import io.tieringkv.webconsole.observability.OpsEventCode;
import io.tieringkv.webconsole.observability.OpsStructuredLog;
import io.tieringkv.webconsole.security.RequestBodySizeLimitFilter;
import io.tieringkv.webconsole.security.SensitiveValueRedactor;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.context.request.async.AsyncRequestTimeoutException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.Set;
import java.util.stream.Collectors;

/** 全局异常 → 统一响应。 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);
    private final LogRateLimiter clientWarnLimiter = new LogRateLimiter();
    private final LogRateLimiter authWarnLimiter = new LogRateLimiter();
    private final LogRateLimiter serverErrorLimiter = new LogRateLimiter();

    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<ApiResponse<Void>> handleBusiness(BusinessException ex,
                                                            HttpServletRequest request) {
        String safeMessage = SensitiveValueRedactor.maskSecrets(ex.getMessage());
        if (ex.getStatus() >= 500) {
            long suppressed = serverErrorLimiter.tryAcquire();
            if (suppressed >= 0L) {
                OpsStructuredLog.error(log, OpsEventCode.GENERAL, ex,
                        "业务上游异常",
                        "method", request != null ? request.getMethod() : "",
                        "path", request != null ? request.getRequestURI() : "",
                        "status", ex.getStatus(),
                        "errCode", ex.getCode(),
                        "suppressed", suppressed);
            } else {
                OpsStructuredLog.debug(log, OpsEventCode.GENERAL,
                        "业务上游异常（已节流）",
                        "method", request != null ? request.getMethod() : "",
                        "path", request != null ? request.getRequestURI() : "",
                        "status", ex.getStatus(),
                        "errCode", ex.getCode());
            }
        } else {
            long suppressed = clientWarnLimiter.tryAcquire();
            if (suppressed >= 0L) {
                OpsStructuredLog.warn(log, OpsEventCode.GENERAL,
                        "业务请求失败: " + safeMessage,
                        "method", request != null ? request.getMethod() : "",
                        "path", request != null ? request.getRequestURI() : "",
                        "status", ex.getStatus(),
                        "errCode", ex.getCode(),
                        "suppressed", suppressed);
            } else {
                OpsStructuredLog.debug(log, OpsEventCode.GENERAL,
                        "业务请求失败（已节流）: " + safeMessage,
                        "method", request != null ? request.getMethod() : "",
                        "path", request != null ? request.getRequestURI() : "",
                        "status", ex.getStatus(),
                        "errCode", ex.getCode());
            }
        }
        return ResponseEntity.status(ex.getStatus())
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.error(ex.getCode(), safeMessage));
    }

    @ExceptionHandler(RequestBodySizeLimitFilter.PayloadTooLargeException.class)
    public ResponseEntity<ApiResponse<Void>> handlePayloadTooLarge(
            RequestBodySizeLimitFilter.PayloadTooLargeException ex) {
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.error(RequestBodySizeLimitFilter.CODE_PAYLOAD_TOO_LARGE,
                        "请求体过大，最大允许 " + ex.maxBodyBytes() + " 字节"));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Void>> handleValidation(MethodArgumentNotValidException ex) {
        String message = ex.getBindingResult().getFieldErrors().stream()
                .map(FieldError::getDefaultMessage)
                .collect(Collectors.joining("; "));
        return ResponseEntity.badRequest().body(ApiResponse.error(40001, message));
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ApiResponse<Void>> handleMissingParam(
            MissingServletRequestParameterException ex) {
        return ResponseEntity.badRequest()
                .body(ApiResponse.error(40002, "缺少参数：" + ex.getParameterName()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiResponse<Void>> handleUnreadableBody(HttpMessageNotReadableException ex) {
        if (RequestBodySizeLimitFilter.isPayloadTooLarge(ex)) {
            return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(ApiResponse.error(RequestBodySizeLimitFilter.CODE_PAYLOAD_TOO_LARGE,
                            "请求体过大，超出最大允许字节上限"));
        }
        return ResponseEntity.badRequest()
                .body(ApiResponse.error(40003, "请求体 JSON 格式非法或字段类型不匹配"));
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiResponse<Void>> handleTypeMismatch(MethodArgumentTypeMismatchException ex) {
        return ResponseEntity.badRequest()
                .body(ApiResponse.error(40004, "参数格式非法：" + ex.getName()));
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ApiResponse<Void>> handleConstraintViolation(ConstraintViolationException ex) {
        String message = ex.getConstraintViolations().stream()
                .map(v -> v.getMessage())
                .collect(Collectors.joining("; "));
        return ResponseEntity.badRequest()
                .body(ApiResponse.error(40001, message.isBlank() ? "参数校验失败" : message));
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ApiResponse<Void>> handleUnsupportedMediaType(HttpMediaTypeNotSupportedException ex) {
        return ResponseEntity.status(HttpStatus.UNSUPPORTED_MEDIA_TYPE)
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.error(41500, "不支持的请求媒体类型"));
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiResponse<Void>> handleMethodNotSupported(HttpRequestMethodNotSupportedException ex) {
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                .contentType(MediaType.APPLICATION_JSON);
        Set<HttpMethod> supported = ex.getSupportedHttpMethods();
        if (supported != null && !supported.isEmpty()) {
            builder.header(HttpHeaders.ALLOW, supported.stream()
                    .map(HttpMethod::name)
                    .sorted()
                    .collect(Collectors.joining(", ")));
        }
        return builder.body(ApiResponse.error(40500, "不支持的 HTTP 请求方法"));
    }

    @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
    public ResponseEntity<ApiResponse<Void>> handleNotAcceptable(HttpMediaTypeNotAcceptableException ex) {
        return ResponseEntity.status(HttpStatus.NOT_ACCEPTABLE)
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.error(40600, "不支持的响应媒体类型"));
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ApiResponse<Void>> handleAccessDenied(AccessDeniedException ex,
                                                                HttpServletRequest request) {
        long suppressed = authWarnLimiter.tryAcquire();
        if (suppressed >= 0L) {
            OpsStructuredLog.warn(log, OpsEventCode.AUTH_APIKEY_DENIED,
                    "接口访问被拒绝（权限不足）",
                    "method", request != null ? request.getMethod() : "",
                    "path", request != null ? request.getRequestURI() : "",
                    "status", 403,
                    "suppressed", suppressed);
        } else {
            OpsStructuredLog.debug(log, OpsEventCode.AUTH_APIKEY_DENIED,
                    "接口访问被拒绝（权限不足，已节流）",
                    "method", request != null ? request.getMethod() : "",
                    "path", request != null ? request.getRequestURI() : "",
                    "status", 403);
        }
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(ApiResponse.error(40300, "权限不足"));
    }

    @ExceptionHandler(AuthenticationException.class)
    public ResponseEntity<ApiResponse<Void>> handleAuth(AuthenticationException ex,
                                                        HttpServletRequest request) {
        long suppressed = authWarnLimiter.tryAcquire();
        if (suppressed >= 0L) {
            OpsStructuredLog.warn(log, OpsEventCode.AUTH_LOGIN_FAIL,
                    "请求未认证或凭证已失效",
                    "method", request != null ? request.getMethod() : "",
                    "path", request != null ? request.getRequestURI() : "",
                    "status", 401,
                    "suppressed", suppressed);
        } else {
            OpsStructuredLog.debug(log, OpsEventCode.AUTH_LOGIN_FAIL,
                    "请求未认证或凭证已失效（已节流）",
                    "method", request != null ? request.getMethod() : "",
                    "path", request != null ? request.getRequestURI() : "",
                    "status", 401);
        }
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .body(ApiResponse.error(40100, "未认证或凭证已失效"));
    }

    @ExceptionHandler({
            NoResourceFoundException.class,
            NoHandlerFoundException.class
    })
    public ResponseEntity<ApiResponse<Void>> handleNotFound(Exception ex) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(ApiResponse.error(40400, "资源不存在"));
    }

    /**
     * 数据库不可用（Phase 11 P1）。
     *
     * <p>只覆盖"连不上数据库"这一类：事务创建失败、连接获取失败、数据访问资源不可用。
     * 语义上是"依赖暂不可用"，应为 503 而不是 500；其余异常仍走兜底处理器。
     * 文案不暴露 SQL、驱动、连接串或堆栈。
     */
    @ExceptionHandler({
            org.springframework.transaction.CannotCreateTransactionException.class,
            org.springframework.dao.DataAccessResourceFailureException.class,
            org.springframework.jdbc.CannotGetJdbcConnectionException.class
    })
    public ResponseEntity<ApiResponse<Void>> handleDatabaseUnavailable(Exception ex,
                                                                      HttpServletRequest request) {
        long suppressed = serverErrorLimiter.tryAcquire();
        if (suppressed >= 0L) {
            OpsStructuredLog.error(log, OpsEventCode.GENERAL, null,
                    "数据库不可用",
                    "method", request != null ? request.getMethod() : "",
                    "path", request != null ? request.getRequestURI() : "",
                    "errClass", ex.getClass().getSimpleName(),
                    "suppressed", suppressed);
        } else {
            OpsStructuredLog.debug(log, OpsEventCode.GENERAL,
                    "数据库不可用（已节流）",
                    "method", request != null ? request.getMethod() : "",
                    "path", request != null ? request.getRequestURI() : "",
                    "errClass", ex.getClass().getSimpleName());
        }
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(ApiResponse.error(50300, "数据库暂不可用，请稍后重试"));
    }

    /**
     * SSE 等长连接被客户端正常关闭或异步超时：不再输出 ERROR 堆栈，也不尝试往
     * {@code text/event-stream} 响应写 JSON {@link ApiResponse}（避免二次 HttpMessageNotWritableException）。
     */
    @ExceptionHandler({
            AsyncRequestNotUsableException.class,
            AsyncRequestTimeoutException.class
    })
    public void handleAsyncStreamClosed(Exception ex, HttpServletRequest request) {
        log.debug("异步流连接已关闭 {} {}: {}", request.getMethod(), request.getRequestURI(),
                ex.getClass().getSimpleName());
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleOther(Exception ex,
                                                         HttpServletRequest request,
                                                         HttpServletResponse response) {
        if (RequestBodySizeLimitFilter.isPayloadTooLarge(ex)) {
            return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(ApiResponse.error(RequestBodySizeLimitFilter.CODE_PAYLOAD_TOO_LARGE,
                            "请求体过大，超出最大允许字节上限"));
        }
        if (response != null && response.isCommitted()) {
            log.debug("响应已提交，跳过全局 JSON 错误写回 {} {}: {}",
                    request != null ? request.getMethod() : "",
                    request != null ? request.getRequestURI() : "",
                    ex.getMessage());
            return null;
        }
        long suppressed = serverErrorLimiter.tryAcquire();
        if (suppressed >= 0L) {
            OpsStructuredLog.error(log, OpsEventCode.GENERAL, ex,
                    "请求处理失败",
                    "method", request != null ? request.getMethod() : "",
                    "path", request != null ? request.getRequestURI() : "",
                    "suppressed", suppressed);
        } else {
            OpsStructuredLog.debug(log, OpsEventCode.GENERAL,
                    "请求处理失败（已节流）",
                    "method", request != null ? request.getMethod() : "",
                    "path", request != null ? request.getRequestURI() : "",
                    "errClass", ex.getClass().getSimpleName());
        }
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ApiResponse.error(50000, "服务内部错误，请稍后重试"));
    }
}