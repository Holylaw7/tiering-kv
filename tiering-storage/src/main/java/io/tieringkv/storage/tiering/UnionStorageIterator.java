package io.tieringkv.storage.tiering;

import io.tieringkv.storage.StorageIterator;
import io.tieringkv.storage.memory.KeyValueEntry;

import java.util.Arrays;
import java.util.NoSuchElementException;
import java.util.function.Predicate;

/**
 * 热层 + 冷层的归并迭代器（TD-086 + v6.5.2 P1-05）。
 *
 * <p>两层都按 key 的无符号字典序有序；同键时**热层优先**（热层更新），
 * 冷层的旧版本被丢弃；同时过滤热层墓碑及被热层墓碑遮蔽的冷层键，防止崩溃窗口期旧冷值经
 * {@code SCAN} / 向量重建复活。冷层迭代器已过滤冷层墓碑与过期条目。
 */
final class UnionStorageIterator implements StorageIterator {

    private final StorageIterator hot;
    private final StorageIterator cold;
    private final Predicate<byte[]> hotTombstoneCheck;
    private KeyValueEntry nextHot;
    private KeyValueEntry nextCold;

    UnionStorageIterator(StorageIterator hot, StorageIterator cold) {
        this(hot, cold, key -> false);
    }

    UnionStorageIterator(StorageIterator hot, StorageIterator cold, Predicate<byte[]> hotTombstoneCheck) {
        this.hot = hot;
        this.cold = cold;
        this.hotTombstoneCheck = hotTombstoneCheck == null ? key -> false : hotTombstoneCheck;
        advanceHot();
        advanceCold();
    }

    private void advanceHot() {
        while (hot.hasNext()) {
            KeyValueEntry candidate = hot.next();
            if (candidate != null && !candidate.deleted()) {
                nextHot = candidate;
                return;
            }
        }
        nextHot = null;
    }

    private void advanceCold() {
        while (cold.hasNext()) {
            KeyValueEntry candidate = cold.next();
            if (candidate != null && !candidate.deleted() && !hotTombstoneCheck.test(candidate.key())) {
                nextCold = candidate;
                return;
            }
        }
        nextCold = null;
    }

    @Override
    public boolean hasNext() {
        return nextHot != null || nextCold != null;
    }

    @Override
    public KeyValueEntry next() {
        if (!hasNext()) {
            throw new NoSuchElementException("iterator exhausted");
        }
        if (nextHot == null) {
            KeyValueEntry result = nextCold;
            advanceCold();
            return result;
        }
        if (nextCold == null) {
            KeyValueEntry result = nextHot;
            advanceHot();
            return result;
        }
        int cmp = Arrays.compareUnsigned(nextHot.key(), nextCold.key());
        if (cmp < 0) {
            KeyValueEntry result = nextHot;
            advanceHot();
            return result;
        }
        if (cmp > 0) {
            KeyValueEntry result = nextCold;
            advanceCold();
            return result;
        }
        // 同键：热层优先，冷层旧值跳过
        KeyValueEntry result = nextHot;
        advanceHot();
        advanceCold();
        return result;
    }

    @Override
    public void close() {
        hot.close();
        cold.close();
    }
}
