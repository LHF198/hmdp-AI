package com.hmdp.ai.tool;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import com.hmdp.ai.dto.AiCardVO;
import com.hmdp.ai.service.AiTurnContext;
import com.hmdp.ai.tool.vo.ShopReviewVO;
import com.hmdp.ai.tool.vo.ShopVO;
import com.hmdp.ai.tool.vo.VoucherVO;
import com.hmdp.enums.VoucherStatusEnum;
import com.hmdp.utils.MoneyUtils;

/**
 * 业务查询工具（Function Calling）：
 * 模型在回答店铺推荐、多条件筛选、口碑优缺点总结、优惠券查询等问题时自动调用，数据来源于 hmdp 业务库（只读）。
 *
 * <p>通过 Spring AI {@link ToolContext} 将真实查询到的商铺/优惠券实体回传至 {@link AiTurnContext}，
 * 供 SSE 服务端下发确定性推荐卡片（杜绝模型编造 shopId 或价格）。
 */
@Component
public class ShopQueryTool {

    /**
     * 店铺评分存储精度：tb_shop.score 以 0.1 分精度存储（如 45 表示 4.5 分），展示时除以 10
     */
    private static final double SCORE_SCALE = 10.0;
    private static final int MAX_BLOG_EXCERPT_LEN = 220;

    private static final String SHOP_SQL = """
            SELECT s.id, s.name, s.city, t.name AS type_name, s.area, s.address,
                   s.avg_price, s.sold, s.comments, s.score, s.open_hours, s.images
            FROM tb_shop s
            LEFT JOIN tb_shop_type t ON s.type_id = t.id
            WHERE s.name LIKE CONCAT('%', ?, '%')
               OR t.name LIKE CONCAT('%', ?, '%')
               OR s.area LIKE CONCAT('%', ?, '%')
               OR s.city LIKE CONCAT('%', ?, '%')
            ORDER BY s.score DESC, s.comments DESC
            LIMIT 10
            """;

    private static final String SHOP_BY_ID_SQL = """
            SELECT s.id, s.name, s.city, t.name AS type_name, s.area, s.address,
                   s.avg_price, s.sold, s.comments, s.score, s.open_hours, s.images
            FROM tb_shop s
            LEFT JOIN tb_shop_type t ON s.type_id = t.id
            WHERE s.id = ?
            LIMIT 1
            """;

    private static final String VOUCHER_SQL = """
            SELECT id, shop_id, title, sub_title, pay_value, actual_value, type, status
            FROM tb_voucher
            WHERE shop_id = ? AND status = ?
            LIMIT 20
            """;

    private static final String BLOGS_BY_SHOP_SQL = """
            SELECT id, title, content, liked
            FROM tb_blog
            WHERE shop_id = ?
            ORDER BY liked DESC, create_time DESC
            LIMIT 3
            """;

    private static final String COMMENTS_BY_SHOP_SQL = """
            SELECT c.content
            FROM tb_blog_comments c
            INNER JOIN tb_blog b ON c.blog_id = b.id
            WHERE b.shop_id = ? AND (c.status IS NULL OR c.status = 0)
            ORDER BY c.liked DESC, c.create_time DESC
            LIMIT 5
            """;

    private final JdbcTemplate jdbcTemplate;

    public ShopQueryTool(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 按关键词查询店铺：支持店铺类型（如：美食、KTV）、店铺名称、商圈（如：大关、运河上街）或城市
     */
    @Tool(description = "按关键词查询店铺列表，支持店铺类型（如美食、KTV）、店铺名、商圈或城市关键词，返回评分最高的前10家")
    public List<ShopVO> queryShops(
            @ToolParam(description = "查询关键词，可以是店铺类型、店铺名、商圈或城市，例如：美食、KTV、103茶餐厅、运河上街") String keyword,
            ToolContext toolContext) {
        AiTurnContext turnCtx = AiTurnContext.from(toolContext);
        if (turnCtx != null) {
            turnCtx.recordToolCall("queryShops", "正在检索「" + (keyword == null ? "" : keyword.trim()) + "」相关商铺...");
        }
        if (!StringUtils.hasText(keyword)) {
            return Collections.emptyList();
        }
        String like = keyword.trim();
        return queryShopRows(SHOP_SQL, new Object[] { like, like, like, like }, turnCtx);
    }

    /**
     * 多条件筛选店铺：支持城市、品类、关键词、人均预算上限及排序方式（评分/销量/低价）
     */
    @Tool(description = "按城市、店铺分类、商圈/店名关键词、人均预算上限与排序方式多条件筛选商铺，适合带预算或城市约束的推荐场景")
    public List<ShopVO> searchShops(
            @ToolParam(description = "城市名（可选），如：杭州、上海、北京，不确定时可传空字符串", required = false) String city,
            @ToolParam(description = "店铺类型（可选），如：美食、KTV、按摩·足疗、酒吧，不确定时可传空字符串", required = false) String category,
            @ToolParam(description = "店名、商圈或菜系关键词（可选），如：火锅、运河上街、茶餐厅", required = false) String keyword,
            @ToolParam(description = "人均消费上限（单位：元，可选，例如 100 表示人均不超过100元）", required = false) Integer maxAvgPrice,
            @ToolParam(description = "排序方式（可选）：score（默认按评分）、sold（按销量）、price_asc（按人均从低到高）", required = false) String sortBy,
            ToolContext toolContext) {
        AiTurnContext turnCtx = AiTurnContext.from(toolContext);
        if (turnCtx != null) {
            turnCtx.recordToolCall("searchShops", buildSearchStatusLabel(city, category, keyword, maxAvgPrice));
        }

        StringBuilder sql = new StringBuilder("""
                SELECT s.id, s.name, s.city, t.name AS type_name, s.area, s.address,
                       s.avg_price, s.sold, s.comments, s.score, s.open_hours, s.images
                FROM tb_shop s
                LEFT JOIN tb_shop_type t ON s.type_id = t.id
                WHERE 1=1
                """);
        List<Object> params = new ArrayList<>();

        if (StringUtils.hasText(city)) {
            sql.append(" AND (s.city LIKE CONCAT('%', ?, '%') OR s.address LIKE CONCAT('%', ?, '%'))");
            String c = city.trim();
            params.add(c);
            params.add(c);
        }
        if (StringUtils.hasText(category)) {
            sql.append(" AND t.name LIKE CONCAT('%', ?, '%')");
            params.add(category.trim());
        }
        if (StringUtils.hasText(keyword)) {
            sql.append(" AND (s.name LIKE CONCAT('%', ?, '%') OR s.area LIKE CONCAT('%', ?, '%') OR s.address LIKE CONCAT('%', ?, '%') OR t.name LIKE CONCAT('%', ?, '%'))");
            String k = keyword.trim();
            params.add(k);
            params.add(k);
            params.add(k);
            params.add(k);
        }
        if (maxAvgPrice != null && maxAvgPrice > 0) {
            sql.append(" AND s.avg_price IS NOT NULL AND s.avg_price <= ?");
            params.add(maxAvgPrice);
        }

        String orderClause = switch (sortBy == null ? "" : sortBy.trim().toLowerCase()) {
            case "sold" -> " ORDER BY s.sold DESC, s.score DESC";
            case "price_asc" -> " ORDER BY s.avg_price ASC, s.score DESC";
            default -> " ORDER BY s.score DESC, s.comments DESC";
        };
        sql.append(orderClause).append(" LIMIT 10");

        return queryShopRows(sql.toString(), params.toArray(), turnCtx);
    }

    /**
     * 查询指定店铺正在上架的优惠券/代金券
     */
    @Tool(description = "查询指定店铺当前上架的优惠券列表，返回券标题、支付金额与抵扣金额（单位：元）")
    public List<VoucherVO> queryVouchers(
            @ToolParam(description = "店铺ID，通常来自 queryShops 或 searchShops 的返回结果") Long shopId,
            ToolContext toolContext) {
        AiTurnContext turnCtx = AiTurnContext.from(toolContext);
        if (turnCtx != null) {
            turnCtx.recordToolCall("queryVouchers", "正在核对店铺实时在售优惠券...");
        }
        if (shopId == null || shopId <= 0) {
            return Collections.emptyList();
        }
        List<VoucherVO> vouchers = jdbcTemplate.query(VOUCHER_SQL, (rs, rowNum) -> {
            VoucherVO vo = new VoucherVO(
                    rs.getLong("id"),
                    rs.getLong("shop_id"),
                    rs.getString("title"),
                    rs.getString("sub_title"),
                    MoneyUtils.fenToYuan(rs.getDouble("pay_value")),
                    MoneyUtils.fenToYuan(rs.getDouble("actual_value")),
                    rs.getInt("type"),
                    rs.getInt("status"));
            if (turnCtx != null) {
                turnCtx.addVoucherCard(new AiCardVO.VoucherCard(
                        vo.id(), vo.shopId(), vo.title(), vo.subTitle(),
                        vo.payValue(), vo.actualValue(), vo.type()));
            }
            return vo;
        }, shopId, VoucherStatusEnum.ON_SALE.getCode());

        if (turnCtx != null) {
            ensureShopCardLoaded(shopId, turnCtx);
        }
        return vouchers;
    }

    /**
     * 查询指定店铺的真实探店笔记与用户评论摘要，用于客观总结店铺优缺点或辅助写探店笔记
     */
    @Tool(description = "查询指定店铺的真实探店笔记与精选用户评论摘要，用于总结菜品、环境、服务的优缺点或辅助写探店笔记")
    public ShopReviewVO queryShopReviews(
            @ToolParam(description = "店铺ID，通常来自 queryShops 或 searchShops 的返回结果") Long shopId,
            ToolContext toolContext) {
        AiTurnContext turnCtx = AiTurnContext.from(toolContext);
        if (turnCtx != null) {
            turnCtx.recordToolCall("queryShopReviews", "正在读取真实探店笔记与用户评价...");
        }
        if (shopId == null || shopId <= 0) {
            return null;
        }
        List<ShopVO> shops = queryShopRows(SHOP_BY_ID_SQL, new Object[] { shopId }, turnCtx);
        if (shops.isEmpty()) {
            return null;
        }
        ShopVO shop = shops.get(0);

        List<ShopReviewVO.BlogExcerpt> blogs = jdbcTemplate.query(BLOGS_BY_SHOP_SQL, (rs, rowNum) -> new ShopReviewVO.BlogExcerpt(
                rs.getLong("id"),
                rs.getString("title"),
                cleanExcerpt(rs.getString("content")),
                rs.getInt("liked")), shopId);

        List<String> comments = jdbcTemplate.query(COMMENTS_BY_SHOP_SQL, (rs, rowNum) -> rs.getString("content"), shopId);

        return new ShopReviewVO(
                shop.id(),
                shop.name(),
                shop.score(),
                shop.comments(),
                blogs,
                comments);
    }

    private void ensureShopCardLoaded(Long shopId, AiTurnContext turnCtx) {
        if (turnCtx.getCardShopIds().contains(shopId)) {
            return;
        }
        queryShopRows(SHOP_BY_ID_SQL, new Object[] { shopId }, turnCtx);
    }

    private List<ShopVO> queryShopRows(String sql, Object[] args, AiTurnContext turnCtx) {
        return jdbcTemplate.query(sql, (rs, rowNum) -> {
            long id = rs.getLong("id");
            String name = rs.getString("name");
            String city = rs.getString("city");
            String typeName = rs.getString("type_name");
            String area = rs.getString("area");
            String address = rs.getString("address");
            int avgPrice = rs.getInt("avg_price");
            int sold = rs.getInt("sold");
            int comments = rs.getInt("comments");
            double score = rs.getDouble("score") / SCORE_SCALE;
            String openHours = rs.getString("open_hours");
            String images = rs.getString("images");

            if (turnCtx != null) {
                turnCtx.addShopCard(new AiCardVO.ShopCard(
                        id, name, city, typeName, area, address,
                        avgPrice, score, sold, comments,
                        extractCoverImage(images), openHours));
            }
            return new ShopVO(id, name, typeName, area, address, avgPrice, sold, comments, score, openHours);
        }, args);
    }

    private static String extractCoverImage(String images) {
        if (!StringUtils.hasText(images)) {
            return "";
        }
        String[] parts = images.split(",");
        for (String part : parts) {
            if (StringUtils.hasText(part)) {
                return part.trim();
            }
        }
        return "";
    }

    private static String cleanExcerpt(String content) {
        if (!StringUtils.hasText(content)) {
            return "";
        }
        String normalized = content.replaceAll("\\s+", " ").trim();
        return normalized.length() <= MAX_BLOG_EXCERPT_LEN
                ? normalized
                : normalized.substring(0, MAX_BLOG_EXCERPT_LEN) + "...";
    }

    private static String buildSearchStatusLabel(String city, String category, String keyword, Integer maxAvgPrice) {
        List<String> parts = new ArrayList<>();
        if (StringUtils.hasText(city)) {
            parts.add(city.trim());
        }
        if (StringUtils.hasText(category)) {
            parts.add(category.trim());
        }
        if (StringUtils.hasText(keyword)) {
            parts.add(keyword.trim());
        }
        if (maxAvgPrice != null && maxAvgPrice > 0) {
            parts.add("人均≤" + maxAvgPrice + "元");
        }
        return parts.isEmpty() ? "正在筛选高分商铺..." : "正在按条件筛选：" + String.join(" · ", parts) + "...";
    }
}
