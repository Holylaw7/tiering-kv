package io.tieringkv.agentmemory.api;

/**
 * 记忆模块结构化业务异常，直接映射 HTTP 状态码与错误码，绝不向上泄露堆栈、内部 key 或 token。
 */
public final class MemoryException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public enum Code {
        BAD_REQUEST(400, "bad_request", false),
        INVALID_JSON(400, "invalid_json", false),
        UNAUTHENTICATED(401, "unauthenticated", false),
        FORBIDDEN(403, "forbidden", false),
        NOT_FOUND(404, "not_found", false),
        METHOD_NOT_ALLOWED(405, "method_not_allowed", false),
        NOT_ACCEPTABLE(406, "not_acceptable", false),
        CONFLICT(409, "conflict", false),
        PAYLOAD_TOO_LARGE(413, "payload_too_large", false),
        UNSUPPORTED_MEDIA_TYPE(415, "unsupported_media_type", false),
        VALIDATION_ERROR(422, "validation_error", false),
        CAPACITY_EXCEEDED(422, "capacity_exceeded", false),
        RATE_LIMITED(429, "rate_limited", true),
        SERVICE_UNAVAILABLE(503, "service_unavailable", true),
        INTERNAL_ERROR(500, "internal_error", true);

        private final int httpStatus;
        private final String errorCode;
        private final boolean retryable;

        Code(int httpStatus, String errorCode, boolean retryable) {
            this.httpStatus = httpStatus;
            this.errorCode = errorCode;
            this.retryable = retryable;
        }

        public int httpStatus() {
            return httpStatus;
        }

        public String errorCode() {
            return errorCode;
        }

        public boolean retryable() {
            return retryable;
        }
    }

    private final Code code;
    private final boolean closeConnection;

    public MemoryException(Code code, String message) {
        this(code, message, false, null);
    }

    public MemoryException(Code code, String message, boolean closeConnection) {
        this(code, message, closeConnection, null);
    }

    public MemoryException(Code code, String message, boolean closeConnection, Throwable cause) {
        super(message, cause);
        this.code = code == null ? Code.INTERNAL_ERROR : code;
        this.closeConnection = closeConnection;
    }

    public Code code() {
        return code;
    }

    public int httpStatus() {
        return code.httpStatus();
    }

    public String errorCode() {
        return code.errorCode();
    }

    public boolean retryable() {
        return code.retryable();
    }

    public boolean closeConnection() {
        return closeConnection;
    }
}
