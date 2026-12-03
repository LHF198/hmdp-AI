package com.hmdp.ai.tool.vo;

import java.util.List;

/**
 * 店铺探店口碑摘要（只读查询 tb_blog + tb_blog_comments，供模型总结优缺点）
 */
public record ShopReviewVO(
        Long shopId,
        String shopName,
        Double score,
        Integer totalComments,
        List<BlogExcerpt> topBlogs,
        List<String> recentComments
) {
    public record BlogExcerpt(
            Long blogId,
            String title,
            String excerpt,
            Integer liked
    ) {
    }
}
