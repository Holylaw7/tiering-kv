package io.tieringkv.extension;

import io.tieringkv.command.Command;
import io.tieringkv.lifecycle.PreCheckpointDrainable;
import io.tieringkv.logging.OpsEventCode;
import io.tieringkv.logging.OpsStructuredLog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@link ServerExtension} 启动期发现、初始化与生命周期协调器。
 *
 * <ul>
 *   <li>无扩展 JAR 或扩展禁用时保持零线程、零端口、零对象；</li>
 *   <li>显式启用的扩展在 {@code initialize} 阶段抛出异常时执行 Fail-Closed 阻断启动并回滚已初始化扩展；</li>
 *   <li>运行期 {@code onStarted} 故障仅隔离并降级对应扩展，绝不拖垮核心 RESP 服务。</li>
 * </ul>
 */
public final class ServerExtensionLoader {

    private static final Logger log = LoggerFactory.getLogger(ServerExtensionLoader.class);

    private ServerExtensionLoader() {
    }

    public static LoadedExtensions loadAndInitialize(ServerExtensionContext context) throws Exception {
        Objects.requireNonNull(context, "context required");
        return loadAndInitialize(ServiceLoader.load(ServerExtension.class), context);
    }

    public static LoadedExtensions loadAndInitialize(
            Iterable<ServerExtension> candidates,
            ServerExtensionContext context) throws Exception {
        Objects.requireNonNull(context, "context required");
        if (candidates == null) {
            return LoadedExtensions.empty();
        }
        List<ServerExtension> active = new ArrayList<>();
        List<Command> commands = new ArrayList<>();
        Set<String> seenIds = new HashSet<>();
        ServerExtension current = null;
        try {
            for (ServerExtension extension : candidates) {
                if (extension == null) {
                    continue;
                }
                String id = extension.id();
                if (id == null || id.isBlank()) {
                    throw new IllegalStateException(
                            "ServerExtension must declare a non-blank id: " + extension.getClass().getName());
                }
                if (!seenIds.add(id)) {
                    throw new IllegalStateException("Duplicate ServerExtension id: " + id);
                }
                current = extension;
                if (!extension.initialize(context)) {
                    current = null;
                    continue;
                }
                List<Command> extCommands = extension.additionalCommands(context);
                if (extCommands != null && !extCommands.isEmpty()) {
                    commands.addAll(extCommands);
                }
                active.add(extension);
                current = null;
            }
        } catch (Throwable t) {
            if (current != null) {
                closeSingleQuietly(current);
            }
            closeQuietlyReverse(active);
            if (t instanceof Exception ex) {
                throw ex;
            }
            if (t instanceof Error err) {
                throw err;
            }
            throw new IllegalStateException("ServerExtension initialization failed", t);
        }
        return active.isEmpty() ? LoadedExtensions.empty() : new LoadedExtensions(active, commands);
    }

    private static void closeSingleQuietly(ServerExtension ext) {
        try {
            ext.close();
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError vme) {
                throw vme;
            }
            log.warn("Failed to close extension {} after initialization error: {}", ext.id(), t.getMessage());
        }
    }

    private static void closeQuietlyReverse(List<ServerExtension> extensions) {
        for (int i = extensions.size() - 1; i >= 0; i--) {
            ServerExtension ext = extensions.get(i);
            try {
                ext.close();
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError vme) {
                    throw vme;
                }
                log.warn("Failed to close extension {} during rollback: {}", ext.id(), t.getMessage());
            }
        }
    }

    /** 已激活扩展集合（实现 {@link PreCheckpointDrainable} 确保停机先排空扩展再做 WAL checkpoint）。 */
    public static final class LoadedExtensions implements PreCheckpointDrainable, AutoCloseable {

        private static final LoadedExtensions EMPTY = new LoadedExtensions(List.of(), List.of());

        private final CopyOnWriteArrayList<ServerExtension> active;
        private final List<Command> additionalCommands;
        private final AtomicBoolean drained = new AtomicBoolean();
        private volatile boolean drainSucceeded = true;
        private final AtomicBoolean closed = new AtomicBoolean();

        private LoadedExtensions(List<ServerExtension> active, List<Command> additionalCommands) {
            this.active = new CopyOnWriteArrayList<>(active);
            this.additionalCommands = List.copyOf(additionalCommands);
        }

        public static LoadedExtensions empty() {
            return EMPTY;
        }

        public boolean isEmpty() {
            return active.isEmpty();
        }

        public List<ServerExtension> activeExtensions() {
            return List.copyOf(active);
        }

        public List<Command> additionalCommands() {
            return additionalCommands;
        }

        /** 核心 RESP 启动后依次激活已初始化扩展；单个扩展失败仅降级该扩展，不阻断核心服务。 */
        public void startAll(ServerExtensionContext context) {
            for (ServerExtension ext : List.copyOf(active)) {
                try {
                    ext.onStarted(context);
                } catch (Throwable t) {
                    if (t instanceof VirtualMachineError vme) {
                        throw vme;
                    }
                    active.remove(ext);
                    OpsStructuredLog.error(log, OpsEventCode.GENERAL, t,
                            "ServerExtension failed during onStarted; isolated from core RESP",
                            OpsStructuredLog.KV_MODULE, "extension",
                            "extensionId", ext.id());
                    try {
                        ext.close();
                    } catch (Throwable closeEx) {
                        if (closeEx instanceof VirtualMachineError vme) {
                            throw vme;
                        }
                        log.warn("Failed closing degraded extension {}: {}", ext.id(), closeEx.getMessage());
                    }
                }
            }
        }

        @Override
        public boolean drainBeforeCheckpoint(long timeoutMillis) {
            if (!drained.compareAndSet(false, true)) {
                return drainSucceeded;
            }
            if (active.isEmpty()) {
                return true;
            }
            boolean allDrained = true;
            List<ServerExtension> snapshot = List.copyOf(active);
            for (int i = snapshot.size() - 1; i >= 0; i--) {
                ServerExtension ext = snapshot.get(i);
                try {
                    if (!ext.stopAccepting(timeoutMillis)) {
                        allDrained = false;
                        log.warn("ServerExtension {} did not finish draining within {} ms",
                                ext.id(), timeoutMillis);
                    }
                } catch (Throwable t) {
                    if (t instanceof VirtualMachineError vme) {
                        throw vme;
                    }
                    allDrained = false;
                    log.warn("ServerExtension {} failed during pre-checkpoint drain: {}",
                            ext.id(), t.getMessage());
                }
            }
            drainSucceeded = allDrained;
            return allDrained;
        }

        public String prometheusMetrics() {
            if (active.isEmpty()) {
                return "";
            }
            StringBuilder sb = new StringBuilder();
            for (ServerExtension ext : active) {
                try {
                    String text = ext.prometheusMetrics();
                    if (text != null && !text.isBlank()) {
                        sb.append(text);
                        if (!text.endsWith("\n")) {
                            sb.append('\n');
                        }
                    }
                } catch (Throwable t) {
                    if (t instanceof VirtualMachineError vme) {
                        throw vme;
                    }
                    log.warn("ServerExtension {} prometheusMetrics failed: {}", ext.id(), t.getMessage());
                }
            }
            return sb.toString();
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true) || active.isEmpty()) {
                return;
            }
            List<ServerExtension> snapshot = List.copyOf(active);
            for (int i = snapshot.size() - 1; i >= 0; i--) {
                ServerExtension ext = snapshot.get(i);
                try {
                    ext.close();
                } catch (Throwable t) {
                    if (t instanceof VirtualMachineError vme) {
                        throw vme;
                    }
                    log.warn("ServerExtension {} failed to close cleanly: {}", ext.id(), t.getMessage());
                }
            }
            active.clear();
        }
    }
}
