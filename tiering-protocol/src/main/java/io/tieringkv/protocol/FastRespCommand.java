package io.tieringkv.protocol;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * RESP2 高频热命令扁平直解载体（Wave 11C / ADR-0401）：
 *
 * <p>归属零内部依赖的 {@code tiering-protocol} 模块（严守 {@code PackageBoundaryTest}），
 * 仅承载四类无歧义高频形态：{@code GET k}、{@code SET k v}、单键 {@code DEL k}、偶数参 {@code MSET}，
 * 彻底绕过 {@code RespBulkString} × N + {@code ArrayList} × 2 + {@code RespArray(List.copyOf)} +
 * {@code RespRequestParser} + {@code RespCommand(List.copyOf)} 五层中间包装分配。
 *
 * <p>任何非匹配命令、扩展参数（如 {@code SET EX/PX}、多键 {@code DEL}）、内联命令或控制面回落场景均
 * 无损走标准 {@link RespValue} 管线；必要时可通过 {@link #toRespArray()} 按需物化标准表示。
 */
public final class FastRespCommand {

    public enum Opcode {
        GET("get", "GET".getBytes(StandardCharsets.US_ASCII)),
        SET("set", "SET".getBytes(StandardCharsets.US_ASCII)),
        DEL("del", "DEL".getBytes(StandardCharsets.US_ASCII)),
        MSET("mset", "MSET".getBytes(StandardCharsets.US_ASCII));

        private final String lowerName;
        private final byte[] asciiBytes;

        Opcode(String lowerName, byte[] asciiBytes) {
            this.lowerName = lowerName;
            this.asciiBytes = asciiBytes;
        }

        public String lowerName() {
            return lowerName;
        }

        byte[] asciiBytes() {
            return asciiBytes;
        }
    }

    private final Opcode opcode;
    private final byte[] key;
    private final byte[] value;
    private final byte[][] kvPairs;

    private FastRespCommand(Opcode opcode, byte[] key, byte[] value, byte[][] kvPairs) {
        this.opcode = Objects.requireNonNull(opcode, "opcode");
        this.key = key;
        this.value = value;
        this.kvPairs = kvPairs;
    }

    public static FastRespCommand get(byte[] key) {
        return new FastRespCommand(Opcode.GET, Objects.requireNonNull(key, "key"), null, null);
    }

    public static FastRespCommand set(byte[] key, byte[] value) {
        return new FastRespCommand(
                Opcode.SET,
                Objects.requireNonNull(key, "key"),
                Objects.requireNonNull(value, "value"),
                null);
    }

    public static FastRespCommand del(byte[] key) {
        return new FastRespCommand(Opcode.DEL, Objects.requireNonNull(key, "key"), null, null);
    }

    public static FastRespCommand mset(byte[][] kvPairs) {
        Objects.requireNonNull(kvPairs, "kvPairs");
        if (kvPairs.length < 2 || (kvPairs.length & 1) != 0) {
            throw new IllegalArgumentException("MSET requires an even number of arguments >= 2");
        }
        return new FastRespCommand(Opcode.MSET, kvPairs[0], null, kvPairs);
    }

    public Opcode opcode() {
        return opcode;
    }

    public String commandName() {
        return opcode.lowerName();
    }

    public byte[] key() {
        return key;
    }

    public byte[] value() {
        return value;
    }

    public byte[][] kvPairs() {
        return kvPairs;
    }

    /** 仅在事务入队/非标准命令覆写/诊断测试等冷路径按需物化标准 {@link RespArray}。 */
    public RespArray toRespArray() {
        return switch (opcode) {
            case GET, DEL -> new RespArray(List.of(
                    new RespBulkString(opcode.asciiBytes()),
                    new RespBulkString(key)));
            case SET -> new RespArray(List.of(
                    new RespBulkString(opcode.asciiBytes()),
                    new RespBulkString(key),
                    new RespBulkString(value)));
            case MSET -> {
                List<RespValue> values = new ArrayList<>(1 + kvPairs.length);
                values.add(new RespBulkString(opcode.asciiBytes()));
                for (byte[] arg : kvPairs) {
                    values.add(new RespBulkString(arg));
                }
                yield new RespArray(values);
            }
        };
    }
}
