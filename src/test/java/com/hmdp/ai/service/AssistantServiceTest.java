package com.hmdp.ai.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.function.Consumer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;

import com.hmdp.ai.dto.ChatRequest;
import com.hmdp.dto.UserDTO;
import com.hmdp.utils.UserHolder;

import reactor.core.publisher.Flux;

/**
 * AssistantService 单元测试：覆盖会话归属隔离、ID 生成/复用、格式校验、清理隔离与流式固定（不依赖模型与 Redis）
 */
class AssistantServiceTest {

    private final ChatClient chatClient = mock(ChatClient.class);
    private final ChatMemory chatMemory = mock(ChatMemory.class);
    private final AssistantService service = new AssistantService(chatClient, chatMemory);

    @BeforeEach
    void setUp() {
        saveUser(101L);
    }

    @AfterEach
    void tearDown() {
        UserHolder.removeUser();
    }

    private void saveUser(Long userId) {
        UserDTO user = new UserDTO();
        user.setId(userId);
        UserHolder.saveUser(user);
    }

    private ChatRequest requestWithId(String conversationId) {
        ChatRequest request = new ChatRequest();
        request.setMessage("你好");
        request.setConversationId(conversationId);
        return request;
    }

    @Test
    void resolveConversationId_未登录时拒绝() {
        UserHolder.removeUser();
        assertThrows(IllegalStateException.class,
                () -> service.resolveConversationId(requestWithId("1754899200000")));
    }

    @Test
    void resolveConversationId_未传会话ID时生成带用户前缀的32位hex() {
        String id = service.resolveConversationId(requestWithId(null));

        assertTrue(id.startsWith("u:101:"));
        String external = id.substring("u:101:".length());
        assertEquals(32, external.length());
        assertTrue(external.matches("[0-9a-f]{32}"));
    }

    @Test
    void resolveConversationId_合法会话ID映射为当前用户命名空间并去空白() {
        assertEquals("u:101:1754899200000",
                service.resolveConversationId(requestWithId(" 1754899200000 ")));
    }

    @Test
    void resolveConversationId_不同用户使用相同外部ID时严格隔离() {
        saveUser(101L);
        String userAScoped = service.resolveConversationId(requestWithId("shared-session-001"));
        saveUser(202L);
        String userBScoped = service.resolveConversationId(requestWithId("shared-session-001"));

        assertEquals("u:101:shared-session-001", userAScoped);
        assertEquals("u:202:shared-session-001", userBScoped);
        assertNotEquals(userAScoped, userBScoped);
    }

    @Test
    void resolveConversationId_同一用户使用同一外部ID时续聊命中同一命名空间() {
        saveUser(101L);
        String first = service.resolveConversationId(requestWithId("session-abc-123"));
        String second = service.resolveConversationId(requestWithId("session-abc-123"));

        assertEquals(first, second);
        assertEquals("u:101:session-abc-123", first);
    }

    @Test
    void resolveConversationId_含非法字符或冒号时拒绝() {
        assertThrows(IllegalArgumentException.class,
                () -> service.resolveConversationId(requestWithId("abc; drop table")));
        assertThrows(IllegalArgumentException.class,
                () -> service.resolveConversationId(requestWithId("中文会话")));
        assertThrows(IllegalArgumentException.class,
                () -> service.resolveConversationId(requestWithId("u:202:hijack-id")));
    }

    @Test
    void resolveConversationId_长度超限时拒绝() {
        assertThrows(IllegalArgumentException.class,
                () -> service.resolveConversationId(requestWithId("a".repeat(65))));
    }

    @Test
    void clearConversation_仅清理当前用户命名空间且拒绝越权与非法ID() {
        assertThrows(IllegalArgumentException.class, () -> service.clearConversation("bad/id!"));
        verify(chatMemory, never()).clear(any());

        saveUser(101L);
        service.clearConversation("conv-12345678");
        verify(chatMemory).clear("u:101:conv-12345678");
        verify(chatMemory, never()).clear("u:202:conv-12345678");
        verify(chatMemory, never()).clear("conv-12345678");

        UserHolder.removeUser();
        assertThrows(IllegalStateException.class, () -> service.clearConversation("conv-12345678"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void chatStream_进入Flux前同步固定归属ID() {
        ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
        ChatClient.StreamResponseSpec streamSpec = mock(ChatClient.StreamResponseSpec.class);
        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.advisors(any(Consumer.class))).thenReturn(requestSpec);
        when(requestSpec.user("你好")).thenReturn(requestSpec);
        when(requestSpec.stream()).thenReturn(streamSpec);
        when(streamSpec.content()).thenReturn(Flux.just("ok"));

        saveUser(303L);
        Flux<String> flux = service.chatStream(requestWithId("client-uuid-1234"));
        // 清理 ThreadLocal 后再订阅，验证不会在异步流中依赖或丢失身份
        UserHolder.removeUser();
        assertEquals("ok", flux.blockFirst());

        ArgumentCaptor<Consumer<ChatClient.AdvisorSpec>> advisorCaptor = ArgumentCaptor.forClass(Consumer.class);
        verify(requestSpec).advisors(advisorCaptor.capture());
        ChatClient.AdvisorSpec advisorSpec = mock(ChatClient.AdvisorSpec.class);
        advisorCaptor.getValue().accept(advisorSpec);
        verify(advisorSpec).param(ChatMemory.CONVERSATION_ID, "u:303:client-uuid-1234");
    }
}
