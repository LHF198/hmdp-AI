package com.hmdp.ai.rag;

/**
 * 轻量查询意图分类：决定单轮对话是否需要触发 RAG 向量检索。
 */
public enum QueryIntent {

    /**
     * 需要检索知识库：平台规则/秒杀 FAQ、商圈攻略对比、笔记写作模板、静态表结构或静态/实时冲突核对
     */
    RAG_REQUIRED,

    /**
     * 仅走实时业务工具（跳过 RAG 检索，降低延迟与 Token 消耗）
     */
    REALTIME_TOOL_ONLY,

    /**
     * 通用对话 / 越权拒答 / 空输入（跳过 RAG 检索）
     */
    GENERAL_CHAT
}
