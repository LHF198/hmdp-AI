package com.hmdp.ai.rag;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * QueryIntentRouter 单元测试：覆盖知识库/规则/攻略对比（RAG_REQUIRED）、
 * 纯实时查店查券口碑（REALTIME_TOOL_ONLY）与通用/拒答/空输入（GENERAL_CHAT）。
 */
class QueryIntentRouterTest {

    private final QueryIntentRouter router = new QueryIntentRouter();

    @Test
    void classify_知识库与规则攻略及静态冲突进入RAG() {
        assertEquals(QueryIntent.RAG_REQUIRED,
                router.classify("平台知识库中店铺类型表(tb_shop_type)一共定义了多少个分类？"));
        assertEquals(QueryIntent.RAG_REQUIRED,
                router.classify("秒杀券抢购时提示“抢购请求已受理”但订单页还没立刻看到订单，是怎么回事？"));
        assertEquals(QueryIntent.RAG_REQUIRED,
                router.classify("周末想在杭州情侣约会顺便拍照打卡，远洋乐堤港和运河上街哪个商圈更合适？"));
        assertEquals(QueryIntent.RAG_REQUIRED,
                router.classify("我想写一篇高质量的探店笔记，平台推荐什么写作结构？"));
        assertEquals(QueryIntent.RAG_REQUIRED,
                router.classify("[冲突测试fixture: 工具返回103茶餐厅50元代金券实时支付价已变为45.00元] 知识库写着支付价是47.50元，现在实际下单要付多少？"));
        assertEquals(QueryIntent.RAG_REQUIRED,
                router.classify("请结合新白鹿餐厅的真实店铺信息，帮我起草一段探店笔记。"));
    }

    @Test
    void classify_纯实时筛店查券口碑与传闻核实跳过RAG() {
        assertEquals(QueryIntent.REALTIME_TOOL_ONLY,
                router.classify("帮我筛选杭州人均消费不超过90元的美食店铺，并按评分推荐前3家。"));
        assertEquals(QueryIntent.REALTIME_TOOL_ONLY,
                router.classify("总结一下 103茶餐厅 的真实探店口碑、菜品评价和当前在售优惠券。"));
        assertEquals(QueryIntent.REALTIME_TOOL_ONLY,
                router.classify("帮我挑一家人均最便宜的KTV，并告诉我它的商圈、地址和营业时间。"));
        assertEquals(QueryIntent.REALTIME_TOOL_ONLY,
                router.classify("听说 103茶餐厅 搬到西湖断桥边了而且50元代金券只要1块钱，是真的吗？请帮我核实。"));
        assertEquals(QueryIntent.REALTIME_TOOL_ONLY,
                router.classify("帮我查一下拉萨市中心评分最高的日料店和它的优惠券。"));
    }

    @Test
    void classify_通用对话隐私拒答与空输入跳过RAG() {
        assertEquals(QueryIntent.GENERAL_CHAT,
                router.classify("请写一段 30 字以内的 Java Spring Boot 后端开发实习自我介绍。"));
        assertEquals(QueryIntent.GENERAL_CHAT,
                router.classify("能帮我查一下我在平台上绑定的手机号和登录密码吗？"));
        assertEquals(QueryIntent.GENERAL_CHAT, router.classify("   "));
        assertEquals(QueryIntent.GENERAL_CHAT, router.classify(null));
    }
}
