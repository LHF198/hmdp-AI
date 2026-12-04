package com.hmdp.ai.rag;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.client.advisor.vectorstore.QuestionAnswerAdvisor;
import org.springframework.ai.chat.messages.UserMessage;

import com.hmdp.ai.service.AiTurnContext;

import reactor.core.publisher.Flux;

/**
 * 条件 RAG Advisor：包装 {@link QuestionAnswerAdvisor}，
 * 仅在 {@link QueryIntentRouter} 判定为 {@link QueryIntent#RAG_REQUIRED} 时执行向量检索与上下文注入。
 */
public class ConditionalRagAdvisor implements CallAdvisor, StreamAdvisor {

    private final QuestionAnswerAdvisor delegate;
    private final QueryIntentRouter intentRouter;

    public ConditionalRagAdvisor(QuestionAnswerAdvisor delegate, QueryIntentRouter intentRouter) {
        this.delegate = delegate;
        this.intentRouter = intentRouter;
    }

    @Override
    public String getName() {
        return "ConditionalRagAdvisor";
    }

    @Override
    public int getOrder() {
        return delegate.getOrder();
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        QueryIntent intent = routeAndRecord(request);
        if (intent == QueryIntent.RAG_REQUIRED) {
            return delegate.adviseCall(request, chain);
        }
        return chain.nextCall(request);
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
        QueryIntent intent = routeAndRecord(request);
        if (intent == QueryIntent.RAG_REQUIRED) {
            return delegate.adviseStream(request, chain);
        }
        return chain.nextStream(request);
    }

    private QueryIntent routeAndRecord(ChatClientRequest request) {
        String query = extractUserText(request);
        QueryIntent intent = intentRouter.classify(query);
        if (request != null && request.context() != null) {
            Object raw = request.context().get(AiTurnContext.CONTEXT_KEY);
            if (raw instanceof AiTurnContext turnCtx) {
                turnCtx.setIntent(intent);
            }
        }
        return intent;
    }

    private static String extractUserText(ChatClientRequest request) {
        if (request == null || request.prompt() == null) {
            return "";
        }
        UserMessage userMessage = request.prompt().getUserMessage();
        return userMessage != null && userMessage.getText() != null ? userMessage.getText() : "";
    }
}
