package io.tieringkv.webconsole.service;

import io.tieringkv.webconsole.resp.RespReply;
import io.tieringkv.webconsole.support.Text;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PushbackInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPInputStream;

/** 备份/恢复/校验共享的无状态 I/O 与格式辅助工具（Wave 3B M2 拆分 + v7.4.0 P0-04 / P2-05）。 */
final class BackupSnapshotSupport {

    static final long PROGRESS_FLUSH_KEYS = 500L;
    static final long PROGRESS_FLUSH_MS = 1_000L;
    static final int PIPELINE_BATCH_SIZE = 100;
    static final String AGENT_MEMORY_KEY_PREFIX = "am:v1:";
    static final Set<String> SUPPORTED_LOGICAL_TYPES = Set.of(
            "string", "hash", "list", "set", "zset", "json");
    static final String PHYSICAL_SNAPSHOT_GUIDANCE =
            "请改用物理快照（BGSAVE / SNAPSHOT）或 PITR 进行无损备份与恢复";

    private BackupSnapshotSupport() {
    }

    static boolean isAgentMemoryKey(String key) {
        return key != null && key.startsWith(AGENT_MEMORY_KEY_PREFIX);
    }

    static boolean isSupportedLogicalType(String type) {
        return type != null && SUPPORTED_LOGICAL_TYPES.contains(type);
    }

    static boolean containsLossyBase64Text(Object value) {
        if (value instanceof String s) {
            return s.startsWith(Text.BASE64_PREFIX);
        }
        if (value instanceof Collection<?> col) {
            for (Object item : col) {
                if (containsLossyBase64Text(item)) {
                    return true;
                }
            }
            return false;
        }
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (containsLossyBase64Text(e.getKey()) || containsLossyBase64Text(e.getValue())) {
                    return true;
                }
            }
            return false;
        }
        return false;
    }

    /**
     * D7-A 严格 Fail-Closed 逻辑条目校验：拒绝 Agent Memory 前缀键、不支持逻辑恢复的类型
     * （stream/timeseries/vector 等）及非 UTF-8 退化为 {@code base64:} 的二进制条目，杜绝毁损或假绿。
     *
     * @return 合法可无损逻辑往返时返回 {@code null}；否则返回阻断原因
     */
    static String validateLogicalEntry(BackupService.SnapshotEntry entry) {
        if (entry == null || entry.key() == null || entry.key().isBlank()) {
            return "归档条目缺少必填字段 key";
        }
        if (entry.type() == null || entry.type().isBlank()) {
            return "归档条目缺少必填字段 type（key=" + entry.key() + "）";
        }
        if (isAgentMemoryKey(entry.key())) {
            return "检测到 Agent Memory 内部键（" + entry.key()
                    + "），逻辑备份/恢复不支持无损往返，" + PHYSICAL_SNAPSHOT_GUIDANCE;
        }
        if (!isSupportedLogicalType(entry.type())) {
            return "检测到不支持逻辑恢复的键类型 " + entry.type()
                    + "（key=" + entry.key() + "），" + PHYSICAL_SNAPSHOT_GUIDANCE;
        }
        if (entry.key().startsWith(Text.BASE64_PREFIX) || containsLossyBase64Text(entry.value())) {
            return "检测到非 UTF-8 二进制退化编码（base64:）条目（key=" + entry.key()
                    + "），逻辑备份/恢复会破坏原始字节，" + PHYSICAL_SNAPSHOT_GUIDANCE;
        }
        return null;
    }

    /** 自动识别 GZIP 魔数（0x1F 0x8B），兼容明文 .jsonl 与压缩 .jsonl.gz；异常路径保证关闭底层流（P2-05）。 */
    static BufferedReader openSnapshotReader(BackupStorageBackend storageBackend, String fileName)
            throws IOException {
        InputStream raw = storageBackend.openInput(fileName);
        try {
            PushbackInputStream pb = new PushbackInputStream(new BufferedInputStream(raw), 2);
            byte[] header = new byte[2];
            int read = pb.read(header);
            if (read > 0) {
                pb.unread(header, 0, read);
            }
            InputStream decoded = isGzipHeader(header, read) ? new GZIPInputStream(pb, 8192) : pb;
            return new BufferedReader(new InputStreamReader(decoded, StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException ex) {
            try {
                raw.close();
            } catch (IOException closeEx) {
                ex.addSuppressed(closeEx);
            }
            throw ex;
        }
    }

    static boolean isGzipHeader(byte[] header, int read) {
        return read == 2 && (header[0] & 0xff) == 0x1f && (header[1] & 0xff) == 0x8b;
    }

    static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("JDK 缺少 SHA-256 算法实现", ex);
        }
    }

    static String instanceName(InstanceService instanceService, Long instanceId) {
        try {
            return instanceService.require(instanceId).getName();
        } catch (RuntimeException ex) {
            return "instance#" + instanceId;
        }
    }

    static boolean isFresh(LocalDateTime time, long minutes) {
        return time != null && time.isAfter(LocalDateTime.now().minusMinutes(minutes));
    }

    static String text(RespReply reply) {
        return reply instanceof RespReply.Bulk bulk ? Text.decode(bulk.value()) : null;
    }

    static String truncate(String message) {
        if (message == null) {
            return null;
        }
        return message.length() > 240 ? message.substring(0, 240) : message;
    }

    static final class CountingInputStream extends FilterInputStream {
        private long count;

        CountingInputStream(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b != -1) {
                count++;
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n > 0) {
                count += n;
            }
            return n;
        }

        long bytesRead() {
            return count;
        }
    }

    static final class NonClosingInputStream extends FilterInputStream {
        NonClosingInputStream(InputStream in) {
            super(in);
        }

        @Override
        public void close() {
            // 保留外层 DigestInputStream 供尾部排空计算完整文件 SHA-256
        }
    }
}
