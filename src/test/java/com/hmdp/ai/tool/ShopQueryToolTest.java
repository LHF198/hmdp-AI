package com.hmdp.ai.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import com.hmdp.ai.service.AiTurnContext;
import com.hmdp.ai.tool.vo.ShopReviewVO;
import com.hmdp.ai.tool.vo.ShopVO;

/**
 * ShopQueryTool 单元测试：验证多条件筛选 SQL 构造、口碑查询与 ToolContext 状态回调
 */
class ShopQueryToolTest {

    @Test
    @SuppressWarnings("unchecked")
    void searchShops_按城市品类预算和低价排序构造参数化SQL并通知状态() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenReturn(List.of());

        List<String> statuses = new ArrayList<>();
        AiTurnContext turnCtx = new AiTurnContext("msg-1", 1L, "u:1:c1", (tool, label) -> statuses.add(tool + ":" + label));
        ToolContext toolContext = new ToolContext(Map.of(AiTurnContext.CONTEXT_KEY, turnCtx));

        ShopQueryTool tool = new ShopQueryTool(jdbc);
        List<ShopVO> result = tool.searchShops("杭州", "美食", "运河上街", 100, "price_asc", toolContext);

        assertNotNull(result);
        assertEquals(1, statuses.size());
        assertTrue(statuses.get(0).contains("searchShops"));
        assertTrue(statuses.get(0).contains("人均≤100元"));
        assertEquals(List.of("searchShops"), turnCtx.getToolsCalled());

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(jdbc).query(sqlCaptor.capture(), any(RowMapper.class), any(Object[].class));
        String sql = sqlCaptor.getValue();
        assertTrue(sql.contains("s.city LIKE"));
        assertTrue(sql.contains("t.name LIKE"));
        assertTrue(sql.contains("s.avg_price <= ?"));
        assertTrue(sql.contains("ORDER BY s.avg_price ASC"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void queryShopReviews_查询店铺探店笔记与精选评论并记录工具名() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ShopVO shop = new ShopVO(1L, "103茶餐厅", "美食", "大关", "金华路29号", 80, 4215, 3035, 4.5, "10:00-22:00");
        ShopReviewVO.BlogExcerpt blog = new ShopReviewVO.BlogExcerpt(5L, "港式茶餐厅测评", "菠萝油外酥里嫩", 12);

        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class)))
                .thenReturn(List.of(shop))
                .thenReturn(List.of(blog))
                .thenReturn(List.of("奶茶很正宗，午高峰需排队"));

        AiTurnContext turnCtx = new AiTurnContext("msg-2", 1L, "u:1:c1", null);
        ToolContext toolContext = new ToolContext(Map.of(AiTurnContext.CONTEXT_KEY, turnCtx));

        ShopQueryTool tool = new ShopQueryTool(jdbc);
        ShopReviewVO reviews = tool.queryShopReviews(1L, toolContext);

        assertNotNull(reviews);
        assertEquals("103茶餐厅", reviews.shopName());
        assertEquals(1, reviews.topBlogs().size());
        assertEquals(1, reviews.recentComments().size());
        assertEquals(List.of("queryShopReviews"), turnCtx.getToolsCalled());
    }
}
