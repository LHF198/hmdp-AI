-- ============================================================
-- hmdp 数据库增量迁移脚本（V3：AI 探店助手问答埋点、转化与反馈表）
-- 适用场景：已通过 hmdp.sql 建过表的存量环境（幂等 CREATE TABLE IF NOT EXISTS）
-- 日期：2026-12
-- ============================================================

USE `hmdp`;

CREATE TABLE IF NOT EXISTS `tb_ai_chat_log` (
  `id` bigint(20) UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
  `message_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '单轮问答唯一ID（UUID）',
  `user_id` bigint(20) UNSIGNED NOT NULL COMMENT '提问用户ID',
  `conversation_id` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '内部会话ID（u:<userId>:<externalId>）',
  `user_query` varchar(2000) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '用户提问原文',
  `assistant_answer` text CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT '模型完整回答',
  `tools_called` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '本次调用的工具列表（JSON数组）',
  `rag_sources` varchar(1024) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '本次命中的知识库来源（JSON数组）',
  `card_shop_ids` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '本次下发的防幻觉商铺卡片ID列表（JSON数组）',
  `ttft_ms` int(11) UNSIGNED NULL DEFAULT NULL COMMENT '首字延迟（毫秒）',
  `total_ms` int(11) UNSIGNED NULL DEFAULT NULL COMMENT '端到端总耗时（毫秒）',
  `prompt_tokens` int(11) UNSIGNED NULL DEFAULT NULL COMMENT '输入Token数',
  `completion_tokens` int(11) UNSIGNED NULL DEFAULT NULL COMMENT '输出Token数',
  `status` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT 'SUCCESS' COMMENT '执行状态：SUCCESS / ERROR',
  `card_clicks` int(11) UNSIGNED NOT NULL DEFAULT 0 COMMENT '推荐卡片点击总次数',
  `clicked_shop_ids` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '点击过的商铺ID列表（JSON数组）',
  `feedback` tinyint(4) NOT NULL DEFAULT 0 COMMENT '用户反馈：0未评 / 1点赞 / -1点踩',
  `feedback_reason` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '点踩归因标签',
  `feedback_comment` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '补充反馈说明',
  `create_time` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE KEY `uk_message_id` (`message_id`) USING BTREE,
  INDEX `idx_user_time` (`user_id`, `create_time`) USING BTREE,
  INDEX `idx_feedback_time` (`feedback`, `create_time`) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = 'AI 探店助手问答埋点、转化与反馈表';
