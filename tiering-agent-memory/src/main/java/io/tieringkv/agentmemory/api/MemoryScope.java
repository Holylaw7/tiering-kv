package io.tieringkv.agentmemory.api;

/**
 * 记忆作用域：{@code tenantId} 与 {@code agentId} 必填构成物理 namespace；
 * {@code sessionId} 可为 {@code null}（语义/画像跨会话记忆）。
 */
public record MemoryScope(String tenantId, String agentId, String sessionId) {

    public static final int MAX_ID_LENGTH = 128;

    public MemoryScope {
        validateRequired(tenantId, "tenant_id");
        validateRequired(agentId, "agent_id");
        if (sessionId != null) {
            if (sessionId.length() > MAX_ID_LENGTH) {
                throw new IllegalArgumentException("session_id must be at most " + MAX_ID_LENGTH + " characters");
            }
            rejectControlChars(sessionId, "session_id");
        }
    }

    public static MemoryScope namespace(String tenantId, String agentId) {
        return new MemoryScope(tenantId, agentId, null);
    }

    /** 规范化 namespace 键（使用 NUL 分隔防拼接歧义）。 */
    public String namespaceId() {
        return tenantId + "\0" + agentId;
    }

    public MemoryScope withoutSession() {
        return sessionId == null ? this : new MemoryScope(tenantId, agentId, null);
    }

    private static void validateRequired(String value, String field) {
        if (value == null || value.isEmpty() || value.length() > MAX_ID_LENGTH) {
            throw new IllegalArgumentException(
                    field + " must be a non-empty string of at most " + MAX_ID_LENGTH + " characters");
        }
        rejectControlChars(value, field);
    }

    private static void rejectControlChars(String value, String field) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                throw new IllegalArgumentException(field + " must not contain control characters");
            }
        }
    }
}
