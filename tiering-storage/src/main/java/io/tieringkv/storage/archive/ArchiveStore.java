package io.tieringkv.storage.archive;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 对象存储最小公共语义的不可变归档抽象（ADR-0377 / ADR-0378）：
 * 仅提供 Put-Once 不可变对象读写与前缀列举，严禁原地追加、字节随机写或目录原子重命名；
 * 支持本地盘与纯 JDK 21 {@link S3ArchiveStore} 双后端，并提供文件流式上传接口避免大文件 OOM。
 */
public interface ArchiveStore extends AutoCloseable {

    /**
     * 幂等写入不可变对象：同 key 已存在且 SHA-256 一致直接成功返回；内容不一致抛 {@link ArchiveConflictException}。
     */
    void putObject(String key, InputStream content, long contentLength, String expectedSha256) throws IOException;

    /**
     * 流式上传整文件（避免大文件如 {@code .sst} / {@code checkpoint.bin} 读入堆内存，并在 S3 后端天然支持重试）。
     */
    default void putFile(String key, Path file, String expectedSha256) throws IOException {
        long size = Files.size(file);
        try (InputStream in = Files.newInputStream(file)) {
            putObject(key, in, size, expectedSha256);
        }
    }

    /**
     * 流式上传文件前缀切片 {@code [0, length)}（用于剥离 WAL 预分配全零尾区后的零拷贝流式上传）。
     */
    default void putFileSlice(String key, Path file, long length, String expectedSha256) throws IOException {
        if (length == Files.size(file)) {
            putFile(key, file, expectedSha256);
            return;
        }
        try (InputStream in = new BoundedFileInputStream(Files.newInputStream(file), length)) {
            putObject(key, in, length, expectedSha256);
        }
    }

    /** 流式打开不可变对象；不存在抛 {@link java.nio.file.NoSuchFileException}。 */
    InputStream openObject(String key) throws IOException;

    /** 检查对象是否已完整提交（对应 S3 HeadObject）。 */
    boolean exists(String key) throws IOException;

    /** 按前缀字典序列举已提交对象键（POSIX {@code /} 分隔，对应 S3 ListObjectsV2）。 */
    List<String> listKeys(String prefix) throws IOException;

    /** 幂等删除对象（不存在视为成功）。 */
    void deleteObject(String key) throws IOException;

    /** 归档后端类型标识（如 {@code local} / {@code s3}，用于观测与审计）。 */
    default String backendType() {
        return "custom";
    }

    /** 脱敏归档位置描述（严禁包含任何密钥或敏感凭据）。 */
    default String locationDescription() {
        return "";
    }

    @Override
    default void close() throws IOException {
    }
}
