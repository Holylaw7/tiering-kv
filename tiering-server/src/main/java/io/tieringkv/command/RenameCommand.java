package io.tieringkv.command;

import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespSimpleString;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.storage.AtomicStringOps;
import io.tieringkv.storage.StorageEngine;

import java.util.Arrays;
import java.util.List;

/**
 * RENAME key newkey（ADR-0404 B2-P1-10）：
 * 通过 {@link AtomicStringOps#rename(byte[], byte[])} 在统一键条带升序锁内原子迁移原始字节与剩余 TTL，
 * 严防跨分片 AB-BA 死锁并无损兼容全部类型（含 TK\x00 转义字符串与复合结构）。
 */
public final class RenameCommand implements Command {

    @Override
    public String name() {
        return "rename";
    }

    @Override
    public RespValue execute(List<byte[]> args, StorageEngine storage) {
        if (args.size() != 2) {
            return RespError.wrongArity(name());
        }
        byte[] oldKey = args.get(0);
        byte[] newKey = args.get(1);
        if (Arrays.equals(oldKey, newKey)) {
            return storage.exists(oldKey)
                    ? new RespSimpleString("OK")
                    : new RespError("ERR no such key");
        }
        if (storage instanceof AtomicStringOps atomic) {
            return atomic.rename(oldKey, newKey)
                    ? new RespSimpleString("OK")
                    : new RespError("ERR no such key");
        }
        byte[] raw = storage.get(oldKey);
        if (raw == null) {
            return new RespError("ERR no such key");
        }
        storage.put(newKey, raw);
        storage.delete(oldKey);
        return new RespSimpleString("OK");
    }
}
