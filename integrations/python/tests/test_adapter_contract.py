"""Contract tests for the thin Python adapter (stdlib unittest, zero external deps)."""
from __future__ import annotations

import json
import sys
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from tiering_agent_memory import (
    AgentMemoryClient,
    AgentMemoryError,
    TieringLangGraphStoreAdapter,
    TieringLlamaIndexMemoryAdapter,
    TieringOpenAIAgentsSessionAdapter,
)


class _StubServerState:
    def __init__(self, expected_token: str, *, e4_enabled: bool = True) -> None:
        self.expected_token = expected_token
        self.e4_enabled = e4_enabled
        self.records: dict[tuple[str, str], dict[str, Any]] = {}
        self.events: list[dict[str, Any]] = []
        self.last_touch: int | None = None
        self.drop_next_keepalive: bool = False
        self.request_count: int = 0
        self.last_put_body: dict[str, Any] | None = None
        self.last_search_body: dict[str, Any] | None = None


def _start_stub_server(
    token: str, *, e4_enabled: bool = True
) -> tuple[ThreadingHTTPServer, _StubServerState, str]:
    state = _StubServerState(token, e4_enabled=e4_enabled)

    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, _fmt: str, *_args: Any) -> None:
            return

        def _maybe_drop_stale_socket(self) -> bool:
            if state.drop_next_keepalive:
                state.drop_next_keepalive = False
                self.close_connection = True
                return True
            return False

        def _send(self, status: int, body: dict[str, Any]) -> None:
            raw = json.dumps(body).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def _auth_ok(self) -> bool:
            if self.headers.get("Authorization") != f"Bearer {state.expected_token}":
                self._send(401, {"error": {"code": "unauthenticated", "message": "bad token", "retryable": False, "request_id": "req-1"}})
                return False
            return True

        def do_GET(self) -> None:  # noqa: N802
            state.request_count += 1
            if self._maybe_drop_stale_socket():
                return
            if self.path == "/v1/healthz":
                self._send(200, {
                    "status": "ok",
                    "service": "tiering-agent-memory",
                    "api_version": "1.1",
                    "features": {
                        "hnsw_sq8": True,
                        "segmented_budget": True,
                        "consolidate": True,
                        "mcp_http": True,
                        "ext_tlv_roundtrip": True,
                        "slot_evolution": state.e4_enabled,
                        "explain": state.e4_enabled,
                        "max_context_bytes": state.e4_enabled,
                    },
                })
                return
            if not self._auth_ok():
                return
            if self.path.startswith("/v1/memory/stats"):
                self._send(200, {
                    "records": len(state.records),
                    "index_resident_bytes": 128,
                    "index_budget_bytes": 1024,
                    "namespaces": 1,
                    "degraded": False,
                    "schema_version": 2,
                    "as_of": "2026-12-30T00:00:00.000Z",
                    "scope": "tenant",
                    "index_mode": "exact",
                    "index_scan_state": "completed",
                    "features": {"consolidate": True, "mcp_http": True},
                    "budget": {
                        "global_budget_bytes": 1024,
                        "global_accounted_bytes": 128,
                        "peak_accounted_bytes": 256,
                        "tenant_quota_bytes": 1024,
                        "tenant_accounted_bytes": 128,
                        "enforce_tenant_quota": True,
                        "by_category": {"hot": 64, "delta": 0, "segment": 0, "manifest": 64, "tombstone": 0, "build": 0, "loading": 0},
                    },
                    "eviction": {"evictions_total": 0, "budget_rejections_total": 0, "pinned_deferrals_total": 0, "streaming_fallbacks_total": 0},
                    "segments": {"loaded_namespaces": 1, "tracked_namespaces": 1, "resident_segments": 0, "cold_evicted_namespaces": 0, "tombstone_entries": 0},
                    "consolidate": {"supported": True, "runs_total": 0, "merged_records_total": 0, "deleted_records_total": 0},
                })
                return
            if self.path.startswith("/v1/memory/records/"):
                path_part, _, query = self.path.partition("?")
                rec_id = path_part.split("/v1/memory/records/", 1)[1]
                params = dict(p.split("=", 1) for p in query.split("&") if "=" in p)
                if "touch_ttl_ms" in params:
                    state.last_touch = int(params["touch_ttl_ms"])
                rec = state.records.get((params.get("agent_id", ""), rec_id))
                if rec is None:
                    self._send(404, {"error": {"code": "not_found", "message": "not found", "retryable": False, "request_id": "req-2"}})
                    return
                self._send(200, rec)
                return
            if "/events" in self.path:
                self._send(200, {"items": state.events, "cursor": state.events[-1]["event_id"] if state.events else None, "truncated": False})
                return
            self._send(404, {"error": {"code": "not_found", "message": "not found", "retryable": False, "request_id": "req-3"}})

        def do_POST(self) -> None:  # noqa: N802
            state.request_count += 1
            if self._maybe_drop_stale_socket():
                return
            if not self._auth_ok():
                return
            length = int(self.headers.get("Content-Length", "0"))
            body = json.loads(self.rfile.read(length).decode("utf-8"))
            if self.path == "/v1/memory/records":
                state.last_put_body = dict(body)
                rec_id = body.get("id") or f"rec-{len(state.records) + 1}"
                agent_id = body["agent_id"]
                stored = {
                    "id": rec_id,
                    "version": 1,
                    "agent_id": agent_id,
                    "session_id": body.get("session_id"),
                    "kind": body["kind"],
                    "text": body["text"],
                    "metadata": body.get("metadata", {}),
                    "importance": body.get("importance", 0.0),
                    "created_at": "2026-12-27T00:00:00.000Z",
                    "updated_at": "2026-12-27T00:00:00.000Z",
                    "expires_at": None,
                }
                if "slot_key" in body:
                    stored["slot_key"] = body["slot_key"]
                if "supersedes_id" in body:
                    stored["supersedes_id"] = body["supersedes_id"]
                state.records[(agent_id, rec_id)] = stored
                resp_body: dict[str, Any] = {
                    "id": rec_id,
                    "version": 1,
                    "created_at": stored["created_at"],
                    "expires_at": None,
                }
                if "slot_key" in body:
                    resp_body["slot_key"] = body["slot_key"]
                if "supersedes_id" in body:
                    resp_body["supersedes_id"] = body["supersedes_id"]
                self._send(201, resp_body)
                return
            if self.path == "/v1/memory/batch":
                self._send(200, {"results": [{"index": i, "status": 201, "id": f"b-{i}", "version": 1} for i in range(len(body["records"]))], "atomic": False})
                return
            if self.path == "/v1/memory/search":
                state.last_search_body = dict(body)
                items = []
                for (ag, _rid), rec in state.records.items():
                    if ag != body["agent_id"]:
                        continue
                    item: dict[str, Any] = {
                        "id": rec["id"],
                        "score": 0.99,
                        "similarity": 0.99,
                        "kind": rec["kind"],
                        "text": rec["text"],
                        "text_truncated": False,
                        "metadata": rec["metadata"],
                        "importance": rec["importance"],
                        "created_at": rec["created_at"],
                        "updated_at": rec["updated_at"],
                        "slot_key": rec.get("slot_key", "future-additive-slot"),
                        "explain": {
                            "similarity": 0.99,
                            "similarity_term": 0.99,
                            "importance_term": 0.0,
                            "recency_term": 0.0,
                            "total_score": 0.99,
                            "source": "exact_index",
                        },
                    }
                    if "supersedes_id" in rec:
                        item["supersedes_id"] = rec["supersedes_id"]
                    items.append(item)
                items = items[: body.get("top_k", 5)]
                self._send(200, {
                    "items": items,
                    "truncated": False,
                    "degraded": False,
                    "context_bytes": 128,
                    "context_truncated": False,
                })
                return
            if self.path == "/v1/memory/consolidate":
                dry_run = bool(body.get("dry_run", False))
                self._send(200, {
                    "dry_run": dry_run,
                    "scanned_records": len(state.records),
                    "duplicate_groups": 1,
                    "merged_records": 1,
                    "deleted_records": 0 if dry_run else 1,
                    "namespace_generation": 1 if dry_run else 2,
                    "groups": [],
                    "truncated": False,
                })
                return
            if self.path.endswith("/events"):
                ev_id = f"1000-{len(state.events)}"
                ev = body["event"]
                ev_str = ev if isinstance(ev, str) else json.dumps(ev)
                state.events.append({"event_id": ev_id, "timestamp": "2026-12-27T00:00:00.000Z", "event": ev_str})
                self._send(201, {"event_id": ev_id, "bucket": 0, "cursor": ev_id})
                return
            self._send(404, {"error": {"code": "not_found", "message": "not found", "retryable": False, "request_id": "req-4"}})

        def do_DELETE(self) -> None:  # noqa: N802
            if not self._auth_ok():
                return
            path_part, _, query = self.path.partition("?")
            rec_id = path_part.split("/v1/memory/records/", 1)[1]
            params = dict(p.split("=", 1) for p in query.split("&") if "=" in p)
            existed = state.records.pop((params.get("agent_id", ""), rec_id), None) is not None
            self._send(200, {"deleted": 1 if existed else 0})

    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    host, port = server.server_address[:2]
    return server, state, f"http://{host}:{port}"


class AdapterContractTests(unittest.TestCase):
    def setUp(self) -> None:
        self.token = "test-synthetic-token-01"
        self.server, self.state, self.base_url = _start_stub_server(self.token)

    def tearDown(self) -> None:
        self.server.shutdown()
        self.server.server_close()

    def test_client_and_adapters_roundtrip(self) -> None:
        embedder = lambda text: [1.0, float(len(text)) / 100.0]
        with AgentMemoryClient(self.base_url, self.token, embedder=embedder) as client:
            self.assertEqual(client.healthz()["status"], "ok")

            lg = TieringLangGraphStoreAdapter(client)
            res = lg.put(("agent-01", "s01"), "k1", {"text": "user prefers dark mode", "metadata": {"tags": "pref"}})
            self.assertEqual(res["id"], "k1")
            got = lg.get(("agent-01", "s01"), "k1", touch_ttl_ms=60000)
            self.assertIsNotNone(got)
            self.assertEqual(self.state.last_touch, 60000)
            hits = lg.search(("agent-01",), query="dark mode", limit=5)
            self.assertEqual(len(hits), 1)
            self.assertTrue(lg.delete(("agent-01", "s01"), "k1"))
            self.assertIsNone(lg.get(("agent-01", "s01"), "k1"))

            oa = TieringOpenAIAgentsSessionAdapter(client, agent_id="agent-01", session_id="sess-9")
            oa.add_items([{"role": "user", "content": "hello"}, {"role": "assistant", "content": "hi"}])
            items = oa.get_items(limit=10)
            self.assertEqual(len(items), 2)
            self.assertEqual(items[0]["role"], "user")

            li = TieringLlamaIndexMemoryAdapter(client, agent_id="agent-02")
            li.put_memory("deployment uses java 25", importance=0.8)
            ctx = li.retrieve_untrusted_context(query_text="java", top_k=3)
            self.assertEqual(ctx["untrusted_data"][0]["role"], "untrusted_memory_data")
            self.assertFalse(ctx["truncated"])

            batch = client.put_batch([{"agent_id": "agent-01", "kind": "semantic", "text": "x"}])
            self.assertFalse(batch["atomic"])
            self.assertEqual(len(batch["results"]), 1)
            self.assertEqual(client.stats()["records"], 1)

    def test_auth_error_raised_cleanly(self) -> None:
        with AgentMemoryClient(self.base_url, "wrong-token") as client:
            with self.assertRaises(AgentMemoryError) as ctx:
                client.stats()
            self.assertEqual(ctx.exception.status, 401)
            self.assertEqual(ctx.exception.code, "unauthenticated")

    def test_langgraph_rejects_deep_namespace_gt_2(self) -> None:
        # AM-P2-18: len(namespace) > 2 必须显式抛 ValueError，绝不静默丢弃第 3 层
        with AgentMemoryClient(self.base_url, self.token) as client:
            lg = TieringLangGraphStoreAdapter(client)
            with self.assertRaises(ValueError):
                lg.put(("agent-01", "user-1", "thread-a"), "k1", {"text": "hello"})
            with self.assertRaises(ValueError):
                lg.get(("agent-01", "user-1", "thread-a"), "k1")
            with self.assertRaises(ValueError):
                lg.search(("agent-01", "user-1", "thread-a"), query_embedding=[1.0, 0.0])

    def test_client_reconnects_once_on_idle_remote_disconnected_for_idempotent_requests(self) -> None:
        # AM-P2-20: 复用空闲长连接遇 RemoteDisconnected 时对幂等请求自动重连重试一次，非幂等写不静默重试
        with AgentMemoryClient(self.base_url, self.token) as client:
            self.assertEqual(client.healthz()["status"], "ok")
            # 模拟服务端关闭空闲 keep-alive 连接，下一次幂等 GET 应自动重连并成功
            self.state.drop_next_keepalive = True
            self.assertEqual(client.stats()["records"], 0)

            # 对非幂等 put_record（未带 idempotency_key）不静默重放，抛出可重试 transport_error
            self.assertEqual(client.healthz()["status"], "ok")
            self.state.drop_next_keepalive = True
            with self.assertRaises(AgentMemoryError) as ctx:
                client.put_record(agent_id="agent-01", kind="semantic", text="no-idem")
            self.assertEqual(ctx.exception.code, "transport_error")
            self.assertTrue(ctx.exception.retryable)

            # 带 idempotency_key 的 put_record 允许自动重连重试一次
            self.assertEqual(client.healthz()["status"], "ok")
            self.state.drop_next_keepalive = True
            res = client.put_record(
                agent_id="agent-01",
                kind="semantic",
                text="with-idem",
                idempotency_key="idem-reconnect-1",
            )
            self.assertTrue(res["id"].startswith("rec-"))

    def test_forward_compat_additive_fields_and_consolidate(self) -> None:
        with AgentMemoryClient(self.base_url, self.token) as client:
            hz = client.healthz()
            self.assertEqual(hz["status"], "ok")
            self.assertEqual(hz["api_version"], "1.1")
            self.assertTrue(hz["features"]["consolidate"])
            self.assertTrue(hz["features"]["slot_evolution"])
            self.assertTrue(hz["features"]["explain"])
            self.assertTrue(hz["features"]["max_context_bytes"])

            st = client.stats()
            self.assertEqual(st["schema_version"], 2)
            self.assertIn("budget", st)
            self.assertIn("segments", st)
            self.assertTrue(st["consolidate"]["supported"])

            client.put_record(agent_id="agent-01", kind="semantic", text="fact a", embedding=[1.0, 0.0])
            res = client.search(agent_id="agent-01", query_embedding=[1.0, 0.0], top_k=3)
            self.assertEqual(len(res["items"]), 1)
            self.assertEqual(res["context_bytes"], 128)
            self.assertEqual(res["items"][0]["slot_key"], "future-additive-slot")

            dry = client.consolidate(agent_id="agent-01", dry_run=True)
            self.assertTrue(dry["dry_run"])
            self.assertEqual(dry["deleted_records"], 0)
            applied = client.consolidate(agent_id="agent-01", dry_run=False, max_groups=64)
            self.assertFalse(applied["dry_run"])
            self.assertEqual(applied["deleted_records"], 1)

    def test_v741_e4_params_capability_negotiation_and_adapter_passthrough(self) -> None:
        embedder = lambda text: [1.0, float(len(text)) / 100.0]
        # 1. 对开启 E4 的服务端，透传 slot_key/supersedes_id/since_ms/include_superseded/explain/max_context_bytes
        with AgentMemoryClient(self.base_url, self.token, embedder=embedder) as client:
            self.assertTrue(client.supports("slot_evolution"))
            self.assertTrue(client.supports("explain"))
            self.assertTrue(client.supports("max_context_bytes"))

            put_res = client.put_record(
                agent_id="agent-e4",
                kind="profile",
                text="prefers rust",
                slot_key="pref.lang",
                supersedes_id="old-1",
            )
            self.assertEqual(put_res["slot_key"], "pref.lang")
            self.assertEqual(put_res["supersedes_id"], "old-1")
            assert self.state.last_put_body is not None
            self.assertEqual(self.state.last_put_body["slot_key"], "pref.lang")
            self.assertEqual(self.state.last_put_body["supersedes_id"], "old-1")

            search_res = client.search(
                agent_id="agent-e4",
                query_text="rust",
                since_ms=1_700_000_000_000,
                slot_key="pref.lang",
                include_superseded=True,
                explain=True,
                max_context_bytes=2048,
            )
            assert self.state.last_search_body is not None
            self.assertEqual(self.state.last_search_body["since_ms"], 1_700_000_000_000)
            self.assertEqual(self.state.last_search_body["slot_key"], "pref.lang")
            self.assertTrue(self.state.last_search_body["include_superseded"])
            self.assertTrue(self.state.last_search_body["explain"])
            self.assertEqual(self.state.last_search_body["max_context_bytes"], 2048)
            self.assertEqual(search_res["items"][0]["explain"]["source"], "exact_index")

            # LlamaIndex 适配器保留新增 hit 字段与顶层 context_bytes/context_truncated
            li = TieringLlamaIndexMemoryAdapter(client, agent_id="agent-e4")
            li.put_memory("v2 fact", slot_key="pref.lang", supersedes_id=put_res["id"])
            ctx = li.retrieve_untrusted_context(
                query_text="fact",
                since_ms=1_000,
                slot_key="pref.lang",
                explain=True,
                max_context_bytes=1024,
            )
            self.assertEqual(ctx["context_bytes"], 128)
            self.assertFalse(ctx["context_truncated"])
            self.assertEqual(ctx["untrusted_data"][0]["slot_key"], "pref.lang")
            self.assertIn("explain", ctx["untrusted_data"][0])

            # LangGraph 适配器支持 slot 参数与 search_with_metadata 完整信封
            lg = TieringLangGraphStoreAdapter(client)
            lg.put(("agent-e4",), None, {"text": "lg slot"}, slot_key="pref.lg")
            envelope = lg.search_with_metadata(
                ("agent-e4",), query="lg", explain=True, max_context_bytes=512
            )
            self.assertEqual(envelope["context_bytes"], 128)
            self.assertGreaterEqual(len(envelope["items"]), 1)

            # OpenAI Agents 适配器支持 get_items_page 分页元信息与 recall 新参数
            oa = TieringOpenAIAgentsSessionAdapter(client, agent_id="agent-e4", session_id="sess-e4")
            oa.add_items([{"role": "user", "content": "ping"}])
            page = oa.get_items_page(limit=10)
            self.assertEqual(len(page["items"]), 1)
            self.assertIsNotNone(page["cursor"])
            self.assertFalse(page["truncated"])
            recalled = oa.recall(query_text="rust", explain=True, max_context_bytes=512)
            self.assertEqual(recalled["context_bytes"], 128)

        # 2. 对旧版 v7.4.0 服务端（features.* = False），客户端必须 Fail-Closed 拒发 E4 参数，绝不静默丢弃
        old_server, old_state, old_url = _start_stub_server(self.token, e4_enabled=False)
        try:
            with AgentMemoryClient(old_url, self.token, embedder=embedder) as old_client:
                self.assertFalse(old_client.supports("slot_evolution"))
                self.assertFalse(old_client.supports("explain"))
                self.assertFalse(old_client.supports("max_context_bytes"))

                with self.assertRaises(AgentMemoryError) as put_err:
                    old_client.put_record(
                        agent_id="a0", kind="semantic", text="x", slot_key="s1"
                    )
                self.assertEqual(put_err.exception.code, "unsupported_feature")
                self.assertIsNone(old_state.last_put_body)

                with self.assertRaises(AgentMemoryError) as exp_err:
                    old_client.search(agent_id="a0", query_text="x", explain=True)
                self.assertEqual(exp_err.exception.code, "unsupported_feature")

                with self.assertRaises(AgentMemoryError) as ctx_err:
                    old_client.search(agent_id="a0", query_text="x", max_context_bytes=512)
                self.assertEqual(ctx_err.exception.code, "unsupported_feature")
                self.assertIsNone(old_state.last_search_body)

                # v7.4.0 已支持的 since_ms 仍可正常发送，不被门控误伤
                old_client.search(agent_id="a0", query_text="x", since_ms=12345)
                assert old_state.last_search_body is not None
                self.assertEqual(old_state.last_search_body["since_ms"], 12345)
        finally:
            old_server.shutdown()
            old_server.server_close()


if __name__ == "__main__":
    unittest.main()
