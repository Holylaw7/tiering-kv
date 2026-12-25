package io.tieringkv.storage.wal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * M1-P1-04 (v7.3.2) Red test: EVERY_SEC 后台 flushQuietly() 在 writer 无脏写时无条件清 ENOSPC 锁存器。
 *
 * <p>缺陷链路：空分片上 rotate() 的 rotateIfNeeded(0) 触发 IOException 后，
 * WALShard.rotate() 1072-1075 行把异常锁存进 latchedBgError；此时 writer.dirty == false。
 * 下一轮定时 flushQuietly()（961-992 行）因 latchedBgError != null 通过 965 行入口；
 * 981 行 writer.force() 因 WALWriter.java 211-218 行 {@code if (!dirty) return;} 直接早退（零真实 I/O），
 * 982 行却无条件置 latchedBgError = null，错误地解除了 Fail-Closed 锁存。
 * 对照 NO 写路径 920-954 行只在 writer.forceForHealthCheck()（WALWriter.java 220-224）真实探测成功后才清锁存。
 *
 * <p>当前 v7.3.2 上稳定 Red：锁存被清空，hasLatchedBackgroundError() 变 false，后续 append 被静默接受。
 */
class M1P1_04_EverySecLatchRedTest {

    @TempDir
    Path tempDir;

    private static WALWriter writerOf(WALShard shard) throws Exception {
        Field field = WALShard.class.getDeclaredField("writer");
        field.setAccessible(true);
        return (WALWriter) field.get(shard);
    }

    @Test
    @Timeout(15)
    void everySecFlushQuietlyMustNotClearEnospcLatchWhenWriterHasNoDirtyData() throws Exception {
        Path walDir = tempDir.resolve("wal-everysec-rotate-enospc-latch");
        WALConfig cfg = new WALConfig(
                walDir, 4L << 20, WALConfig.FsyncPolicy.EVERY_SEC, 1, WALConfig.IoMode.NIO, false);
        AtomicBoolean injectEnospc = new AtomicBoolean(true);
        WALShard shard = new WALShard(0, cfg);
        try {
            shard.setDiskIoHook(op -> {
                if (injectEnospc.get()) {
                    throw new IOException("injected ENOSPC on " + op);
                }
            });

            // 1) 空分片没有任何 stage/pending/dirty 数据：rotate() -> rotateIfNeeded(0) -> hook 抛 IOException。
            assertThatThrownBy(shard::rotate)
                    .as("rotate() on an empty EVERY_SEC shard must surface the injected rotate ENOSPC")
                    .isInstanceOf(WalWriteException.class)
                    .hasRootCauseMessage("injected ENOSPC on rotate");

            WALWriter writer = writerOf(shard);
            assertThat(writer.hasPendingWrites())
                    .as("precondition: the failed rotate happened with no dirty WALWriter write (force is a no-op)")
                    .isFalse();
            assertThat(shard.hasLatchedBackgroundError())
                    .as("precondition: the rotate IOException must latch the Fail-Closed background error")
                    .isTrue();

            // 2) 下一轮 EVERY_SEC 定时 flushQuietly()：dirty=false 且无 pending 数据。
            //    writer.force() 在 dirty=false 时零 I/O 早退，因此不得清掉锁存。
            shard.flushQuietly();

            assertThat(shard.hasLatchedBackgroundError())
                    .as("flushQuietly() must NOT clear the ENOSPC latch via an empty no-op WALWriter.force(); "
                            + "no real write or health-probe I/O succeeded")
                    .isTrue();

            // 3) Fail-Closed 必须继续生效：后续前台 append 必须被拒绝，而不是被静默接受。
            byte[] key = "m1p1-04-latched-key".getBytes(StandardCharsets.UTF_8);
            byte[] value = "m1p1-04-latched-value".getBytes(StandardCharsets.UTF_8);
            assertThatThrownBy(() -> shard.append(WALEntry.put(System.currentTimeMillis(), key, value, -1L, 1L)))
                    .as("a latched EVERY_SEC ENOSPC must keep rejecting foreground appends (Fail-Closed)")
                    .isInstanceOf(WalWriteException.class);
        } finally {
            injectEnospc.set(false);
            try {
                shard.close();
            } catch (Exception ignored) {
                // best-effort cleanup for the @TempDir shard
            }
        }
    }
}
