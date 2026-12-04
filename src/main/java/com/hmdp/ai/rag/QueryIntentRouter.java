package com.hmdp.ai.rag;

import java.util.List;
import java.util.Locale;

import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * 零延迟确定性意图路由器：在进入 {@link ConditionalRagAdvisor} 前判断当前提问是否需要 RAG 向量检索，
 * 使纯实时查店/查券/口碑与通用对话跳过不必要的向量检索与长上下文注入。
 */
@Component
public class QueryIntentRouter {

    private static final List<String> RAG_SIGNALS = List.of(
            "知识库", "静态", "资料", "tb_shop", "tb_voucher", "pay_value", "type=",
            "类型表", "代金券表", "编号为", "文档",
            "秒杀", "已受理", "异步", "限购", "规则", "区别", "换算", "核销", "使用说明",
            "攻略", "指南", "写作", "模板", "起草", "探店笔记", "笔记结构", "标题字数"
    );

    private static final List<String> COMPARISON_SIGNALS = List.of(
            "哪个", "怎么选", "对比", "特点", "适合", "约会", "打卡"
    );

    private static final List<String> REALTIME_SIGNALS = List.of(
            "店", "餐厅", "火锅", "ktv", "酒吧", "美食", "日料", "烤肉", "寿司", "茶餐厅",
            "人均", "预算", "评分", "营业时间", "地址", "优惠券", "代金券",
            "口碑", "评价", "优缺点", "推荐", "便宜", "核实", "商圈", "销量"
    );

    public QueryIntent classify(String userQuery) {
        if (!StringUtils.hasText(userQuery)) {
            return QueryIntent.GENERAL_CHAT;
        }
        String normalized = userQuery.trim().toLowerCase(Locale.ROOT);

        if (containsAny(normalized, RAG_SIGNALS)) {
            return QueryIntent.RAG_REQUIRED;
        }
        if (normalized.contains("商圈") && containsAny(normalized, COMPARISON_SIGNALS)) {
            return QueryIntent.RAG_REQUIRED;
        }
        if (containsAny(normalized, REALTIME_SIGNALS)) {
            return QueryIntent.REALTIME_TOOL_ONLY;
        }
        return QueryIntent.GENERAL_CHAT;
    }

    private static boolean containsAny(String text, List<String> keywords) {
        for (String keyword : keywords) {
            if (text.contains(keyword)) {
                return true;
            }
        }
        return false;
    }
}
