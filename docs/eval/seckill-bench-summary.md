# 秒杀可靠性验证与并发对账汇总报告

> 本文基于 2026-12-03 本地隔离环境实测生成，所有吞吐、延迟与库存对账数据均对应 `docs/eval/` 下的原始 CSV 与 Markdown 记录，不包含任何未经复测的估算值。

## 1. 测试环境与隔离边界

| 维度 | 配置 |
|---|---|
| 操作系统 / 硬件 | macOS (arm64) |
| 运行时 | OpenJDK 17.0.20 · Spring Boot 4.1.1 · Redisson 4.7.0 |
| 存储与消息 | MySQL 8.4.9（本地 `hmdp` 库，独占测试券 ID，测后自动清理）· Redis 8.8（独占 DB 15，与日常 DB 0/1 严格隔离） |
| 消费架构 | 单实例 `VoucherOrderHandler`（消费者组 `g1` / 消费者 `c1`），启动及主循环主动有上限排空 pending，`NOGROUP` 自动以 `0-0` 重建，死信由 `dlq_transfer.lua` 原子去重并 XACK |
| 压测隔离 | 测试后端独立监听 `127.0.0.1:8084`，关闭代理干扰（`NO_PROXY=127.0.0.1,localhost`），提前预置 200 个真实用户登录 Token 于 Redis DB 15，避免登录耗时混入下单链路 |

## 2. 隔离可靠性集成测试（`SeckillReliabilityIntegrationTest`）

执行命令：

```bash
mvn test -Dseckill.it=true -Dspring.ai.openai.api-key= -Dspring.data.redis.database=15 -Dtest=SeckillReliabilityIntegrationTest
```

| 场景 | 验证内容 | 实测结果 |
|---|---|---|
| **S1 同用户并发** | 同券同用户 50 线程同时抢购（初始库存 20） | 准入成功 `1` 次，其余 49 次 Lua 一人一单拦截；异步落库 `1` 单；Redis 剩余库存 `19`，MySQL 剩余库存 `19`（通过） |
| **S2 最后 1 件库存争抢** | 50 名不同用户同时争抢最后 1 件库存（初始库存 1） | 准入成功 `1` 次，其余 49 次库存不足拒绝；异步落库 `1` 单；Redis/MySQL 剩余库存均为 `0`，无超卖（通过） |
| **S7 畸形死信原子转移与去重** | 向 `stream.orders` 注入畸形载荷并连续两次触发 `moveToDlq` | 首次 `dlq_transfer.lua` 返回 `dedupStatus=1` 原子入 DLQ 并 XACK；二次返回 `dedupStatus=2` 幂等去重，不重复追加死信（通过） |

> 补充说明：实施过程同时修复了 `SeckillReliabilityIntegrationTest` 中 `Executors.newFixedThreadPool(16)` 与 50 线程 `CountDownLatch(50)` 引发的线程池饥饿死锁，并在 `VoucherOrderServiceImplTest` 中通过 18 项单元测试覆盖了瞬态异常退避、同订单幂等确认、同用户不同订单冲突转 DLQ、`NOGROUP` 建组与启动 pending 恢复。

## 3. 三档并发压测与自动对账实测

脚本：[scripts/seckill_reliability_bench.sh](../../scripts/seckill_reliability_bench.sh)

| 轮次 | 并发 / 请求数 | 初始库存 N | 受理吞吐 (req/s) | 受理成功 A | 业务拒绝 | HTTP 异常 | 受理 P50 / P95 / P99 (ms) | Redis 剩余 | MySQL 剩余 | MySQL 订单 D | Pending | 对账差额 (`N-D-剩余`) | 原始记录 |
|---|---:|---:|---:|---:|---:|---:|---|---:|---:|---:|---:|---:|---|
| Round 1（充足库存） | 10 / 50 | 50 | 166.67 | 50 | 0 | 0 | 10.98 / 113.94 / 115.68 | 0 | 0 | 50 | 0 | **0** | [seckill-20261203-203802.md](seckill-20261203-203802.md) / [CSV](seckill-20261203-203802.csv) |
| Round 2（高争抢超量） | 30 / 150 | 100 | 505.05 | 100 | 50 | 0 | 18.09 / 34.17 / 40.48 | 0 | 0 | 100 | 0 | **0** | [seckill-20261203-203807.md](seckill-20261203-203807.md) / [CSV](seckill-20261203-203807.csv) |
| Round 3（高争抢 2x） | 50 / 200 | 100 | 877.19 | 100 | 100 | 0 | 12.49 / 22.98 / 26.06 | 0 | 0 | 100 | 0 | **0** | [seckill-20261203-203812.md](seckill-20261203-203812.md) / [CSV](seckill-20261203-203812.csv) |

## 4. 关键结论与工程边界

1. **正确性零偏差**：3 轮共 400 次并发请求、250 个有效库存配额全部准确兑现（超卖 `0`、重复下单 `0`、HTTP 异常 `0`、Pending 残留 `0`、Redis 与 MySQL 最终库存差额 `0`）。
2. **首轮冷启动波动**：Round 1 的 P95（113.94 ms）包含 JVM JIT 与首次连接池预热开销；Round 2 / Round 3 热态下受理 P95 稳定在 **22.98–34.17 ms**，吞吐随并发提升至 **877.19 req/s**。
3. **语义与部署边界**：接口返回 `orderId` 仅代表 Lua 预扣与入队受理完成，实际落库由单实例异步线程保障最终一致；多实例水平扩展时需将固定消费者名 `c1` 改为实例唯一标识并补充 `XAUTOCLAIM` 接管逻辑。
