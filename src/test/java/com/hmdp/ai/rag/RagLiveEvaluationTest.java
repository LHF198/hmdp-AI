package com.hmdp.ai.rag;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;

import com.hmdp.ai.config.FallbackChatModel;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 真实模型 RAG 40 题评测驱动（默认跳过，需显式传入 {@code -Drag.eval=true} 且配置 AI_API_KEY）。
 * <p>
 * 分两条链采集并落盘原始 JSONL 与汇总 Markdown 至 {@code docs/eval/}：
 * <ul>
 * <li>Track 1（纯检索）：调用 VectorStore Top-K=3, threshold=0.5，统计 Hit@3、Recall@3 与检索耗时；</li>
 * <li>Track 2（端到端）：每题独立会话调用 ChatClient（含记忆 + RAG + ShopQueryTool），记录回答、耗时与 token usage。</li>
 * </ul>
 * 通过 {@code -Drag.eval.maxCalls=90} 控制最大 API 调用预算，防止意外超额消费。
 */
@SpringBootTest
class RagLiveEvaluationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired
    private VectorStore vectorStore;

    @Autowired
    private ChatClient chatClient;

    @Autowired
    private org.springframework.ai.chat.model.ChatModel chatModel;

    @Value("${app.ai.rag.store:simple}")
    private String storeType;

    @Value("${spring.ai.openai.chat.model:qwen-flash}")
    private String chatModelName;

    @Value("${spring.ai.openai.embedding.model:text-embedding-v4}")
    private String embeddingModelName;

    @Value("${spring.ai.openai.embedding.dimensions:1024}")
    private int dimensions;

    @BeforeAll
    static void checkOptIn() {
        Assumptions.assumeTrue("true".equalsIgnoreCase(System.getProperty("rag.eval")),
                "未传入 -Drag.eval=true，跳过真实模型 RAG 评测");
    }

    @Test
    void run40QuestionEvaluationAndWriteEvidence() throws Exception {
        Assumptions.assumeFalse(chatModel instanceof FallbackChatModel,
                "未配置有效 AI_API_KEY / API_KEY，无法执行真实模型评测");

        int maxCalls = Integer.getInteger("rag.eval.maxCalls", 100);
        String runId = "rag-eval-" + DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").format(LocalDateTime.now());

        String datasetRaw = new ClassPathResource("rag-eval/dataset-v1.jsonl").getContentAsString(StandardCharsets.UTF_8);
        String promptRaw = new ClassPathResource("prompts/system-prompt.st").getContentAsString(StandardCharsets.UTF_8);
        List<JsonNode> items = datasetRaw.lines().filter(l -> !l.isBlank()).map(this::parseLine).toList();
        assertEquals(40, items.size());

        Path evalDir = Path.of("docs", "eval");
        Files.createDirectories(evalDir);
        Path outJsonl = evalDir.resolve(runId + ".jsonl");
        Path outReport = evalDir.resolve(runId + "-report.md");

        int apiCalls = 0;
        int retrievableCount = 0;
        int hitAt3Count = 0;
        double recallSum = 0.0;
        List<Double> retrievalLatenciesMs = new ArrayList<>();
        List<Double> e2eLatenciesMs = new ArrayList<>();
        List<String> jsonlLines = new ArrayList<>();

        for (JsonNode item : items) {
            String qId = item.path("id").asText();
            String split = item.path("split").asText();
            String category = item.path("category").asText();
            String question = item.path("question").asText();
            String sourceFile = item.path("sourceFile").asText();
            String expectedSection = item.path("expectedSection").asText();

            // Track 1: 纯检索
            List<Map<String, Object>> hitSummaries = List.of();
            Double retrievalMs = null;
            Boolean hitAt3 = null;
            Double recallAt3 = null;
            if ("店铺信息.md".equals(sourceFile) && apiCalls < maxCalls) {
                apiCalls++;
                long t0 = System.nanoTime();
                List<Document> docs = vectorStore.similaritySearch(SearchRequest.builder()
                        .query(question)
                        .topK(3)
                        .similarityThreshold(0.5)
                        .build());
                retrievalMs = (System.nanoTime() - t0) / 1_000_000.0;
                retrievalLatenciesMs.add(retrievalMs);

                retrievableCount++;
                hitSummaries = docs.stream().map(d -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", d.getId());
                    m.put("source", d.getMetadata().get("source"));
                    m.put("section", d.getMetadata().get("section"));
                    m.put("score", d.getScore());
                    return m;
                }).toList();

                boolean hit = docs.stream().anyMatch(d ->
                        expectedSection.equals(String.valueOf(d.getMetadata().get("section")))
                                || d.getText().contains(expectedSection));
                hitAt3 = hit;
                recallAt3 = hit ? 1.0 : 0.0;
                if (hit) {
                    hitAt3Count++;
                }
                recallSum += recallAt3;
            }

            // Track 2: 端到端（每题独立会话，防止串题）
            String answer = "";
            String e2eError = null;
            Double e2eMs = null;
            Integer promptTokens = null;
            Integer completionTokens = null;
            if (apiCalls < maxCalls) {
                apiCalls++;
                long t0 = System.nanoTime();
                try {
                    ChatResponse resp = chatClient.prompt()
                            .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, runId + "-" + qId))
                            .user(question)
                            .call()
                            .chatResponse();
                    e2eMs = (System.nanoTime() - t0) / 1_000_000.0;
                    e2eLatenciesMs.add(e2eMs);
                    if (resp != null && resp.getResult() != null && resp.getResult().getOutput() != null) {
                        answer = resp.getResult().getOutput().getText();
                    }
                    if (resp != null && resp.getMetadata() != null && resp.getMetadata().getUsage() != null) {
                        promptTokens = resp.getMetadata().getUsage().getPromptTokens();
                        completionTokens = resp.getMetadata().getUsage().getCompletionTokens();
                    }
                } catch (Exception ex) {
                    e2eMs = (System.nanoTime() - t0) / 1_000_000.0;
                    e2eError = ex.getClass().getSimpleName() + ": " + ex.getMessage();
                }
            }

            Map<String, Object> record = new LinkedHashMap<>();
            record.put("runId", runId);
            record.put("id", qId);
            record.put("split", split);
            record.put("category", category);
            record.put("question", question);
            record.put("retrievalMs", retrievalMs);
            record.put("hitAt3", hitAt3);
            record.put("recallAt3", recallAt3);
            record.put("hits", hitSummaries);
            record.put("e2eMs", e2eMs);
            record.put("promptTokens", promptTokens);
            record.put("completionTokens", completionTokens);
            record.put("answer", answer);
            record.put("error", e2eError);
            jsonlLines.add(MAPPER.writeValueAsString(record));
        }

        Files.write(outJsonl, jsonlLines, StandardCharsets.UTF_8);

        String report = buildReport(
                runId, storeType, chatModelName, embeddingModelName, dimensions,
                sha256(datasetRaw), sha256(promptRaw),
                retrievableCount, hitAt3Count, recallSum,
                retrievalLatenciesMs, e2eLatenciesMs, outJsonl.toString());
        Files.writeString(outReport, report, StandardCharsets.UTF_8);

        assertTrue(Files.exists(outJsonl));
        assertFalse(Files.readString(outReport).isBlank());
    }

    private JsonNode parseLine(String line) {
        try {
            return MAPPER.readTree(line);
        } catch (Exception e) {
            throw new IllegalStateException("解析 JSONL 失败: " + line, e);
        }
    }

    private static String sha256(String text) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8))).substring(0, 16);
    }

    private static double percentile(List<Double> values, double p) {
        if (values.isEmpty()) {
            return 0.0;
        }
        List<Double> sorted = values.stream().sorted().toList();
        int idx = Math.min(sorted.size() - 1, Math.max(0, (int) Math.ceil(sorted.size() * p) - 1));
        return sorted.get(idx);
    }

    private static String buildReport(String runId, String store, String chatModel, String embModel, int dims,
            String datasetHash, String promptHash,
            int retrievableCount, int hitAt3Count, double recallSum,
            List<Double> retrievalLatencies, List<Double> e2eLatencies, String rawJsonlPath) {
        double hitRate = retrievableCount > 0 ? (100.0 * hitAt3Count / retrievableCount) : 0.0;
        double recallAvg = retrievableCount > 0 ? (recallSum / retrievableCount) : 0.0;
        return """
                # RAG 40 题真实模型评测记录 (%s)

                - Store: `%s` | Chat Model: `%s` | Embedding Model: `%s` (%d 维)
                - Top-K: `3` | Similarity Threshold: `0.5`
                - Dataset SHA256(16): `%s` | Prompt SHA256(16): `%s`
                - 原始输出: `%s`

                ## 指标汇总（未标注人工复核字段请基于原始 JSONL 逐题复核）

                | 指标 | 实测结果 |
                |---|---|
                | 可检索知识题 Hit@3 | %d / %d (%.1f%%) |
                | 可检索知识题 Recall@3 宏平均 | %.3f |
                | 纯检索 P50 / P95 | %.1f ms / %.1f ms |
                | 端到端 P50 / P95 | %.1f ms / %.1f ms |
                """.formatted(
                runId, store, chatModel, embModel, dims,
                datasetHash, promptHash, rawJsonlPath,
                hitAt3Count, retrievableCount, hitRate,
                recallAvg,
                percentile(retrievalLatencies, 0.50), percentile(retrievalLatencies, 0.95),
                percentile(e2eLatencies, 0.50), percentile(e2eLatencies, 0.95));
    }
}
