package com.hmdp.ai.rag;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.client.advisor.vectorstore.QuestionAnswerAdvisor;
import org.springframework.ai.chat.prompt.Prompt;

import com.hmdp.ai.service.AiTurnContext;

import reactor.core.publisher.Flux;

/**
 * ConditionalRagAdvisor 单元测试：验证按意图委托或跳过 QuestionAnswerAdvisor，并回写 AiTurnContext。
 */
class ConditionalRagAdvisorTest {

    private final QuestionAnswerAdvisor delegate = mock(QuestionAnswerAdvisor.class);
    private final QueryIntentRouter router = new QueryIntentRouter();
    private final ConditionalRagAdvisor advisor = new ConditionalRagAdvisor(delegate, router);

    @Test
    void adviseCall_需要RAG时委托QuestionAnswerAdvisor并记录意图() {
        AiTurnContext turnCtx = new AiTurnContext("m1", 1L, "u:1:c1", null);
        ChatClientRequest request = new ChatClientRequest(
                new Prompt("秒杀抢购请求已受理是怎么回事？"),
                Map.of(AiTurnContext.CONTEXT_KEY, turnCtx));
        CallAdvisorChain chain = mock(CallAdvisorChain.class);
        ChatClientResponse expected = new ChatClientResponse(null, Map.of());
        when(delegate.adviseCall(request, chain)).thenReturn(expected);

        ChatClientResponse actual = advisor.adviseCall(request, chain);

        assertSame(expected, actual);
        assertEquals(QueryIntent.RAG_REQUIRED, turnCtx.getIntent());
        assertFalse(turnCtx.isRagSkipped());
        verify(delegate).adviseCall(request, chain);
        verify(chain, never()).nextCall(request);
    }

    @Test
    void adviseCall_纯实时查店跳过RAG并直接放行() {
        AiTurnContext turnCtx = new AiTurnContext("m2", 1L, "u:1:c1", null);
        ChatClientRequest request = new ChatClientRequest(
                new Prompt("杭州人均90元以内的美食店有哪些？"),
                Map.of(AiTurnContext.CONTEXT_KEY, turnCtx));
        CallAdvisorChain chain = mock(CallAdvisorChain.class);
        ChatClientResponse expected = new ChatClientResponse(null, Map.of());
        when(chain.nextCall(request)).thenReturn(expected);

        ChatClientResponse actual = advisor.adviseCall(request, chain);

        assertSame(expected, actual);
        assertEquals(QueryIntent.REALTIME_TOOL_ONLY, turnCtx.getIntent());
        assertTrue(turnCtx.isRagSkipped());
        verify(chain).nextCall(request);
        verify(delegate, never()).adviseCall(request, chain);
    }

    @Test
    void adviseStream_通用问答跳过RAG并回写上下文() {
        AiTurnContext turnCtx = new AiTurnContext("m3", 1L, "u:1:c1", null);
        ChatClientRequest request = new ChatClientRequest(
                new Prompt("写一段30字Java实习自我介绍"),
                Map.of(AiTurnContext.CONTEXT_KEY, turnCtx));
        StreamAdvisorChain chain = mock(StreamAdvisorChain.class);
        Flux<ChatClientResponse> expected = Flux.empty();
        when(chain.nextStream(request)).thenReturn(expected);

        Flux<ChatClientResponse> actual = advisor.adviseStream(request, chain);

        assertSame(expected, actual);
        assertEquals(QueryIntent.GENERAL_CHAT, turnCtx.getIntent());
        assertTrue(turnCtx.isRagSkipped());
        verify(chain).nextStream(request);
        verify(delegate, never()).adviseStream(request, chain);
    }
}
