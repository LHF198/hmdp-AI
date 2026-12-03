package com.hmdp.ai.controller;

import java.util.Map;

import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.hmdp.ai.dto.ChatRequest;
import com.hmdp.ai.service.AssistantService;
import com.hmdp.annotation.Anonymous;
import com.hmdp.dto.Result;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import reactor.core.publisher.Flux;

/**
 * 智能问答接口
 *
 * <pre>
 *  GET  /api/ai/chat/stream     标准 SSE 事件流问答（需登录；event: status / delta / cards / done / error）
 *  GET  /api/ai/health          健康检查（匿名放行）
 * </pre>
 */
@Validated
@RestController
@RequestMapping("/api/ai")
public class ChatController {

    private final AssistantService assistantService;

    public ChatController(AssistantService assistantService) {
        this.assistantService = assistantService;
    }

    /**
     * 标准 SSE 事件流问答：支持工具调用状态、逐字文本增量、服务端防幻觉推荐卡片与埋点元数据
     */
    @GetMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> chatStreamGet(
            @RequestParam("message") @NotBlank(message = "提问内容不能为空")
            @Size(max = 2000, message = "提问内容过长（最多2000字）") String message,
            @RequestParam(value = "conversationId", required = false)
            @Size(max = 64, message = "会话ID过长") String conversationId) {
        ChatRequest request = new ChatRequest();
        request.setMessage(message);
        request.setConversationId(conversationId);
        return assistantService.chatSseStream(request);
    }

    /**
     * 健康检查
     */
    @Anonymous
    @GetMapping("/health")
    public Result health() {
        return Result.ok(Map.of(
                "status", "UP",
                "service", "hmdp-ai-assistant",
                "timestamp", System.currentTimeMillis()
        ));
    }
}
