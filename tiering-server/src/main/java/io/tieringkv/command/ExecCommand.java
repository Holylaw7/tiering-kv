package io.tieringkv.command;

import io.tieringkv.observability.SlowLog;
import io.tieringkv.protocol.RespArray;
import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespNull;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.security.AclPolicy;
import io.tieringkv.session.ConnectionContext;
import io.tieringkv.storage.AtomicStringOps;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.types.ByteArrayKey;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** EXEC：顺序执行队列命令并返回结果数组（ADR-0287 + v7.3.3 M2-P1-04/05/06 全键回滚与事务隔离）。 */
public final class ExecCommand implements Command {

    public static final String EXECABORT_ERROR =
            "EXECABORT Transaction discarded because of previous errors.";

    private static final AtomicLong DEFAULT_SEQ = new AtomicLong();
    private static final ExecRecorder DEFAULT_RECORDER =
            (count, outcome) -> DEFAULT_SEQ.incrementAndGet();

    private final Supplier<CommandRegistry> registrySupplier;
    private final ExecRecorder journal;
    private final AclPolicy aclPolicy;

    public ExecCommand(CommandRegistry registry) {
        this(() -> registry, DEFAULT_RECORDER, null);
    }

    public ExecCommand(CommandRegistry registry, AclPolicy aclPolicy) {
        this(() -> registry, DEFAULT_RECORDER, aclPolicy);
    }

    public ExecCommand(Supplier<CommandRegistry> registrySupplier, AclPolicy aclPolicy) {
        this(registrySupplier, DEFAULT_RECORDER, aclPolicy);
    }

    public ExecCommand(CommandRegistry registry, ExecRecorder journal) {
        this(() -> registry, journal, null);
    }

    public ExecCommand(CommandRegistry registry, ExecRecorder journal, AclPolicy aclPolicy) {
        this(() -> registry, journal, aclPolicy);
    }

    public ExecCommand(Supplier<CommandRegistry> registrySupplier, ExecRecorder journal, AclPolicy aclPolicy) {
        if (registrySupplier == null) {
            throw new IllegalArgumentException("registrySupplier required");
        }
        this.registrySupplier = registrySupplier;
        this.journal = journal == null ? DEFAULT_RECORDER : journal;
        this.aclPolicy = aclPolicy;
    }

    @Override
    public String name() {
        return "exec";
    }

    @Override
    public RespValue execute(List<byte[]> args,
                             StorageEngine storage) {
        return executeInEngine(args, storage, null, null);
    }

    /** 供 CommandEngine 在 TxnBarrier 排他屏障内调用，完整继承 memoryPressure 与 slowLog。 */
    RespValue executeInEngine(List<byte[]> args,
                              StorageEngine storage,
                              BooleanSupplier memoryPressure,
                              SlowLog slowLog) {
        if (!args.isEmpty()) {
            return RespError.wrongArity(name());
        }
        ConnectionContext context = ConnectionContext.current();
        if (context == null || !context.inMulti()) {
            return new RespError("ERR EXEC without MULTI");
        }
        if (context.isTxnDirty()) {
            context.clearTxnQueue();
            context.unwatchAll();
            return new RespError(EXECABORT_ERROR);
        }
        List<RespCommand> queue = context.txnQueue();
        // 防御性校验：即使绕过 CommandEngine 直接入队，也不允许执行不可安全回滚的禁入 MULTI 命令
        for (RespCommand queued : queue) {
            CommandMetadata meta = CommandMetadataRegistry.find(queued.name());
            if (meta != null && !meta.isAllowedInMulti()) {
                context.clearTxnQueue();
                context.unwatchAll();
                return new RespError(EXECABORT_ERROR);
            }
        }
        if (!context.versionsMatch(storage::watchTokenOf)) {
            context.clearTxnQueue();
            context.unwatchAll();
            return RespNull.ARRAY;
        }
        context.clearTxnQueue();
        context.unwatchAll();
        CommandRegistry activeRegistry = registrySupplier.get();
        // 内部引擎不重复加 TxnBarrier（已由外层 EXEC 持有全条带写锁），同时完整透传 memoryPressure 与 slowLog
        CommandEngine engine = new CommandEngine(
                activeRegistry, storage, null, memoryPressure, aclPolicy, slowLog, false, null);
        List<RespValue> results = new ArrayList<>();
        Map<ByteArrayKey, SnapshotEntry> oldValues = snapshot(queue, storage);
        boolean failed = false;
        context.setExecutingTransaction(true);
        try {
            for (RespCommand command : queue) {
                RespValue result = engine.execute(command);
                results.add(result);
                if (result instanceof RespError) {
                    failed = true;
                    break;
                }
            }
        } finally {
            context.setExecutingTransaction(false);
        }
        if (failed) {
            rollback(oldValues, storage);
            journal.recordOutcome(queue.size(),
                    ExecRecorder.Outcome.ROLLED_BACK);
        } else {
            journal.recordOutcome(queue.size(),
                    ExecRecorder.Outcome.SUCCESS);
        }
        return new RespArray(results);
    }

    private record SnapshotEntry(byte[] value, long ttlMillis) { }

    /** 按 CommandMetadata 提取每条入队命令涉及的全部真实键（M2-P1-04：彻底覆盖 DEL 多键/RENAME/LMOVE/BITOP/S*STORE/XGROUP 等）。 */
    private static Map<ByteArrayKey, SnapshotEntry> snapshot(
            List<RespCommand> queue, StorageEngine storage) {
        Map<ByteArrayKey, SnapshotEntry> old = new LinkedHashMap<>();
        for (RespCommand command : queue) {
            List<byte[]> touchedKeys = CommandMetadataRegistry.extractKeys(command.name(), command.args());
            for (byte[] key : touchedKeys) {
                if (key != null) {
                    putSnapshotIfAbsent(old, key, storage);
                }
            }
        }
        return old;
    }

    private static void putSnapshotIfAbsent(Map<ByteArrayKey, SnapshotEntry> old,
                                            byte[] rawKey,
                                            StorageEngine storage) {
        ByteArrayKey key = new ByteArrayKey(rawKey);
        if (!old.containsKey(key)) {
            byte[] value = storage.get(key.data());
            long ttl = (value != null && storage instanceof AtomicStringOps atomic)
                    ? atomic.ttlMillis(key.data())
                    : -1L;
            old.put(key, new SnapshotEntry(value, ttl));
        }
    }

    private static void rollback(Map<ByteArrayKey, SnapshotEntry> old,
                                 StorageEngine storage) {
        for (Map.Entry<ByteArrayKey, SnapshotEntry> entry : old.entrySet()) {
            byte[] key = entry.getKey().data();
            SnapshotEntry snap = entry.getValue();
            if (snap.value() == null) {
                storage.delete(key);
            } else if (snap.ttlMillis() > 0) {
                storage.put(key, snap.value(), snap.ttlMillis());
            } else {
                storage.put(key, snap.value());
            }
        }
    }
}
