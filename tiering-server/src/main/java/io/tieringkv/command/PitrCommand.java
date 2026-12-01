package io.tieringkv.command;

import io.tieringkv.lifecycle.PhysicalSnapshotCoordinator;
import io.tieringkv.protocol.RespBulkString;
import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.storage.StorageEngine;
import io.tieringkv.storage.archive.ArchiveStore;
import io.tieringkv.storage.pitr.PitrPlan;
import io.tieringkv.storage.pitr.PitrRecoveryCoordinator;
import io.tieringkv.storage.pitr.PitrTarget;
import io.tieringkv.storage.pitr.PitrWindow;
import io.tieringkv.storage.snapshot.ConsistentSnapshotManager;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * {@code PITR.WINDOW} 与 {@code PITR.PLAN <timestampMs|LATEST> [snapshotId]}（Wave 4 K3-3，ADR-0378）：
 * {@code @admin} 严格只读观测与 Dry-Run 预演命令，绝不向运行中实例目录执行任何写操作。
 */
public final class PitrCommand implements Command {

    private final String commandName;
    private final PhysicalSnapshotCoordinator snapshotCoordinator;
    private final ArchiveStore archiveStore;
    private final PitrRecoveryCoordinator pitrCoordinator = new PitrRecoveryCoordinator();

    public PitrCommand(
            String commandName,
            PhysicalSnapshotCoordinator snapshotCoordinator,
            ArchiveStore archiveStore) {
        this.commandName = Objects.requireNonNull(commandName, "commandName").toLowerCase(Locale.ROOT);
        this.snapshotCoordinator = Objects.requireNonNull(snapshotCoordinator, "snapshotCoordinator");
        this.archiveStore = archiveStore;
    }

    @Override
    public String name() {
        return commandName;
    }

    @Override
    public RespValue execute(List<byte[]> args, StorageEngine storage) {
        ConsistentSnapshotManager snapManager = snapshotCoordinator.snapshotManager();
        Path localSnapRoot = snapManager == null ? null : snapManager.snapshotRootDir();

        if ("pitr.window".equals(commandName)) {
            if (!args.isEmpty()) {
                return RespError.wrongArity(commandName);
            }
            try {
                PitrWindow window = pitrCoordinator.inspectWindow(localSnapRoot, archiveStore);
                return new RespBulkString(window.toJson().getBytes(StandardCharsets.UTF_8));
            } catch (IOException ex) {
                return new RespError("ERR PITR.WINDOW failed: " + ex.getMessage());
            }
        }

        if ("pitr.plan".equals(commandName)) {
            if (args.isEmpty() || args.size() > 2) {
                return RespError.wrongArity(commandName);
            }
            String rawTarget = new String(args.get(0), StandardCharsets.UTF_8).trim();
            PitrTarget target;
            if ("LATEST".equalsIgnoreCase(rawTarget)) {
                target = PitrTarget.latest();
            } else {
                try {
                    long ts = Long.parseLong(rawTarget);
                    target = PitrTarget.atTimestamp(ts);
                } catch (IllegalArgumentException ex) {
                    return new RespError("ERR invalid target timestamp (expected epochMillis or LATEST)");
                }
            }
            String requestedSnapshotId = null;
            if (args.size() == 2) {
                requestedSnapshotId = new String(args.get(1), StandardCharsets.UTF_8).trim();
                if (requestedSnapshotId.contains("/") || requestedSnapshotId.contains("\\")
                        || requestedSnapshotId.contains("..")) {
                    return new RespError("ERR invalid snapshotId");
                }
            }
            try {
                PitrPlan plan = pitrCoordinator.plan(localSnapRoot, archiveStore, target, requestedSnapshotId);
                return new RespBulkString(plan.toJson().getBytes(StandardCharsets.UTF_8));
            } catch (IOException ex) {
                return new RespError("ERR PITR.PLAN failed: " + ex.getMessage());
            }
        }

        return new RespError("ERR unsupported pitr command: " + commandName);
    }
}
