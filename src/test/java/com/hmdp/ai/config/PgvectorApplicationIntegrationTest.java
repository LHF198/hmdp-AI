package com.hmdp.ai.config;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;

import javax.sql.DataSource;

import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;

import com.hmdp.ai.rag.StubEmbeddingModel;
import com.hmdp.ai.rag.store.PgVectorKnowledgeStore;
import com.hmdp.ai.tool.ShopQueryTool;
import com.hmdp.mapper.ShopMapper;

import jakarta.annotation.Resource;

@EnabledIfSystemProperty(named = "pgvector.it", matches = "true")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.ai.rag.store=pgvector", "app.ai.memory.type=memory", "spring.data.redis.database=15",
        "spring.ai.openai.api-key=pgvector-integration-test" })
@Import(PgvectorApplicationIntegrationTest.TestEmbeddingConfiguration.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PgvectorApplicationIntegrationTest {

    private static final String SCHEMA = "hmdp_it_app_" + UUID.randomUUID().toString().replace("-", "");
    private static final String URL = System.getProperty("pgvector.url", "jdbc:postgresql://localhost:5432/hmdp_vector");
    private static final String USER = System.getProperty("pgvector.username", "hmdp");
    private static final String PASSWORD = System.getProperty("pgvector.password",
            System.getenv().getOrDefault("HMDP_PG_PASSWORD", "hmdp_dev_password"));

    @Resource
    private ApplicationContext context;
    @Resource
    private Environment environment;
    @Resource
    private DataSource dataSource;
    @Resource
    private JdbcTemplate jdbcTemplate;
    @Resource
    private SqlSessionFactory sqlSessionFactory;
    @Resource
    private PlatformTransactionManager transactionManager;
    @Resource
    private ShopMapper shopMapper;
    @Resource
    private ShopQueryTool shopQueryTool;
    @Resource
    private VectorStore vectorStore;

    @DynamicPropertySource
    static void 隔离测试知识库(DynamicPropertyRegistry properties) {
        properties.add("app.ai.rag.pgvector.url", () -> URL);
        properties.add("app.ai.rag.pgvector.username", () -> USER);
        properties.add("app.ai.rag.pgvector.password", () -> PASSWORD);
        properties.add("app.ai.rag.pgvector.schema", () -> SCHEMA);
    }

    @Test
    void 业务始终使用MySQL且pgvector故障不阻断商铺接口() throws Exception {
        assertInstanceOf(PgVectorKnowledgeStore.class, vectorStore);
        assertEquals(1, context.getBeansOfType(DataSource.class).size());
        assertEquals(1, context.getBeansOfType(JdbcTemplate.class).size());
        assertSame(dataSource, jdbcTemplate.getDataSource());
        assertSame(dataSource, sqlSessionFactory.getConfiguration().getEnvironment().getDataSource());
        assertSame(dataSource, ((DataSourceTransactionManager) transactionManager).getDataSource());
        try (var connection = dataSource.getConnection()) {
            assertTrue(connection.getMetaData().getURL().startsWith("jdbc:mysql:"));
        }
        assertNotNull(shopMapper.selectById(1L));
        assertFalse(shopQueryTool.queryShops("美食", null).isEmpty());
        assertFalse(vectorStore.similaritySearch("平台店铺分类").isEmpty());
        assertEquals(Status.UP, context.getBean("ragHealthIndicator", HealthIndicator.class).health().getStatus());
        assertShopEndpoint();

        pgJdbc().execute("DROP TABLE " + SCHEMA + ".knowledge_vector");
        assertTrue(vectorStore.similaritySearch("平台店铺分类").isEmpty());
        assertEquals(Status.UNKNOWN, context.getBean("ragHealthIndicator", HealthIndicator.class).health().getStatus());
        assertFalse(shopQueryTool.queryVouchers(1L, null).isEmpty());
        assertShopEndpoint();
    }

    private void assertShopEndpoint() throws Exception {
        URI uri = URI.create("http://localhost:" + environment.getRequiredProperty("local.server.port") + "/shop/1");
        HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("\"success\":true"));
        assertTrue(response.body().contains("103茶餐厅"));
    }

    @AfterAll
    void 清理测试schema() {
        pgJdbc().execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
    }

    private JdbcTemplate pgJdbc() {
        return new JdbcTemplate(new DriverManagerDataSource(URL, USER, PASSWORD));
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestEmbeddingConfiguration {
        @Bean
        @Primary
        EmbeddingModel testEmbeddingModel() {
            return new StubEmbeddingModel(1024);
        }
    }
}
