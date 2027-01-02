# Tiering-KV AI Agent Memory Python Adapter (MVP-1)

Pure Python 3 standard-library HTTP/JSON client and thin protocol-mapping adapters for the Tiering-KV `tiering-agent-memory` loopback data plane.

> **Honest Scope Notice (MVP-1)**
> - Zero third-party Python dependencies required.
> - `langgraph_adapter.py`, `openai_agents_adapter.py`, and `llamaindex_adapter.py` provide **thin duck-typed protocol mappings** against the HTTP/JSON contract, verified by contract unit tests (`python3 -B -m unittest discover -s integrations/python/tests -v`) against an in-process stub HTTP server (end-to-end Java HTTP server verification is covered by the `tiering-agent-memory` JUnit suite and `innovation-b-bench-kit`). They do **not** claim official upstream framework E2E certification until real framework E2E suites are executed in MVP-2.
> - `TieringLangGraphStoreAdapter` supports at most 2-level namespaces `(agent_id[, session_id])` and raises `ValueError` for deeper tuples.
> - `AgentMemoryClient` is **not thread-safe** (create one client per thread or synchronize externally); idempotent requests automatically reconnect and retry once if the server closes an idle keep-alive socket.
> - All recalled memory text must be treated by callers as **untrusted data** (never concatenated raw into system prompts).
