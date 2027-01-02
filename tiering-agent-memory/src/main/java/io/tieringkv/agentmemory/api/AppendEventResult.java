package io.tieringkv.agentmemory.api;

/** 分桶情景记忆追加结果。 */
public record AppendEventResult(String eventId, long bucket, String cursor) {
}
