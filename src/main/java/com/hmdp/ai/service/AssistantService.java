package com.hmdp.ai.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.vectorstore.QuestionAnswerAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import com.hmdp.ai.dto.ChatRequest;
import com.hmdp.ai.entity.AiChatLog;
import com.hmdp.dto.UserDTO;
import com.hmdp.utils.UserHolder;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import tools.jackson.databind.ObjectMapper;

/**
 * 问答服务：多轮（会话记忆由 MessageChatMemoryAdvisor 自动维护）流式问答、
 * 标准 SSE 事件流（status / delta / cards / done / error）与可观测性埋点落库。
 */
@Slf4j
@Service
public class AssistantService {

    /**
     * 外部会话 ID 规则：8~64 位，仅允许字母、数字、连字符（前端会话 ID 为 UUID 或毫秒时间戳，属合法输入）
     */
    private static final Pattern CONVERSATION_ID_PATTERN = Pattern.compile("[A-Za-z0-9-]{8,64}");

    private final ChatClient chatClient;
    private final ChatMemory chatMemory;
    private final AiInsightsService aiInsightsService;
    private final ObjectMapper objectMapper;

    public AssistantService(ChatClient chatClient, ChatMemory chatMemory,
            ObjectProvider<AiInsightsService> aiInsightsServiceProvider,
            ObjectProvider<ObjectMapper> objectMapperProvider) {
        this.chatClient = chatClient;
        this.chatMemory = chatMemory;
        this.aiInsightsService = aiInsightsServiceProvider != null ? aiInsightsServiceProvider.getIfAvailable() : null;
        this.objectMapper = objectMapperProvider != null && objectMapperProvider.getIfAvailable() != null
                ? objectMapperProvider.getIfAvailable()
                : new ObjectMapper();
    }

    /** 仅供单元测试快速构造（避免双构造器引发 Spring 构造器选择歧义） */
    static AssistantService forTest(ChatClient chatClient, ChatMemory chatMemory) {
        return new AssistantService(chatClient, chatMemory, null, null);
    }

    /**
     * 纯文本流式问答（保留兼容既有调用方与测试）
     */
    public Flux<String> chatStream(ChatRequest request) {
        String scopedConversationId = resolveConversationId(request);
        return chatClient.prompt()
                .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, scopedConversationId))
                .user(request.getMessage())
                .stream()
                .content()
                .onErrorResume(e -> {
                    log.error("AI 流式问答失败，conversationId={}", scopedConversationId, e);
                    return Flux.just("\n\n[出错了] 暂时无法回答，请稍后重试");
                });
    }

    /**
     * 标准 SSE 事件流问答：
     * <ul>
     * <li>{@code status}：思考与工具调用实时进度</li>
     * <li>{@code delta}：逐片 Markdown 文本增量</li>
     * <li>{@code cards}：服务端从真实业务工具提取的确定性商铺/优惠券推荐卡片（防幻觉）</li>
     * <li>{@code done}：含 messageId、调用工具、知识来源与 TTFT/总耗时</li>
     * <li>{@code error}：流式异常友好提示</li>
     * </ul>
     */
    public Flux<ServerSentEvent<String>> chatSseStream(ChatRequest request) {
        // 同步在 HTTP 请求线程读取并固定用户归属，绝不在响应式回调中读 ThreadLocal
        Long userId = requireCurrentUserId();
        String clientId = request != null ? request.getConversationId() : null;
        String scopedConversationId = resolveConversationId(userId, clientId);
        String externalConversationId = scopedConversationId.substring(("u:" + userId + ":").length());
        String userQuery = request != null && request.getMessage() != null ? request.getMessage() : "";
        String messageId = UUID.randomUUID().toString().replace("-", "");

        long startNanos = System.nanoTime();
        AtomicInteger ttftMs = new AtomicInteger(-1);
        AtomicInteger promptTokens = new AtomicInteger(0);
        AtomicInteger completionTokens = new AtomicInteger(0);
        AtomicBoolean failed = new AtomicBoolean(false);
        StringBuilder answerBuffer = new StringBuilder();

        Sinks.Many<ServerSentEvent<String>> statusSink = Sinks.many().unicast().onBackpressureBuffer();
        AiTurnContext turnContext = new AiTurnContext(messageId, userId, scopedConversationId, (tool, label) -> {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("stage", "tool_calling");
            payload.put("tool", tool);
            payload.put("label", label);
            statusSink.tryEmitNext(sse("status", payload));
        });

        Flux<ServerSentEvent<String>> contentFlux = chatClient.prompt()
                .advisors(a -> a
                        .param(ChatMemory.CONVERSATION_ID, scopedConversationId)
                        .param(AiTurnContext.CONTEXT_KEY, turnContext))
                .toolContext(Map.of(AiTurnContext.CONTEXT_KEY, turnContext))
                .user(userQuery)
                .stream()
                .chatResponse()
                .flatMap(chunk -> {
                    extractChunkMetadata(chunk, turnContext, promptTokens, completionTokens);
                    String delta = extractDeltaText(chunk);
                    if (!StringUtils.hasLength(delta)) {
                        return Flux.empty();
                    }
                    ttftMs.compareAndSet(-1, elapsedMs(startNanos));
                    synchronized (answerBuffer) {
                        answerBuffer.append(delta);
                    }
                    return Flux.just(sse("delta", Map.of("text", delta)));
                })
                .onErrorResume(e -> {
                    failed.set(true);
                    log.error("AI SSE 流式问答失败，conversationId={}, messageId={}", scopedConversationId, messageId, e);
                    persistTelemetry(turnContext, userQuery, answerBuffer.toString(),
                            ttftMs.get(), elapsedMs(startNanos),
                            promptTokens.get(), completionTokens.get(), "ERROR");
                    Map<String, Object> err = new LinkedHashMap<>();
                    err.put("messageId", messageId);
                    err.put("message", "暂时无法回答，请稍后重试");
                    return Flux.just(sse("error", err));
                })
                .doFinally(sig -> statusSink.tryEmitComplete());

        ServerSentEvent<String> initialStatus = sse("status", Map.of(
                "stage", "thinking",
                "label", "正在理解问题并检索资料..."));

        Flux<ServerSentEvent<String>> tailFlux = Flux.defer(() -> {
            if (failed.get()) {
                return Flux.empty();
            }
            int totalMs = elapsedMs(startNanos);
            int finalTtft = ttftMs.get() >= 0 ? ttftMs.get() : totalMs;
            String finalAnswer;
            synchronized (answerBuffer) {
                finalAnswer = answerBuffer.toString();
            }
            persistTelemetry(turnContext, userQuery, finalAnswer,
                    finalTtft, totalMs, promptTokens.get(), completionTokens.get(), "SUCCESS");

            List<ServerSentEvent<String>> tail = new ArrayList<>();
            if (turnContext.hasCards()) {
                tail.add(sse("cards", turnContext.buildCards()));
            }
            Map<String, Object> donePayload = new LinkedHashMap<>();
            donePayload.put("messageId", messageId);
            donePayload.put("conversationId", externalConversationId);
            donePayload.put("toolsCalled", turnContext.getToolsCalled());
            donePayload.put("ragSources", turnContext.getRagSources());
            if (turnContext.getIntent() != null) {
                donePayload.put("intent", turnContext.getIntent().name());
            }
            donePayload.put("ragSkipped", turnContext.isRagSkipped());
            donePayload.put("ttftMs", finalTtft);
            donePayload.put("totalMs", totalMs);
            tail.add(sse("done", donePayload));
            return Flux.fromIterable(tail);
        });

        return Flux.concat(
                Flux.just(initialStatus),
                Flux.merge(statusSink.asFlux(), contentFlux),
                tailFlux);
    }

    /**
     * 清空指定会话（按当前登录用户归属映射后清理，防止越权清理他人会话）
     */
    public void clearConversation(String conversationId) {
        Long userId = requireCurrentUserId();
        if (StringUtils.hasText(conversationId)) {
            String scopedId = resolveConversationId(userId, conversationId);
            chatMemory.clear(scopedId);
        }
    }

    /**
     * 生成/复用带用户归属隔离的内部会话 ID（package-private 便于单元测试）。
     * 先校验外部会话 ID 格式，再由服务端拼接 {@code u:<userId>:<externalId>}，不接受客户端直接指定归属。
     */
    String resolveConversationId(ChatRequest request) {
        Long userId = requireCurrentUserId();
        String clientId = request != null ? request.getConversationId() : null;
        return resolveConversationId(userId, clientId);
    }

    /**
     * 基于显式 userId 与外部会话 ID 构造内部记忆 ID（package-private 便于单元测试）。
     */
    String resolveConversationId(Long userId, String clientConversationId) {
        if (userId == null) {
            throw new IllegalStateException("用户未登录，无法访问AI会话");
        }
        String externalId;
        if (StringUtils.hasText(clientConversationId)) {
            externalId = clientConversationId.trim();
            validateConversationId(externalId);
        } else {
            externalId = UUID.randomUUID().toString().replace("-", "");
        }
        return "u:" + userId + ":" + externalId;
    }

    private void extractChunkMetadata(ChatResponse chunk, AiTurnContext turnContext,
            AtomicInteger promptTokens, AtomicInteger completionTokens) {
        if (chunk == null || chunk.getMetadata() == null) {
            return;
        }
        Usage usage = chunk.getMetadata().getUsage();
        if (usage != null) {
            if (usage.getPromptTokens() != null && usage.getPromptTokens() > 0) {
                promptTokens.set(usage.getPromptTokens());
            }
            if (usage.getCompletionTokens() != null && usage.getCompletionTokens() > 0) {
                completionTokens.set(usage.getCompletionTokens());
            }
        }
        Object rawDocs = chunk.getMetadata().get(QuestionAnswerAdvisor.RETRIEVED_DOCUMENTS);
        if (rawDocs instanceof List<?> docs) {
            for (Object item : docs) {
                if (item instanceof Document doc && doc.getMetadata() != null) {
                    Object src = doc.getMetadata().get("source");
                    Object sec = doc.getMetadata().get("section");
                    String label = src != null ? String.valueOf(src) : "";
                    if (sec != null && !String.valueOf(sec).isBlank()) {
                        label = label.isBlank() ? String.valueOf(sec) : label + " · " + sec;
                    }
                    turnContext.recordRagSource(label);
                }
            }
        }
    }

    private static String extractDeltaText(ChatResponse chunk) {
        if (chunk == null || chunk.getResult() == null || chunk.getResult().getOutput() == null) {
            return null;
        }
        return chunk.getResult().getOutput().getText();
    }

    private void persistTelemetry(AiTurnContext turnContext, String userQuery, String answer,
            int ttftMs, int totalMs, int promptTokens, int completionTokens, String status) {
        if (aiInsightsService == null) {
            return;
        }
        AiChatLog chatLog = new AiChatLog()
                .setMessageId(turnContext.getMessageId())
                .setUserId(turnContext.getUserId())
                .setConversationId(turnContext.getScopedConversationId())
                .setUserQuery(userQuery)
                .setAssistantAnswer(answer)
                .setToolsCalled(aiInsightsService.toJson(turnContext.getToolsCalled()))
                .setRagSources(aiInsightsService.toJson(turnContext.getRagSources()))
                .setCardShopIds(aiInsightsService.toJson(turnContext.getCardShopIds()))
                .setTtftMs(ttftMs >= 0 ? ttftMs : null)
                .setTotalMs(totalMs >= 0 ? totalMs : null)
                .setPromptTokens(promptTokens > 0 ? promptTokens : null)
                .setCompletionTokens(completionTokens > 0 ? completionTokens : null)
                .setStatus(status)
                .setCardClicks(0)
                .setFeedback(0);
        aiInsightsService.recordChatLog(chatLog);
    }

    private ServerSentEvent<String> sse(String event, Object payload) {
        String json;
        try {
            json = objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            json = "{}";
        }
        return ServerSentEvent.<String>builder()
                .event(event)
                .data(json)
                .build();
    }

    private static int elapsedMs(long startNanos) {
        return (int) Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    private Long requireCurrentUserId() {
        UserDTO user = UserHolder.getUser();
        if (user == null || user.getId() == null) {
            throw new IllegalStateException("用户未登录，无法访问AI会话");
        }
        return user.getId();
    }

    /**
     * 外部会话 ID 格式校验：避免异常长度/字符进入 Redis key 拼接与记忆存储
     */
    private void validateConversationId(String conversationId) {
        if (!CONVERSATION_ID_PATTERN.matcher(conversationId).matches()) {
            throw new IllegalArgumentException("会话ID格式不正确，仅支持8~64位字母、数字或连字符");
        }
    }
}
