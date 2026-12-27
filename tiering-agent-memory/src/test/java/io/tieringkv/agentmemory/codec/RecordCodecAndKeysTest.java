package io.tieringkv.agentmemory.codec;

import io.tieringkv.agentmemory.api.MemoryKey;
import io.tieringkv.agentmemory.api.MemoryKind;
import io.tieringkv.agentmemory.api.MemoryLimits;
import io.tieringkv.agentmemory.api.MemoryRecord;
import io.tieringkv.agentmemory.api.MemoryScope;
import io.tieringkv.storage.types.TypedValueCodec;
import io.tieringkv.storage.types.ValueType;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RecordCodecAndKeysTest {

    @Test
    void namespaceHashPreventsConcatenationCollisionAndPrefixOrderingWorks() {
        String h1 = NamespaceKeys.namespaceHash("a:b", "c");
        String h2 = NamespaceKeys.namespaceHash("a", "b:c");
        assertThat(h1).hasSize(32).isNotEqualTo(h2);

        byte[] prefix = NamespaceKeys.recordNamespacePrefix("t00", "agent-00");
        byte[] key = NamespaceKeys.recordKey("t00", "agent-00", "mem-001");
        assertThat(NamespaceKeys.compareToPrefix(key, prefix)).isZero();
        assertThat(NamespaceKeys.compareToPrefix("am:v0:rec".getBytes(StandardCharsets.UTF_8), prefix)).isNegative();
        assertThat(NamespaceKeys.compareToPrefix("am:v2:rec".getBytes(StandardCharsets.UTF_8), prefix)).isPositive();
        assertThat(NamespaceKeys.extractNamespaceHashFromRecordKey(key))
                .isEqualTo(NamespaceKeys.namespaceHash("t00", "agent-00"));
    }

    @Test
    void k1CodecRoundTripsWithAndWithoutEmbeddingAndDoesNotCollideWithTypedValueCodec() {
        float[] vec = new float[]{0.6f, 0.8f, 0.0f};
        MemoryScope scope = new MemoryScope("t00", "agent-01", "s007");
        Map<String, String> orderedMeta = new LinkedHashMap<>();
        orderedMeta.put("tags", "coffee,pref");
        orderedMeta.put("source", "chat");
        orderedMeta.put("a_last", "v");
        MemoryRecord original = new MemoryRecord(
                new MemoryKey(scope, "mem-001"),
                MemoryKind.SEMANTIC,
                "user likes espresso",
                vec,
                MemoryLimits.computeNorm(vec),
                orderedMeta,
                0.85,
                1000L,
                2000L,
                9000L,
                3L,
                "idem-1");

        byte[] encoded = RecordCodec.encode(original);
        // 严禁命中 TypedValueCodec 魔数或转义头
        assertThat(TypedValueCodec.isTyped(encoded)).isFalse();
        assertThat(TypedValueCodec.isEscapedString(encoded)).isFalse();
        assertThat(TypedValueCodec.typeOf(encoded)).isEqualTo(ValueType.STRING);

        MemoryRecord full = RecordCodec.decode(encoded, true);
        assertThat(full.id()).isEqualTo("mem-001");
        assertThat(full.scope()).isEqualTo(scope);
        assertThat(full.kind()).isEqualTo(MemoryKind.SEMANTIC);
        assertThat(full.text()).isEqualTo("user likes espresso");
        assertThat(full.embeddingCopy()).containsExactly(0.6f, 0.8f, 0.0f);
        assertThat(full.embeddingNorm()).isCloseTo(1.0, org.assertj.core.data.Offset.offset(1e-6));
        assertThat(full.metadata().keySet()).containsExactly("tags", "source", "a_last");
        assertThat(full.importance()).isEqualTo(0.85);
        assertThat(full.version()).isEqualTo(3L);
        assertThat(full.expiresAtMillis()).isEqualTo(9000L);
        assertThat(full.idempotencyKey()).isEqualTo("idem-1");

        MemoryRecord withoutEmb = RecordCodec.decode(encoded, false);
        assertThat(withoutEmb.hasEmbedding()).isFalse();
        assertThat(withoutEmb.text()).isEqualTo("user likes espresso");

        RecordCodec.RecordHeader header = RecordCodec.decodeHeaderOnly(encoded);
        assertThat(header.tenantId()).isEqualTo("t00");
        assertThat(header.agentId()).isEqualTo("agent-01");
        assertThat(header.recordId()).isEqualTo("mem-001");
        assertThat(header.version()).isEqualTo(3L);
        assertThat(header.expiresAtMillis()).isEqualTo(9000L);
        assertThat(header.hasEmbedding()).isTrue();
        assertThat(header.embeddingDim()).isEqualTo(3);
    }

    @Test
    void k1CodecForwardSkipsOptionalExtensionTlvAndDetectsCorruption() {
        MemoryRecord rec = new MemoryRecord(
                new MemoryKey(MemoryScope.namespace("t00", "a0"), "rec-1"),
                MemoryKind.WORKING,
                "scratchpad",
                null,
                0.0,
                Map.of(),
                0.2,
                100L,
                100L,
                MemoryRecord.NO_EXPIRY,
                1L,
                null);
        byte[] extTlv = new byte[]{0x00, 0x01, 0x00, 0x00, 0x00, 0x03, 'a', 'b', 'c'};
        byte[] withExt = RecordCodec.encodeWithExtension(rec, extTlv);
        MemoryRecord decoded = RecordCodec.decode(withExt, true);
        assertThat(decoded.text()).isEqualTo("scratchpad");
        assertThat(decoded.hasEmbedding()).isFalse();

        // CRC32C 篡改检测
        byte[] tampered = withExt.clone();
        tampered[12] ^= 0x01;
        assertThatThrownBy(() -> RecordCodec.decode(tampered, true))
                .isInstanceOf(CorruptRecordException.class)
                .hasMessageContaining("CRC32C");

        // 截断检测
        byte[] truncated = new byte[]{RecordCodec.MAGIC_0, RecordCodec.MAGIC_1, 1};
        assertThatThrownBy(() -> RecordCodec.decode(truncated, true))
                .isInstanceOf(CorruptRecordException.class);
    }
}
