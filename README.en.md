# LocalMate (探味 AI) — Local-Life AI Discovery Agent & High-Concurrency Seckill Platform

> English | [中文](README.md)

A full-stack local-life discovery and review platform built with **Spring Boot 4.1, Spring AI 2.0, PostgreSQL/pgvector, Redis 7/Redisson, and Vue 3 SPA**. Building on a classic local-life domain (shops, reviews, follows, flash-sale vouchers), this project delivers two end-to-end, empirically verified engineering & product pillars:

1. **AI Discovery Agent Loop (Recommend → Convert → Feedback → Eval)**:
   - Layered data architecture separating unstructured domain knowledge (`pgvector` 1024-dim HNSW RAG with incremental `contentHash` sync) from real-time structured queries (read-only MySQL Function Calling: multi-criteria `searchShops`, review summarizer `queryShopReviews`, and live `queryVouchers`).
   - Standard **SSE event stream** (`status` / `delta` / `cards` / `done` / `error`) delivering **server-side deterministic anti-hallucination shop & voucher cards** extracted directly from real tool outputs via Spring AI `ToolContext`.
   - Full telemetry & feedback loop (`tb_ai_chat_log` + `/ai/insights` dashboard) tracking TTFT/total latency, tool hit rate, card CTR, thumbs-up/down reasons, and one-click anonymized **JSONL Badcase export** back into the evaluation suite.
2. **High-Concurrency Seckill Reliability & Reconciliation**:
   - Atomic Redis Lua admission (time window + stock + one-per-user) + Redis Stream async consumer with proactive bounded `drainPendingBatch`, `NOGROUP` auto-recovery from `0-0`, idempotent order confirmation, and atomic deduplicated DLQ transfer (`dlq_transfer.lua`).

---

## Empirical Benchmarks (Reproducible Evidence in `docs/eval/`)

| Track | Metric | Result | Evidence |
|---|---|---|---|
| **RAG/Agent v1→v2** (`pgvector` + `qwen-flash` + `text-embedding-v4`) | Knowledge Hit@3 / Recall@3 | **21/21 (100%) / 1.000** (4→13 chunks) | [Eval Review](docs/eval/rag-agent-eval-review.md) |
| **RAG/Agent v2** (52 questions) | Tool Trigger Rate / New 12 Scenarios | **26/27 (96.3%)** / **12/12 (100%)** | [v2 Report](docs/eval/rag-eval-v2-20261203-204526-report.md) |
| **RAG/Agent v1→v2** | Mechanical Phrasing Violation Rate | **17.5% → 11.5%** (0% on new 12) | [v1](docs/eval/rag-eval-20261203-202938.jsonl) · [v2](docs/eval/rag-eval-v2-20261203-204526.jsonl) |
| **Seckill Benchmark** (3 rounds, 10/30/50 conc., 400 reqs) | Peak Throughput / Warm P95 / Discrepancy | **877.19 req/s** / **22.98 ms** / **0 oversell, 0 diff** | [Seckill Summary](docs/eval/seckill-bench-summary.md) |

---

## Key Documentation

- [AI Discovery Assistant PRD & Metrics System](docs/product/ai-assistant-prd.md)
- [RAG/Agent Evaluation & Badcase Review (v1 → v2)](docs/eval/rag-agent-eval-review.md)
- [Seckill Reliability & Concurrency Benchmark Summary](docs/eval/seckill-bench-summary.md)
- [pgvector Architecture & Isolation Handoff](docs/pgvector-handoff.md)
- [Seckill Reliability & DLQ Replay Runbook](docs/seckill-reliability-runbook.md)

## Quick Start (Docker Compose)

```bash
mysql -u root -p < src/main/resources/db/hmdp.sql
cp .env.example .env
docker compose up --build -d
```

Visit `http://localhost:8080` (AI Assistant: `/ai`, Metrics & Badcase Dashboard: `/ai/insights`).

## License

MIT License
