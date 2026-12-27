package io.tieringkv.agentmemory.api;

/** 单条情景记忆事件（来自底层分桶 Stream 条目）。 */
public record SessionEvent(String eventId, long timestampMillis, String payloadJson) {
}
