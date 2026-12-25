package io.tieringkv.storage;

/**
 * 无溢出过期时间与截止时间计算工具（v7.3.3 M2-P0-04）。
 *
 * <p>统一消除 {@code expireAtMillis - now} 在极小负时间戳（如 {@code Long.MIN_VALUE}）下
 * 发生有符号 64 位整数下溢回绕为大正数 TTL 的缺陷。
 */
public final class ExpirationMath {

    private ExpirationMath() {
    }

    /** 判断绝对过期时间戳在当前时刻是否已到期（含相等与任意过去/负时间戳）。 */
    public static boolean isExpired(long expireAtMillis, long nowMillis) {
        return expireAtMillis <= nowMillis;
    }

    /**
     * 计算距离 {@code expireAtMillis} 的剩余毫秒数；若已过期返回 {@code 0L}，
     * 若差值超过 {@link Long#MAX_VALUE} 则饱和返回 {@link Long#MAX_VALUE}，永不下溢或回绕。
     */
    public static long remainingMillis(long expireAtMillis, long nowMillis) {
        if (expireAtMillis <= nowMillis) {
            return 0L;
        }
        long diff = expireAtMillis - nowMillis;
        return diff <= 0L ? Long.MAX_VALUE : diff;
    }

    /** 计算饱和截止时间戳（防 {@code nowMillis + timeoutMillis} 正向溢出回绕）。 */
    public static long saturatingDeadline(long nowMillis, long timeoutMillis) {
        if (timeoutMillis <= 0L) {
            return nowMillis;
        }
        if (nowMillis > Long.MAX_VALUE - timeoutMillis) {
            return Long.MAX_VALUE;
        }
        return nowMillis + timeoutMillis;
    }
}
