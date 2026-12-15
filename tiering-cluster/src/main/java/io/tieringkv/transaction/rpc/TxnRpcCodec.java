package io.tieringkv.transaction.rpc;

import io.tieringkv.cluster.rpc.RpcFrame;
import io.tieringkv.cluster.rpc.RpcMessageType;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** 事务 RPC 编解码（ADR-0083）：紧凑二进制 + 长度前缀。 */
public final class TxnRpcCodec {

    private static final TxnMessages.Status[] STATUS_VALUES =
            TxnMessages.Status.values();
    private static final byte[] RAW_GET_NOT_FOUND =
            new byte[]{(byte) TxnMessages.Status.ALREADY.ordinal()};

    private TxnRpcCodec() {
    }

    public static byte[] encodePrewrite(TxnMessages.Prewrite request) {
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream();
             DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeUTF(request.txnId());
            out.writeLong(request.startTS());
            writeBytes(out, request.primary());
            out.writeShort(request.mutations().size());
            for (TxnMessages.Mutation mutation : request.mutations()) {
                writeBytes(out, mutation.key());
                writeNullable(out, mutation.value());
                out.writeBoolean(mutation.deleted());
            }
            out.flush();
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static TxnMessages.Prewrite decodePrewrite(byte[] payload) {
        try (DataInputStream in = new DataInputStream(
                new ByteArrayInputStream(payload))) {
            String txnId = in.readUTF();
            long startTS = in.readLong();
            byte[] primary = readBytes(in);
            int count = in.readUnsignedShort();
            List<TxnMessages.Mutation> mutations = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                byte[] key = readBytes(in);
                byte[] value = readNullable(in);
                boolean deleted = in.readBoolean();
                mutations.add(new TxnMessages.Mutation(key, value, deleted));
            }
            return new TxnMessages.Prewrite(txnId, startTS, primary,
                    mutations);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static byte[] encodeCommit(TxnMessages.Commit request) {
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream();
             DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeUTF(request.txnId());
            out.writeLong(request.startTS());
            out.writeLong(request.commitTS());
            writeBytes(out, request.primary());
            out.writeShort(request.mutations().size());
            for (TxnMessages.Mutation mutation : request.mutations()) {
                writeBytes(out, mutation.key());
                writeNullable(out, mutation.value());
                out.writeBoolean(mutation.deleted());
            }
            List<String> involved = request.involvedRegions();
            out.writeShort(involved.size());
            for (String region : involved) {
                out.writeUTF(region);
            }
            out.flush();
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static TxnMessages.Commit decodeCommit(byte[] payload) {
        try (DataInputStream in = new DataInputStream(
                new ByteArrayInputStream(payload))) {
            String txnId = in.readUTF();
            long startTS = in.readLong();
            long commitTS = in.readLong();
            byte[] primary = readBytes(in);
            int count = in.readUnsignedShort();
            List<TxnMessages.Mutation> mutations = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                byte[] key = readBytes(in);
                byte[] value = readNullable(in);
                boolean deleted = in.readBoolean();
                mutations.add(new TxnMessages.Mutation(key, value, deleted));
            }
            List<String> involved = List.of();
            if (in.available() > 0) {
                int regionCount = in.readUnsignedShort();
                List<String> regions = new ArrayList<>(regionCount);
                for (int i = 0; i < regionCount; i++) {
                    regions.add(in.readUTF());
                }
                involved = regions;
            }
            return new TxnMessages.Commit(txnId, startTS, commitTS,
                    primary, mutations, involved);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static byte[] encodeRollback(TxnMessages.Rollback request) {
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream();
             DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeUTF(request.txnId());
            out.writeLong(request.startTS());
            writeBytes(out, request.primary());
            out.flush();
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static TxnMessages.Rollback decodeRollback(byte[] payload) {
        try (DataInputStream in = new DataInputStream(
                new ByteArrayInputStream(payload))) {
            return new TxnMessages.Rollback(in.readUTF(), in.readLong(),
                    readBytes(in));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static byte[] encodeHeartbeat(TxnMessages.Heartbeat request) {
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream();
             DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeUTF(request.txnId());
            out.writeLong(request.startTS());
            out.writeLong(request.ttlMillis());
            out.flush();
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static TxnMessages.Heartbeat decodeHeartbeat(byte[] payload) {
        try (DataInputStream in = new DataInputStream(
                new ByteArrayInputStream(payload))) {
            return new TxnMessages.Heartbeat(in.readUTF(), in.readLong(),
                    in.readLong());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static byte[] encodeCheckStatus(TxnMessages.CheckStatus request) {
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream();
             DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeUTF(request.txnId());
            out.writeLong(request.startTS());
            out.flush();
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static TxnMessages.CheckStatus decodeCheckStatus(byte[] payload) {
        try (DataInputStream in = new DataInputStream(
                new ByteArrayInputStream(payload))) {
            return new TxnMessages.CheckStatus(in.readUTF(), in.readLong());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static byte[] encodeResolveLock(TxnMessages.ResolveLock request) {
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream();
             DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeUTF(request.txnId());
            out.writeLong(request.startTS());
            out.writeLong(request.commitTS());
            writeBytes(out, request.primary());
            out.writeBoolean(request.rollback());
            out.writeShort(request.mutations().size());
            for (TxnMessages.Mutation mutation : request.mutations()) {
                writeBytes(out, mutation.key());
                writeNullable(out, mutation.value());
                out.writeBoolean(mutation.deleted());
            }
            out.flush();
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static TxnMessages.ResolveLock decodeResolveLock(byte[] payload) {
        try (DataInputStream in = new DataInputStream(
                new ByteArrayInputStream(payload))) {
            String txnId = in.readUTF();
            long startTS = in.readLong();
            long commitTS = in.readLong();
            byte[] primary = readBytes(in);
            boolean rollback = in.readBoolean();
            int count = in.readUnsignedShort();
            List<TxnMessages.Mutation> mutations = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                byte[] key = readBytes(in);
                byte[] value = readNullable(in);
                boolean deleted = in.readBoolean();
                mutations.add(new TxnMessages.Mutation(key, value, deleted));
            }
            return new TxnMessages.ResolveLock(txnId, startTS, commitTS,
                    primary, mutations, rollback);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static byte[] encodeResponse(TxnMessages.Response response) {
        byte[] message = response.message() == null
                ? new byte[0] : response.message().getBytes(
                java.nio.charset.StandardCharsets.UTF_8);
        byte[] bytes = new byte[1 + message.length];
        bytes[0] = (byte) response.status().ordinal();
        System.arraycopy(message, 0, bytes, 1, message.length);
        return bytes;
    }

    public static TxnMessages.Response decodeResponse(byte[] payload) {
        if (payload.length < 1) {
            return TxnMessages.Response.error("empty response");
        }
        int ordinal = payload[0] & 0xFF;
        if (ordinal >= STATUS_VALUES.length) {
            return TxnMessages.Response.error("invalid status");
        }
        String message = new String(payload, 1, payload.length - 1,
                java.nio.charset.StandardCharsets.UTF_8);
        return new TxnMessages.Response(STATUS_VALUES[ordinal], message);
    }

    /**
     * 零克隆解码事务响应帧（Wave 11A / ADR-0399）：先拦截 {@link RpcMessageType#ERROR} 帧再解码状态字节。
     */
    public static TxnMessages.Response decodeResponseFrame(RpcFrame frame) {
        if (frame == null) {
            return TxnMessages.Response.error("empty response frame");
        }
        if (frame.type() == RpcMessageType.ERROR) {
            return TxnMessages.Response.error(frame.payloadUtf8(0, frame.payloadLength()));
        }
        int len = frame.payloadLength();
        if (len < 1) {
            return TxnMessages.Response.error("empty response");
        }
        int ordinal = frame.payloadByte(0) & 0xFF;
        if (ordinal >= STATUS_VALUES.length) {
            return TxnMessages.Response.error("invalid status");
        }
        String message = len == 1 ? "" : frame.payloadUtf8(1, len - 1);
        return new TxnMessages.Response(STATUS_VALUES[ordinal], message);
    }

    /**
     * 编码二进制安全 {@code TXN_GET_RESPONSE(27)}（Wave 11A / ADR-0399）：
     * {@code [0=OK][raw bytes]}（含 {@code new byte[0]} 空串）或 {@code [1=ALREADY]}（键不存在），
     * 与 v7.1.0 线格式 100% 向前兼容且彻底免除 UTF-8 转码损坏。
     */
    public static byte[] encodeRawGetResponse(byte[] value) {
        if (value == null) {
            return RAW_GET_NOT_FOUND;
        }
        byte[] out = new byte[1 + value.length];
        out[0] = (byte) TxnMessages.Status.OK.ordinal();
        if (value.length > 0) {
            System.arraycopy(value, 0, out, 1, value.length);
        }
        return out;
    }

    /**
     * 解码二进制安全 {@code TXN_GET_RESPONSE(27)}：拦截 {@link RpcMessageType#ERROR} 帧，
     * {@code OK} 返回原始字节（含空串 {@code byte[0]}），{@code ALREADY} 返回 {@code null}。
     */
    public static byte[] decodeRawGetFrame(RpcFrame frame) {
        if (frame == null) {
            throw new IllegalStateException("null TXN_GET response frame");
        }
        if (frame.type() == RpcMessageType.ERROR) {
            throw new IllegalStateException("TXN_GET RPC error: "
                    + frame.payloadUtf8(0, frame.payloadLength()));
        }
        int len = frame.payloadLength();
        if (len < 1) {
            throw new IllegalStateException("empty TXN_GET response payload");
        }
        int ordinal = frame.payloadByte(0) & 0xFF;
        if (ordinal >= STATUS_VALUES.length) {
            throw new IllegalStateException("invalid TXN_GET response status: " + ordinal);
        }
        TxnMessages.Status status = STATUS_VALUES[ordinal];
        if (status == TxnMessages.Status.OK) {
            return frame.copyPayloadRange(1, len);
        }
        if (status == TxnMessages.Status.ALREADY) {
            return null;
        }
        throw new IllegalStateException("TXN_GET failed (" + status + "): "
                + frame.payloadUtf8(1, len - 1));
    }

    public static byte[] encodeScanResponse(List<TxnMessages.ScanEntry> entries) {
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream();
             DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeInt(entries == null ? 0 : entries.size());
            if (entries != null) {
                for (TxnMessages.ScanEntry entry : entries) {
                    writeBytes(out, entry.key());
                    writeBytes(out, entry.value() == null ? new byte[0] : entry.value());
                }
            }
            out.flush();
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static List<TxnMessages.ScanEntry> decodeScanResponse(byte[] payload) {
        if (payload == null || payload.length < 4) {
            return List.of();
        }
        try (DataInputStream in = new DataInputStream(
                new ByteArrayInputStream(payload))) {
            int count = in.readInt();
            if (count <= 0) {
                return List.of();
            }
            List<TxnMessages.ScanEntry> entries = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                byte[] key = readBytes(in);
                byte[] value = readBytes(in);
                entries.add(new TxnMessages.ScanEntry(key, value));
            }
            return entries;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 编码分布式 Safe-TS 快照请求（Wave 7A / ADR-0386）。 */
    public static byte[] encodeCheckpointRequest(TxnMessages.CheckpointRequest request) {
        if (request == null) {
            return new byte[0];
        }
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream();
             DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeUTF(request.snapshotId() == null ? "" : request.snapshotId());
            out.writeLong(request.safeTs());
            out.writeLong(request.lockWaitTimeoutMillis());
            out.writeBoolean(request.archiveToS3());
            out.flush();
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 解码分布式 Safe-TS 快照请求；空 payload 向后兼容无界扫描。 */
    public static TxnMessages.CheckpointRequest decodeCheckpointRequest(byte[] payload) {
        if (payload == null || payload.length == 0) {
            return TxnMessages.CheckpointRequest.legacyUnbounded();
        }
        try (DataInputStream in = new DataInputStream(
                new ByteArrayInputStream(payload))) {
            String snapshotId = in.readUTF();
            long safeTs = in.readLong();
            long lockWaitTimeoutMillis = in.readLong();
            boolean archiveToS3 = in.readBoolean();
            return new TxnMessages.CheckpointRequest(
                    snapshotId, safeTs, lockWaitTimeoutMillis, archiveToS3);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 编码 8 字节大端 TSO 时间戳。 */
    public static byte[] encodeTsoResponse(long timestamp) {
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream(8);
             DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeLong(timestamp);
            out.flush();
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 解码 8 字节大端 TSO 时间戳。 */
    public static long decodeTsoResponse(byte[] payload) {
        if (payload == null || payload.length < 8) {
            throw new IllegalArgumentException("invalid TSO response payload length");
        }
        try (DataInputStream in = new DataInputStream(
                new ByteArrayInputStream(payload))) {
            return in.readLong();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 编码单 Region 1PC 原子提交请求（Wave 10B / ADR-0395）。 */
    public static byte[] encodeCommit1Pc(TxnMessages.Commit1Pc request) {
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream(128);
             DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeUTF(request.txnId());
            out.writeLong(request.ts());
            out.writeLong(request.regionEpoch());
            out.writeShort(request.mutations().size());
            for (TxnMessages.Mutation mutation : request.mutations()) {
                writeBytes(out, mutation.key());
                writeNullable(out, mutation.value());
                out.writeBoolean(mutation.deleted());
            }
            out.flush();
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 解码单 Region 1PC 原子提交请求（Wave 10B / ADR-0395）。 */
    public static TxnMessages.Commit1Pc decodeCommit1Pc(byte[] payload) {
        try (DataInputStream in = new DataInputStream(
                new ByteArrayInputStream(payload))) {
            String txnId = in.readUTF();
            long ts = in.readLong();
            long regionEpoch = in.readLong();
            int count = in.readUnsignedShort();
            List<TxnMessages.Mutation> mutations = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                byte[] key = readBytes(in);
                byte[] value = readNullable(in);
                boolean deleted = in.readBoolean();
                mutations.add(new TxnMessages.Mutation(key, value, deleted));
            }
            return new TxnMessages.Commit1Pc(txnId, ts, regionEpoch, mutations);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 编码在途 TSO 批合请求（4 字节大端计数）。 */
    public static byte[] encodeTsoBatchRequest(int count) {
        byte[] bytes = new byte[4];
        bytes[0] = (byte) (count >>> 24);
        bytes[1] = (byte) (count >>> 16);
        bytes[2] = (byte) (count >>> 8);
        bytes[3] = (byte) count;
        return bytes;
    }

    /** 解码在途 TSO 批合请求。 */
    public static int decodeTsoBatchRequest(byte[] payload) {
        if (payload == null || payload.length < 4) {
            return 1;
        }
        int count = ((payload[0] & 0xFF) << 24)
                | ((payload[1] & 0xFF) << 16)
                | ((payload[2] & 0xFF) << 8)
                | (payload[3] & 0xFF);
        return Math.max(1, Math.min(4096, count));
    }

    /** 编码在途 TSO 批合响应（12 字节大端 baseTs + count）。 */
    public static byte[] encodeTsoBatchResponse(long baseTs, int count) {
        byte[] bytes = new byte[12];
        for (int i = 0; i < 8; i++) {
            bytes[i] = (byte) (baseTs >>> (56 - i * 8));
        }
        bytes[8] = (byte) (count >>> 24);
        bytes[9] = (byte) (count >>> 16);
        bytes[10] = (byte) (count >>> 8);
        bytes[11] = (byte) count;
        return bytes;
    }

    /** 解码在途 TSO 批合响应。 */
    public static TxnMessages.TsoBatch decodeTsoBatchResponse(byte[] payload) {
        if (payload == null || payload.length < 12) {
            throw new IllegalArgumentException("invalid TSO batch response payload length");
        }
        long baseTs = 0L;
        for (int i = 0; i < 8; i++) {
            baseTs = (baseTs << 8) | (payload[i] & 0xFFL);
        }
        int count = ((payload[8] & 0xFF) << 24)
                | ((payload[9] & 0xFF) << 16)
                | ((payload[10] & 0xFF) << 8)
                | (payload[11] & 0xFF);
        if (count <= 0) {
            throw new IllegalArgumentException("invalid TSO batch count: " + count);
        }
        return new TxnMessages.TsoBatch(baseTs, count);
    }

    /** 将 CheckpointReceipt 编码为响应消息文本（key=value 换行格式）。 */
    public static String encodeCheckpointReceiptMessage(TxnMessages.CheckpointReceipt receipt) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("regionId=").append(receipt.regionId() == null ? "" : receipt.regionId()).append('\n');
        sb.append("snapshotId=").append(receipt.snapshotId() == null ? "" : receipt.snapshotId()).append('\n');
        sb.append("safeTs=").append(receipt.safeTs()).append('\n');
        sb.append("entries=").append(receipt.entryCount()).append('\n');
        sb.append("sizeBytes=").append(receipt.sizeBytes()).append('\n');
        sb.append("sha256=").append(receipt.sha256() == null ? "" : receipt.sha256()).append('\n');
        sb.append("archiveKey=").append(receipt.archiveKey() == null ? "" : receipt.archiveKey()).append('\n');
        sb.append("commitLogWatermarkSeq=").append(receipt.commitLogWatermarkSeq());
        return sb.toString();
    }

    /** 解析 CheckpointReceipt 响应消息。 */
    public static TxnMessages.CheckpointReceipt decodeCheckpointReceiptMessage(String message) {
        if (message == null || message.isBlank()) {
            throw new IllegalArgumentException("empty checkpoint receipt message");
        }
        String regionId = "";
        String snapshotId = "";
        long safeTs = Long.MAX_VALUE;
        int entries = 0;
        long sizeBytes = 0L;
        String sha256 = "";
        String archiveKey = "";
        long watermark = 0L;
        for (String line : message.split("\\R")) {
            int eq = line.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String k = line.substring(0, eq).trim();
            String v = line.substring(eq + 1).trim();
            switch (k) {
                case "regionId" -> regionId = v;
                case "snapshotId" -> snapshotId = v;
                case "safeTs" -> safeTs = Long.parseLong(v);
                case "entries" -> entries = Integer.parseInt(v);
                case "sizeBytes" -> sizeBytes = Long.parseLong(v);
                case "sha256" -> sha256 = v;
                case "archiveKey" -> archiveKey = v;
                case "commitLogWatermarkSeq" -> watermark = Long.parseLong(v);
                default -> {
                    // 忽略未知扩展键
                }
            }
        }
        return new TxnMessages.CheckpointReceipt(
                regionId, snapshotId, safeTs, entries, sizeBytes, sha256, archiveKey, watermark);
    }

    private static void writeBytes(DataOutputStream out, byte[] bytes)
            throws IOException {
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static void writeNullable(DataOutputStream out, byte[] bytes)
            throws IOException {
        if (bytes == null) {
            out.writeInt(-1);
        } else {
            out.writeInt(bytes.length);
            out.write(bytes);
        }
    }

    private static byte[] readBytes(DataInputStream in) throws IOException {
        int length = in.readInt();
        byte[] bytes = new byte[length];
        in.readFully(bytes);
        return bytes;
    }

    private static byte[] readNullable(DataInputStream in)
            throws IOException {
        int length = in.readInt();
        if (length == -1) {
            return null;
        }
        byte[] bytes = new byte[length];
        in.readFully(bytes);
        return bytes;
    }
}
