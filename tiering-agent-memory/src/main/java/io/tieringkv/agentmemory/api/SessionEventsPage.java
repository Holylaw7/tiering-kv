package io.tieringkv.agentmemory.api;

import java.util.List;

/** 分桶情景记忆倒序/游标拉取页。 */
public record SessionEventsPage(List<SessionEvent> items, String cursor, boolean truncated) {

    public SessionEventsPage {
        items = items == null ? List.of() : List.copyOf(items);
    }
}
