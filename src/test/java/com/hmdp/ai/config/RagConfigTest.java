package com.hmdp.ai.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.util.List;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;

import com.hmdp.ai.rag.StubEmbeddingModel;
import com.hmdp.ai.rag.store.PgVectorKnowledgeStore;
import com.hmdp.ai.rag.store.VectorSnapshotRepository;

class RagConfigTest {

    private ApplicationContextRunner runner(EmbeddingModel model) {
        return new ApplicationContextRunner().withUserConfiguration(RagConfig.class)
                .withBean(EmbeddingModel.class, () -> model)
                .withBean(StringRedisTemplate.class, () -> mock(StringRedisTemplate.class))
                .withPropertyValues("app.ai.rag.pgvector.url=jdbc:postgresql://127.0.0.1:1/unavailable",
                        "app.ai.rag.pgvector.username=test", "app.ai.rag.pgvector.password=test",
                        "spring.ai.openai.embedding.model=test-model");
    }

    @Test
    void 默认仍使用文件快照和内存检索() {
        runner(new FallbackEmbeddingModel()).run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(VectorSnapshotRepository.class);
            assertThat(context.getBean(VectorStore.class)).isInstanceOf(SimpleVectorStore.class);
        });
    }

    @Test
    void Redis快照模式仍可装配() {
        runner(new FallbackEmbeddingModel()).withPropertyValues("app.ai.rag.store=redis").run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(VectorSnapshotRepository.class);
            assertThat(context.getBean(VectorStore.class)).isInstanceOf(SimpleVectorStore.class);
        });
    }

    @Test
    void 无Key选择pgvector也不创建连接或访问快照() {
        runner(new FallbackEmbeddingModel()).withPropertyValues("app.ai.rag.store=pgvector",
                "app.ai.rag.pgvector.schema=无Key时不应读取的非法配置").run(context -> {
            assertThat(context).hasNotFailed().doesNotHaveBean(DataSource.class)
                    .doesNotHaveBean(JdbcTemplate.class).doesNotHaveBean(VectorSnapshotRepository.class);
            assertThat(context.getBean(VectorStore.class)).isInstanceOf(SimpleVectorStore.class);
            assertThat(context.getBean(HealthIndicator.class).health().getStatus()).isEqualTo(Status.UNKNOWN);
        });
    }

    @Test
    void 配置维度错误时停止知识库初始化() {
        runner(new StubEmbeddingModel(1024)).withPropertyValues("app.ai.rag.store=pgvector",
                "spring.ai.openai.embedding.dimensions=768").run(context -> {
            assertThat(context).hasNotFailed();
            PgVectorKnowledgeStore store = (PgVectorKnowledgeStore) context.getBean(VectorStore.class);
            assertThat(store.health().getStatus()).isEqualTo(Status.UNKNOWN);
            assertThat(store.similaritySearch("附近商店")).isEmpty();
        });
    }

    @Test
    void pgvector不可用时保留MySQL默认连接和事务() {
        runner(new StubEmbeddingModel(1024)).withPropertyValues("app.ai.rag.store=pgvector",
                "spring.datasource.url=jdbc:mysql://localhost:3306/hmdp",
                "spring.datasource.username=test", "spring.datasource.password=test")
                .withConfiguration(AutoConfigurations.of(DataSourceAutoConfiguration.class,
                        JdbcTemplateAutoConfiguration.class, DataSourceTransactionManagerAutoConfiguration.class))
                .run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(DataSource.class).hasSingleBean(JdbcTemplate.class);
                    DataSource business = context.getBean(DataSource.class);
                    assertThat(context.getBean(JdbcTemplate.class).getDataSource()).isSameAs(business);
                    assertThat(context.getBean(JdbcTransactionManager.class).getDataSource()).isSameAs(business);
                    PgVectorKnowledgeStore store = (PgVectorKnowledgeStore) context.getBean(VectorStore.class);
                    assertThat(store.similaritySearch("附近商店")).isEqualTo(List.of());
                    assertThat(store.health().getStatus()).isEqualTo(Status.UNKNOWN);
                });
    }
}
