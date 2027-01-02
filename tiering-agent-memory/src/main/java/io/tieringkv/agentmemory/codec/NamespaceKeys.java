package io.tieringkv.agentmemory.codec;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Locale;

/**
 * 模块保留命名空间键构造与无符号字典序前缀工具：
 * <ul>
 *   <li>K1 记录键：{@code am:v1:rec:<nsHash32>:<recordId>}；</li>
 *   <li>Episodic 分桶 Stream 键：{@code am:v1:ep:<nsHash32>:<sessHash16>:<bucketSeq10>}；</li>
 *   <li>Episodic 桶元信息键：{@code am:v1:epm:<nsHash32>:<sessHash16>}。</li>
 * </ul>
 */
public final class NamespaceKeys {

    public static final String RECORD_PREFIX_STR = "am:v1:rec:";
    public static final byte[] RECORD_PREFIX_BYTES = RECORD_PREFIX_STR.getBytes(StandardCharsets.UTF_8);
    public static final String EPISODIC_PREFIX_STR = "am:v1:ep:";
    public static final String EPISODIC_META_PREFIX_STR = "am:v1:epm:";
    public static final int NS_HASH_HEX_LEN = 32;
    public static final int SESS_HASH_HEX_LEN = 16;

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private NamespaceKeys() {
    }

    /** 128-bit SHA-256 前缀（32 位小写十六进制），用 NUL 分隔防拼接歧义。 */
    public static String namespaceHash(String tenantId, String agentId) {
        MessageDigest md = sha256();
        md.update(tenantId.getBytes(StandardCharsets.UTF_8));
        md.update((byte) 0);
        md.update(agentId.getBytes(StandardCharsets.UTF_8));
        return toHex(md.digest(), 16);
    }

    /** 64-bit SHA-256 前缀（16 位小写十六进制）。 */
    public static String sessionHash(String sessionId) {
        MessageDigest md = sha256();
        md.update(sessionId.getBytes(StandardCharsets.UTF_8));
        return toHex(md.digest(), 8);
    }

    public static byte[] recordNamespacePrefix(String tenantId, String agentId) {
        return recordNamespacePrefixByHash(namespaceHash(tenantId, agentId));
    }

    public static byte[] recordNamespacePrefixByHash(String nsHash) {
        return (RECORD_PREFIX_STR + nsHash + ":").getBytes(StandardCharsets.UTF_8);
    }

    public static byte[] recordKey(String tenantId, String agentId, String recordId) {
        return recordKeyByHash(namespaceHash(tenantId, agentId), recordId);
    }

    public static byte[] recordKeyByHash(String nsHash, String recordId) {
        return (RECORD_PREFIX_STR + nsHash + ":" + recordId).getBytes(StandardCharsets.UTF_8);
    }

    public static byte[] episodicMetaKey(String tenantId, String agentId, String sessionId) {
        return (EPISODIC_META_PREFIX_STR + namespaceHash(tenantId, agentId) + ":" + sessionHash(sessionId))
                .getBytes(StandardCharsets.UTF_8);
    }

    public static byte[] episodicBucketKey(String tenantId, String agentId, String sessionId, long bucketSeq) {
        String formatted = String.format(Locale.ROOT, "%010d", bucketSeq);
        return (EPISODIC_PREFIX_STR + namespaceHash(tenantId, agentId) + ":"
                + sessionHash(sessionId) + ":" + formatted)
                .getBytes(StandardCharsets.UTF_8);
    }

    public static boolean hasPrefix(byte[] key, byte[] prefix) {
        if (key == null || prefix == null || key.length < prefix.length) {
            return false;
        }
        return Arrays.equals(key, 0, prefix.length, prefix, 0, prefix.length);
    }

    /**
     * 按无符号字典序比较 {@code key} 与 {@code prefix}：
     * 返回 {@code < 0} 表示键仍在目标前缀之前；{@code 0} 表示匹配前缀；{@code > 0} 表示已越过前缀上界（可提前终止扫描）。
     */
    public static int compareToPrefix(byte[] key, byte[] prefix) {
        int cmpLen = Math.min(key.length, prefix.length);
        int cmp = Arrays.compareUnsigned(key, 0, cmpLen, prefix, 0, cmpLen);
        if (cmp != 0) {
            return cmp;
        }
        return key.length >= prefix.length ? 0 : -1;
    }

    /** 从 {@code am:v1:rec:<nsHash32>:<id>} 提取 32 字符 nsHash；格式不符返回 {@code null}。 */
    public static String extractNamespaceHashFromRecordKey(byte[] key) {
        int minLen = RECORD_PREFIX_BYTES.length + NS_HASH_HEX_LEN + 2;
        if (!hasPrefix(key, RECORD_PREFIX_BYTES) || key.length < minLen) {
            return null;
        }
        if (key[RECORD_PREFIX_BYTES.length + NS_HASH_HEX_LEN] != ':') {
            return null;
        }
        return new String(key, RECORD_PREFIX_BYTES.length, NS_HASH_HEX_LEN, StandardCharsets.US_ASCII);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static String toHex(byte[] bytes, int byteCount) {
        char[] out = new char[byteCount * 2];
        for (int i = 0; i < byteCount; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = HEX[v >>> 4];
            out[i * 2 + 1] = HEX[v & 0x0F];
        }
        return new String(out);
    }
}
