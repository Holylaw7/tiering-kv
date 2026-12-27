"""Thin conceptual LangGraph BaseStore-shaped adapter over AgentMemoryClient (MVP-1).

Maps LangGraph's namespace tuple (agent_id[, session_id]) onto Tiering-KV
HTTP/JSON records without taking a hard dependency on langgraph.
"""
from __future__ import annotations

import json
from typing import Any, Mapping, Sequence

from .client import AgentMemoryClient


class TieringLangGraphStoreAdapter:
    """Duck-typed BaseStore mapping (put / get / delete / search)."""

    def __init__(self, client: AgentMemoryClient, *, default_kind: str = "semantic") -> None:
        self._client = client
        self._default_kind = default_kind

    @staticmethod
    def _parse_namespace(namespace: Sequence[str]) -> tuple[str, str | None]:
        if not namespace or not namespace[0]:
            raise ValueError("namespace must contain at least (agent_id,)")
        if len(namespace) > 2:
            raise ValueError(
                "TieringLangGraphStoreAdapter MVP-1 supports at most 2-level namespace "
                "(agent_id[, session_id]); got %d levels" % len(namespace)
            )
        agent_id = str(namespace[0])
        session_id = str(namespace[1]) if len(namespace) == 2 and namespace[1] else None
        return agent_id, session_id

    def put(
        self,
        namespace: Sequence[str],
        key: str,
        value: Mapping[str, Any],
        *,
        embedding: Sequence[float] | None = None,
        ttl_ms: int | None = None,
    ) -> dict[str, Any]:
        agent_id, session_id = self._parse_namespace(namespace)
        text = str(value["text"]) if "text" in value else json.dumps(value, ensure_ascii=False, separators=(",", ":"))
        kind = str(value.get("kind", self._default_kind))
        importance = float(value.get("importance", 0.0))
        raw_meta = value.get("metadata") or {}
        metadata = {str(k): str(v) for k, v in raw_meta.items()} if isinstance(raw_meta, Mapping) else {}
        return self._client.put_record(
            agent_id=agent_id,
            session_id=session_id,
            record_id=key,
            kind=kind,
            text=text,
            embedding=embedding,
            metadata=metadata,
            importance=importance,
            ttl_ms=ttl_ms,
        )

    def get(
        self,
        namespace: Sequence[str],
        key: str,
        *,
        touch_ttl_ms: int | None = None,
    ) -> dict[str, Any] | None:
        agent_id, session_id = self._parse_namespace(namespace)
        return self._client.get_record(key, agent_id=agent_id, session_id=session_id, touch_ttl_ms=touch_ttl_ms)

    def delete(self, namespace: Sequence[str], key: str) -> bool:
        agent_id, session_id = self._parse_namespace(namespace)
        return self._client.delete_record(key, agent_id=agent_id, session_id=session_id)

    def search(
        self,
        namespace_prefix: Sequence[str],
        *,
        query_embedding: Sequence[float] | None = None,
        query: str | None = None,
        limit: int = 5,
    ) -> list[dict[str, Any]]:
        agent_id, session_id = self._parse_namespace(namespace_prefix)
        resp = self._client.search(
            agent_id=agent_id,
            session_id=session_id,
            query_embedding=query_embedding,
            query_text=query,
            top_k=limit,
        )
        return list(resp.get("items", []))
