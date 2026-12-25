package io.tieringkv.pubsub;

import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongConsumer;

/**
 * 连接级订阅者（ADR-0284 + ADR-0404 B2-P1-8）：
 * <ul>
 *   <li>使用 {@link ReentrantLock} 替代 {@code synchronized}，保证虚拟线程零 pinning；</li>
 *   <li>双重背压预算：消息条数上限 {@code capacity} + 队列总字节上限 {@code maxQueuedBytes}（默认 1 MiB）；</li>
 *   <li>通过 {@link AtomicBoolean} 合并唤醒 Netty EventLoop，高扇出下绝不逐条投递任务打爆队列。</li>
 * </ul>
 */
public final class ConnectionSubscriber implements Subscriber {

    public static final String SYSPROP_MAX_QUEUED_BYTES = "tieringkv.pubsub.max-queued-bytes";
    public static final String ENV_MAX_QUEUED_BYTES = "TIERING_PUBSUB_MAX_QUEUED_BYTES";
    public static final long DEFAULT_MAX_QUEUED_BYTES = 1024L * 1024L;
    private static final int DEFAULT_CAPACITY = 1024;

    private final int capacity;
    private final long maxQueuedBytes;
    private final ReentrantLock lock = new ReentrantLock();
    private final Queue<QueuedEntry> queue;
    private long queuedBytes;
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicBoolean pushScheduled = new AtomicBoolean(false);
    private volatile Runnable pushListener;
    private volatile LongConsumer dropListener;

    private record QueuedEntry(String channel, byte[] payload, long bytes) {
    }

    public record Message(String channel, byte[] payload) {
        public Message {
            payload = payload.clone();
        }

        long estimatedBytes() {
            return (long) channel.length() + payload.length;
        }
    }

    public ConnectionSubscriber() {
        this(DEFAULT_CAPACITY, resolveDefaultMaxQueuedBytes());
    }

    public ConnectionSubscriber(int capacity) {
        this(capacity, resolveDefaultMaxQueuedBytes());
    }

    public ConnectionSubscriber(int capacity, long maxQueuedBytes) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity must be positive");
        }
        if (maxQueuedBytes <= 0L) {
            throw new IllegalArgumentException("maxQueuedBytes must be positive");
        }
        this.capacity = capacity;
        this.maxQueuedBytes = maxQueuedBytes;
        this.queue = new ArrayDeque<>(Math.min(capacity, 64));
    }

    static long resolveDefaultMaxQueuedBytes() {
        String raw = System.getProperty(SYSPROP_MAX_QUEUED_BYTES);
        if (raw == null || raw.isBlank()) {
            raw = System.getenv(ENV_MAX_QUEUED_BYTES);
        }
        if (raw != null && !raw.isBlank()) {
            try {
                long parsed = Long.parseLong(raw.trim());
                if (parsed >= 1024L) {
                    return parsed;
                }
            } catch (NumberFormatException ignored) {
                // 非法值安全回退默认
            }
        }
        return DEFAULT_MAX_QUEUED_BYTES;
    }

    public void setPushListener(Runnable pushListener) {
        this.pushListener = pushListener;
        if (pushListener == null) {
            pushScheduled.set(false);
        }
    }

    public void setDropListener(LongConsumer dropListener) {
        this.dropListener = dropListener;
    }

    public void clearPushScheduled() {
        pushScheduled.set(false);
    }

    public void schedulePushIfNeeded() {
        Runnable listener = pushListener;
        if (listener != null && pushScheduled.compareAndSet(false, true)) {
            listener.run();
        }
    }

    @Override
    public void onMessage(String channel, byte[] message) {
        if (channel == null || message == null) {
            return;
        }
        // v7.3.3 M2-P1-13：先在分配/克隆前做消息大小预算校验，超预算消息零拷贝直接丢弃
        long msgBytes = (long) channel.length() + message.length;
        if (msgBytes > maxQueuedBytes) {
            dropped.incrementAndGet();
            LongConsumer dl = dropListener;
            if (dl != null) {
                dl.accept(1L);
            }
            return;
        }
        enqueueMessage(new Message(channel, message));
    }

    /**
     * 供 {@link PubSubBroker} 扇出投递使用：由 broker 仅克隆一次不可变共享载荷，
     * 订阅者先检查预算再决定是否入队，彻底消除 N 订阅者 × 完整载荷的瞬时克隆放大（v7.3.3 M2-P1-13）。
     */
    boolean canAcceptBytes(long msgBytes) {
        return msgBytes <= maxQueuedBytes;
    }

    void onTrustedSharedMessage(String channel, byte[] sharedPayload) {
        long msgBytes = (long) channel.length() + sharedPayload.length;
        if (msgBytes > maxQueuedBytes) {
            dropped.incrementAndGet();
            LongConsumer dl = dropListener;
            if (dl != null) {
                dl.accept(1L);
            }
            return;
        }
        enqueueRaw(new QueuedEntry(channel, sharedPayload, msgBytes));
    }

    private void enqueueMessage(Message msg) {
        enqueueRaw(new QueuedEntry(msg.channel(), msg.payload(), msg.estimatedBytes()));
    }

    private void enqueueRaw(QueuedEntry entry) {
        long msgBytes = entry.bytes;
        long droppedNow = 0L;
        boolean enqueued = false;
        lock.lock();
        try {
            if (msgBytes > maxQueuedBytes) {
                dropped.incrementAndGet();
                droppedNow = 1L;
            } else {
                while (!queue.isEmpty()
                        && (queue.size() >= capacity || queuedBytes + msgBytes > maxQueuedBytes)) {
                    QueuedEntry evicted = queue.poll();
                    if (evicted != null) {
                        queuedBytes = Math.max(0L, queuedBytes - evicted.bytes);
                        dropped.incrementAndGet();
                        droppedNow++;
                    }
                }
                queue.offer(entry);
                queuedBytes += msgBytes;
                enqueued = true;
            }
        } finally {
            lock.unlock();
        }
        if (droppedNow > 0L) {
            LongConsumer dl = dropListener;
            if (dl != null) {
                dl.accept(droppedNow);
            }
        }
        if (enqueued) {
            schedulePushIfNeeded();
        }
    }

    public Message poll() {
        QueuedEntry entry;
        lock.lock();
        try {
            entry = queue.poll();
            if (entry != null) {
                queuedBytes = Math.max(0L, queuedBytes - entry.bytes);
            }
        } finally {
            lock.unlock();
        }
        return entry == null ? null : new Message(entry.channel, entry.payload);
    }

    public boolean isEmpty() {
        lock.lock();
        try {
            return queue.isEmpty();
        } finally {
            lock.unlock();
        }
    }

    public int size() {
        lock.lock();
        try {
            return queue.size();
        } finally {
            lock.unlock();
        }
    }

    public long queuedBytes() {
        lock.lock();
        try {
            return queuedBytes;
        } finally {
            lock.unlock();
        }
    }

    public long maxQueuedBytes() {
        return maxQueuedBytes;
    }

    public long dropped() {
        return dropped.get();
    }

    public void clear() {
        lock.lock();
        try {
            queue.clear();
            queuedBytes = 0L;
            dropped.set(0L);
            pushScheduled.set(false);
        } finally {
            lock.unlock();
        }
    }
}
