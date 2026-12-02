package io.tieringkv.execution;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/** Wave D2 P1-11 证伪测试：验证 ShardWorker 捕获 InterruptedException 时正确恢复中断标志并退出。 */
class WaveD2ShardWorkerTest {

    @Test
    void p1_11_shardWorkerRestoresInterruptFlagAndExitsWhenInterrupted() throws Exception {
        ShardQueue queue = new ShardQueue();
        AtomicBoolean closed = new AtomicBoolean(false);
        ShardWorker worker = new ShardWorker(0, queue, closed, 16);
        AtomicBoolean interruptedPreserved = new AtomicBoolean(false);

        Thread t = new Thread(() -> {
            worker.run();
            interruptedPreserved.set(Thread.currentThread().isInterrupted());
        }, "test-shard-worker-interrupt");
        t.start();
        Thread.sleep(30);
        t.interrupt();
        t.join(2000);

        assertThat(t.isAlive()).isFalse();
        assertThat(interruptedPreserved.get()).isTrue();
    }
}
