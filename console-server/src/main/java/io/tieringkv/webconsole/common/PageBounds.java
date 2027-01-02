package io.tieringkv.webconsole.common;

import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;

/**
 * JPA 分页参数安全钳制工具：防止 {@code Integer.MIN_VALUE - 1} 下溢与
 * {@code (page - 1) * size > Integer.MAX_VALUE} 在 Hibernate {@code setFirstResult} 中抛 500。
 */
public final class PageBounds {

    public static final int MAX_PAGE_SIZE = 200;

    private PageBounds() {
    }

    public static int safePage(int page) {
        return Math.max(1, page);
    }

    public static int safeSize(int size) {
        return Math.min(MAX_PAGE_SIZE, Math.max(1, size));
    }

    /** 判断 1-based 页码对应偏移量是否超出 JPA int 上界。 */
    public static boolean isOffsetOverflow(int page, int size) {
        int sPage = safePage(page);
        int sSize = safeSize(size);
        return (long) (sPage - 1) * (long) sSize > Integer.MAX_VALUE;
    }

    public static PageRequest of(int page, int size) {
        return PageRequest.of(safePage(page) - 1, safeSize(size));
    }

    public static PageRequest of(int page, int size, Sort sort) {
        return PageRequest.of(safePage(page) - 1, safeSize(size), sort);
    }
}
