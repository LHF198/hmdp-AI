package com.hmdp.ai.dto;

import java.util.List;

/**
 * SSE 服务端确定性推荐卡片载荷（直接来源于业务工具真实查询结果，杜绝模型幻觉）
 */
public record AiCardVO(
        List<ShopCard> shops,
        List<VoucherCard> vouchers
) {
    public record ShopCard(
            Long id,
            String name,
            String city,
            String typeName,
            String area,
            String address,
            Integer avgPrice,
            Double score,
            Integer sold,
            Integer comments,
            String coverImage,
            String openHours
    ) {
    }

    public record VoucherCard(
            Long id,
            Long shopId,
            String title,
            String subTitle,
            Double payValue,
            Double actualValue,
            Integer type
    ) {
    }
}
