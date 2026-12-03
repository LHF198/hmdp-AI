package com.hmdp.ai.entity;

import java.io.Serializable;
import java.time.LocalDateTime;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.experimental.Accessors;

/**
 * AI 探店助手问答埋点、转化与反馈实体（对应 tb_ai_chat_log）
 */
@Data
@EqualsAndHashCode(callSuper = false)
@Accessors(chain = true)
@TableName("tb_ai_chat_log")
public class AiChatLog implements Serializable {

    private static final long serialVersionUID = 1L;

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    /** 单轮问答唯一 ID（UUID） */
    private String messageId;

    /** 提问用户 ID */
    private Long userId;

    /** 内部隔离会话 ID（u:<userId>:<externalId>） */
    private String conversationId;

    /** 用户提问原文 */
    private String userQuery;

    /** 模型完整回答 */
    private String assistantAnswer;

    /** 本次调用的工具列表（JSON 数组） */
    private String toolsCalled;

    /** 本次命中的知识库来源（JSON 数组） */
    private String ragSources;

    /** 本次下发的防幻觉商铺卡片 ID 列表（JSON 数组） */
    private String cardShopIds;

    /** 首字延迟（毫秒） */
    private Integer ttftMs;

    /** 端到端总耗时（毫秒） */
    private Integer totalMs;

    /** 输入 Token 数 */
    private Integer promptTokens;

    /** 输出 Token 数 */
    private Integer completionTokens;

    /** 执行状态：SUCCESS / ERROR */
    private String status;

    /** 推荐卡片点击总次数 */
    private Integer cardClicks;

    /** 点击过的商铺 ID 列表（JSON 数组） */
    private String clickedShopIds;

    /** 用户反馈：0 未评 / 1 点赞 / -1 点踩 */
    private Integer feedback;

    /** 点踩归因标签 */
    private String feedbackReason;

    /** 补充反馈说明 */
    private String feedbackComment;

    /** 创建时间 */
    private LocalDateTime createTime;

    /** 更新时间 */
    private LocalDateTime updateTime;
}
