package io.tieringkv.storage.archive;

import java.io.IOException;
import java.io.InputStream;

/**
 * 限制读取字节上限的流包装器，用于 WAL 剥离预分配全零尾区后的零堆拷贝流式上传。
 */
final class BoundedFileInputStream extends InputStream {

    private final InputStream delegate;
    private long remaining;

    BoundedFileInputStream(InputStream delegate, long limit) {
        this.delegate = delegate;
        this.remaining = Math.max(0L, limit);
    }

    @Override
    public int read() throws IOException {
        if (remaining <= 0L) {
            return -1;
        }
        int b = delegate.read();
        if (b != -1) {
            remaining--;
        }
        return b;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        if (remaining <= 0L) {
            return -1;
        }
        int toRead = (int) Math.min(len, remaining);
        int n = delegate.read(b, off, toRead);
        if (n > 0) {
            remaining -= n;
        }
        return n;
    }

    @Override
    public void close() throws IOException {
        delegate.close();
    }
}
