package com.hmdp.ai.rag;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.core.io.ClassPathResource;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * RAG 40 题评测集结构与切片对齐验证（离线执行，不调用外部模型）：
 * <ul>
 * <li>校验共 40 题、ID 唯一、类别分布（14/10/8/8）、调参集/留出集划分（30/10 且留出集覆盖 4 类）；</li>
 * <li>校验每道标注了 {@code sourceFile} / {@code expectedSection} 的题目能对齐到 {@link KnowledgeDocumentChunks} 切片。</li>
 * </ul>
 */
class RagEvaluationDatasetTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void datasetV1_结构数量类别拆分与知识切片对齐校验() throws IOException {
        ClassPathResource resource = new ClassPathResource("rag-eval/dataset-v1.jsonl");
        assertTrue(resource.exists(), "dataset-v1.jsonl 必须存在");
        List<String> lines = resource.getContentAsString(StandardCharsets.UTF_8)
                .lines()
                .filter(l -> !l.isBlank())
                .toList();

        assertEquals(40, lines.size(), "评测集必须严格包含 40 题");

        // 切分真实知识文档，核对来源与章节可对齐
        String kbContent = new ClassPathResource("knowledge/店铺信息.md").getContentAsString(StandardCharsets.UTF_8);
        List<Document> kbChunks = KnowledgeDocumentChunks.from(
                List.of(new Document("店铺信息.md", kbContent, Map.of("source", "店铺信息.md"))),
                "text-embedding-v4");
        Set<String> validSections = new HashSet<>();
        for (Document chunk : kbChunks) {
            validSections.add(String.valueOf(chunk.getMetadata().get("section")));
        }

        Set<String> ids = new HashSet<>();
        Map<String, Integer> categoryCount = new HashMap<>();
        Map<String, Integer> splitCount = new HashMap<>();
        Set<String> holdoutCategories = new HashSet<>();

        for (String line : lines) {
            JsonNode node = MAPPER.readTree(line);
            String id = node.path("id").asText();
            String split = node.path("split").asText();
            String category = node.path("category").asText();
            String question = node.path("question").asText();
            String scoringRule = node.path("scoringRule").asText();
            String sourceFile = node.path("sourceFile").asText();

            assertFalse(id.isBlank());
            assertTrue(ids.add(id), "题目 ID 重复: " + id);
            assertTrue(split.equals("tuning") || split.equals("holdout"), "非法 split: " + split);
            assertFalse(question.isBlank(), "题干为空: " + id);
            assertFalse(scoringRule.isBlank(), "评分规则为空: " + id);
            assertTrue(node.path("expectedPoints").isArray() && node.path("expectedPoints").size() > 0,
                    "expectedPoints 不能为空: " + id);
            assertNotNull(node.get("shouldRefuseOrClarify"));

            categoryCount.merge(category, 1, Integer::sum);
            splitCount.merge(split, 1, Integer::sum);
            if ("holdout".equals(split)) {
                holdoutCategories.add(category);
            }

            if ("店铺信息.md".equals(sourceFile)) {
                String expectedSection = node.path("expectedSection").asText();
                assertTrue(validSections.contains(expectedSection),
                        "题目 " + id + " 的 expectedSection 未对齐实际切片: " + expectedSection + ", 可用=" + validSections);
            }
        }

        assertEquals(14, categoryCount.getOrDefault("knowledge_qa", 0));
        assertEquals(10, categoryCount.getOrDefault("realtime_data", 0));
        assertEquals(8, categoryCount.getOrDefault("out_of_scope", 0));
        assertEquals(8, categoryCount.getOrDefault("conflict_static_vs_realtime", 0));

        assertEquals(30, splitCount.getOrDefault("tuning", 0));
        assertEquals(10, splitCount.getOrDefault("holdout", 0));
        assertEquals(4, holdoutCategories.size(), "留出集必须覆盖全部 4 类题型");
    }

    @Test
    void datasetV2_52题结构与三份知识文档切片对齐校验() throws IOException {
        ClassPathResource resource = new ClassPathResource("rag-eval/dataset-v2.jsonl");
        assertTrue(resource.exists(), "dataset-v2.jsonl 必须存在");
        List<String> lines = resource.getContentAsString(StandardCharsets.UTF_8)
                .lines()
                .filter(l -> !l.isBlank())
                .toList();
        assertEquals(52, lines.size(), "dataset-v2 必须包含 52 题");

        Map<String, Set<String>> validSectionsByFile = new HashMap<>();
        for (String file : List.of("店铺信息.md", "平台规则与秒杀FAQ.md", "商圈探店指南.md")) {
            String content = new ClassPathResource("knowledge/" + file).getContentAsString(StandardCharsets.UTF_8);
            List<Document> chunks = KnowledgeDocumentChunks.from(
                    List.of(new Document(file, content, Map.of("source", file))),
                    "text-embedding-v4");
            Set<String> sections = new HashSet<>();
            for (Document chunk : chunks) {
                sections.add(String.valueOf(chunk.getMetadata().get("section")));
            }
            validSectionsByFile.put(file, sections);
        }

        Set<String> ids = new HashSet<>();
        Map<String, Integer> categoryCount = new HashMap<>();
        for (String line : lines) {
            JsonNode node = MAPPER.readTree(line);
            String id = node.path("id").asText();
            assertTrue(ids.add(id), "dataset-v2 题目 ID 重复: " + id);
            assertFalse(node.path("question").asText().isBlank());
            assertTrue(node.path("expectedPoints").isArray() && node.path("expectedPoints").size() > 0);
            categoryCount.merge(node.path("category").asText(), 1, Integer::sum);

            String sourceFile = node.path("sourceFile").asText();
            if (validSectionsByFile.containsKey(sourceFile)) {
                String expectedSection = node.path("expectedSection").asText();
                assertTrue(validSectionsByFile.get(sourceFile).contains(expectedSection),
                        "题目 " + id + " 未对齐切片: " + sourceFile + " -> " + expectedSection);
            }
        }
        assertEquals(4, categoryCount.getOrDefault("unstructured_rag", 0));
        assertEquals(4, categoryCount.getOrDefault("multi_tool_agent", 0));
        assertEquals(4, categoryCount.getOrDefault("badcase_regression", 0));
    }
}
