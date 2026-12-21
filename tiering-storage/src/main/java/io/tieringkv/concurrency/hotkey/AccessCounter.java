package io.tieringkv.concurrency.hotkey;

import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * HeavyKeeper 固定内存时间窗访问计数器（ADR-0396 / USENIX ATC'18）：
 * <ul>
 *   <li>以单一扁平 {@link AtomicLongArray}（默认 {@code 4 × 4096 = 16,384} 槽位 = {@code 128 KiB}）
 *       取代离散 {@code ConcurrentHashMap}，热路径零堆分配、零 GC 压力、彻底消除高基数扫描内存膨胀；</li>
 *   <li>每槽位紧凑封装 {@code (fp32 << 32) | (count32 & 0xFFFF_FFFFL)}，碰撞时按
 *       {@code b = 1.08} 指数衰减查找表对鼠流快速衰减、对象流（热键）近乎零衰减；</li>
 *   <li>跨时间窗通过 CAS 原子翻转 epoch 并顺写清零，{@link #reset(byte[])} 按 32 位指纹精确清槽。</li>
 * </ul>
 */
public final class AccessCounter {

    public static final int DEFAULT_MAX_ENTRIES = 100_000;
    private static final int DEFAULT_ROWS = 4;
    private static final int DEFAULT_WIDTH = 4096;
    private static final int DECAY_LUT_SIZE = 512;
    private static final double DECAY_BASE = 1.08;
    private static final int[] DECAY_THRESHOLD = buildDecayLut();

    private final int maxEntries;
    private final int rows;
    private final int width;
    private final int colMask;
    private final AtomicLongArray buckets;
    private final AtomicInteger occupiedBuckets = new AtomicInteger();
    private final AtomicLong activeWindow = new AtomicLong(Long.MIN_VALUE);

    public AccessCounter() {
        this(DEFAULT_MAX_ENTRIES);
    }

    public AccessCounter(int maxEntries) {
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("maxEntries must be positive");
        }
        this.maxEntries = maxEntries;
        int maxSlots = Math.min(maxEntries, DEFAULT_ROWS * DEFAULT_WIDTH);
        if (maxSlots >= DEFAULT_ROWS) {
            this.rows = DEFAULT_ROWS;
            this.width = Math.max(1, Integer.highestOneBit(maxSlots / DEFAULT_ROWS));
        } else {
            this.rows = maxSlots;
            this.width = 1;
        }
        this.colMask = this.width - 1;
        this.buckets = new AtomicLongArray(this.rows * this.width);
    }

    private static int[] buildDecayLut() {
        int[] lut = new int[DECAY_LUT_SIZE];
        lut[0] = 65_536;
        for (int c = 1; c < DECAY_LUT_SIZE; c++) {
            lut[c] = (int) Math.round(Math.pow(DECAY_BASE, -c) * 65_536.0);
        }
        return lut;
    }

    /** 记录访问并返回当前窗口估算计数（无锁、零堆分配）。 */
    public long record(byte[] key, long nowMillis, long windowMillis) {
        return record(key, nowMillis, windowMillis, 1);
    }

    /**
     * 按权重步长记录访问（Stage 3.5 / ADR-0406 P2）：配合 {@link HotKeyDetector} 高阈值 1/8 采样，
     * 单遍哈希计算 {@code (h1, fp)}，零堆分配。
     */
    public long record(byte[] key, long nowMillis, long windowMillis, int weight) {
        int step = Math.max(1, weight);
        long window = nowMillis / windowMillis;
        maybeAdvanceWindow(window);
        long h1 = hash1(key);
        int fp = fingerprintSinglePass(key, h1);
        int maxCount = 0;

        for (int r = 0; r < rows; r++) {
            int slot = slotFor(r, h1);
            for (int spin = 0; spin < 8; spin++) {
                long cur = buckets.get(slot);
                int curCnt = (int) cur;
                int curFp = (int) (cur >>> 32);
                if (curCnt == 0) {
                    if (buckets.compareAndSet(slot, 0L, pack(fp, step))) {
                        occupiedBuckets.incrementAndGet();
                        if (step > maxCount) {
                            maxCount = step;
                        }
                        break;
                    }
                    continue;
                }
                if (curFp == fp) {
                    int next = curCnt <= Integer.MAX_VALUE - step ? curCnt + step : Integer.MAX_VALUE;
                    if (buckets.compareAndSet(slot, cur, pack(fp, next))) {
                        if (next > maxCount) {
                            maxCount = next;
                        }
                        break;
                    }
                    continue;
                }
                // 碰撞：HeavyKeeper 指数衰减（大计数象流几乎不衰减，小计数鼠流快速让出槽位）
                if (curCnt < DECAY_LUT_SIZE) {
                    int threshold = DECAY_THRESHOLD[curCnt];
                    if (threshold > 0
                            && (ThreadLocalRandom.current().nextInt() & 0xFFFF) < threshold) {
                        int dec = curCnt - 1;
                        if (dec == 0) {
                            if (buckets.compareAndSet(slot, cur, pack(fp, step))) {
                                if (step > maxCount) {
                                    maxCount = step;
                                }
                                break;
                            }
                            continue;
                        }
                        if (buckets.compareAndSet(slot, cur, pack(curFp, dec))) {
                            break;
                        }
                        continue;
                    }
                }
                break;
            }
        }
        return maxCount == 0 ? step : maxCount;
    }

    private void maybeAdvanceWindow(long window) {
        long prev = activeWindow.get();
        if (window > prev && activeWindow.compareAndSet(prev, window)) {
            if (prev != Long.MIN_VALUE) {
                clearBuckets();
            }
        }
    }

    /** 当前活跃占槽数（严格受限于构造上限 {@code maxEntries}）。 */
    public int trackedSize() {
        int occupied = occupiedBuckets.get();
        if (occupied <= 0) {
            return 0;
        }
        return Math.min(maxEntries, occupied);
    }

    /** 估算数据结构占用的堆内存字节数（含扁平数组体，用于可观测与回归断言）。 */
    public long estimatedMemoryBytes() {
        return 64L + (long) buckets.length() * Long.BYTES;
    }

    public long count(byte[] key) {
        if (occupiedBuckets.get() <= 0) {
            return 0L;
        }
        long h1 = hash1(key);
        int fp = fingerprintSinglePass(key, h1);
        int maxCount = 0;
        for (int r = 0; r < rows; r++) {
            long cur = buckets.get(slotFor(r, h1));
            int curCnt = (int) cur;
            if (curCnt != 0 && (int) (cur >>> 32) == fp && curCnt > maxCount) {
                maxCount = curCnt;
            }
        }
        return maxCount;
    }

    /** 按 32 位指纹精确重置指定键的计数槽位，不误伤同桶其他键。 */
    public void reset(byte[] key) {
        if (occupiedBuckets.get() <= 0) {
            return;
        }
        long h1 = hash1(key);
        int fp = fingerprintSinglePass(key, h1);
        for (int r = 0; r < rows; r++) {
            int slot = slotFor(r, h1);
            long cur = buckets.get(slot);
            if ((int) cur != 0 && (int) (cur >>> 32) == fp) {
                if (buckets.compareAndSet(slot, cur, 0L)) {
                    decrementOccupied();
                }
            }
        }
    }

    /** 清空全部窗口计数槽位。 */
    public void clear() {
        clearBuckets();
    }

    private void clearBuckets() {
        int len = buckets.length();
        for (int i = 0; i < len; i++) {
            if (buckets.get(i) != 0L) {
                buckets.set(i, 0L);
            }
        }
        occupiedBuckets.set(0);
    }

    private void decrementOccupied() {
        while (true) {
            int cur = occupiedBuckets.get();
            if (cur <= 0 || occupiedBuckets.compareAndSet(cur, cur - 1)) {
                return;
            }
        }
    }

    private int slotFor(int row, long h1) {
        long mixed = mix64(h1 + (row + 1L) * 0x9E3779B97F4A7C15L);
        return row * width + ((int) mixed & colMask);
    }

    private static long pack(int fp, int count) {
        return (((long) fp) << 32) | (count & 0xFFFF_FFFFL);
    }

    private static int fingerprintSinglePass(byte[] key, long h1) {
        long h2 = mix64(h1 ^ 0x9E3779B97F4A7C15L ^ ((long) key.length * 0xBF58476D1CE4E5B9L));
        int fp = (int) (h2 ^ (h2 >>> 32));
        return fp == 0 ? 1 : fp;
    }

    private static long hash1(byte[] key) {
        long h = 0xCBF29CE484222325L;
        for (int i = 0; i < key.length; i++) {
            h ^= (key[i] & 0xFFL);
            h *= 0x100000001B3L;
        }
        return mix64(h ^ key.length);
    }

    private static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }
}
