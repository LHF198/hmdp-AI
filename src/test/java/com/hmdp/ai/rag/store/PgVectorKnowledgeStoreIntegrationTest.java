package com.hmdp.ai.rag.store;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.boot.health.contributor.Status;
import org.springframework.jdbc.core.JdbcTemplate;

import com.hmdp.ai.rag.KnowledgeDocumentChunks;
import com.hmdp.ai.rag.StubEmbeddingModel;
import com.zaxxer.hikari.HikariDataSource;

/** 显式启用 -Dpgvector.it=true；每个测试只创建和清理自己的随机 schema。 */
@EnabledIfSystemProperty(named = "pgvector.it", matches = "true")
class PgVectorKnowledgeStoreIntegrationTest {

    private HikariDataSource dataSource;
    private JdbcTemplate jdbc;
    private PgVectorKnowledgeStore store;
    private KeywordEmbeddingModel model;
    private String schema;
    private String table;

    @BeforeEach
    void 创建隔离知识库() {
        schema = "hmdp_it_" + UUID.randomUUID().toString().replace("-", "");
        table = schema + ".knowledge_vector";
        dataSource = new HikariDataSource();
        dataSource.setJdbcUrl(System.getProperty("pgvector.url", "jdbc:postgresql://localhost:5432/hmdp_vector"));
        dataSource.setUsername(System.getProperty("pgvector.username", "hmdp"));
        dataSource.setPassword(System.getProperty("pgvector.password",
                System.getenv().getOrDefault("HMDP_PG_PASSWORD", "hmdp_dev_password")));
        dataSource.setMaximumPoolSize(2);
        dataSource.setMinimumIdle(0);
        dataSource.setConnectionTimeout(1500);
        jdbc = new JdbcTemplate(dataSource);
        model = new KeywordEmbeddingModel();
        store = new PgVectorKnowledgeStore(dataSource, model, schema);
    }

    @AfterEach
    void 清理测试独占schema和连接池() {
        try {
            jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        } finally {
            store.close();
        }
        assertTrue(dataSource.isClosed());
    }

    @Test
    void 同步支持幂等更新删除重建和模型变化() {
        List<Document> original = chunks("guide.md", "### 火锅\n火锅招牌菜是牛肉。\n### 停车\n停车优惠为免费两小时。", "test-v1");
        store.synchronize(original, false);
        assertEquals(2L, count());
        int embedded = model.embedded;
        store.synchronize(original, false);
        assertEquals(embedded, model.embedded, "重复导入不应调用 embedding");
        assertEquals(2L, count());

        List<Document> updated = chunks("guide.md", "### 火锅\n火锅招牌菜改成羊肉。", "test-v1");
        store.synchronize(updated, false);
        assertEquals(1L, count());
        assertEquals(original.get(0).getId(), updated.get(0).getId());
        assertTrue(store.similaritySearch("火锅招牌菜").get(0).getText().contains("羊肉"));
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM " + table
                + " WHERE content LIKE '%牛肉%' OR content LIKE '%停车%'", Long.class));

        embedded = model.embedded;
        store.synchronize(updated, true);
        assertTrue(model.embedded > embedded, "显式重建必须重新向量化");
        embedded = model.embedded;
        store.synchronize(chunks("guide.md", "### 火锅\n火锅招牌菜改成羊肉。", "test-v2"), false);
        assertTrue(model.embedded > embedded, "模型改变必须重新向量化");
        assertEquals("test-v2", jdbc.queryForObject("SELECT metadata->>'embeddingModel' FROM " + table, String.class));

        store.synchronize(List.of(), false);
        assertEquals(0L, count());
        assertEquals(Status.UP, store.health().getStatus());
    }

    @Test
    void 向量化失败回滚更新和删除并保留旧知识() {
        store.synchronize(chunks("guide.md", "### 火锅\n火锅提供牛肉菜品。\n### 停车\n停车提供免费车位。", "test-v1"), false);
        model.fail = true;
        assertThrows(RuntimeException.class, () -> store.synchronize(
                chunks("guide.md", "### 火锅\n火锅新菜单全部更新。", "test-v1"), true));
        assertEquals(2L, count());
        assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE content LIKE '%牛肉%'", Long.class));
        assertTrue(store.similaritySearch("火锅").isEmpty(), "embedding 故障也应降级");
        model.fail = false;
        assertFalse(store.similaritySearch("火锅").isEmpty());
    }

    @Test
    void 检索表故障时安全回退且恢复后能再次检索() {
        List<Document> documents = chunks("guide.md", "### 停车\n停车提供地下车库。", "test-v1");
        store.synchronize(documents, false);
        jdbc.execute("DROP TABLE " + table);
        assertTrue(store.similaritySearch("停车").isEmpty());
        assertEquals(Status.UNKNOWN, store.health().getStatus());
        store.synchronize(documents, false);
        assertFalse(store.similaritySearch("停车").isEmpty());
        assertEquals(Status.UP, store.health().getStatus());
    }

    @Test
    void 向量维度错误拒绝写入且DDL随事务回滚() {
        PgVectorKnowledgeStore wrongDimensions = new PgVectorKnowledgeStore(dataSource, new StubEmbeddingModel(3), schema);
        assertThrows(RuntimeException.class, () -> wrongDimensions.synchronize(
                chunks("guide.md", "### 停车\n停车提供地下车库。", "test-v1"), false));
        assertNull(jdbc.queryForObject("SELECT to_regclass(?)::text", String.class, table));
    }

    @Test
    void 测量固定向量的检索结果和延迟() {
        List<Document> documents = List.of(
                new Document("### 火锅\n火锅招牌是牛肉。", Map.of("source", "menu.md")),
                new Document("### 停车\n停车可免费两小时。", Map.of("source", "parking.md")),
                new Document("### 退款\n退款请联系客服。", Map.of("source", "refund.md")));
        List<Document> chunks = KnowledgeDocumentChunks.from(documents, "test-keyword-1024");
        long start = System.nanoTime();
        store.synchronize(chunks, true);
        double rebuildMs = (System.nanoTime() - start) / 1_000_000.0;
        String[] queries = {"火锅", "停车", "退款"};
        String[] expected = {"menu.md", "parking.md", "refund.md"};
        for (int i = 0; i < queries.length; i++) {
            List<Document> hits = store.similaritySearch(SearchRequest.builder().query(queries[i])
                    .topK(3).similarityThreshold(0).build());
            assertEquals(expected[i], hits.get(0).getMetadata().get("source"));
            System.out.println("PGVECTOR_TOPK " + queries[i] + " -> "
                    + hits.stream().map(hit -> hit.getMetadata().get("source")).toList());
        }
        double[] timings = new double[20];
        for (int i = 0; i < timings.length; i++) {
            start = System.nanoTime();
            assertFalse(store.similaritySearch("火锅").isEmpty());
            timings[i] = (System.nanoTime() - start) / 1_000_000.0;
        }
        Arrays.sort(timings);
        System.out.printf(Locale.ROOT, "PGVECTOR_METRICS chunks=%d dimensions=1024 synthetic_top1=3/3 "
                + "rebuild_ms=%.3f mean_ms=%.3f p95_ms=%.3f%n", chunks.size(), rebuildMs,
                Arrays.stream(timings).average().orElseThrow(), timings[18]);
        String index = jdbc.queryForObject("SELECT indexdef FROM pg_indexes WHERE schemaname=? "
                + "AND indexname='knowledge_vector_hnsw'", String.class, schema);
        assertTrue(index.contains("hnsw") && index.contains("vector_cosine_ops"));
    }

    private long count() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
    }

    private List<Document> chunks(String source, String text, String embeddingModel) {
        return KnowledgeDocumentChunks.from(List.of(new Document(text, Map.of("source", source))), embeddingModel);
    }

    private static class KeywordEmbeddingModel extends StubEmbeddingModel {
        int embedded;
        boolean fail;

        KeywordEmbeddingModel() {
            super(1024);
        }

        @Override
        public EmbeddingResponse call(EmbeddingRequest request) {
            return new EmbeddingResponse(java.util.stream.IntStream.range(0, request.getInstructions().size())
                    .mapToObj(i -> new Embedding(vector(request.getInstructions().get(i)), i)).toList());
        }

        @Override
        public float[] embed(Document document) {
            return vector(document.getText());
        }

        private float[] vector(String text) {
            if (fail) {
                throw new IllegalStateException("测试向量化失败");
            }
            embedded++;
            float[] result = new float[1024];
            result[0] = 0.1f;
            result[text.contains("火锅") ? 1 : text.contains("停车") ? 2 : text.contains("退款") ? 3 : 4] = 1;
            return result;
        }
    }
}
