package io.tieringkv.logging;

import org.slf4j.Logger;
import org.slf4j.spi.LoggingEventBuilder;

/**
 * 基于 SLF4J 2.0 KeyValuePair 的轻量运维事件日志入口（零 ThreadLocal MDC 污染、级别关闭零分配）。
 */
public final class OpsStructuredLog {

    public static final String KV_EVENT_CODE = "eventCode";
    public static final String KV_MODULE = "module";
    public static final String KV_CONN_ID = "connId";
    public static final String KV_SHARD_ID = "shardId";
    public static final String KV_REQUEST_ID = "requestId";

    private OpsStructuredLog() {
    }

    public static void info(Logger logger, OpsEventCode code, String message, Object... kvPairs) {
        if (logger == null || !logger.isInfoEnabled()) {
            return;
        }
        emit(logger.atInfo(), code, null, message, kvPairs);
    }

    public static void warn(Logger logger, OpsEventCode code, String message, Object... kvPairs) {
        if (logger == null || !logger.isWarnEnabled()) {
            return;
        }
        emit(logger.atWarn(), code, null, message, kvPairs);
    }

    public static void warn(Logger logger, OpsEventCode code, Throwable cause, String message, Object... kvPairs) {
        if (logger == null || !logger.isWarnEnabled()) {
            return;
        }
        emit(logger.atWarn(), code, cause, message, kvPairs);
    }

    public static void error(Logger logger, OpsEventCode code, Throwable cause, String message, Object... kvPairs) {
        if (logger == null || !logger.isErrorEnabled()) {
            return;
        }
        emit(logger.atError(), code, cause, message, kvPairs);
    }

    private static void emit(LoggingEventBuilder builder,
                             OpsEventCode code,
                             Throwable cause,
                             String message,
                             Object... kvPairs) {
        OpsEventCode effective = code == null ? OpsEventCode.GENERAL : code;
        builder.addKeyValue(KV_EVENT_CODE, effective.name());
        builder.addKeyValue(KV_MODULE, effective.defaultModule());
        if (kvPairs != null) {
            for (int i = 0; i + 1 < kvPairs.length; i += 2) {
                Object keyObj = kvPairs[i];
                Object valObj = kvPairs[i + 1];
                if (keyObj != null && valObj != null) {
                    builder.addKeyValue(String.valueOf(keyObj), valObj);
                }
            }
        }
        if (cause != null) {
            builder.setCause(cause);
        }
        builder.log(message == null ? "" : message);
    }
}
