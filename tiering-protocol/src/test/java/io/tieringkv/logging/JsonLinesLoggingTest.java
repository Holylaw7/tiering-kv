package io.tieringkv.logging;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.classic.spi.ILoggingEvent;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.event.KeyValuePair;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** Step 1 单测：JSONL 契约、脱敏、防控制字符注入、512 B UTF-8 截断与无递归降级。 */
class JsonLinesLoggingTest {

    private static final Pattern CLOUD_GATE_WAL_PATTERN = Pattern.compile(
            "\\b(ERROR|WARN)\\b.*(WAL|ENOSPC|No space|append failed|disk)",
            Pattern.CASE_INSENSITIVE);

    @Test
    void opsEventCodesCoverAllFourCategories() {
        assertThat(OpsEventCode.STORAGE_WAL_ROTATE_FAIL.category()).isEqualTo("STORAGE");
        assertThat(OpsEventCode.STORAGE_WAL_ROTATE_FAIL.defaultModule()).isEqualTo("wal");
        assertThat(OpsEventCode.NET_BUDGET_HARD_KICK.category()).isEqualTo("NET_BUDGET");
        assertThat(OpsEventCode.AUTH_PATH_BLOCKED.category()).isEqualTo("AUTH");
        assertThat(OpsEventCode.LIFECYCLE_SHUTDOWN_DRAIN_TIMEOUT.category()).isEqualTo("LIFECYCLE");
    }

    @Test
    void sanitizerRedactsSecretsPreventsLogInjectionAndTruncatesUtf8Safely() {
        String raw = "url=https://u:pw@hooks.example.com/hook?token=secret123 "
                + "Authorization: Bearer jwt-secret-val tkv_AbCd1234_supersecretapikey999\r\n"
                + "{\"level\":\"INFO\",\"msg\":\"forged\"}\t\u0007";
        String sanitized = LogSanitizer.sanitizeField(raw, 512);
        assertThat(sanitized)
                .doesNotContain("pw@")
                .doesNotContain("secret123")
                .doesNotContain("jwt-secret-val")
                .doesNotContain("supersecretapikey999")
                .doesNotContain("\r")
                .doesNotContain("\n")
                .doesNotContain("\t")
                .doesNotContain("\u0007")
                .contains("tkv_AbCd1234_***");

        // URL 脱敏
        assertThat(LogSanitizer.redactUrl("https://admin:pass@s3.internal:9000/bucket/key?sig=1#frag"))
                .isEqualTo("https://s3.internal:9000");
        assertThat(LogSanitizer.redactUrl("https://hooks.example.com/token/xyz"))
                .isEqualTo("https://hooks.example.com");
        assertThat(LogSanitizer.redactUrl("not a url")).isEqualTo("<redacted>");
        assertThat(LogSanitizer.redactUrl("   ")).isEqualTo("<empty>");

        // 多字节中文 + 4字节 Emoji UTF-8 截断不得超字节预算
        String longUtf8 = "日志测试🔥".repeat(80);
        String truncated = LogSanitizer.truncateUtf8(longUtf8, 512);
        assertThat(truncated.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(512);
        assertThat(truncated).endsWith("...(truncated)");
        // 极小预算边界
        assertThat(LogSanitizer.truncateUtf8("abcdef", 4).getBytes(StandardCharsets.UTF_8).length)
                .isLessThanOrEqualTo(4);
    }

    @Test
    void jsonStringEscapesAllQuotesBackslashesAndControlChars() {
        StringBuilder sb = new StringBuilder();
        LogSanitizer.appendJsonString(sb, "a\"b\\c\rd\ne\tf\bg\fh\u0001\u001f");
        assertThat(sb.toString())
                .isEqualTo("\"a\\\"b\\\\c\\rd\\ne\\tf\\bg\\fh\\u0001\\u001f\"");
    }

    @Test
    void encoderProducesSingleLineJsonlWithLevelBeforeMsgAndCompatibleWithCloudGateRegex() {
        LoggerContext ctx = new LoggerContext();
        Logger logger = ctx.getLogger("io.tieringkv.storage.wal.WALShard");
        JsonLinesEncoder encoder = new JsonLinesEncoder();
        encoder.setContext(ctx);
        encoder.setService("kv-core");
        encoder.setMaxFieldBytes(512);
        encoder.start();

        LoggingEvent event = new LoggingEvent(
                Logger.FQCN,
                logger,
                Level.ERROR,
                "WAL rotate failed on shard=2: No space left on device (ENOSPC)\nforged line",
                new IllegalStateException("disk full password=hidden"),
                null);
        event.addKeyValuePair(new KeyValuePair(OpsStructuredLog.KV_EVENT_CODE,
                OpsEventCode.STORAGE_WAL_ROTATE_FAIL.name()));
        event.addKeyValuePair(new KeyValuePair(OpsStructuredLog.KV_SHARD_ID, 2));
        event.addKeyValuePair(new KeyValuePair(OpsStructuredLog.KV_CONN_ID, "conn-9"));
        event.addKeyValuePair(new KeyValuePair("latencyMs", 42.5));
        event.addKeyValuePair(new KeyValuePair("fatal", true));
        event.addKeyValuePair(new KeyValuePair("nanVal", Double.NaN));

        byte[] encoded = encoder.encode(event);
        String line = new String(encoded, StandardCharsets.UTF_8);

        // 严格单行 JSONL
        assertThat(line).endsWith("\n");
        assertThat(line.substring(0, line.length() - 1)).doesNotContain("\n").doesNotContain("\r");
        // level 严格在 msg 之前且匹配 cloud-gate.sh 正则
        assertThat(line.indexOf("\"level\":\"ERROR\"")).isLessThan(line.indexOf("\"msg\":"));
        assertThat(CLOUD_GATE_WAL_PATTERN.matcher(line).find()).isTrue();
        // 关键契约字段齐全且异常消息已脱敏
        assertThat(line)
                .contains("\"service\":\"kv-core\"")
                .contains("\"module\":\"wal\"")
                .contains("\"eventCode\":\"STORAGE_WAL_ROTATE_FAIL\"")
                .contains("\"connId\":\"conn-9\"")
                .contains("\"shardId\":2")
                .contains("\"errClass\":\"IllegalStateException\"")
                .doesNotContain("hidden");
        assertThat(encoder.headerBytes()).isNull();
        assertThat(encoder.footerBytes()).isNull();
        assertThat(encoder.encode(null)).isEmpty();
    }

    @Test
    void encoderFallbackNeverRecursesWhenEventThrows() {
        JsonLinesEncoder encoder = new JsonLinesEncoder();
        ILoggingEvent broken = (ILoggingEvent) java.lang.reflect.Proxy.newProxyInstance(
                ILoggingEvent.class.getClassLoader(),
                new Class<?>[]{ILoggingEvent.class},
                (proxy, method, args) -> {
                    if ("getLevel".equals(method.getName())) {
                        return Level.ERROR;
                    }
                    throw new RuntimeException("boom in event");
                });
        String fallback = new String(encoder.encode(broken), StandardCharsets.UTF_8);
        assertThat(fallback).contains("\"level\":\"ERROR\"").contains("<log-encode-fallback>").endsWith("\n");
    }

    @Test
    void opsStructuredLogEmitsEventsAndInfersModules() {
        org.slf4j.Logger slf4j = LoggerFactory.getLogger("io.tieringkv.lifecycle.ShutdownManager");
        OpsStructuredLog.info(slf4j, OpsEventCode.LIFECYCLE_SHUTDOWN_DRAIN_START, "drain start", "timeoutMs", 5000);
        OpsStructuredLog.warn(slf4j, OpsEventCode.LIFECYCLE_SHUTDOWN_DRAIN_TIMEOUT, "drain timeout", "active", 1);
        OpsStructuredLog.warn(slf4j, OpsEventCode.STORAGE_FSYNC_SLOW, new RuntimeException("slow"), "fsync slow",
                OpsStructuredLog.KV_SHARD_ID, 0);
        OpsStructuredLog.error(slf4j, OpsEventCode.STORAGE_COMPACTION_FAIL, new RuntimeException("io"), "compact err");

        assertThat(JsonLinesEncoder.inferModule("io.tieringkv.storage.wal.WALShard")).isEqualTo("wal");
        assertThat(JsonLinesEncoder.inferModule("io.tieringkv.storage.cold.ColdStorageEngine")).isEqualTo("storage");
        assertThat(JsonLinesEncoder.inferModule("io.tieringkv.network.connection.CommandHandler")).isEqualTo("net");
        assertThat(JsonLinesEncoder.inferModule("io.tieringkv.security.AclPolicy")).isEqualTo("auth");
        assertThat(JsonLinesEncoder.inferModule("io.tieringkv.lifecycle.ShutdownManager")).isEqualTo("lifecycle");
        assertThat(JsonLinesEncoder.inferModule("io.tieringkv.webconsole.service.InstanceService")).isEqualTo("console");
        assertThat(JsonLinesEncoder.inferModule("io.tieringkv.webconsole.service.AuthService")).isEqualTo("auth");
        assertThat(JsonLinesEncoder.inferModule("io.tieringkv.operator.Reconciler")).isEqualTo("operator");
        assertThat(JsonLinesEncoder.inferModule("")).isEqualTo("core");
    }

    @Test
    void encoderReadsMdcFieldsWhenPresent() {
        LoggerContext ctx = new LoggerContext();
        Logger logger = ctx.getLogger("io.tieringkv.Main");
        JsonLinesEncoder encoder = new JsonLinesEncoder();
        encoder.setContext(ctx);
        encoder.start();

        LoggingEvent event = new LoggingEvent(Logger.FQCN, logger, Level.INFO, "boot ok", null, null);
        event.setMDCPropertyMap(Map.of(
                OpsStructuredLog.KV_REQUEST_ID, "req-1234",
                OpsStructuredLog.KV_MODULE, "lifecycle",
                OpsStructuredLog.KV_EVENT_CODE, OpsEventCode.LIFECYCLE_BOOT_GUARD_FAIL.name(),
                OpsStructuredLog.KV_CONN_ID, "77",
                OpsStructuredLog.KV_SHARD_ID, "3",
                "actor", "admin",
                "clientIp", "10.0.0.1"
        ));
        String line = new String(encoder.encode(event), StandardCharsets.UTF_8);
        assertThat(line)
                .contains("\"requestId\":\"req-1234\"")
                .contains("\"connId\":\"77\"")
                .contains("\"shardId\":3")
                .contains("\"actor\":\"admin\"")
                .contains("\"clientIp\":\"10.0.0.1\"");
    }
}
