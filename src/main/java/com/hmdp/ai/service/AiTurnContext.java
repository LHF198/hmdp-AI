package com.hmdp.ai.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

import org.springframework.ai.chat.model.ToolContext;

import com.hmdp.ai.dto.AiCardVO;
import com.hmdp.ai.rag.QueryIntent;

/**
 * 单轮 AI 对话上下文（线程安全）：
 * 通过 Spring AI {@link ToolContext} 跨响应式线程透传，无副作用采集真实工具返回值与状态事件，
 * 既支撑服务端确定性防幻觉卡片下发，也支撑问答埋点与可观测性落库。
 */
public class AiTurnContext {

    public static final String CONTEXT_KEY = "hmdpAiTurnContext";

    private static final int MAX_SHOP_CARDS = 6;
    private static final int MAX_VOUCHER_CARDS = 6;

    private final String messageId;
    private final Long userId;
    private final String scopedConversationId;
    private final BiConsumer<String, String> statusListener;

    private final Set<String> toolsCalled = new LinkedHashSet<>();
    private final Set<String> ragSources = new LinkedHashSet<>();
    private final Map<Long, AiCardVO.ShopCard> shopCards = new LinkedHashMap<>();
    private final Map<Long, AiCardVO.VoucherCard> voucherCards = new LinkedHashMap<>();
    private volatile QueryIntent intent;

    public AiTurnContext(String messageId, Long userId, String scopedConversationId,
            BiConsumer<String, String> statusListener) {
        this.messageId = messageId;
        this.userId = userId;
        this.scopedConversationId = scopedConversationId;
        this.statusListener = statusListener;
    }

    public static AiTurnContext from(ToolContext toolContext) {
        if (toolContext == null || toolContext.getContext() == null) {
            return null;
        }
        Object raw = toolContext.getContext().get(CONTEXT_KEY);
        return raw instanceof AiTurnContext ctx ? ctx : null;
    }

    public String getMessageId() {
        return messageId;
    }

    public Long getUserId() {
        return userId;
    }

    public String getScopedConversationId() {
        return scopedConversationId;
    }

    public synchronized void recordToolCall(String toolName, String statusLabel) {
        if (toolName != null && !toolName.isBlank()) {
            toolsCalled.add(toolName);
        }
        if (statusListener != null && statusLabel != null && !statusLabel.isBlank()) {
            statusListener.accept(toolName != null ? toolName : "tool", statusLabel);
        }
    }

    public synchronized void recordRagSource(String sourceLabel) {
        if (sourceLabel != null && !sourceLabel.isBlank()) {
            ragSources.add(sourceLabel);
        }
    }

    public synchronized void addShopCard(AiCardVO.ShopCard card) {
        if (card == null || card.id() == null) {
            return;
        }
        if (!shopCards.containsKey(card.id()) && shopCards.size() >= MAX_SHOP_CARDS) {
            return;
        }
        shopCards.putIfAbsent(card.id(), card);
    }

    public synchronized void addVoucherCard(AiCardVO.VoucherCard card) {
        if (card == null || card.id() == null) {
            return;
        }
        if (!voucherCards.containsKey(card.id()) && voucherCards.size() >= MAX_VOUCHER_CARDS) {
            return;
        }
        voucherCards.putIfAbsent(card.id(), card);
    }

    public synchronized List<String> getToolsCalled() {
        return new ArrayList<>(toolsCalled);
    }

    public synchronized List<String> getRagSources() {
        return new ArrayList<>(ragSources);
    }

    public synchronized AiCardVO buildCards() {
        return new AiCardVO(new ArrayList<>(shopCards.values()), new ArrayList<>(voucherCards.values()));
    }

    public synchronized boolean hasCards() {
        return !shopCards.isEmpty() || !voucherCards.isEmpty();
    }

    public synchronized List<Long> getCardShopIds() {
        return new ArrayList<>(shopCards.keySet());
    }

    public void setIntent(QueryIntent intent) {
        this.intent = intent;
    }

    public QueryIntent getIntent() {
        return intent;
    }

    public boolean isRagSkipped() {
        return intent != null && intent != QueryIntent.RAG_REQUIRED;
    }
}
