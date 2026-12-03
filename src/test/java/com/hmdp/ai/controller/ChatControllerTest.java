package com.hmdp.ai.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.hmdp.ai.service.AssistantService;
import com.hmdp.dto.UserDTO;
import com.hmdp.utils.LoginInterceptor;
import com.hmdp.utils.UserHolder;

import reactor.core.publisher.Flux;

/**
 * ChatController + LoginInterceptor 独立 MockMvc 测试：
 * 验证标准 SSE 流式问答要求登录（未登录 401 且不触发模型/记忆调用），健康检查匿名放行。
 */
class ChatControllerTest {

    private AssistantService assistantService;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        assistantService = mock(AssistantService.class);
        ChatController controller = new ChatController(assistantService);
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .addInterceptors(new LoginInterceptor())
                .build();
        UserHolder.removeUser();
    }

    @AfterEach
    void tearDown() {
        UserHolder.removeUser();
    }

    @Test
    void chatStreamGet_未登录返回401且不调用问答服务() throws Exception {
        mockMvc.perform(get("/api/ai/chat/stream")
                        .param("message", "杭州有什么好吃的")
                        .param("conversationId", "session-12345678"))
                .andExpect(status().isUnauthorized());

        verify(assistantService, never()).chatSseStream(any());
    }

    @Test
    void chatStreamGet_已登录放行并调用SSE问答服务() throws Exception {
        UserDTO user = new UserDTO();
        user.setId(88L);
        UserHolder.saveUser(user);
        when(assistantService.chatSseStream(any())).thenReturn(Flux.just(
                ServerSentEvent.<String>builder().event("delta").data("{\"text\":\"推荐103茶餐厅\"}").build()));

        mockMvc.perform(get("/api/ai/chat/stream")
                        .param("message", "杭州有什么好吃的")
                        .param("conversationId", "session-12345678"))
                .andExpect(status().isOk());

        verify(assistantService).chatSseStream(any());
    }

    @Test
    void health_未登录匿名放行() throws Exception {
        mockMvc.perform(get("/api/ai/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.status").value("UP"));
    }
}
