package io.tieringkv.agentmemory.codec;

/** K1 二进制记录载荷损坏、截断、魔数/版本非法或 CRC32C 校验失败异常。 */
public final class CorruptRecordException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public CorruptRecordException(String message) {
        super(message);
    }

    public CorruptRecordException(String message, Throwable cause) {
        super(message, cause);
    }
}
