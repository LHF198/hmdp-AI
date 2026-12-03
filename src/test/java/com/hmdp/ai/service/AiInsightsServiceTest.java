package com.hmdp.ai.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.hmdp.ai.dto.AiCardClickDTO;
import com.hmdp.ai.dto.AiFeedbackDTO;
import com.hmdp.ai.entity.AiChatLog;
import com.hmdp.ai.mapper.AiChatLogMapper;

import tools.jackson.databind.ObjectMapper;

/**
 * AiInsightsService 单元测试：验证聚合指标口径、CTR、好评率、脱敏与 JSONL 导出
 */
class AiInsightsServiceTest {

    @Test
    void getSummary_正确计算工具命中率卡片CTR好评率与P95耗时() {
        AiChatLogMapper mapper = mock(AiChatLogMapper.class);
        AiChatLog l1 = new AiChatLog()
                .setMessageId("m1").setUserId(1L).setStatus("SUCCESS")
                .setToolsCalled("[\"searchShops\"]").setRagSources("[\"商圈探店指南.md\"]")
                .setCardShopIds("[1,2]").setCardClicks(2).setFeedback(1)
                .setTtftMs(500).setTotalMs(1800).setCreateTime(LocalDateTime.now());
        AiChatLog l2 = new AiChatLog()
                .setMessageId("m2").setUserId(2L).setStatus("SUCCESS")
                .setToolsCalled("[\"queryVouchers\"]").setRagSources("[]")
                .setCardShopIds("[1]").setCardClicks(0).setFeedback(-1).setFeedbackReason("没查到券")
                .setTtftMs(900).setTotalMs(3200).setCreateTime(LocalDateTime.now());

        when(mapper.selectList(any())).thenReturn(List.of(l1, l2));
        AiInsightsService service = new AiInsightsService(mapper, new ObjectMapper());

        Map<String, Object> summary = service.getSummary();
        assertEquals(2, summary.get("totalQueries"));
        assertEquals(100.0, summary.get("toolHitRate"));
        assertEquals(50.0, summary.get("cardCtr"));
        assertEquals(50.0, summary.get("positiveRate"));
        assertEquals(900, summary.get("ttftP95Ms"));
        assertEquals(3200, summary.get("totalP95Ms"));
    }

    @Test
    void exportBadcasesJsonl_自动脱敏手机号并生成合法JSONL() {
        AiChatLogMapper mapper = mock(AiChatLogMapper.class);
        AiChatLog bad = new AiChatLog()
                .setMessageId("bad-1").setUserId(1L)
                .setUserQuery("帮我查手机号 13812345678 的订单")
                .setAssistantAnswer("无法查询 13812345678 的记录")
                .setToolsCalled("[]").setRagSources("[\"平台规则与秒杀FAQ.md\"]")
                .setFeedback(-1).setFeedbackReason("信息不准").setFeedbackComment("测试备注")
                .setCreateTime(LocalDateTime.now());

        when(mapper.selectList(any())).thenReturn(List.of(bad));
        AiInsightsService service = new AiInsightsService(mapper, new ObjectMapper());

        String jsonl = service.exportBadcasesJsonl(1L, "mine");
        assertTrue(jsonl.contains("138****5678"));
        assertFalse(jsonl.contains("13812345678"));
        assertTrue(jsonl.contains("\"split\":\"badcase_replay\""));
        assertTrue(jsonl.contains("\"id\":\"BC01\""));
    }

    @Test
    void submitFeedback与recordCardClick_校验归属并更新记录() {
        AiChatLogMapper mapper = mock(AiChatLogMapper.class);
        AiChatLog existing = new AiChatLog().setId(9L).setMessageId("m9").setUserId(10L).setCardClicks(1).setClickedShopIds("[1]");
        when(mapper.selectOne(any())).thenReturn(existing);

        AiInsightsService service = new AiInsightsService(mapper, new ObjectMapper());
        AiFeedbackDTO fb = new AiFeedbackDTO();
        fb.setMessageId("m9");
        fb.setFeedback(-1);
        fb.setReason("推荐不符");
        assertTrue(service.submitFeedback(10L, fb));

        AiCardClickDTO click = new AiCardClickDTO();
        click.setMessageId("m9");
        click.setShopId(3L);
        assertTrue(service.recordCardClick(10L, click));
        verify(mapper, org.mockito.Mockito.times(2)).updateById(any(AiChatLog.class));
    }
}
