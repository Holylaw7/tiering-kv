package io.tieringkv.agentmemory.codec;

import io.tieringkv.agentmemory.api.ConsolidateRequest;
import io.tieringkv.agentmemory.api.MemoryKey;
import io.tieringkv.agentmemory.api.MemoryKind;
import io.tieringkv.agentmemory.api.MemoryLimits;
import io.tieringkv.agentmemory.api.MemoryRecord;
import io.tieringkv.agentmemory.api.MemoryScope;
import io.tieringkv.agentmemory.api.PutMemory;
import io.tieringkv.agentmemory.config.AgentMemoryConfig;
import io.tieringkv.agentmemory.config.TokenRegistry;
import io.tieringkv.agentmemory.core.DefaultMemoryStore;
import io.tieringkv.storage.memory.MemTable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * S0 AM v1 黄金字节回归 + E1 结构化 TLV 编解码与无损往返门禁（含护栏 2）：
 * <ul>
 *   <li>空 {@code extTlvEntries} 绝不设置 {@code FLAG_HAS_EXT_TLV}，字节流与 AM v1 黄金字节 100% 一致；</li>
 *   <li>未知非关键 tag（{@code < 0x8000}）按原顺序无损透传，未知关键 tag（{@code >= 0x8000}）Fail-Closed 拒收；</li>
 *   <li>覆盖 {@code put} 更新、{@code getAndTouch} 滑窗续租与 {@code consolidate} 合并三条全路径无损保留 TLV。</li>
 * </ul>
 */
class RecordCodecGoldenAndTlvTest {

    // AM v1 最小记录（无 embedding/session/idem/ext）冻结黄金字节（CRC32C 含尾部 4 字节）
    private static final String GOLDEN_MINIMAL_HEX =
            "414d010000000000" // magic='A','M', v1, flags=0x0000, kind=WORKING(0), dtype=NONE(0), reserved=0
            + "0000000000000001" // version=1
            + "00000000000003e8" // createdAt=1000
            + "00000000000007d0" // updatedAt=2000
            + "ffffffffffffffff" // expiresAt=-1
            + "3fe0000000000000" // importance=0.5 (IEEE 754)
            + "00000000"         // headerDim=0
            + "000000027430"     // tenant="t0"
            + "000000026130"     // agent="a0"
            + "000000027231"     // id="r1"
            + "0000000568656c6c6f" // text="hello"
            + "0000";            // metaCount=0 (+ 4-byte CRC32C verified below)

    @Test
    void amV1GoldenBytesStayBitIdenticalWhenExtTlvEmpty() {
        MemoryRecord minimal = new MemoryRecord(
                new MemoryKey(MemoryScope.namespace("t0", "a0"), "r1"),
                MemoryKind.WORKING,
                "hello",
                null,
                0.0,
                Map.of(),
                0.5,
                1000L,
                2000L,
                MemoryRecord.NO_EXPIRY,
                1L,
                null);

        byte[] encoded = RecordCodec.encode(minimal);
        int flags = ((encoded[3] & 0xFF) << 8) | (encoded[4] & 0xFF);
        assertThat(flags & RecordCodec.FLAG_HAS_EXT_TLV)
                .as("护栏 2：空 extTlvEntries 绝不置位 FLAG_HAS_EXT_TLV")
                .isZero();
        String payloadHex = HexFormat.of().formatHex(encoded, 0, encoded.length - 4);
        assertThat(payloadHex).isEqualTo(GOLDEN_MINIMAL_HEX);

        // 含 embedding/session/metadata/idem 的全量 AM v1 往返同样不置 FLAG_HAS_EXT_TLV
        float[] emb = new float[]{1.0f, 0.0f};
        Map<String, String> meta = new LinkedHashMap<>();
        meta.put("k", "v");
        MemoryRecord full = new MemoryRecord(
                new MemoryKey(new MemoryScope("t0", "a0", "s1"), "r2"),
                MemoryKind.SEMANTIC,
                "world",
                emb,
                MemoryLimits.computeNorm(emb),
                meta,
                0.75,
                1000L,
                2000L,
                5000L,
                2L,
                "idem-1");
        byte[] fullBytes = RecordCodec.encode(full);
        int fullFlags = ((fullBytes[3] & 0xFF) << 8) | (fullBytes[4] & 0xFF);
        assertThat(fullFlags & RecordCodec.FLAG_HAS_EXT_TLV).isZero();
        MemoryRecord decoded = RecordCodec.decode(fullBytes, true);
        assertThat(decoded.hasExtTlv()).isFalse();
        assertThat(decoded.extTlvEntries()).isEmpty();
        assertThat(RecordCodec.encode(decoded)).isEqualTo(fullBytes);
    }

    @Test
    void structuredTlvPreservesOrderAndRejectsUnknownCriticalTagsAndMalformedFrames() {
        List<RecordTlv.Entry> ordered = List.of(
                new RecordTlv.Entry(RecordTlv.TAG_SLOT_KEY, "user.pref.theme".getBytes(StandardCharsets.UTF_8)),
                new RecordTlv.Entry(RecordTlv.TAG_SUPERSEDES_ID, "mem-old-01".getBytes(StandardCharsets.UTF_8)),
                new RecordTlv.Entry(0x042A, new byte[]{0x11, 0x22, 0x33})
        );
        MemoryRecord rec = new MemoryRecord(
                new MemoryKey(MemoryScope.namespace("t0", "a0"), "r-tlv"),
                MemoryKind.SEMANTIC,
                "prefers dark",
                new float[]{1f, 0f},
                1.0,
                Map.of("tags", "pref"),
                0.8,
                100L,
                200L,
                MemoryRecord.NO_EXPIRY,
                1L,
                null,
                ordered);

        byte[] encoded = RecordCodec.encode(rec);
        int flags = ((encoded[3] & 0xFF) << 8) | (encoded[4] & 0xFF);
        assertThat(flags & RecordCodec.FLAG_HAS_EXT_TLV).isEqualTo(RecordCodec.FLAG_HAS_EXT_TLV);

        // includeEmbedding=false、true 与 decodeHeaderOnly 均准确还原全部 TLV 元数据（零向量分配）
        MemoryRecord decNoEmb = RecordCodec.decode(encoded, false);
        MemoryRecord decFull = RecordCodec.decode(encoded, true);
        assertThat(decNoEmb.extTlvEntries()).containsExactlyElementsOf(ordered);
        assertThat(decFull.extTlvEntries()).containsExactlyElementsOf(ordered);
        assertThat(decFull.slotKey()).isEqualTo("user.pref.theme");
        assertThat(decFull.supersedesId()).isEqualTo("mem-old-01");
        assertThat(decFull.isSuperseded()).isFalse();
        assertThat(RecordCodec.encode(decFull)).isEqualTo(encoded);

        RecordCodec.RecordHeader hdr = RecordCodec.decodeHeaderOnly(encoded);
        assertThat(hdr.tenantId()).isEqualTo("t0");
        assertThat(hdr.agentId()).isEqualTo("a0");
        assertThat(hdr.recordId()).isEqualTo("r-tlv");
        assertThat(hdr.hasEmbedding()).isTrue();
        assertThat(hdr.embeddingDim()).isEqualTo(2);
        assertThat(hdr.slotKey()).isEqualTo("user.pref.theme");
        assertThat(hdr.supersedesId()).isEqualTo("mem-old-01");
        assertThat(hdr.supersededById()).isNull();
        assertThat(hdr.isSuperseded()).isFalse();

        // 含 0x0103 superseded_by_id、session_id 与 idempotency_key 时 decodeHeaderOnly 同样精准解码
        List<RecordTlv.Entry> supersededTlv = RecordTlv.withIdentityTags(
                ordered, "user.pref.theme", "mem-old-01", "mem-new-02");
        MemoryRecord supRec = new MemoryRecord(
                new MemoryKey(new MemoryScope("t0", "a0", "s1"), "r-sup"),
                MemoryKind.SEMANTIC, "body text", new float[]{1f, 0f, 0f}, 1.0,
                Map.of("tags", "pref", "k2", "v2"), 0.8, 100L, 200L, 5000L, 3L, "idem-hdr", supersededTlv);
        RecordCodec.RecordHeader supHdr = RecordCodec.decodeHeaderOnly(RecordCodec.encode(supRec));
        assertThat(supHdr.slotKey()).isEqualTo("user.pref.theme");
        assertThat(supHdr.supersedesId()).isEqualTo("mem-old-01");
        assertThat(supHdr.supersededById()).isEqualTo("mem-new-02");
        assertThat(supHdr.isSuperseded()).isTrue();
        assertThat(supHdr.embeddingDim()).isEqualTo(3);

        // 未知关键位（>= 0x8000）在 decode 与 decodeHeaderOnly 均必须 Fail-Closed 抛出 CorruptRecordException
        byte[] criticalTlv = RecordTlv.encode(List.of(
                new RecordTlv.Entry(0x8001, "must-understand".getBytes(StandardCharsets.UTF_8))));
        byte[] withCritical = RecordCodec.encodeWithExtension(
                new MemoryRecord(rec.key(), rec.kind(), rec.text(), null, 0.0, Map.of(),
                        0.5, 100L, 100L, MemoryRecord.NO_EXPIRY, 1L, null),
                criticalTlv);
        assertThatThrownBy(() -> RecordCodec.decode(withCritical, true))
                .isInstanceOf(CorruptRecordException.class)
                .hasMessageContaining("critical TLV tag");
        assertThatThrownBy(() -> RecordCodec.decodeHeaderOnly(withCritical))
                .isInstanceOf(CorruptRecordException.class)
                .hasMessageContaining("critical TLV tag");

        // 截断 TLV 帧必须抛 CorruptRecordException
        assertThatThrownBy(() -> RecordTlv.decode(new byte[]{0x01, 0x01, 0x00, 0x00, 0x00, 0x05, 0x01}, 0, 7))
                .isInstanceOf(CorruptRecordException.class);
        assertThatThrownBy(() -> RecordTlv.decode(new byte[]{0x01, 0x01, 0x00}, 0, 3))
                .isInstanceOf(CorruptRecordException.class);
    }

    @Test
    void unknownNonCriticalTlvSurvivesPutUpdateGetAndTouchAndConsolidate(@TempDir Path dir) throws Exception {
        Path tokFile = dir.resolve("tokens.json");
        Files.writeString(tokFile, "{\"t0\":\"tok-tlv\"}", StandardCharsets.UTF_8);
        TokenRegistry tokens = TokenRegistry.fromFile(tokFile);
        AgentMemoryConfig cfg = new AgentMemoryConfig(
                true, "127.0.0.1", 0, tokFile, null,
                8L << 20, 10_000, 1_000, 2, 16, 64 * 1024, 32 * 1024, 512,
                64, 8, 60_000L, true);
        AtomicLong clock = new AtomicLong(10_000L);

        List<RecordTlv.Entry> tlv = List.of(
                new RecordTlv.Entry(0x0201, "retrieval-hint".getBytes(StandardCharsets.UTF_8)),
                new RecordTlv.Entry(0x0555, "future-payload".getBytes(StandardCharsets.UTF_8))
        );

        try (MemTable mem = MemTable.create();
             DefaultMemoryStore store = new DefaultMemoryStore(mem, cfg, tokens, clock::get, false)) {
            MemoryScope ns = MemoryScope.namespace("t0", "a0");
            MemoryRecord seeded = new MemoryRecord(
                    new MemoryKey(ns, "w1"), MemoryKind.SEMANTIC, "same fact",
                    new float[]{1f, 0f}, 1.0, Map.of("tags", "t1"), 0.6,
                    10_000L, 10_000L, 20_000L, 5L, null, tlv);
            mem.put(NamespaceKeys.recordKey("t0", "a0", "w1"), RecordCodec.encode(seeded));
            store.reconcileSync();

            // 1. Working getAndTouch 续租后 TLV 完整保序保留
            clock.set(15_000L);
            MemoryRecord touched = store.getAndTouch(new MemoryKey(ns, "w1"), 30_000L, true).orElseThrow();
            assertThat(touched.extTlvEntries()).containsExactlyElementsOf(tlv);
            assertThat(store.get(new MemoryKey(ns, "w1"), false).orElseThrow().extTlvEntries())
                    .containsExactlyElementsOf(tlv);

            // 2. 先写入重复 loser w2，再通过 DefaultMemoryStore.put 更新 w1（保证 w1 持有最高版本为 winner）并校验 TLV 无损保留
            clock.set(16_000L);
            store.put(new PutMemory(
                    ns, "w2", MemoryKind.SEMANTIC, "  same   fact  ", new float[]{1f, 0f},
                    Map.of("tags", "t2"), 0.9, 60_000L, null));
            clock.set(17_000L);
            MemoryRecord updated = store.put(new PutMemory(
                    ns, "w1", MemoryKind.SEMANTIC, "same fact", new float[]{1f, 0f},
                    Map.of("tags", "t1"), 0.7, 30_000L, null));
            assertThat(updated.extTlvEntries()).containsExactlyElementsOf(tlv);

            // 3. 执行 consolidate：w1 为 winner，完整保留原 TLV 且吸收 w2 更高 importance
            var cons = store.consolidate(ConsolidateRequest.of(ns, false));
            assertThat(cons.deletedRecords()).isEqualTo(1);

            MemoryRecord afterCons = store.get(new MemoryKey(ns, "w1"), true).orElseThrow();
            assertThat(afterCons.extTlvEntries()).containsExactlyElementsOf(tlv);
            assertThat(afterCons.importance()).isEqualTo(0.9);
        }
    }
}
