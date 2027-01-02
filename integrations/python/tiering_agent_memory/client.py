"""Stdlib-only HTTP/JSON client for Tiering-KV tiering-agent-memory (MVP-1)."""
from __future__ import annotations

import http.client
import json
import urllib.parse
from typing import Any, Callable, Mapping, Sequence

EmbeddingFn = Callable[[str], Sequence[float]]


class AgentMemoryError(RuntimeError):
    """Structured error returned by the Tiering-KV Agent Memory HTTP API."""

    def __init__(
        self,
        status: int,
        code: str,
        message: str,
        *,
        retryable: bool = False,
        request_id: str | None = None,
    ) -> None:
        super().__init__(f"HTTP {status} [{code}]: {message}")
        self.status = status
        self.code = code
        self.message = message
        self.retryable = retryable
        self.request_id = request_id


class AgentMemoryClient:
    """Thin loopback HTTP/JSON client (zero third-party dependencies)."""

    def __init__(
        self,
        base_url: str,
        token: str,
        *,
        timeout_sec: float = 10.0,
        embedder: EmbeddingFn | None = None,
    ) -> None:
        parts = urllib.parse.urlsplit(base_url)
        if parts.scheme not in ("http", "https") or not parts.hostname:
            raise ValueError("base_url must be a valid http(s) URL")
        if not token or any(ch.isspace() for ch in token):
            raise ValueError("token must be a non-empty string without whitespace")
        self._scheme = parts.scheme
        self._host = parts.hostname
        self._port = parts.port or (443 if parts.scheme == "https" else 80)
        self._timeout = float(timeout_sec)
        self._token = token
        self._embedder = embedder
        self._conn: http.client.HTTPConnection | None = None
        self._features: dict[str, bool] | None = None

    def close(self) -> None:
        conn, self._conn = self._conn, None
        if conn is not None:
            try:
                conn.close()
            except OSError:
                pass

    def __enter__(self) -> "AgentMemoryClient":
        return self

    def __exit__(self, *_exc: object) -> None:
        self.close()

    def _connection(self) -> http.client.HTTPConnection:
        if self._conn is None:
            if self._scheme == "https":
                self._conn = http.client.HTTPSConnection(self._host, self._port, timeout=self._timeout)
            else:
                self._conn = http.client.HTTPConnection(self._host, self._port, timeout=self._timeout)
        return self._conn

    def _request(
        self,
        method: str,
        path: str,
        *,
        body: Mapping[str, Any] | None = None,
        auth: bool = True,
        request_id: str | None = None,
        idempotent: bool = False,
    ) -> Any:
        payload: bytes | None = None
        headers: dict[str, str] = {"Accept": "application/json"}
        if body is not None:
            payload = json.dumps(body, ensure_ascii=False, separators=(",", ":"), allow_nan=False).encode("utf-8")
            headers["Content-Type"] = "application/json; charset=utf-8"
        if auth:
            headers["Authorization"] = f"Bearer {self._token}"
        if request_id:
            headers["X-Request-Id"] = request_id

        # AM-P2-20: 对幂等请求在复用空闲 keep-alive 连接遇 RemoteDisconnected/BrokenPipe/ConnectionReset 时自动重连重试一次
        for attempt in range(2):
            reused = self._conn is not None
            try:
                conn = self._connection()
                conn.request(method, path, body=payload, headers=headers)
                resp = conn.getresponse()
                raw = resp.read()
                if getattr(resp, "will_close", False):
                    self.close()
                break
            except (http.client.RemoteDisconnected, BrokenPipeError, ConnectionResetError) as exc:
                self.close()
                if attempt == 0 and reused and idempotent:
                    continue
                raise AgentMemoryError(0, "transport_error", str(exc), retryable=True) from exc
            except (OSError, http.client.HTTPException) as exc:
                self.close()
                raise AgentMemoryError(0, "transport_error", str(exc), retryable=True) from exc

        parsed: Any = None
        if raw:
            try:
                parsed = json.loads(raw.decode("utf-8"))
            except (UnicodeDecodeError, json.JSONDecodeError) as exc:
                raise AgentMemoryError(resp.status, "invalid_response", str(exc)) from exc

        if 200 <= resp.status < 300:
            return parsed

        err_obj = parsed.get("error") if isinstance(parsed, dict) else None
        if isinstance(err_obj, dict):
            raise AgentMemoryError(
                resp.status,
                str(err_obj.get("code", "error")),
                str(err_obj.get("message", "request failed")),
                retryable=bool(err_obj.get("retryable", False)),
                request_id=err_obj.get("request_id"),
            )
        raise AgentMemoryError(resp.status, "http_error", f"HTTP {resp.status}")

    def _update_features(self, payload: Any) -> None:
        if isinstance(payload, dict):
            raw_features = payload.get("features")
            if isinstance(raw_features, dict):
                merged = dict(self._features or {})
                for k, v in raw_features.items():
                    merged[str(k)] = bool(v)
                self._features = merged

    def healthz(self) -> dict[str, Any]:
        res = self._request("GET", "/v1/healthz", auth=False, idempotent=True)
        self._update_features(res)
        return res

    def features(self, *, refresh: bool = False) -> dict[str, bool]:
        """Return server capability flags from /v1/healthz (cached per client)."""
        if self._features is None or refresh:
            res = self.healthz()
            if self._features is None and isinstance(res, dict):
                self._features = {}
        return dict(self._features or {})

    def supports(self, feature: str, *, refresh: bool = False) -> bool:
        """Check whether the connected server advertises a specific feature flag."""
        return bool(self.features(refresh=refresh).get(feature, False))

    def _require_feature(self, feature: str, param_name: str) -> None:
        if not self.supports(feature):
            raise AgentMemoryError(
                422,
                "unsupported_feature",
                f"server does not advertise feature '{feature}' required for '{param_name}'",
                retryable=False,
            )

    def put_record(
        self,
        *,
        agent_id: str,
        kind: str,
        text: str,
        record_id: str | None = None,
        session_id: str | None = None,
        embedding: Sequence[float] | None = None,
        metadata: Mapping[str, str] | None = None,
        importance: float = 0.0,
        ttl_ms: int | None = None,
        idempotency_key: str | None = None,
        slot_key: str | None = None,
        supersedes_id: str | None = None,
    ) -> dict[str, Any]:
        if slot_key is not None or supersedes_id is not None:
            self._require_feature("slot_evolution", "slot_key/supersedes_id")
        if embedding is None and self._embedder is not None:
            embedding = list(self._embedder(text))
        body: dict[str, Any] = {
            "agent_id": agent_id,
            "kind": kind,
            "text": text,
            "importance": importance,
        }
        if record_id is not None:
            body["id"] = record_id
        if session_id is not None:
            body["session_id"] = session_id
        if embedding is not None:
            body["embedding"] = [float(x) for x in embedding]
        if metadata is not None:
            body["metadata"] = {str(k): str(v) for k, v in metadata.items()}
        if ttl_ms is not None:
            body["ttl_ms"] = int(ttl_ms)
        if idempotency_key is not None:
            body["idempotency_key"] = idempotency_key
        if slot_key is not None:
            body["slot_key"] = slot_key
        if supersedes_id is not None:
            body["supersedes_id"] = supersedes_id
        return self._request(
            "POST",
            "/v1/memory/records",
            body=body,
            idempotent=idempotency_key is not None,
        )

    def put_batch(self, records: Sequence[Mapping[str, Any]]) -> dict[str, Any]:
        return self._request("POST", "/v1/memory/batch", body={"records": list(records), "atomic": False})

    def get_record(
        self,
        record_id: str,
        *,
        agent_id: str,
        session_id: str | None = None,
        include_embedding: bool = False,
        touch_ttl_ms: int | None = None,
    ) -> dict[str, Any] | None:
        params: list[tuple[str, str]] = [("agent_id", agent_id)]
        if session_id is not None:
            params.append(("session_id", session_id))
        if include_embedding:
            params.append(("include_embedding", "true"))
        if touch_ttl_ms is not None:
            params.append(("touch_ttl_ms", str(int(touch_ttl_ms))))
        path = "/v1/memory/records/" + urllib.parse.quote(record_id, safe="") + "?" + urllib.parse.urlencode(params)
        try:
            return self._request("GET", path, idempotent=touch_ttl_ms is None)
        except AgentMemoryError as exc:
            if exc.status == 404:
                return None
            raise

    def delete_record(
        self,
        record_id: str,
        *,
        agent_id: str,
        session_id: str | None = None,
    ) -> bool:
        params: list[tuple[str, str]] = [("agent_id", agent_id)]
        if session_id is not None:
            params.append(("session_id", session_id))
        path = "/v1/memory/records/" + urllib.parse.quote(record_id, safe="") + "?" + urllib.parse.urlencode(params)
        res = self._request("DELETE", path, idempotent=True)
        return bool(isinstance(res, dict) and res.get("deleted", 0) > 0)

    def search(
        self,
        *,
        agent_id: str,
        query_embedding: Sequence[float] | None = None,
        query_text: str | None = None,
        session_id: str | None = None,
        top_k: int = 5,
        kinds: Sequence[str] | None = None,
        required_tags: Sequence[str] | None = None,
        min_importance: float | None = None,
        since_ms: int | None = None,
        metadata_equals: Mapping[str, str] | None = None,
        include_cold: bool = True,
        scoring: Mapping[str, Any] | None = None,
        slot_key: str | None = None,
        include_superseded: bool = False,
        explain: bool = False,
        max_context_bytes: int | None = None,
    ) -> dict[str, Any]:
        if slot_key is not None:
            self._require_feature("slot_evolution", "slot_key")
        if include_superseded:
            self._require_feature("slot_evolution", "include_superseded")
        if explain:
            self._require_feature("explain", "explain")
        if max_context_bytes is not None:
            self._require_feature("max_context_bytes", "max_context_bytes")
        if query_embedding is None:
            if query_text is not None and self._embedder is not None:
                query_embedding = list(self._embedder(query_text))
            else:
                raise ValueError("query_embedding is required (or supply query_text with a configured embedder)")
        body: dict[str, Any] = {
            "agent_id": agent_id,
            "query_embedding": [float(x) for x in query_embedding],
            "top_k": int(top_k),
            "include_cold": bool(include_cold),
        }
        if session_id is not None:
            body["session_id"] = session_id
            body["filters"] = {"session_id": session_id}
        if kinds is not None:
            body["kinds"] = list(kinds)
        if required_tags is not None:
            body["required_tags"] = list(required_tags)
        if min_importance is not None:
            body["min_importance"] = float(min_importance)
        if since_ms is not None:
            body["since_ms"] = int(since_ms)
        if metadata_equals is not None:
            body["metadata_equals"] = {str(k): str(v) for k, v in metadata_equals.items()}
        if scoring is not None:
            body["scoring"] = dict(scoring)
        if slot_key is not None:
            body["slot_key"] = slot_key
        if include_superseded:
            body["include_superseded"] = True
        if explain:
            body["explain"] = True
        if max_context_bytes is not None:
            body["max_context_bytes"] = int(max_context_bytes)
        return self._request("POST", "/v1/memory/search", body=body, idempotent=True)

    def stats(self, *, agent_id: str | None = None) -> dict[str, Any]:
        path = "/v1/memory/stats"
        if agent_id is not None:
            path += "?" + urllib.parse.urlencode([("agent_id", agent_id)])
        res = self._request("GET", path, idempotent=True)
        self._update_features(res)
        return res

    def append_event(
        self,
        *,
        agent_id: str,
        session_id: str,
        event: Any,
        max_events_per_bucket: int | None = None,
    ) -> dict[str, Any]:
        body: dict[str, Any] = {"agent_id": agent_id, "event": event}
        if max_events_per_bucket is not None:
            body["max_events_per_bucket"] = int(max_events_per_bucket)
        path = "/v1/memory/sessions/" + urllib.parse.quote(session_id, safe="") + "/events"
        return self._request("POST", path, body=body)

    def recent_events(
        self,
        *,
        agent_id: str,
        session_id: str,
        after_id: str | None = None,
        limit: int = 50,
    ) -> dict[str, Any]:
        params: list[tuple[str, str]] = [("agent_id", agent_id), ("limit", str(int(limit)))]
        if after_id is not None:
            params.append(("after_id", after_id))
        path = (
            "/v1/memory/sessions/"
            + urllib.parse.quote(session_id, safe="")
            + "/events?"
            + urllib.parse.urlencode(params)
        )
        return self._request("GET", path, idempotent=True)

    def consolidate(
        self,
        *,
        agent_id: str,
        session_id: str | None = None,
        kinds: Sequence[str] | None = None,
        dry_run: bool = False,
        max_groups: int | None = None,
    ) -> dict[str, Any]:
        body: dict[str, Any] = {
            "agent_id": agent_id,
            "dry_run": bool(dry_run),
        }
        if session_id is not None:
            body["session_id"] = session_id
        if kinds is not None:
            body["kinds"] = list(kinds)
        if max_groups is not None:
            body["max_groups"] = int(max_groups)
        return self._request("POST", "/v1/memory/consolidate", body=body, idempotent=True)
