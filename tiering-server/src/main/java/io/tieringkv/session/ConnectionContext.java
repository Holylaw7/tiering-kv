package io.tieringkv.session;

import io.tieringkv.command.RespCommand;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.protocol.RespVersion;
import io.tieringkv.pubsub.ConnectionSubscriber;
import io.tieringkv.pubsub.PubSubBroker;
import io.tieringkv.storage.types.ByteArrayKey;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 连接级上下文（ADR-0283/0287 + ADR-0404）：协议版本 + 会话元数据 + Pub/Sub 订阅与附加帧 + 事务队列。
 * 由网络处理器在事件循环内设置 ThreadLocal，命令层只读/有限访问，严禁反向依赖网络层。
 */
public final class ConnectionContext {

    private static final class Holder {
        ConnectionContext value;
    }

    private static final ThreadLocal<Holder> CURRENT =
            ThreadLocal.withInitial(Holder::new);
    private static final PubSubBroker SHARED_BROKER =
            new PubSubBroker();
    private static final AtomicLong NEXT_ID = new AtomicLong(1L);
    private static final ConcurrentHashMap<Long, ConnectionContext> ACTIVE_CONNECTIONS =
            new ConcurrentHashMap<>();

    private final long id = NEXT_ID.getAndIncrement();
    private final long connectedAtMillis = System.currentTimeMillis();
    private volatile String remoteAddress = "127.0.0.1:0";
    private volatile String clientName;
    private volatile String lastCommandName = "";
    private volatile RespVersion version = RespVersion.RESP2;
    private volatile String authenticatedUser;
    private final ConnectionSubscriber subscriber =
            new ConnectionSubscriber();
    private final Set<String> subscribedChannels = ConcurrentHashMap.newKeySet();
    private final Set<String> subscribedPatterns = ConcurrentHashMap.newKeySet();
    private final Queue<RespValue> extraFrames = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Set<Runnable> disconnectHooks = ConcurrentHashMap.newKeySet();
    private volatile boolean inMulti;
    private volatile boolean executingTransaction;
    private final List<RespCommand> txnQueue = new ArrayList<>();
    private final Map<ByteArrayKey, Long> watched = new HashMap<>();

    public static ConnectionContext enter() {
        ConnectionContext context = new ConnectionContext();
        CURRENT.get().value = context;
        return context;
    }

    public static ConnectionContext current() {
        return CURRENT.get().value;
    }

    public static void exit() {
        CURRENT.get().value = null;
    }

    /** 将指定上下文绑定到当前线程（异步 worker 用）。 */
    public static ConnectionContext attach(
            ConnectionContext context) {
        if (context == null) {
            throw new IllegalArgumentException(
                    "context required");
        }
        CURRENT.get().value = context;
        return context;
    }

    public static void detach() {
        CURRENT.get().value = null;
    }

    public static void restore(ConnectionContext previous) {
        CURRENT.get().value = previous;
    }

    public static PubSubBroker sharedBroker() {
        return SHARED_BROKER;
    }

    public static Collection<ConnectionContext> activeConnections() {
        return List.copyOf(ACTIVE_CONNECTIONS.values());
    }

    /** 校验 Redis CLIENT SETNAME / HELLO SETNAME 客户端名称合法性（不允许空白或控制字符）。 */
    public static boolean isValidClientName(String name) {
        if (name == null) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x21 || c > 0x7E) {
                return false;
            }
        }
        return true;
    }

    public long id() {
        return id;
    }

    public long connectedAtMillis() {
        return connectedAtMillis;
    }

    public String remoteAddress() {
        return remoteAddress;
    }

    public void registerActive(String remoteAddress) {
        if (remoteAddress != null && !remoteAddress.isBlank()) {
            this.remoteAddress = remoteAddress;
        }
        ACTIVE_CONNECTIONS.put(id, this);
    }

    public void unregisterActive() {
        ACTIVE_CONNECTIONS.remove(id);
    }

    public String clientName() {
        return clientName;
    }

    public void setClientName(String name) {
        if (name == null || name.isEmpty()) {
            this.clientName = null;
            return;
        }
        if (!isValidClientName(name)) {
            throw new IllegalArgumentException(
                    "Client names cannot contain spaces, newlines or special characters.");
        }
        this.clientName = name;
    }

    public String lastCommandName() {
        return lastCommandName;
    }

    public void setLastCommandName(String commandName) {
        this.lastCommandName = commandName == null ? "" : commandName;
    }

    public boolean isSubscribed() {
        return !subscribedChannels.isEmpty() || !subscribedPatterns.isEmpty();
    }

    public int addSubscribedChannel(String channel) {
        subscribedChannels.add(channel);
        return subscriptionCount();
    }

    public int removeSubscribedChannel(String channel) {
        subscribedChannels.remove(channel);
        return subscriptionCount();
    }

    public int addSubscribedPattern(String pattern) {
        subscribedPatterns.add(pattern);
        return subscriptionCount();
    }

    public int removeSubscribedPattern(String pattern) {
        subscribedPatterns.remove(pattern);
        return subscriptionCount();
    }

    public List<String> snapshotSubscribedChannels() {
        return List.copyOf(subscribedChannels);
    }

    public List<String> snapshotSubscribedPatterns() {
        return List.copyOf(subscribedPatterns);
    }

    public int channelSubscriptionCount() {
        return subscribedChannels.size();
    }

    public int patternSubscriptionCount() {
        return subscribedPatterns.size();
    }

    public int subscriptionCount() {
        return subscribedChannels.size() + subscribedPatterns.size();
    }

    public void enqueueExtraFrame(RespValue frame) {
        if (frame != null) {
            extraFrames.offer(frame);
        }
    }

    public RespValue pollExtraFrame() {
        return extraFrames.poll();
    }

    public boolean isClosed() {
        return closed.get();
    }

    /**
     * 注册断连即时取消钩子（ADR-0404 B2-P1-3：BLPOP/BRPOP 虚拟线程零延迟取消）；
     * 返回解绑函数供正常退出时清理。
     */
    public Runnable registerDisconnectHook(Runnable hook) {
        if (hook == null) {
            return () -> {
            };
        }
        disconnectHooks.add(hook);
        if (closed.get() && disconnectHooks.remove(hook)) {
            hook.run();
            return () -> {
            };
        }
        return () -> disconnectHooks.remove(hook);
    }

    public RespVersion version() {
        return version;
    }

    public void setVersion(RespVersion version) {
        if (version == null) {
            throw new IllegalArgumentException(
                    "version required");
        }
        this.version = version;
    }

    public String authenticatedUser() {
        return authenticatedUser;
    }

    public void setAuthenticatedUser(String authenticatedUser) {
        this.authenticatedUser = authenticatedUser;
    }

    public ConnectionSubscriber subscriber() {
        return subscriber;
    }

    public boolean inMulti() {
        return inMulti;
    }

    public void setInMulti(boolean inMulti) {
        this.inMulti = inMulti;
    }

    public boolean isExecutingTransaction() {
        return executingTransaction;
    }

    public void setExecutingTransaction(boolean executingTransaction) {
        this.executingTransaction = executingTransaction;
    }

    public synchronized void enqueue(RespCommand command) {
        if (command == null) {
            throw new IllegalArgumentException(
                    "command required");
        }
        txnQueue.add(command);
    }

    public synchronized List<RespCommand> txnQueue() {
        return List.copyOf(txnQueue);
    }

    public synchronized void clearTxnQueue() {
        txnQueue.clear();
        inMulti = false;
    }

    public synchronized void watch(ByteArrayKey key, long version) {
        watched.put(key, version);
    }

    public synchronized Map<ByteArrayKey, Long> watched() {
        return Map.copyOf(watched);
    }

    public synchronized void unwatchAll() {
        watched.clear();
    }

    /** EXEC 前校验：全部被观察键版本一致。 */
    public synchronized boolean versionsMatch(
            java.util.function.Function<byte[], Long> versionOf) {
        for (Map.Entry<ByteArrayKey, Long> entry
                : watched.entrySet()) {
            long current = versionOf.apply(entry.getKey().data());
            if (current != entry.getValue()) {
                return false;
            }
        }
        return true;
    }

    /** 连接关闭清理：标记关闭并触发取消钩子 + 注销会话 + 退订 + 清空事务 + 重置协议版本。 */
    public void cleanup() {
        closed.set(true);
        for (Runnable hook : List.copyOf(disconnectHooks)) {
            if (disconnectHooks.remove(hook)) {
                try {
                    hook.run();
                } catch (RuntimeException ignored) {
                    // 尽力唤醒阻塞等待者，不阻断连接清理
                }
            }
        }
        unregisterActive();
        SHARED_BROKER.unsubscribeAll(subscriber);
        subscribedChannels.clear();
        subscribedPatterns.clear();
        extraFrames.clear();
        clearTxnQueue();
        executingTransaction = false;
        unwatchAll();
        version = RespVersion.RESP2;
        authenticatedUser = null;
        clientName = null;
        subscriber.clear();
    }
}
