package com.hmdp.ai.rag.store;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.ai.vectorstore.pgvector.PgVectorStore;
import org.springframework.ai.vectorstore.pgvector.PgVectorStore.PgDistanceType;
import org.springframework.boot.health.contributor.Health;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.Assert;

import com.hmdp.ai.rag.KnowledgeDocumentChunks;
import com.zaxxer.hikari.HikariDataSource;

/** 独立连接池的知识库：同步原子提交，检索失败时跳过 RAG，业务库不受影响。 */
public class PgVectorKnowledgeStore implements VectorStore, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(PgVectorKnowledgeStore.class);
    private final HikariDataSource dataSource;
    private final JdbcTemplate jdbc;
    private final PgVectorStore delegate;
    private final String schema;
    private final String table;
    private volatile boolean initialized;

    public PgVectorKnowledgeStore(HikariDataSource dataSource, EmbeddingModel embeddingModel, String schema) {
        Assert.isTrue(schema != null && schema.matches("[a-z][a-z0-9_]{0,62}"), "知识库 schema 必须是小写 SQL 标识符");
        this.dataSource = dataSource;
        this.schema = schema;
        this.table = schema + ".knowledge_vector";
        this.jdbc = new JdbcTemplate(dataSource);
        this.jdbc.setQueryTimeout(5);
        // 不向容器暴露 DataSource/JdbcTemplate Bean，保留 MySQL 自动配置及业务事务。
        this.delegate = PgVectorStore.builder(jdbc, embeddingModel)
                .schemaName(schema).vectorTableName("knowledge_vector")
                .dimensions(KnowledgeDocumentChunks.DIMENSIONS)
                .distanceType(PgDistanceType.COSINE_DISTANCE).initializeSchema(false).build();
    }

    public void synchronize(List<Document> documents, boolean rebuild) {
        Set<String> ids = new HashSet<>();
        for (Document document : documents) {
            Assert.isTrue(ids.add(document.getId()), "知识片段 ID 重复");
        }
        long started = System.nanoTime();
        TransactionTemplate transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        transaction.executeWithoutResult(status -> {
            // 多实例串行同步同一知识库，避免并发导入或清理相互覆盖。
            jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", rs -> { }, table);
            jdbc.execute("CREATE SCHEMA IF NOT EXISTS " + schema);
            jdbc.execute("CREATE TABLE IF NOT EXISTS " + table + " (id uuid PRIMARY KEY, content text NOT NULL, "
                    + "metadata jsonb NOT NULL, embedding vector(" + KnowledgeDocumentChunks.DIMENSIONS + ") NOT NULL)");
            String vectorType = jdbc.queryForObject("SELECT format_type(atttypid, atttypmod) FROM pg_attribute "
                    + "WHERE attrelid = ?::regclass AND attname = 'embedding'", String.class, table);
            Assert.state(("vector(" + KnowledgeDocumentChunks.DIMENSIONS + ")").equals(vectorType),
                    "知识库向量维度不匹配，需在独立 schema 全量重建");
            jdbc.execute("CREATE INDEX IF NOT EXISTS knowledge_vector_hnsw ON " + table
                    + " USING hnsw (embedding vector_cosine_ops) WITH (m = 16, ef_construction = 64)");

            Map<String, Map<String, String>> existing = new HashMap<>();
            jdbc.query("SELECT id, metadata->>'contentHash' AS hash, metadata->>'version' AS version, "
                    + "metadata->>'embeddingModel' AS model, metadata->>'embeddingDimensions' AS dimensions FROM " + table,
                    rs -> {
                        Map<String, String> metadata = new HashMap<>();
                        metadata.put("contentHash", rs.getString("hash"));
                        metadata.put("version", rs.getString("version"));
                        metadata.put("embeddingModel", rs.getString("model"));
                        metadata.put("embeddingDimensions", rs.getString("dimensions"));
                        existing.put(rs.getString("id"), metadata);
                    });
            List<Document> changed = documents.stream().filter(document -> {
                Map<String, String> old = existing.get(document.getId());
                return rebuild || old == null || old.entrySet().stream()
                        .anyMatch(entry -> !String.valueOf(document.getMetadata().get(entry.getKey())).equals(entry.getValue()));
            }).toList();
            if (!changed.isEmpty()) {
                delegate.add(changed);
            }
            List<String> deleted = existing.keySet().stream().filter(id -> !ids.contains(id)).toList();
            if (!deleted.isEmpty()) {
                delegate.delete(deleted);
            }
            log.info("pgvector 知识库同步：总片段={}，更新={}，删除={}", documents.size(), changed.size(), deleted.size());
        });
        initialized = true;
        log.info("pgvector 知识库同步提交完成，耗时={}ms", (System.nanoTime() - started) / 1_000_000);
    }

    @Override
    public List<Document> similaritySearch(SearchRequest request) {
        if (!initialized) {
            return List.of();
        }
        try {
            return delegate.similaritySearch(request);
        } catch (RuntimeException e) {
            log.warn("pgvector 检索失败，本次跳过知识库增强：{}", e.getClass().getSimpleName());
            return List.of();
        }
    }

    @Override
    public void add(List<Document> documents) {
        Assert.state(initialized, "pgvector 知识库尚未初始化");
        delegate.add(documents);
    }

    @Override
    public void delete(List<String> ids) {
        Assert.state(initialized, "pgvector 知识库尚未初始化");
        delegate.delete(ids);
    }

    @Override
    public void delete(Filter.Expression filterExpression) {
        Assert.state(initialized, "pgvector 知识库尚未初始化");
        delegate.delete(filterExpression);
    }

    public Health health() {
        if (!initialized) {
            return Health.unknown().withDetail("store", "pgvector").withDetail("rag", "初始化失败，重启后重试").build();
        }
        try {
            jdbc.queryForList("SELECT 1 FROM " + table + " LIMIT 1");
            return Health.up().withDetail("store", "pgvector").build();
        } catch (RuntimeException e) {
            // 可选知识库故障不将整个应用标记为 DOWN。
            return Health.unknown().withDetail("store", "pgvector").withDetail("rag", "暂不可用").build();
        }
    }

    @Override
    public void close() {
        dataSource.close();
    }
}
