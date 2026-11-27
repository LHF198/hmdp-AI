# 秒杀可靠性与死信重放操作手册

## 1. 受理与落库语义

- `POST /voucher-order/seckill/{id}` 执行 `seckill.lua` 后返回字符串订单号 `orderId`，仅表示**请求已受理并预扣 Redis 库存、写入 `stream.orders`**，不代表 MySQL 订单事务已提交。
- 异步消费线程 `VoucherOrderHandler` 采用单应用实例固定消费者组/消费者（`g1` / `c1`），启动和主循环均主动执行有上限的 `drainPendingBatch()`，避免仅靠新消息异常才触发 pending 恢复，也避免单条坏消息阻塞新消息。
- 消费者组缺失（`NOGROUP`）时自动调用 `ensureStreamGroup()` 显式以 `0-0` 起点建组并退避。

## 2. 故障分类与死信策略

| 场景 | 处理方式 | 是否进 DLQ | 库存预留处置 |
|---|---|---|---|
| 短暂 DB/Redis 连接或锁竞争 | 保留 pending，退避重试 | 否 | 保留预留，恢复后自动落库 |
| 同订单 ID 重投（如提交后 ACK 失败） | 幂等确认并 XACK | 否 | 已落库，不重复扣减 |
| 畸形载荷 / 缺少正整数 ID | 立即原子转入 DLQ 并 XACK | 是 (`MALFORMED_PAYLOAD`) | 人工核对 |
| 同用户同券不同订单 ID 冲突 | 记录冲突、原子转 DLQ 并 XACK | 是 (`USER_VOUCHER_CONFLICT`) | 不冒充成功，人工核对 |
| 连续 3 次非瞬态异常（如 `save` 返回 false） | 原子转 DLQ、XACK 并清理计数 | 是 (`PERMANENT_FAILURE`) | **不自动返还库存**（DB 状态未知时禁止补偿） |

死信转移由 `src/main/resources/dlq_transfer.lua` 在单次 Lua 调用中完成 `SISMEMBER(seckill:dlq:seen)` 去重、`XADD stream.orders.dlq`、`SADD` 与 `XACK stream.orders g1 <id>`，避免写 DLQ 后 ACK 失败产生重复死信。

## 3. S1–S9 验收与可复现脚本

- **隔离集成测试**（需本机测试 MySQL 与隔离 Redis DB ≥ 2，默认跳过）：
  ```bash
  mvn test -Dseckill.it=true -Dspring.data.redis.database=15 -Dtest=SeckillReliabilityIntegrationTest
  ```
- **压测与自动对账脚本**（输出原始 CSV 与 Markdown 报告至 `docs/eval/`）：
  ```bash
  VOUCHER_ID=10 TOKENS_FILE=/tmp/tokens.txt scripts/seckill_reliability_bench.sh --concurrency 20 --requests 100
  ```
- **DLQ 只读核对（默认 `--dry-run`）**：
  ```bash
  scripts/seckill_dlq_replay.sh --dry-run --redis-db 15
  ```
- **显式原订单 ID 重放（仅限隔离测试环境，且不重跑 `seckill.lua`）**：
  ```bash
  scripts/seckill_dlq_replay.sh --replay --order-id <ORDER_ID> --redis-db 15 --confirm-test-env
  ```
  注：重放脚本拒绝操作 Redis DB 0 或 DB 1；生产/日常环境处置前需先核对 MySQL `tb_voucher_order` 与 DLQ 记录后单独审批。
