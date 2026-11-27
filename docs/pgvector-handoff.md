# MySQL 业务库＋PostgreSQL/pgvector 知识库

已接入可选的 `pgvector` 模式，业务 MySQL、秒杀事务和 Redis 会话记忆保持原有职责。
开发环境默认 `simple`，生产环境默认 `redis`；通过 `HMDP_RAG_STORE=pgvector` 显式启用。
Spring Boot 4.1.1、Spring AI 2.0.1、JDK 17 保持不变。

## 启用

```bash
docker compose -f docker-compose.pgvector.yml up -d
docker compose -f docker-compose.pgvector.yml ps

# AI_API_KEY 或兼容变量 API_KEY 需已在当前终端设置
export HMDP_RAG_STORE=pgvector
# 开发环境密码默认与 Compose 一致；生产必须显式设置
export HMDP_PG_PASSWORD=hmdp_dev_password
scripts/start_backend_local.sh
```

生产环境沿用原有 MySQL/Redis 环境变量，并额外设置 PostgreSQL 连接信息：

| 配置 | 默认值或用途 |
|---|---|
| `HMDP_RAG_STORE` | 开发 `simple`，生产 `redis`；设置 `pgvector` 启用 PostgreSQL |
| `HMDP_PG_URL` | `jdbc:postgresql://localhost:5432/hmdp_vector` |
| `HMDP_PG_USERNAME` | `hmdp` |
| `HMDP_PG_PASSWORD` | 开发有本地默认值，生产需提供 |
| `app.ai.rag.pgvector.schema` | `hmdp_ai`；仅允许小写 SQL 标识符 |
| `app.ai.rag.rebuild` | 默认 `false`；置 `true` 对所有当前片段重新向量化 |

应用不自动安装扩展。初始化脚本安装 `vector` 扩展；应用账号需要在目标 schema 建表、建索引及读写权限。
部署时应由数据库管理员提前准备这些权限，不需要给应用超级用户权限。

## 数据与连接边界

- `spring.datasource` 仍连接 MySQL。MyBatis、评论/消息 JdbcTemplate、ShopQueryTool 和业务事务使用原有连接。
- 只引入 `spring-ai-pgvector-store` 核心组件，不引入 pgvector 自动配置 starter。
- `PgVectorKnowledgeStore` 独立持有并关闭 Hikari 连接池，不注册额外的 DataSource、JdbcTemplate 或事务管理器 Bean。
- 知识库事务使用自己的 PostgreSQL 连接；不引入跨库事务。
- 店铺、优惠券、库存等实时数据通过 ShopQueryTool 查询 MySQL，知识库不成为这些数据的事实来源。
- Redis 继续负责登录态、缓存、限流、秒杀 Stream 和最近对话上下文。

## 向量与同步

- 表：`hmdp_ai.knowledge_vector`，UUID 主键，`content text`、`metadata jsonb`、`embedding vector(1024)`。
- 模型：`text-embedding-v4`；显式请求 1024 维；余弦距离；检索保持 Top-K=3、阈值 0.5。
- 索引：HNSW，`vector_cosine_ops`，`m=16`、`ef_construction=64`，查询使用 pgvector 默认 `ef_search=40`。
- Markdown 先按标题划分，再按 token 切分。ID 由来源、章节位置、片段位置确定，正文更新可复用 ID。
- 元数据包含 `source`、`section`、`chunkIndex`、`contentHash`、`version`、`embeddingModel`、`embeddingDimensions`。
- 启动时同步当前发布包内 `classpath:knowledge/*.md`：未变化片段不再调用 embedding；变化片段 upsert；缺失片段删除。
- 同步由 PostgreSQL 事务和 advisory lock 保护；失败时新增、更新和清理一起回滚。同版本多实例启动不会重复全量写入。
- 模型名或切分版本变化会重新向量化受影响的全部片段。1024 以外的配置或实际向量会被拒绝，避免复用不兼容向量。
- 调整维度属于后续结构变更：同时调整代码、模型配置及表结构，在新 schema 全量构建后切换。不会自动删表。
- `rebuild=true` 使用事务 upsert 重建，不清空整库、不删除业务表；成功后应改回 `false`，避免每次启动重算。

该表由发布包知识文档独占管理。删除 Markdown 后重新启动会清理对应片段；不要向该表手工添加需要长期保留的其他来源数据。
当前没有新增上传接口或知识库管理页面。不同发布版本不应同时向同一 schema 同步不同内容。

## 降级与健康检查

- 无 AI Key：沿用 FallbackChatModel 和 FallbackEmbeddingModel，返回原有配置提示；不创建 PostgreSQL 连接池，不读写知识库或快照。
- `simple` / `redis`：保留原有内存检索、快照恢复和快照失败重建流程。
- pgvector 启动连接或同步失败：应用继续启动，知识库增强关闭，聊天模型和 MySQL 工具查询继续可用。
- 运行中检索失败：该次返回空知识片段；后续检索继续尝试，数据库恢复后可恢复增强。
- 启动初始化失败的实例需要在数据库恢复后重启，重新同步知识库。
- Actuator 增加 `rag` 健康组件：pgvector 正常为 `UP`，降级为 `UNKNOWN`，不会因可选知识库故障把主业务标记为 `DOWN`。
- 健康检查只检查连接和知识表，不消耗模型 API 配额。生产继续隐藏健康详情；开发可临时设置 `management.endpoint.health.show-details=always` 查看。
- 连接获取超时 1.5 秒、建连超时 2 秒、SQL/套接字超时 5 秒；查询仍受外部 embedding 服务耗时影响。

## 验证命令

```bash
mvn compile

# 全量回归；强制无 Key，避免使用本机密钥，Redis DB 15 需预先确认为测试专用
mvn test -Dspring.ai.openai.api-key= -Dspring.data.redis.database=15

# 实际 PostgreSQL 集成：固定 1024 维测试 embedding，不调用外部模型
mvn test -Dpgvector.it=true \
  -Dtest=PgVectorKnowledgeStoreIntegrationTest,PgvectorApplicationIntegrationTest

# 显式 pgvector＋无 Key 的完整应用降级验证
mvn test -Dtest=AiFallbackContextTest -Dspring.ai.openai.api-key= \
  -Dapp.ai.rag.store=pgvector -Dapp.ai.rag.pgvector.schema=hmdp_it_no_key \
  -Dspring.data.redis.database=15
```

集成测试需要本机 MySQL、Redis、pgvector。可用 `-Dpgvector.url=...`、`-Dpgvector.username=...`、`-Dpgvector.password=...` 覆盖 PostgreSQL 测试连接。
默认测试连接为本地 `hmdp_vector`，密码读取 `HMDP_PG_PASSWORD`，缺省使用开发密码。
每个 PostgreSQL 集成测试创建随机 `hmdp_it_*` schema，并在结束时清理；应用集成测试使用 Redis DB 15 和随机 HTTP 端口。
未设置 `pgvector.it=true` 时，六个需要实际 PostgreSQL 的测试显式跳过；其余回归测试正常执行。

## 验证记录（2026-11-17）

- 环境：PostgreSQL 17 容器健康，pgvector 0.8.6；MySQL 业务数据包含 14 家商铺。
- `mvn compile` 通过；全量回归 102 项中 96 项通过、6 项需显式启用的 PostgreSQL 集成测试跳过，失败和错误均为 0。
- 六项 PostgreSQL 集成测试随后通过定向命令全部执行通过，失败和错误均为 0。
- 显式 pgvector＋无 AI Key 的完整应用测试通过；验证后数据库不存在 `hmdp_it_no_key` 或其他 `hmdp*` schema，未产生降级模式 DDL，也没有遗留集成测试 schema。
- 集成覆盖：幂等导入、更新和删除、模型变化、强制重建、维度拒绝、事务回滚、检索故障及恢复、连接池关闭。
- 完整后端测试确认容器内仅有一个业务 DataSource / JdbcTemplate，MyBatis 和事务管理器均绑定 MySQL。
- 真实 HTTP `/shop/1` 在 pgvector 正常及知识表不可用时均返回成功，AI 工具仍能查询 MySQL。
- 固定向量样本共 3 个片段、1024 维，Top-1 命中 3/3；Top-K=3 分别以 `menu.md`、`parking.md`、`refund.md` 为首条来源。
- 最后一次本地运行：重建 47.648ms；20 次检索平均 1.083ms，P95 为 1.250ms。测试使用固定关键词向量，不含外部 API 延迟，也不能视为真实模型召回质量评估。
- 未调用外部 embedding 或聊天模型，未执行前端构建或生产发布。

## 启用与真实模型验证（2026-11-18）

- 本次运行通过 `HMDP_RAG_STORE=pgvector` 启用；应用默认配置保持原有模式。
- 现有 `API_KEY` 通过进程环境传入，未写入项目文件、命令参数或验证记录；后端日志检查未发现密钥明文。
- 前端：http://127.0.0.1:8082/；后端：http://localhost:8083/。前后端保持运行。
- PostgreSQL、MySQL、Redis 使用现有本地实例；前端代理 `/api/shop/1` 返回 HTTP 200 和真实 MySQL 商铺数据。
- 启动时使用真实 `text-embedding-v4` 入库 4 个片段，全部为 1024 维；同步提交耗时 1893ms。
- 真实检索问题：请说明平台知识库中代金券 pay_value 的金额单位，4750 对应多少元，以及 type=0 代表哪种券。
- 使用真实查询向量，按应用一致的余弦距离、Top-K=3、阈值 0.5 检索，命中两条：

| 知识来源 | 章节 | 相似度 |
|---|---|---|
| 店铺信息.md | 3. 代金券表 (tb_voucher) | 0.711745 |
| 店铺信息.md | 1. 店铺类型表 (tb_shop_type) | 0.511530 |

- 查询向量 API 耗时 1171.998ms；数据库检索连同 Docker/psql 调用耗时 122.040ms，后者不等于纯 SQL 执行延迟。
- 经前端代理 `/api/ai/chat/stream` 调用真实聊天模型，HTTP 200，完整响应耗时 1745.464ms。
- 实际回答：金额单位是分；4750 分＝47.50 元；type=0 代表普通券。断言通过，未出现配置缺失或降级错误提示。
- 只验证本次代表性问题，未进行批量召回率评测、并发压测或生产发布。

实现依据：[Spring AI pgvector 文档](https://docs.spring.io/spring-ai/reference/api/vectordbs/pgvector.html)、[Spring AI 2.0.1 PgVectorStore 源码](https://github.com/spring-projects/spring-ai/blob/v2.0.1/vector-stores/spring-ai-pgvector-store/src/main/java/org/springframework/ai/vectorstore/pgvector/PgVectorStore.java)、[Spring Boot 多数据源说明](https://docs.spring.io/spring-boot/how-to/data-access.html)。
