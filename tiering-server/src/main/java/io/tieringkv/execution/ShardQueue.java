package io.tieringkv.execution;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Collection;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/**
 * 纯标准 JDK 25 无锁 MPSC 分片任务队列（ADR-0023 / Stage 3.5 ADR-0406 P2）：
 * <ul>
 *   <li>基于 Vyukov 无锁 MPSC 链队列 + {@link VarHandle}，零第三方依赖、零 Netty 内部类耦合、
 *       零 {@code ReentrantLock}/{@code AQS$ConditionNode} 分配；</li>
 *   <li>严格保留多生产者单消费者 FIFO 语义（含同生产者顺序保序），出队后清空已消费节点引用防 GC 滞留；</li>
 *   <li>消费者休眠采用 Dekker 全内存屏障 {@code ACTIVE/PARKED} 状态机（{@link VarHandle#fullFence()} +
 *       双检 {@code head.next != null || tail != head}），数学级杜绝 lost wakeup 与空闲 CPU 忙等；</li>
 *   <li>兼容 {@link #poll(long)} 的 {@link InterruptedException} 契约（护航 {@code WaveD2ShardWorkerTest}）。</li>
 * </ul>
 */
public final class ShardQueue {

    private static final int ACTIVE = 0;
    private static final int PARKED = 1;
    /** P=1 低并发微秒级乒乓吸收短自旋上限；单核（1C）禁用自旋防抢占唯一核心，队列真为空后转入 LockSupport.parkNanos。 */
    private static final int POLL_SPIN_ITERS =
            Runtime.getRuntime().availableProcessors() <= 1 ? 0 : 32;

    private static final VarHandle TAIL;
    private static final VarHandle NODE_NEXT;
    private static final VarHandle WAITER_STATE;

    static {
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            TAIL = lookup.findVarHandle(ShardQueue.class, "tail", Node.class);
            NODE_NEXT = lookup.findVarHandle(Node.class, "next", Node.class);
            WAITER_STATE = lookup.findVarHandle(ShardQueue.class, "waiterState", int.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private Node head;
    private volatile Node tail;
    private volatile int waiterState = ACTIVE;
    private volatile Thread consumerThread;
    private volatile boolean closed;
    private final AtomicInteger size = new AtomicInteger();

    public ShardQueue() {
        Node stub = new Node(null);
        this.head = stub;
        this.tail = stub;
    }

    public boolean offer(Runnable task) {
        Objects.requireNonNull(task, "task");
        Node node = new Node(task);
        // P1: 原子 XCHG（全屏障）挂接新尾节点，确定全局全序
        Node prev = (Node) TAIL.getAndSet(this, node);
        // P2: Release 发布链接，确保消费者可见 node.task
        NODE_NEXT.setRelease(prev, node);
        // P3: 原子 RMW（全屏障）递增近似深度，确保 P1/P2 严格发生在 P4 读 waiterState 之前
        size.incrementAndGet();
        // P4: 仅当消费者确实处于 PARKED 态且抢赢 CAS 时才执行 unpark，消除热路径冗余唤醒
        if (waiterState == PARKED && WAITER_STATE.compareAndSet(this, PARKED, ACTIVE)) {
            Thread consumer = consumerThread;
            if (consumer != null) {
                LockSupport.unpark(consumer);
            }
        }
        return true;
    }

    public Runnable poll(long timeoutMillis) throws InterruptedException {
        if (Thread.interrupted()) {
            throw new InterruptedException();
        }
        Runnable task = pollFast();
        if (task != null) {
            return task;
        }
        for (int spin = 0; spin < POLL_SPIN_ITERS; spin++) {
            task = pollFast();
            if (task != null) {
                return task;
            }
            Thread.onSpinWait();
        }
        if (timeoutMillis <= 0L) {
            return pollWaitingForInFlight();
        }
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        // C1: 先发布消费者线程引用（volatile），确保后续看到 PARKED 的生产者必可见非空 consumerThread
        consumerThread = Thread.currentThread();
        while (true) {
            if (Thread.interrupted()) {
                WAITER_STATE.setVolatile(this, ACTIVE);
                throw new InterruptedException();
            }
            task = pollWaitingForInFlight();
            if (task != null) {
                return task;
            }
            long remaining = deadlineNanos - System.nanoTime();
            if (remaining <= 0L) {
                return null;
            }
            // C2: 发布 PARKED 态并执行显式 fullFence（Dekker 对偶屏障）
            WAITER_STATE.setVolatile(this, PARKED);
            VarHandle.fullFence();
            // C3: 屏障后双检 head.next 与 tail != head（吸收在途生产者间隙），杜绝任何 lost wakeup
            if (hasPendingOrInFlight()) {
                WAITER_STATE.setVolatile(this, ACTIVE);
                continue;
            }
            if (closed) {
                WAITER_STATE.setVolatile(this, ACTIVE);
                return null;
            }
            // C4: 真正空闲进入内核休眠，零 CPU 忙等；若生产者在此前已 unpark 则直接消费 permit 返回
            LockSupport.parkNanos(remaining);
            WAITER_STATE.setVolatile(this, ACTIVE);
            if (closed) {
                return pollWaitingForInFlight();
            }
        }
    }

    /** 批量排空最多 maxElements 个任务，单消费者无锁遍历，减少高并发下锁获取与线程唤醒次数。 */
    public int drainTo(Collection<? super Runnable> target, int maxElements) {
        Objects.requireNonNull(target, "target");
        if (maxElements <= 0) {
            return 0;
        }
        int drained = 0;
        while (drained < maxElements) {
            Runnable task = pollFast();
            if (task == null) {
                break;
            }
            target.add(task);
            drained++;
        }
        return drained;
    }

    public int size() {
        return Math.max(0, size.get());
    }

    /** 温和唤醒休眠中的消费者线程（无 interrupt，避免优雅停机提前打断在途 FileChannel 写入）。 */
    public void close() {
        closed = true;
        VarHandle.fullFence();
        Thread consumer = consumerThread;
        if (consumer != null) {
            LockSupport.unpark(consumer);
        }
    }

    private boolean hasPendingOrInFlight() {
        Node h = head;
        return NODE_NEXT.getAcquire(h) != null || TAIL.getVolatile(this) != h;
    }

    private Runnable pollFast() {
        Node h = head;
        Node next = (Node) NODE_NEXT.getAcquire(h);
        if (next == null) {
            return null;
        }
        return consumeNext(h, next);
    }

    /** 若存在已 XCHG tail 但尚未完成 prev.next 赋值的在途生产者，短等待其完成链接而不误判为空。 */
    private Runnable pollWaitingForInFlight() {
        Node h = head;
        Node next = (Node) NODE_NEXT.getAcquire(h);
        if (next != null) {
            return consumeNext(h, next);
        }
        if (TAIL.getVolatile(this) == h) {
            return null;
        }
        int spins = 0;
        while ((next = (Node) NODE_NEXT.getAcquire(h)) == null) {
            if (++spins < 64) {
                Thread.onSpinWait();
            } else {
                Thread.yield();
            }
        }
        return consumeNext(h, next);
    }

    private Runnable consumeNext(Node oldHead, Node next) {
        Runnable task = next.task;
        next.task = null;
        // 断开旧哑节点链接，避免老年代跨代引用滞留
        NODE_NEXT.setRelease(oldHead, null);
        head = next;
        size.decrementAndGet();
        return task;
    }

    private static final class Node {
        Runnable task;
        @SuppressWarnings("unused")
        volatile Node next;

        Node(Runnable task) {
            this.task = task;
        }
    }
}
