package io.tieringkv.storage.archive;

import java.io.IOException;

/**
 * 不可变归档对象内容冲突异常（ADR-0377）：同 key 对象已存在但 SHA-256 与待写内容不一致时抛出，防止静默篡改。
 */
public final class ArchiveConflictException extends IOException {

    public ArchiveConflictException(String message) {
        super(message);
    }
}
