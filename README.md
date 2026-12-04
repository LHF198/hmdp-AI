# 探味 AI（LocalMate）— 本地生活 AI 探店 Agent 与高并发秒杀平台

> [English](README.en.md) | 中文

基于 **Spring Boot 4.1 + Spring AI 2.0 + PostgreSQL/pgvector + Redis 7/Redisson + Vue 3 SPA** 构建的本地生活服务与 AI 探店平台。项目在经典商铺/笔记/关注/优惠券业务底座上，重点打通两条可验证的核心工程与产品主线：

1. **AI 探店 Agent 闭环（推荐 → 转化 → 反馈 → 评测迭代）**：非结构化规则/攻略走 `pgvector` RAG、实时商铺/预算筛店/真实笔记口碑/查券走只读 Function Calling，升级标准 **SSE 事件流**并由服务端确定性下发**防幻觉商铺与优惠券直达卡片**，配套埋点落库、`/ai/insights` 指标与 Badcase 回流看板及 **52 题真实模型 v1→v2 评测对比**。
2. **高并发秒杀可靠性闭环**：Redis Lua 库存与一人一单原子预扣 + Redis Stream 异步消费，补齐启动/运行期 `pending` 主动恢复、`NOGROUP` 自动建组、幂等去重与 `dlq_transfer.lua` 原子死信转移，并通过隔离集成测试与 **3 轮并发压测完成零超卖/零差额对账实证**。

---

## 系统架构

```mermaid
flowchart LR
    U["Vue 3 SPA (探味 AI / 指标看板)"] -->|"/api/ai/chat/stream (SSE)"| AI["ChatController & AssistantService"]
    U -->|"/api/shop /blog /voucher-order"| BIZ["业务 Controller / Service"]
    AI -->|"非结构化规则 FAQ / 商圈攻略"| PG["PostgreSQL + pgvector (1024维 HNSW)"]
    AI -->|"实时筛店 / 口碑笔记 / 在售券 (只读)"| TOOL["ShopQueryTool + AiTurnContext"]
    AI -->|"u:userId:cid 会话记忆 (TTL 1天)"| REDIS["Redis 7 + Redisson"]
    TOOL -->|"MySQL 只读查询"| MYSQL["MySQL 8.0/8.4 (业务库)"]
    AI -->|"status / delta / 防幻觉 cards / done"| U
    U -->|"卡片点击 CTR / 点赞点踩归因"| LOG["tb_ai_chat_log → /ai/insights"]
    LOG -->|"脱敏导出 JSONL"| EVAL["RagLiveEvaluationTest (dataset v1→v2)"]
    BIZ -->|"seckill.lua / CacheClient / Stream + DLQ"| REDIS
    BIZ -->|"事务落单 / 唯一键兜底"| MYSQL
```

---

## 核心交互展示（实机截图）

| AI 探店流式回答 + 防幻觉商铺/券直达卡片 | 点踩归因与 Badcase 采集面板 | `/ai/insights` 指标与 Badcase 回流看板 |
| :---: | :---: | :---: |
| ![AI 探店与防幻觉卡片](docs/assets/ai-chat-cards.png) | ![点踩归因反馈面板](docs/assets/ai-feedback-panel.png) | ![AI 指标与 Badcase 看板](docs/assets/ai-insights-dashboard.png) |

---

## 实测数据总览（全部可回溯原始记录）

### 1. RAG / Agent 真实模型评测对比（`pgvector` + `qwen-flash` + `text-embedding-v4`）

| 指标 | v1 基线（40 题） | v2 演进（52 题） | v3 意图路由与边界加固（52 题） | 原始证据 |
|---|---:|---:|---:|---|
| 可检索知识题 Hit@3 | `15 / 15` (100.0%) | `21 / 21` (100.0%) | **`21 / 21` (100.0%)** | [v1](docs/eval/rag-eval-20261203-202938-report.md) · [v2](docs/eval/rag-eval-v2-20261203-204526-report.md) · [v3](docs/eval/rag-eval-v3-20261204-165554-report.md) |
| 可检索知识题 Recall@3 宏平均 | `1.000` | `1.000` | **`1.000`** | [v2 JSONL](docs/eval/rag-eval-v2-20261203-204526.jsonl) · [v3 JSONL](docs/eval/rag-eval-v3-20261204-165554.jsonl) |
| 应调工具题实际触发率 | 未埋点 | `26 / 27` (96.3%) | **`26 / 27` (96.3%)** | [v1→v2→v3 复盘](docs/eval/rag-agent-eval-review.md) |
| 机械套话违规率（Prompt Rule 4） | `7 / 40` (17.5%) | `6 / 52` (11.5%) | **`0 / 52` (0.0%)** | 彻底清零套话口癖 |
| 意图路由 RAG 跳过率 | `0 / 40` (0.0%) | `0 / 52` (0.0%) | **`20 / 52` (38.5%)** | 实时查店/通用聊天跳过检索 |
| 累计输入 Token（均摊/题） | `89,200`（`2,230`） | `234,089`（`4,502`） | **`206,207`（`3,966`）** | 跳过 RAG 组单题输入 **-33%～-50%** |
| 端到端耗时 P50 / P95 | `3349.8 / 7916.0 ms` | `4504.7 / 14377.7 ms` | `5022.8 / 15851.7 ms` | 多工具串行与延迟权衡见复盘第 5 节 |

### 2. 秒杀可靠性隔离压测与自动对账（Redis DB 15 + MySQL 8.4）

| 压测轮次 | 并发 / 请求数 | 初始库存 | 受理吞吐 | 受理 P50 / P95 | 受理成功 / 业务拒绝 / HTTP 异常 | MySQL 落单 / 库存差额 / Pending |
|---|---:|---:|---:|---|---|---|
| Round 1（充足库存） | 10 / 50 | 50 | `166.67 req/s` | `10.98 / 113.94 ms` | `50 / 0 / 0` | `50 / 0 / 0` |
| Round 2（超量争抢） | 30 / 150 | 100 | `505.05 req/s` | `18.09 / 34.17 ms` | `100 / 50 / 0` | `100 / 0 / 0` |
| Round 3（2x 争抢） | 50 / 200 | 100 | **`877.19 req/s`** | **`12.49 / 22.98 ms`** | `100 / 100 / 0` | **`100 / 0 / 0`** |

> 完整环境参数、S1–S9 隔离集成测试及原始 CSV 见 [秒杀压测与对账汇总报告](docs/eval/seckill-bench-summary.md) 与 [秒杀可靠性与死信重放手册](docs/seckill-reliability-runbook.md)。

---

## 文档与作品集导航

| 文档 | 内容说明 |
|---|---|
| [AI 探店助手 PRD 与指标体系](docs/product/ai-assistant-prd.md) | 痛点诊断、用户旅程、RAG vs Tool 分层、防幻觉卡片规范、CTR 北极星指标与 Badcase 飞轮 |
| [RAG/Agent 评测与 Badcase 迭代复盘](docs/eval/rag-agent-eval-review.md) | v1 基线诊断、v2 能力闭环与 v3 意图路由降本提速三版实测对照 |
| [秒杀可靠性验证与并发对账汇总](docs/eval/seckill-bench-summary.md) | S1–S9 集成测试与 3 轮并发压测原始数据索引 |
| [双轨求职简历要点与面试深挖手册](docs/career/resume-and-interview-guide.md) | AI 应用开发 & AI 产品实习双版本 STAR 话术与高频 QA |
| [pgvector 架构边界与验证说明](docs/pgvector-handoff.md) | MySQL 业务库与 PostgreSQL 向量库连接池隔离、增量同步与降级机制 |
| [秒杀可靠性与死信重放操作手册](docs/seckill-reliability-runbook.md) | 受理语义、故障分类、原子 DLQ Lua 与只读核对/原 ID 重放步骤 |

---

## 技术栈

| 层次 | 技术选型 | 核心职责 |
|---|---|---|
| 后端框架 | Spring Boot 4.1.1（JDK 17） | REST API、SSE 流式问答、全局鉴权与限流 |
| AI 引擎 | Spring AI 2.0.1（OpenAI 兼容协议） | `ChatClient` 流式对话、RAG、只读 Function Calling、`ToolContext` |
| 向量与业务库 | PostgreSQL 17 + `pgvector` · MySQL 8 + MyBatis-Plus 3.5.17 | 知识库向量隔离存储（HNSW + 增量同步）与业务事务持久化 |
| 缓存与消息 | Redis 7 + Lettuce + Redisson 4.7.0 + Lua | 多模式缓存、GEO、BitMap、会话记忆、秒杀 Stream 与原子 DLQ |
| 前端 SPA | Vue 3.5 + Vite 7 + Element Plus 2.14 + Pinia 3 + Vue Router 5 | 玻璃拟态移动优先 SPA、SSE 卡片流渲染、`/ai/insights` 指标看板 |
| 容器编排 | Docker Compose + Nginx | 前后端 + Redis + pgvector 一键启动与 SSE 无缓冲反代 |

---

## 核心 API 概览（AI 闭环新增与升级）

| 方法 | 路径 | 鉴权 | 说明 |
|---|---|---|---|
| `GET` | `/api/ai/chat/stream` | 需登录 | 标准 SSE（`text/event-stream`）：`status` / `delta` / `cards` / `done` / `error`，按 `u:<userId>:<cid>` 隔离会话记忆 |
| `POST` | `/api/ai/feedback` | 需登录 | 提交 👍/👎 与归因标签（`信息不准`/`推荐不符`/`没查到券`/`响应太慢`/`其他`） |
| `POST` | `/api/ai/card-click` | 需登录 | 上报推荐商铺/优惠券卡片点击转化，驱动 CTR 统计 |
| `GET` | `/api/ai/insights/summary` | 需登录 | 平台脱敏聚合指标（调用量、工具命中率、CTR、好评率、TTFT/总耗时 P50/P95、归因分布） |
| `GET` | `/api/ai/insights/badcases` | 需登录 | 查询自动脱敏手机号的点踩 Badcase 明细 |
| `GET` | `/api/ai/insights/badcases/export` | 需登录 | 一键导出兼容 `rag-eval` 格式的 NDJSON/JSONL 文件 |
| `GET` | `/api/ai/health` | 匿名 | AI 服务健康检查 |

> 主业务接口（`/user`、`/shop`、`/blog`、`/blog-comments`、`/follow`、`/message`、`/voucher`、`/voucher-order`、`/upload`）保持完整兼容，数据库增量表结构见 [migration_v3_ai_telemetry.sql](src/main/resources/db/migration_v3_ai_telemetry.sql)。

---

## 快速开始

### 方式一：Docker Compose 一键全栈启动（推荐演示）

```bash
# 1. 初始化业务 MySQL 数据库（若尚未导入）
mysql -u root -p < src/main/resources/db/hmdp.sql
# 存量环境仅补齐 AI 埋点表：
mysql -u root -p < src/main/resources/db/migration_v3_ai_telemetry.sql

# 2. 复制环境变量模板并填入 MySQL 密码与 AI_API_KEY（未填 Key 亦可降级启动）
cp .env.example .env

# 3. 启动 Redis + pgvector + Backend + Frontend(Nginx)
docker compose up --build -d
```

启动后浏览器访问 `http://localhost:8080`（AI 助手入口 `/ai`，指标看板 `/ai/insights`）。

### 方式二：本地源码开发与验证

```bash
# 1. 启动本地 pgvector 容器（可选，或使用默认 simple/redis 快照）
docker compose -f docker-compose.pgvector.yml up -d

# 2. 启动后端（端口 8081，或用 scripts/start_backend_local.sh 监听 8083）
export AI_API_KEY="sk-xxxx"
export HMDP_RAG_STORE="pgvector"
mvn spring-boot:run

# 3. 启动前端开发服务
cd frontend && npm install && npm run dev
```

### 自动化验证与复现命令

```bash
# 全量单元测试回归（无 Key 降级模式 + 隔离 Redis DB 15）
mvn test -Dspring.ai.openai.api-key= -Dspring.data.redis.database=15

# 秒杀可靠性隔离集成测试（S1–S9）
mvn test -Dseckill.it=true -Dspring.ai.openai.api-key= -Dspring.data.redis.database=15 \
  -Dtest=SeckillReliabilityIntegrationTest

# RAG / Agent 真实模型评测（v1: 40题 / v2·v3: 52题）
HMDP_RAG_STORE=pgvector mvn test -Drag.eval=true -Drag.eval.dataset=v3 \
  -Dspring.data.redis.database=15 -Dtest=RagLiveEvaluationTest

# 前端生产构建
cd frontend && npm run build
```

---

## 致谢与演进说明

本项目的基础本地生活业务域（商铺、探店笔记、点赞关注、基础秒杀骨架）源自经典 Java 点评教学底座，并保留原有 `com.hmdp` 包结构与表前缀以保证兼容性；在此之上独立完成了 Spring Boot 4 / Spring AI 2 升级、Vue 3 SPA 全量重构、pgvector RAG 与多工具 Agent 闭环、标准 SSE 防幻觉卡片、`/ai/insights` 观测与 Badcase 回流、秒杀 Stream 可靠性改造及全量实测评测体系建设。

## 许可证

MIT License
