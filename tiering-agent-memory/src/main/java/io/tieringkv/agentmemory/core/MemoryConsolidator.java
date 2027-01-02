package io.tieringkv.agentmemory.core;

import io.tieringkv.agentmemory.api.ConsolidateRequest;
import io.tieringkv.agentmemory.api.ConsolidateResult;
import io.tieringkv.agentmemory.api.MemoryKey;
import io.tieringkv.agentmemory.api.MemoryKind;
import io.tieringkv.agentmemory.api.MemoryLimits;
import io.tieringkv.agentmemory.api.MemoryRecord;
import io.tieringkv.agentmemory.api.MemoryScope;
import io.tieringkv.agentmemory.codec.NamespaceKeys;
import io.tieringkv.agentmemory.index.ExactFlatIndex;
import io.tieringkv.agentmemory.index.NamespaceIndexCatalog;
import io.tieringkv.agentmemory.store.KvMemoryRepository;
import io.tieringkv.storage.ExpirationMath;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * 确定性记忆去重合并器（v7.4.0 MVP-2 · S5 / D3）：
 * <ul>
 *   <li>严格在 {@link ScopeLocks#withWriteLock} 内执行；</li>
 *   <li>按 {@code (tenant, agent, session, kind, canonicalText)} 分组（{@code trim} + 连续空白折叠，保留大小写）；</li>
 *   <li>winner 确定性全序：{@code version desc -> updatedAtMillis desc -> id asc}；</li>
 *   <li>合并口径：{@code importance = max}、{@code createdAt = min}、{@code ttl = 任一永久则永久，否则取最长剩余}、
 *       {@code tags} 排序去重（≤ 64）、无损保留 winner {@code extTlvEntries}；</li>
 *   <li>崩溃可重入幂等写序：先写 K1 winner，再按 version 条件删 K1 losers，最后递增 {@code namespaceGeneration}
 *       联动 K3 段失效。</li>
 * </ul>
 */
final class MemoryConsolidator {

    private static final int MAX_REPORTED_GROUPS = 64;

    private static final Comparator<MemoryRecord> WINNER_ORDER = (a, b) -> {
        int cmp = Long.compare(b.version(), a.version());
        if (cmp != 0) {
            return cmp;
        }
        cmp = Long.compare(b.updatedAtMillis(), a.updatedAtMillis());
        if (cmp != 0) {
            return cmp;
        }
        return a.id().compareTo(b.id());
    };

    private final KvMemoryRepository repository;
    private final ScopeLocks scopeLocks;
    private final NamespaceIndexCatalog catalog;
    private final Map<String, Long> deletedVersionLru;

    MemoryConsolidator(
            KvMemoryRepository repository,
            ScopeLocks scopeLocks,
            NamespaceIndexCatalog catalog,
            Map<String, Long> deletedVersionLru) {
        this.repository = Objects.requireNonNull(repository, "repository required");
        this.scopeLocks = Objects.requireNonNull(scopeLocks, "scopeLocks required");
        this.catalog = Objects.requireNonNull(catalog, "catalog required");
        this.deletedVersionLru = Objects.requireNonNull(deletedVersionLru, "deletedVersionLru required");
    }

    ConsolidateResult consolidate(ConsolidateRequest request, Runnable requireOpen) {
        Objects.requireNonNull(request, "request required");
        MemoryScope scope = request.scope();
        String tenant = scope.tenantId();
        String agent = scope.agentId();
        String sessionFilter = scope.sessionId();
        Set<MemoryKind> kindFilter = request.kinds();
        String nsHash = NamespaceKeys.namespaceHash(tenant, agent);

        return scopeLocks.withWriteLock(nsHash, () -> {
            requireOpen.run();
            catalog.requireHeaderScanComplete();
            long now = repository.nowMillis();

            Map<GroupKey, List<MemoryRecord>> buckets = new LinkedHashMap<>();
            int[] scanned = new int[1];
            repository.scanNamespaceRecords(tenant, agent, true, rec -> {
                if (rec.isExpiredAt(now)) {
                    return;
                }
                // E4 槽位演化保护：已被覆盖的历史链记录绝不参与 consolidate，保持链式谱系完整
                if (rec.isSuperseded() || catalog.isSuperseded(nsHash, rec.id())) {
                    return;
                }
                if (sessionFilter != null && !sessionFilter.equals(rec.scope().sessionId())) {
                    return;
                }
                if (kindFilter != null && !kindFilter.isEmpty() && !kindFilter.contains(rec.kind())) {
                    return;
                }
                scanned[0]++;
                GroupKey gk = new GroupKey(
                        rec.scope().sessionId(), rec.kind(), rec.slotKey(), canonicalizeText(rec.text()));
                buckets.computeIfAbsent(gk, k -> new ArrayList<>(2)).add(rec);
            });

            List<List<MemoryRecord>> duplicateGroups = new ArrayList<>();
            for (List<MemoryRecord> members : buckets.values()) {
                if (members.size() >= 2) {
                    members.sort(WINNER_ORDER);
                    duplicateGroups.add(members);
                }
            }
            duplicateGroups.sort((g1, g2) -> {
                MemoryRecord w1 = g1.get(0);
                MemoryRecord w2 = g2.get(0);
                int cmp = compareNullable(w1.scope().sessionId(), w2.scope().sessionId());
                if (cmp != 0) {
                    return cmp;
                }
                cmp = Byte.compare(w1.kind().code(), w2.kind().code());
                if (cmp != 0) {
                    return cmp;
                }
                cmp = compareNullable(w1.slotKey(), w2.slotKey());
                if (cmp != 0) {
                    return cmp;
                }
                return w1.id().compareTo(w2.id());
            });

            int processLimit = Math.min(duplicateGroups.size(), request.maxGroups());
            int totalDuplicateGroups = processLimit;
            int totalMerged = 0;
            int totalDeleted = 0;
            List<ConsolidateResult.MergedGroup> reported = new ArrayList<>(Math.min(processLimit, MAX_REPORTED_GROUPS));
            List<MemoryRecord> appliedWinners = request.dryRun() ? List.of() : new ArrayList<>(processLimit);
            List<String> appliedDeletedLosers = request.dryRun() ? List.of() : new ArrayList<>();

            int establishedDim = catalog.establishedDim(nsHash);
            for (int gi = 0; gi < processLimit; gi++) {
                List<MemoryRecord> members = duplicateGroups.get(gi);
                MemoryRecord winner = members.get(0);
                List<MemoryRecord> losers = new ArrayList<>(members.subList(1, members.size()));
                losers.sort(Comparator.comparing(MemoryRecord::id));

                double mergedImportance = winner.importance();
                long mergedCreatedAt = winner.createdAtMillis();
                boolean anyPermanent = winner.expiresAtMillis() == MemoryRecord.NO_EXPIRY;
                long maxExpiresAt = winner.expiresAtMillis();
                long maxGroupVersion = winner.version();
                float[] mergedEmb = winner.hasEmbedding() ? winner.embeddingCopy() : null;
                double mergedNorm = winner.hasEmbedding() ? winner.embeddingNorm() : 0.0;

                for (MemoryRecord loser : losers) {
                    if (loser.importance() > mergedImportance) {
                        mergedImportance = loser.importance();
                    }
                    if (loser.createdAtMillis() < mergedCreatedAt) {
                        mergedCreatedAt = loser.createdAtMillis();
                    }
                    if (loser.expiresAtMillis() == MemoryRecord.NO_EXPIRY) {
                        anyPermanent = true;
                    } else if (!anyPermanent && loser.expiresAtMillis() > maxExpiresAt) {
                        maxExpiresAt = loser.expiresAtMillis();
                    }
                    if (loser.version() > maxGroupVersion) {
                        maxGroupVersion = loser.version();
                    }
                    if (mergedEmb == null && loser.hasEmbedding()
                            && (establishedDim == 0 || loser.embeddingDim() == establishedDim)) {
                        mergedEmb = loser.embeddingCopy();
                        mergedNorm = loser.embeddingNorm();
                    }
                }

                long mergedExpiresAt = anyPermanent ? MemoryRecord.NO_EXPIRY : maxExpiresAt;
                Map<String, String> mergedMeta = mergeMetadata(winner, losers);
                List<String> loserIds = new ArrayList<>(losers.size());
                for (MemoryRecord l : losers) {
                    loserIds.add(l.id());
                }

                if (request.dryRun()) {
                    totalMerged += losers.size();
                    if (reported.size() < MAX_REPORTED_GROUPS) {
                        reported.add(new ConsolidateResult.MergedGroup(
                                winner.id(), loserIds, winner.kind(), winner.scope().sessionId(),
                                winner.version(), mergedImportance));
                    }
                    continue;
                }

                // 崩溃可重入顺序：1) 分配单调新版本并先写 K1 winner；2) 按 version 条件删 K1 losers
                long nextVersion = catalog.nextMonotonicVersion(nsHash, maxGroupVersion, 0L);
                long effectiveTtl = mergedExpiresAt == MemoryRecord.NO_EXPIRY
                        ? MemoryRecord.NO_EXPIRY
                        : Math.max(1L, ExpirationMath.remainingMillis(mergedExpiresAt, now));
                MemoryRecord mergedWinner = MemoryRecord.fromOwnedEmbedding(
                        winner.key(),
                        winner.kind(),
                        winner.text(),
                        mergedEmb,
                        mergedNorm,
                        mergedMeta,
                        mergedImportance,
                        mergedCreatedAt,
                        now,
                        mergedExpiresAt,
                        nextVersion,
                        winner.idempotencyKey(),
                        winner.extTlvEntries());

                repository.putRecord(mergedWinner, effectiveTtl);
                appliedWinners.add(mergedWinner);

                List<String> actuallyDeleted = new ArrayList<>(losers.size());
                for (MemoryRecord loser : losers) {
                    MemoryKey loserKey = new MemoryKey(loser.scope().withoutSession(), loser.id());
                    if (repository.deleteRecordIfVersionMatches(loserKey, loser.version(), now)) {
                        deletedVersionLru.put(nsHash + "\0" + loser.id(), loser.version());
                        actuallyDeleted.add(loser.id());
                        appliedDeletedLosers.add(loser.id());
                    }
                }
                totalMerged += losers.size();
                totalDeleted += actuallyDeleted.size();
                if (reported.size() < MAX_REPORTED_GROUPS) {
                    reported.add(new ConsolidateResult.MergedGroup(
                            winner.id(), actuallyDeleted, winner.kind(), winner.scope().sessionId(),
                            nextVersion, mergedImportance));
                }
            }

            long nsGen;
            if (request.dryRun()) {
                nsGen = catalog.currentNamespaceGeneration(nsHash);
            } else {
                nsGen = catalog.onConsolidateApplied(tenant, agent, appliedWinners, appliedDeletedLosers, now);
            }

            return new ConsolidateResult(
                    request.dryRun(),
                    scanned[0],
                    totalDuplicateGroups,
                    totalMerged,
                    totalDeleted,
                    nsGen,
                    reported);
        });
    }

    /** 确定性规范文本：去首尾空白并将内部连续空白折叠为单空格，保留大小写。 */
    static String canonicalizeText(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(text.length());
        boolean inSpace = true;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isWhitespace(c)) {
                if (!inSpace) {
                    sb.append(' ');
                    inSpace = true;
                }
            } else {
                sb.append(c);
                inSpace = false;
            }
        }
        int len = sb.length();
        if (len > 0 && sb.charAt(len - 1) == ' ') {
            sb.setLength(len - 1);
        }
        return sb.toString();
    }

    private static Map<String, String> mergeMetadata(MemoryRecord winner, List<MemoryRecord> losers) {
        TreeSet<String> allTags = new TreeSet<>(ExactFlatIndex.parseTagSet(winner.metadata()));
        for (MemoryRecord l : losers) {
            allTags.addAll(ExactFlatIndex.parseTagSet(l.metadata()));
        }
        Map<String, String> merged = new LinkedHashMap<>(winner.metadata());
        if (!allTags.isEmpty()) {
            StringBuilder tagStr = new StringBuilder();
            int count = 0;
            for (String tag : allTags) {
                if (count >= MemoryLimits.MAX_RECORD_TAGS) {
                    break;
                }
                if (count > 0) {
                    tagStr.append(',');
                }
                tagStr.append(tag);
                count++;
            }
            merged.put("tags", tagStr.toString());
        }
        // 仅在满足元数据条数与 4 KiB 字节上限的前提下补齐 winner 缺失的非 tags 键
        for (MemoryRecord l : losers) {
            for (Map.Entry<String, String> e : l.metadata().entrySet()) {
                if ("tags".equals(e.getKey()) || merged.containsKey(e.getKey())) {
                    continue;
                }
                if (merged.size() >= MemoryLimits.MAX_METADATA_ENTRIES) {
                    break;
                }
                if (estimateJsonBytes(merged) + estimateEntryJsonBytes(e.getKey(), e.getValue())
                        <= MemoryLimits.MAX_METADATA_BYTES) {
                    merged.put(e.getKey(), e.getValue());
                }
            }
        }
        return merged.isEmpty() ? Map.of() : merged;
    }

    private static int estimateJsonBytes(Map<String, String> map) {
        int bytes = 2;
        for (Map.Entry<String, String> e : map.entrySet()) {
            bytes += estimateEntryJsonBytes(e.getKey(), e.getValue());
        }
        return bytes;
    }

    private static int estimateEntryJsonBytes(String k, String v) {
        return k.getBytes(StandardCharsets.UTF_8).length
                + v.getBytes(StandardCharsets.UTF_8).length + 8;
    }

    private static int compareNullable(String a, String b) {
        if (a == null && b == null) {
            return 0;
        }
        if (a == null) {
            return -1;
        }
        if (b == null) {
            return 1;
        }
        return a.compareTo(b);
    }

    private record GroupKey(String sessionId, MemoryKind kind, String slotKey, String canonicalText) {
    }
}
