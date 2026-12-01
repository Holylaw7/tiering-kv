package io.tieringkv.storage.archive;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;

/**
 * 对象存储最小公共语义的不可变归档抽象（ADR-0377）：
 * 仅提供 Put-Once 不可变对象读写与前缀列举，严禁原地追加、字节随机写或目录原子重命名；
 * K3-2 先以本地盘实现跑通闭环，K3-3 接入 S3（RustFS/MinIO）零接口返工。
 */
public interface ArchiveStore extends AutoCloseable {

    /**
     * 幂等写入不可变对象：同 key 已存在且 SHA-256 一致直接成功返回；内容不一致抛 {@link ArchiveConflictException}。
     */
    void putObject(String key, InputStream content, long contentLength, String expectedSha256) throws IOException;

    /** 流式打开不可变对象；不存在抛 {@link java.nio.file.NoSuchFileException}。 */
    InputStream openObject(String key) throws IOException;

    /** 检查对象是否已完整提交（对应 S3 HeadObject）。 */
    boolean exists(String key) throws IOException;

    /** 按前缀字典序列举已提交对象键（POSIX {@code /} 分隔，对应 S3 ListObjectsV2）。 */
    List<String> listKeys(String prefix) throws IOException;

    /** 幂等删除对象（不存在视为成功）。 */
    void deleteObject(String key) throws IOException;

    @Override
    default void close() throws IOException {
    }
}
