package com.hmdp.ai.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * AI 回答点赞 / 点踩反馈请求体
 */
@Data
public class AiFeedbackDTO {

    @NotBlank(message = "消息ID不能为空")
    @Size(max = 64, message = "消息ID格式过长")
    private String messageId;

    /** 1 = 点赞，-1 = 点踩，0 = 取消反馈 */
    @NotNull(message = "反馈类型不能为空")
    private Integer feedback;

    /** 点踩归因标签（如：信息不准 / 推荐不符 / 没查到券 / 响应太慢 / 其他） */
    @Size(max = 64, message = "归因标签过长")
    private String reason;

    /** 补充说明（可选） */
    @Size(max = 500, message = "补充说明最多500字")
    private String comment;
}
