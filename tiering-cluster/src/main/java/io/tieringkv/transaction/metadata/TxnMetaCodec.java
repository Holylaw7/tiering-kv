package io.tieringkv.transaction.metadata;

import io.tieringkv.transaction.rpc.TxnMessages;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 元数据命令编解码（ADR-0084）。 */
public final class TxnMetaCodec {

    private static final TxnMetaCommand.Type[] TYPE_VALUES =
            TxnMetaCommand.Type.values();

    public static final int MAX_COMMIT_BATCH_SIZE = 4096;

    /** 异步批量 Finalize 单条提交条目（Wave 10E / ADR-0398）。 */
    public record CommitBatchEntry(String txnId, long commitTS) {
    }

    /** 权威元数据查询请求（Wave 10E / ADR-0398 红线 1）：{@code abortIfUnknown=true} 时对未知事务原子落盘中止墓碑。 */
    public record QueryRequest(String txnId, boolean abortIfUnknown) {
    }

    private TxnMetaCodec() {
    }

    public static byte[] encodeCommitBatch(List<CommitBatchEntry> entries) {
        if (entries == null || entries.size() > MAX_COMMIT_BATCH_SIZE) {
            throw new IllegalArgumentException("invalid commit batch size");
        }
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream(Math.max(64, entries.size() * 32));
             DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeInt(entries.size());
            for (int i = 0; i < entries.size(); i++) {
                CommitBatchEntry entry = entries.get(i);
                out.writeUTF(entry.txnId());
                out.writeLong(entry.commitTS());
            }
            out.flush();
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static List<CommitBatchEntry> decodeCommitBatch(byte[] payload) {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            int count = in.readInt();
            if (count < 0 || count > MAX_COMMIT_BATCH_SIZE) {
                throw new IllegalArgumentException("invalid commit batch count: " + count);
            }
            List<CommitBatchEntry> entries = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                String txnId = in.readUTF();
                long commitTS = in.readLong();
                entries.add(new CommitBatchEntry(txnId, commitTS));
            }
            return entries;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static byte[] encodeQueryRequest(String txnId, boolean abortIfUnknown) {
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream(64);
             DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeUTF(txnId);
            out.writeBoolean(abortIfUnknown);
            out.flush();
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static QueryRequest decodeQueryRequest(byte[] payload) {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            String txnId = in.readUTF();
            boolean abortIfUnknown = in.readBoolean();
            return new QueryRequest(txnId, abortIfUnknown);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static byte[] encodeQueryResponse(TxnMetaEntry entry) {
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream(entry == null ? 4 : 128);
             DataOutputStream out = new DataOutputStream(bytes)) {
            if (entry == null) {
                out.writeBoolean(false);
            } else {
                out.writeBoolean(true);
                TxnMetaCommand snapshotCmd = new TxnMetaCommand(
                        TxnMetaCommand.Type.REGISTER,
                        entry.txnId(),
                        entry.primary(),
                        entry.startTS(),
                        entry.commitTS(),
                        entry.decisionIndex(),
                        entry.state().name(),
                        -1L,
                        entry.regionMutations());
                byte[] encoded = encode(snapshotCmd);
                out.writeInt(encoded.length);
                out.write(encoded);
            }
            out.flush();
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static TxnMetaEntry decodeQueryResponse(byte[] payload) {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            boolean found = in.readBoolean();
            if (!found) {
                return null;
            }
            int len = in.readInt();
            if (len <= 0 || len > (1 << 20)) {
                throw new IllegalArgumentException("invalid metadata query response length: " + len);
            }
            byte[] encoded = new byte[len];
            in.readFully(encoded);
            TxnMetaCommand cmd = decode(encoded);
            TxnMetaEntry.State state = cmd.lifecycleState() == null
                    ? TxnMetaEntry.State.REGISTERED
                    : TxnMetaEntry.State.valueOf(cmd.lifecycleState());
            return new TxnMetaEntry(cmd.txnId(), cmd.primary(), cmd.startTS(),
                    cmd.commitTS(), cmd.decisionIndex(), state, cmd.regionMutations());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static byte[] encodeDecideCommitResponse(long commitTS) {
        return ByteBuffer.allocate(Long.BYTES).putLong(commitTS).array();
    }

    public static long decodeDecideCommitResponse(byte[] payload) {
        if (payload == null || payload.length != Long.BYTES) {
            throw new IllegalArgumentException("invalid decideCommit response length: "
                    + (payload == null ? -1 : payload.length));
        }
        return ByteBuffer.wrap(payload).getLong();
    }

    public static byte[] encode(TxnMetaCommand command) {
        Map<String, List<TxnMessages.Mutation>> regions =
                command.regionMutations() == null
                        ? Map.of() : command.regionMutations();
        int initialCapacity = regions.isEmpty() ? 96 : 256;
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream(initialCapacity);
             DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeByte(command.type().ordinal());
            out.writeUTF(command.txnId());
            writeBytes(out, command.primary() == null
                    ? new byte[0] : command.primary());
            out.writeLong(command.startTS());
            out.writeLong(command.commitTS());
            out.writeLong(command.decisionIndex());
            // 状态名以 UTF 直存：快照可能携带 TxnMetaEntry.State
            // （REGISTERED/PREPARED/...），LIFECYCLE 命令携带
            // TxnLifecycleState（ACTIVE/PREWRITE/...），两种枚举无法
            // 共用 ordinal 空间。
            out.writeBoolean(command.lifecycleState() != null);
            if (command.lifecycleState() != null) {
                out.writeUTF(command.lifecycleState());
            }
            out.writeLong(command.expireAtMillis());
            out.writeShort(regions.size());
            for (Map.Entry<String, List<TxnMessages.Mutation>> entry
                    : regions.entrySet()) {
                out.writeUTF(entry.getKey());
                out.writeShort(entry.getValue().size());
                for (TxnMessages.Mutation mutation : entry.getValue()) {
                    writeBytes(out, mutation.key());
                    writeNullable(out, mutation.value());
                    out.writeBoolean(mutation.deleted());
                }
            }
            out.flush();
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static TxnMetaCommand decode(byte[] payload) {
        try (DataInputStream in = new DataInputStream(
                new ByteArrayInputStream(payload))) {
            int type = in.readUnsignedByte();
            String txnId = in.readUTF();
            byte[] primary = readBytes(in);
            long startTS = in.readLong();
            long commitTS = in.readLong();
            long decisionIndex = in.readLong();
            String lifecycleState = in.readBoolean() ? in.readUTF() : null;
            long expireAtMillis = in.readLong();
            int regionCount = in.readUnsignedShort();
            Map<String, List<TxnMessages.Mutation>> regions =
                    new LinkedHashMap<>();
            for (int r = 0; r < regionCount; r++) {
                String region = in.readUTF();
                int mutationCount = in.readUnsignedShort();
                List<TxnMessages.Mutation> mutations = new ArrayList<>();
                for (int m = 0; m < mutationCount; m++) {
                    byte[] key = readBytes(in);
                    byte[] value = readNullable(in);
                    boolean deleted = in.readBoolean();
                    mutations.add(new TxnMessages.Mutation(
                            key, value, deleted));
                }
                regions.put(region, mutations);
            }
            if (type >= TYPE_VALUES.length) {
                throw new IllegalArgumentException(
                        "invalid metadata command type ordinal: " + type);
            }
            return new TxnMetaCommand(
                    TYPE_VALUES[type], txnId, primary,
                    startTS, commitTS, decisionIndex, lifecycleState,
                    expireAtMillis, regions);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void writeBytes(DataOutputStream out, byte[] bytes)
            throws IOException {
        out.writeShort(bytes.length);
        out.write(bytes);
    }

    private static void writeNullable(DataOutputStream out, byte[] bytes)
            throws IOException {
        if (bytes == null) {
            out.writeShort(-1);
        } else {
            out.writeShort(bytes.length);
            out.write(bytes);
        }
    }

    private static byte[] readBytes(DataInputStream in) throws IOException {
        int length = in.readUnsignedShort();
        byte[] bytes = new byte[length];
        in.readFully(bytes);
        return bytes;
    }

    private static byte[] readNullable(DataInputStream in)
            throws IOException {
        int length = in.readUnsignedShort();
        if (length == 0xFFFF) {
            return null;
        }
        byte[] bytes = new byte[length];
        in.readFully(bytes);
        return bytes;
    }
}
