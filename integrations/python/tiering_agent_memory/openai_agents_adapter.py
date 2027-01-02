"""Thin conceptual OpenAI Agents SDK Session-protocol adapter (MVP-1).

Maps session history (get_items / add_items) to bucketed Episodic events
while exposing semantic recall as an explicit helper method.
"""
from __future__ import annotations

import json
from typing import Any, Sequence

from .client import AgentMemoryClient


class TieringOpenAIAgentsSessionAdapter:
    """Duck-typed Session protocol mapping (get_items / add_items / recall)."""

    def __init__(self, client: AgentMemoryClient, *, agent_id: str, session_id: str) -> None:
        self._client = client
        self.agent_id = agent_id
        self.session_id = session_id

    def add_items(self, items: Sequence[Any]) -> list[dict[str, Any]]:
        results: list[dict[str, Any]] = []
        for item in items:
            results.append(
                self._client.append_event(
                    agent_id=self.agent_id,
                    session_id=self.session_id,
                    event=item,
                )
            )
        return results

    def get_items_page(self, *, limit: int = 50, after_id: str | None = None) -> dict[str, Any]:
        """Return decoded items along with pagination cursor and truncation metadata."""
        page = self._client.recent_events(
            agent_id=self.agent_id,
            session_id=self.session_id,
            after_id=after_id,
            limit=limit,
        )
        decoded: list[Any] = []
        for row in page.get("items") or []:
            raw_event = row.get("event", "{}")
            try:
                decoded.append(json.loads(raw_event))
            except (TypeError, json.JSONDecodeError):
                decoded.append(raw_event)
        return {
            "items": decoded,
            "cursor": page.get("cursor"),
            "truncated": bool(page.get("truncated", False)),
        }

    def get_items(self, *, limit: int = 50, after_id: str | None = None) -> list[Any]:
        return list(self.get_items_page(limit=limit, after_id=after_id)["items"])

    def recall(
        self,
        *,
        query_embedding: Sequence[float] | None = None,
        query_text: str | None = None,
        top_k: int = 5,
        cross_session: bool = True,
        since_ms: int | None = None,
        slot_key: str | None = None,
        include_superseded: bool = False,
        explain: bool = False,
        max_context_bytes: int | None = None,
    ) -> dict[str, Any]:
        return self._client.search(
            agent_id=self.agent_id,
            session_id=None if cross_session else self.session_id,
            query_embedding=query_embedding,
            query_text=query_text,
            top_k=top_k,
            since_ms=since_ms,
            slot_key=slot_key,
            include_superseded=include_superseded,
            explain=explain,
            max_context_bytes=max_context_bytes,
        )
