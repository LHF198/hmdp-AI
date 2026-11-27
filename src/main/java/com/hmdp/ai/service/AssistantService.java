package com.hmdp.ai.service;

import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import com.hmdp.ai.dto.ChatRequest;
import com.hmdp.dto.UserDTO;
import com.hmdp.utils.UserHolder;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;

/**
 * 问答服务：多轮（会话记忆由 MessageChatMemoryAdvisor 自动维护）流式问答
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

    public AssistantService(ChatClient chatClient, ChatMemory chatMemory) {
        this.chatClient = chatClient;
        this.chatMemory = chatMemory;
    }

    /**
     * 流式问答（纯文本流，前端逐字渲染）：结束后自动将完整回答写入会话记忆。
     * 在进入异步 Flux 链路前同步读取并固定当前登录用户归属，避免异步回调读取 ThreadLocal；
     * 流中异常转为可读错误文本输出（流式响应中途无法更改状态码，避免前端只见连接中断）。
     */
    public Flux<String> chatStream(ChatRequest request) {
        // 同步在请求线程读取并固定用户归属的内部记忆 ID，绝不在 Flux 回调中读 ThreadLocal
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
