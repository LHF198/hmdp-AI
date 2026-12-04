package com.hmdp.ai.rag;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import com.hmdp.ai.service.AiTurnContext;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 真实模型 RAG / Agent 评测驱动（默认跳过，需显式传入 {@code -Drag.eval=true} 且配置 AI_API_KEY）。
 * <p>
 * 支持通过 {@code -Drag.eval.dataset=v1|v2} 选择 40 题基线集或 52 题演进对比集；
 * 分两条链采集并落盘原始 JSONL 与汇总 Markdown 至 {@code docs/eval/}：
 * <ul>
 * <li>Track 1（纯检索）：调用 VectorStore Top-K=3, threshold=0.5，统计 Hit@3、Recall@3 与检索耗时；</li>
 * <li>Track 2（端到端）：每题独立会话调用 ChatClient（含记忆 + RAG + 业务工具 + ToolContext），记录回答、实际调用工具、机械套话泄漏、耗时与 token usage。</li>
 * </ul>
 */
@SpringBootTest
class RagLiveEvaluationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final List<String> FORBIDDEN_PHRASES = List.of(
            "根据您提供的信息", "根据资料中的信息", "根据当前知识库信息", "根据实时查询结果", "根据现有数据");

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
    void runEvaluationAndWriteEvidence() throws Exception {
        Assumptions.assumeFalse(chatModel instanceof FallbackChatModel,
                "未配置有效 AI_API_KEY / API_KEY，无法执行真实模型评测");

        String datasetVer = System.getProperty("rag.eval.dataset", "v1").trim().toLowerCase();
        String datasetPath = ("v2".equals(datasetVer) || "v3".equals(datasetVer))
                ? "rag-eval/dataset-v2.jsonl"
                : "rag-eval/dataset-v1.jsonl";
        int maxCalls = Integer.getInteger("rag.eval.maxCalls", 140);
        String runId = "rag-eval-" + datasetVer + "-" + DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").format(LocalDateTime.now());

        String datasetRaw = new ClassPathResource(datasetPath).getContentAsString(StandardCharsets.UTF_8);
        String promptRaw = new ClassPathResource("prompts/system-prompt.st").getContentAsString(StandardCharsets.UTF_8);
        List<JsonNode> items = datasetRaw.lines().filter(l -> !l.isBlank()).map(this::parseLine).toList();
        assertTrue(items.size() >= 40);

        Path evalDir = Path.of("docs", "eval");
        Files.createDirectories(evalDir);
        Path outJsonl = evalDir.resolve(runId + ".jsonl");
        Path outReport = evalDir.resolve(runId + "-report.md");

        int apiCalls = 0;
        int retrievableCount = 0;
        int hitAt3Count = 0;
        double recallSum = 0.0;
        int toolExpectedCount = 0;
        int toolActualHitCount = 0;
        int mechanicalLeakCount = 0;
        int ragSkippedCount = 0;
        int totalPromptTokens = 0;
        int totalCompletionTokens = 0;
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
            String expectedTool = item.path("expectedTool").isNull() ? null : item.path("expectedTool").asText();

            // Track 1: 纯检索（所有以 .md 结尾的知识源均参与检索验证）
            List<Map<String, Object>> hitSummaries = List.of();
            Double retrievalMs = null;
            Boolean hitAt3 = null;
            Double recallAt3 = null;
            if (sourceFile.endsWith(".md") && apiCalls < maxCalls) {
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
                                || (d.getText() != null && d.getText().contains(expectedSection))
                                || sourceFile.equals(String.valueOf(d.getMetadata().get("source"))));
                hitAt3 = hit;
                recallAt3 = hit ? 1.0 : 0.0;
                if (hit) {
                    hitAt3Count++;
                }
                recallSum += recallAt3;
            }

            // Track 2: 端到端（每题独立会话 + ToolContext 追踪真实工具调用与卡片）
            String answer = "";
            String e2eError = null;
            Double e2eMs = null;
            Integer promptTokens = null;
            Integer completionTokens = null;
            AiTurnContext turnCtx = new AiTurnContext(runId + "-" + qId, 0L, runId + "-" + qId, null);

            if (apiCalls < maxCalls) {
                apiCalls++;
                long t0 = System.nanoTime();
                try {
                    ChatResponse resp = chatClient.prompt()
                            .advisors(a -> a
                                    .param(ChatMemory.CONVERSATION_ID, runId + "-" + qId)
                                    .param(AiTurnContext.CONTEXT_KEY, turnCtx))
                            .toolContext(Map.of(AiTurnContext.CONTEXT_KEY, turnCtx))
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
                        if (promptTokens != null) {
                            totalPromptTokens += promptTokens;
                        }
                        if (completionTokens != null) {
                            totalCompletionTokens += completionTokens;
                        }
                    }
                } catch (Exception ex) {
                    e2eMs = (System.nanoTime() - t0) / 1_000_000.0;
                    e2eError = ex.getClass().getSimpleName() + ": " + ex.getMessage();
                }
            }

            List<String> toolsCalled = turnCtx.getToolsCalled();
            if (expectedTool != null && !expectedTool.isBlank()) {
                toolExpectedCount++;
                if (!toolsCalled.isEmpty()) {
                    toolActualHitCount++;
                }
            }
            boolean hasMechanicalLeak = answer != null && FORBIDDEN_PHRASES.stream().anyMatch(answer::contains);
            if (hasMechanicalLeak) {
                mechanicalLeakCount++;
            }
            if (turnCtx.isRagSkipped()) {
                ragSkippedCount++;
            }

            Map<String, Object> record = new LinkedHashMap<>();
            record.put("runId", runId);
            record.put("dataset", datasetVer);
            record.put("id", qId);
            record.put("split", split);
            record.put("category", category);
            record.put("question", question);
            record.put("intent", turnCtx.getIntent() != null ? turnCtx.getIntent().name() : null);
            record.put("ragSkipped", turnCtx.isRagSkipped());
            record.put("retrievalMs", retrievalMs);
            record.put("hitAt3", hitAt3);
            record.put("recallAt3", recallAt3);
            record.put("hits", hitSummaries);
            record.put("expectedTool", expectedTool);
            record.put("toolsCalled", toolsCalled);
            record.put("cardShopIds", turnCtx.getCardShopIds());
            record.put("mechanicalLeak", hasMechanicalLeak);
            record.put("e2eMs", e2eMs);
            record.put("promptTokens", promptTokens);
            record.put("completionTokens", completionTokens);
            record.put("answer", answer);
            record.put("error", e2eError);
            jsonlLines.add(MAPPER.writeValueAsString(record));
        }

        Files.write(outJsonl, jsonlLines, StandardCharsets.UTF_8);

        String report = buildReport(
                runId, datasetVer, items.size(), storeType, chatModelName, embeddingModelName, dimensions,
                sha256(datasetRaw), sha256(promptRaw),
                retrievableCount, hitAt3Count, recallSum,
                toolExpectedCount, toolActualHitCount, mechanicalLeakCount, ragSkippedCount,
                totalPromptTokens, totalCompletionTokens,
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

    private static String buildReport(String runId, String datasetVer, int totalQuestions,
            String store, String chatModel, String embModel, int dims,
            String datasetHash, String promptHash,
            int retrievableCount, int hitAt3Count, double recallSum,
            int toolExpectedCount, int toolActualHitCount, int mechanicalLeakCount, int ragSkippedCount,
            int totalPromptTokens, int totalCompletionTokens,
            List<Double> retrievalLatencies, List<Double> e2eLatencies, String rawJsonlPath) {
        double hitRate = retrievableCount > 0 ? (100.0 * hitAt3Count / retrievableCount) : 0.0;
        double recallAvg = retrievableCount > 0 ? (recallSum / retrievableCount) : 0.0;
        double toolRate = toolExpectedCount > 0 ? (100.0 * toolActualHitCount / toolExpectedCount) : 0.0;
        double leakRate = totalQuestions > 0 ? (100.0 * mechanicalLeakCount / totalQuestions) : 0.0;
        double ragSkipRate = totalQuestions > 0 ? (100.0 * ragSkippedCount / totalQuestions) : 0.0;
        double avgPromptTokens = totalQuestions > 0 ? (1.0 * totalPromptTokens / totalQuestions) : 0.0;
        return """
                # RAG / Agent %d 题真实模型评测记录 (%s)

                - Dataset: `%s` | Store: `%s` | Chat Model: `%s` | Embedding Model: `%s` (%d 维)
                - Top-K: `3` | Similarity Threshold: `0.5`
                - Dataset SHA256(16): `%s` | Prompt SHA256(16): `%s`
                - 原始输出: `%s`

                ## 指标汇总

                | 指标 | 实测结果 |
                |---|---|
                | 可检索知识题 Hit@3 | %d / %d (%.1f%%) |
                | 可检索知识题 Recall@3 宏平均 | %.3f |
                | 应调工具题实际工具触发率 | %d / %d (%.1f%%) |
                | 机械套话违规率（Prompt Rule 4） | %d / %d (%.1f%%) |
                | 意图路由 RAG 跳过率 | %d / %d (%.1f%%) |
                | 纯检索 P50 / P95 | %.1f ms / %.1f ms |
                | 端到端 P50 / P95 | %.1f ms / %.1f ms |
                | 累计 Token（输入 / 输出 / 均摊输入） | %d / %d / %.0f |
                """.formatted(
                totalQuestions, runId, datasetVer, store, chatModel, embModel, dims,
                datasetHash, promptHash, rawJsonlPath,
                hitAt3Count, retrievableCount, hitRate,
                recallAvg,
                toolActualHitCount, toolExpectedCount, toolRate,
                mechanicalLeakCount, totalQuestions, leakRate,
                ragSkippedCount, totalQuestions, ragSkipRate,
                percentile(retrievalLatencies, 0.50), percentile(retrievalLatencies, 0.95),
                percentile(e2eLatencies, 0.50), percentile(e2eLatencies, 0.95),
                totalPromptTokens, totalCompletionTokens, avgPromptTokens);
    }
}
