package io.tieringkv.agentmemory.api;

import java.util.Objects;
import java.util.regex.Pattern;

/** 记忆记录逻辑主键（namespace + record id）。 */
public record MemoryKey(MemoryScope scope, String id) {

    public static final Pattern RECORD_ID_PATTERN = Pattern.compile("[A-Za-z0-9._:-]{1,128}");

    public MemoryKey {
        Objects.requireNonNull(scope, "scope required");
        validateRecordId(id);
    }

    public static void validateRecordId(String id) {
        if (id == null || !RECORD_ID_PATTERN.matcher(id).matches()) {
            throw new IllegalArgumentException("id must match [A-Za-z0-9._:-]{1,128}");
        }
    }
}
