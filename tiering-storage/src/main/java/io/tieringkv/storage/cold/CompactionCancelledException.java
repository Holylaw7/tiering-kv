package io.tieringkv.storage.cold;

import java.io.IOException;

/**
 * 后台 Compaction 因停机或线程中断被取消时抛出的受检异常（Wave 11D / ADR-0402）。
 *
 * <p>继承 {@link IOException}，确保穿过 {@link SSTableWriter} 时触发 {@code try-with-resources}
 * 的 {@link SSTableWriter#close()} 自动删除未完成 {@code .sst} 半成品文件，且由
 * {@link ColdStorageEngine} 捕获后安静退出不污染错误日志。
 */
public final class CompactionCancelledException extends IOException {

    private static final long serialVersionUID = 1L;

    public CompactionCancelledException(String message) {
        super(message);
    }

    public CompactionCancelledException(String message, Throwable cause) {
        super(message, cause);
    }
}
