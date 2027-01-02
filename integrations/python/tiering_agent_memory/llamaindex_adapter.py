"""Thin conceptual LlamaIndex memory-block adapter over AgentMemoryClient (MVP-1).

Formats retrieved hits with explicit untrusted-data framing to prevent
prompt injection when callers assemble model context.
"""
from __future__ import annotations

from typing import Any, Mapping, Sequence

from .client import AgentMemoryClient


class TieringLlamaIndexMemoryAdapter:
    """Thin memory-block helper for storing and recalling untrusted memory snippets."""

    def __init__(self, client: AgentMemoryClient, *, agent_id: str) -> None:
        self._client = client
        self.agent_id = agent_id

    def put_memory(
        self,
        text: str,
        *,
        embedding: Sequence[float] | None = None,
        kind: str = "semantic",
        session_id: str | None = None,
        metadata: Mapping[str, str] | None = None,
        importance: float = 0.5,
        ttl_ms: int | None = None,
        slot_key: str | None = None,
        supersedes_id: str | None = None,
    ) -> dict[str, Any]:
        return self._client.put_record(
            agent_id=self.agent_id,
            session_id=session_id,
            kind=kind,
            text=text,
            embedding=embedding,
            metadata=metadata,
            importance=importance,
            ttl_ms=ttl_ms,
            slot_key=slot_key,
            supersedes_id=supersedes_id,
        )

    def retrieve_untrusted_context(
        self,
        *,
        query_embedding: Sequence[float] | None = None,
        query_text: str | None = None,
        top_k: int = 5,
        session_id: str | None = None,
        since_ms: int | None = None,
        slot_key: str | None = None,
        include_superseded: bool = False,
        explain: bool = False,
        max_context_bytes: int | None = None,
    ) -> dict[str, Any]:
        result = self._client.search(
            agent_id=self.agent_id,
            session_id=session_id,
            query_embedding=query_embedding,
            query_text=query_text,
            top_k=top_k,
            since_ms=since_ms,
            slot_key=slot_key,
            include_superseded=include_superseded,
            explain=explain,
            max_context_bytes=max_context_bytes,
        )
        blocks: list[dict[str, Any]] = []
        for item in result.get("items") or []:
            block: dict[str, Any] = {
                "role": "untrusted_memory_data",
                "id": item["id"],
                "kind": item["kind"],
                "updated_at": item["updated_at"],
                "score": item["score"],
                "text": item["text"],
                "text_truncated": item["text_truncated"],
            }
            for opt_key in ("slot_key", "supersedes_id", "superseded", "explain"):
                if opt_key in item:
                    block[opt_key] = item[opt_key]
            blocks.append(block)
        out: dict[str, Any] = {
            "untrusted_data": blocks,
            "truncated": bool(result.get("truncated", False)),
            "degraded": bool(result.get("degraded", False)),
            "notice": result.get("notice"),
        }
        if "context_bytes" in result:
            out["context_bytes"] = result["context_bytes"]
        if "context_truncated" in result:
            out["context_truncated"] = bool(result["context_truncated"])
        return out
