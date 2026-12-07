package io.tieringkv.runtime;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 分布式集群一致快照原子提交清单（Wave 7A / ADR-0386）：
 * <ul>
 *   <li>仅当全部 Region 的 {@code checkpoint.snap} 与 {@code region-meta.json} 上传完成且
 *       Coordinator 核验通过后，最后以 Put-Once 原子写入 {@code cluster-manifest.json}；</li>
 *   <li>内置规范化字段 SHA-256 摘要 {@code manifestSha256}，读取端严格防篡改、防脏读。</li>
 * </ul>
 */
public record ClusterSnapshotManifest(
        int schemaVersion,
        String clusterId,
        String snapshotId,
        long safeTs,
        long safeTsWallMillis,
        String createdAtIso,
        int regionCount,
        List<RegionEntry> regions,
        String manifestSha256) {

    public static final int SCHEMA_VERSION = 1;
    private static final long HLC_LOGICAL_MODULO = 1_000_000L;

    public record RegionEntry(
            String regionId,
            String s3Key,
            String sha256,
            long sizeBytes,
            int entryCount,
            long commitLogWatermarkSeq) {
    }

    public ClusterSnapshotManifest {
        Objects.requireNonNull(clusterId, "clusterId");
        Objects.requireNonNull(snapshotId, "snapshotId");
        Objects.requireNonNull(createdAtIso, "createdAtIso");
        Objects.requireNonNull(manifestSha256, "manifestSha256");
        List<RegionEntry> sorted = new ArrayList<>(Objects.requireNonNull(regions, "regions"));
        sorted.sort(Comparator.comparing(RegionEntry::regionId));
        regions = List.copyOf(sorted);
    }

    /** 构造并自动计算规范化 {@code manifestSha256}。 */
    public static ClusterSnapshotManifest create(String clusterId,
                                                 String snapshotId,
                                                 long safeTs,
                                                 List<RegionEntry> regions) {
        List<RegionEntry> sorted = new ArrayList<>(Objects.requireNonNull(regions, "regions"));
        sorted.sort(Comparator.comparing(RegionEntry::regionId));
        long wallMs = safeTs / HLC_LOGICAL_MODULO;
        String createdAt = Instant.now().toString();
        String digest = computeManifestSha256(
                SCHEMA_VERSION, clusterId, snapshotId, safeTs, wallMs, createdAt, sorted);
        return new ClusterSnapshotManifest(
                SCHEMA_VERSION, clusterId, snapshotId, safeTs, wallMs,
                createdAt, sorted.size(), sorted, digest);
    }

    /** 校验清单自身完整性（regionCount 对齐 + manifestSha256 一致）。 */
    public void verifyIntegrity() {
        if (schemaVersion != SCHEMA_VERSION) {
            throw new IllegalArgumentException("unsupported cluster manifest schemaVersion: " + schemaVersion);
        }
        if (regionCount != regions.size() || regions.isEmpty()) {
            throw new IllegalArgumentException("cluster manifest regionCount mismatch: declared="
                    + regionCount + " actual=" + regions.size());
        }
        String expected = computeManifestSha256(
                schemaVersion, clusterId, snapshotId, safeTs, safeTsWallMillis, createdAtIso, regions);
        if (!expected.equalsIgnoreCase(manifestSha256)) {
            throw new IllegalArgumentException("cluster manifest sha256 mismatch: expected="
                    + expected + " actual=" + manifestSha256);
        }
    }

    public String toJson() {
        StringBuilder sb = new StringBuilder(512);
        sb.append("{\n");
        sb.append("  \"schemaVersion\": ").append(schemaVersion).append(",\n");
        sb.append("  \"clusterId\": \"").append(escape(clusterId)).append("\",\n");
        sb.append("  \"snapshotId\": \"").append(escape(snapshotId)).append("\",\n");
        sb.append("  \"safeTs\": ").append(safeTs).append(",\n");
        sb.append("  \"safeTsWallMillis\": ").append(safeTsWallMillis).append(",\n");
        sb.append("  \"createdAtIso\": \"").append(escape(createdAtIso)).append("\",\n");
        sb.append("  \"regionCount\": ").append(regionCount).append(",\n");
        sb.append("  \"regions\": [\n");
        for (int i = 0; i < regions.size(); i++) {
            RegionEntry r = regions.get(i);
            sb.append("    {\n");
            sb.append("      \"regionId\": \"").append(escape(r.regionId())).append("\",\n");
            sb.append("      \"s3Key\": \"").append(escape(r.s3Key())).append("\",\n");
            sb.append("      \"sha256\": \"").append(escape(r.sha256())).append("\",\n");
            sb.append("      \"sizeBytes\": ").append(r.sizeBytes()).append(",\n");
            sb.append("      \"entryCount\": ").append(r.entryCount()).append(",\n");
            sb.append("      \"commitLogWatermarkSeq\": ").append(r.commitLogWatermarkSeq()).append('\n');
            sb.append("    }").append(i + 1 < regions.size() ? ",\n" : "\n");
        }
        sb.append("  ],\n");
        sb.append("  \"manifestSha256\": \"").append(escape(manifestSha256)).append("\"\n");
        sb.append("}\n");
        return sb.toString();
    }

    public static String regionMetaToJson(RegionEntry r, String snapshotId, long safeTs) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\n");
        sb.append("  \"snapshotId\": \"").append(escape(snapshotId)).append("\",\n");
        sb.append("  \"safeTs\": ").append(safeTs).append(",\n");
        sb.append("  \"regionId\": \"").append(escape(r.regionId())).append("\",\n");
        sb.append("  \"s3Key\": \"").append(escape(r.s3Key())).append("\",\n");
        sb.append("  \"sha256\": \"").append(escape(r.sha256())).append("\",\n");
        sb.append("  \"sizeBytes\": ").append(r.sizeBytes()).append(",\n");
        sb.append("  \"entryCount\": ").append(r.entryCount()).append(",\n");
        sb.append("  \"commitLogWatermarkSeq\": ").append(r.commitLogWatermarkSeq()).append('\n');
        sb.append("}\n");
        return sb.toString();
    }

    /** 严格解析并验证 {@code cluster-manifest.json}；缺失字段或摘要不匹配即抛 {@link IllegalArgumentException}。 */
    public static ClusterSnapshotManifest fromJson(String json) {
        if (json == null || json.isBlank()) {
            throw new IllegalArgumentException("empty cluster manifest json");
        }
        int regionsKey = json.indexOf("\"regions\"");
        if (regionsKey < 0) {
            throw new IllegalArgumentException("cluster manifest missing regions array");
        }
        int arrStart = json.indexOf('[', regionsKey);
        int arrEnd = json.indexOf(']', arrStart);
        if (arrStart < 0 || arrEnd < 0) {
            throw new IllegalArgumentException("malformed regions array in cluster manifest");
        }
        String topWithoutArray = json.substring(0, regionsKey) + json.substring(arrEnd + 1);
        Map<String, String> top = parseFlatObject(topWithoutArray);

        int schemaVersion = Integer.parseInt(requireField(top, "schemaVersion"));
        String clusterId = requireField(top, "clusterId");
        String snapshotId = requireField(top, "snapshotId");
        long safeTs = Long.parseLong(requireField(top, "safeTs"));
        long safeTsWallMillis = Long.parseLong(requireField(top, "safeTsWallMillis"));
        String createdAtIso = requireField(top, "createdAtIso");
        int regionCount = Integer.parseInt(requireField(top, "regionCount"));
        String manifestSha256 = requireField(top, "manifestSha256");

        String arrayBody = json.substring(arrStart + 1, arrEnd);
        List<RegionEntry> regions = new ArrayList<>();
        int idx = 0;
        while (idx < arrayBody.length()) {
            int objStart = arrayBody.indexOf('{', idx);
            if (objStart < 0) {
                break;
            }
            int objEnd = arrayBody.indexOf('}', objStart);
            if (objEnd < 0) {
                throw new IllegalArgumentException("unterminated region object in cluster manifest");
            }
            Map<String, String> rMap = parseFlatObject(arrayBody.substring(objStart, objEnd + 1));
            regions.add(new RegionEntry(
                    requireField(rMap, "regionId"),
                    requireField(rMap, "s3Key"),
                    requireField(rMap, "sha256"),
                    Long.parseLong(requireField(rMap, "sizeBytes")),
                    Integer.parseInt(requireField(rMap, "entryCount")),
                    Long.parseLong(requireField(rMap, "commitLogWatermarkSeq"))));
            idx = objEnd + 1;
        }
        ClusterSnapshotManifest manifest = new ClusterSnapshotManifest(
                schemaVersion, clusterId, snapshotId, safeTs, safeTsWallMillis,
                createdAtIso, regionCount, regions, manifestSha256);
        manifest.verifyIntegrity();
        return manifest;
    }

    /** 解析单 Region {@code region-meta.json} 供 Coordinator Phase 2 核验。 */
    public static RegionEntry regionMetaFromJson(String json) {
        Map<String, String> m = parseFlatObject(json);
        return new RegionEntry(
                requireField(m, "regionId"),
                requireField(m, "s3Key"),
                requireField(m, "sha256"),
                Long.parseLong(requireField(m, "sizeBytes")),
                Integer.parseInt(requireField(m, "entryCount")),
                Long.parseLong(requireField(m, "commitLogWatermarkSeq")));
    }

    private static String computeManifestSha256(int schemaVersion,
                                                String clusterId,
                                                String snapshotId,
                                                long safeTs,
                                                long safeTsWallMillis,
                                                String createdAtIso,
                                                List<RegionEntry> sortedRegions) {
        StringBuilder canonical = new StringBuilder(512);
        canonical.append("v=").append(schemaVersion)
                .append("|c=").append(clusterId)
                .append("|s=").append(snapshotId)
                .append("|ts=").append(safeTs)
                .append("|ms=").append(safeTsWallMillis)
                .append("|at=").append(createdAtIso);
        for (RegionEntry r : sortedRegions) {
            canonical.append("|r=").append(r.regionId())
                    .append(':').append(r.s3Key())
                    .append(':').append(r.sha256())
                    .append(':').append(r.sizeBytes())
                    .append(':').append(r.entryCount())
                    .append(':').append(r.commitLogWatermarkSeq());
        }
        return sha256Hex(canonical.toString().getBytes(StandardCharsets.UTF_8));
    }

    public static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String escape(String raw) {
        return raw.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static Map<String, String> parseFlatObject(String obj) {
        Map<String, String> map = new LinkedHashMap<>();
        int len = obj.length();
        int i = 0;
        while (i < len) {
            int kStart = obj.indexOf('"', i);
            if (kStart < 0) {
                break;
            }
            StringBuilder keyBuf = new StringBuilder();
            int kEnd = readJsonString(obj, kStart + 1, keyBuf);
            int colon = obj.indexOf(':', kEnd);
            if (colon < 0) {
                break;
            }
            int vPos = colon + 1;
            while (vPos < len && Character.isWhitespace(obj.charAt(vPos))) {
                vPos++;
            }
            if (vPos >= len) {
                break;
            }
            if (obj.charAt(vPos) == '"') {
                StringBuilder valBuf = new StringBuilder();
                int vEnd = readJsonString(obj, vPos + 1, valBuf);
                map.put(keyBuf.toString(), valBuf.toString());
                i = vEnd;
            } else {
                int vEnd = vPos;
                while (vEnd < len && obj.charAt(vEnd) != ',' && obj.charAt(vEnd) != '}' && !Character.isWhitespace(obj.charAt(vEnd))) {
                    vEnd++;
                }
                map.put(keyBuf.toString(), obj.substring(vPos, vEnd));
                i = vEnd;
            }
        }
        return map;
    }

    private static int readJsonString(String src, int pos, StringBuilder out) {
        int i = pos;
        while (i < src.length()) {
            char c = src.charAt(i++);
            if (c == '\\' && i < src.length()) {
                out.append(src.charAt(i++));
            } else if (c == '"') {
                return i;
            } else {
                out.append(c);
            }
        }
        throw new IllegalArgumentException("unterminated json string");
    }

    private static String requireField(Map<String, String> map, String key) {
        String v = map.get(key);
        if (v == null) {
            throw new IllegalArgumentException("cluster manifest missing required field: " + key);
        }
        return v;
    }
}
