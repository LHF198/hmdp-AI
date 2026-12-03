package com.hmdp.ai.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * AI 推荐商铺/优惠券卡片点击转化上报请求体
 */
@Data
public class AiCardClickDTO {

    @NotBlank(message = "消息ID不能为空")
    @Size(max = 64, message = "消息ID格式过长")
    private String messageId;

    @NotNull(message = "商铺ID不能为空")
    @Positive(message = "商铺ID必须为正数")
    private Long shopId;

    /** 可选：点击具体优惠券卡片时传入 */
    private Long voucherId;
}
