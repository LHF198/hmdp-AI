package com.hmdp.ai.service;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hmdp.ai.dto.AiCardClickDTO;
import com.hmdp.ai.dto.AiFeedbackDTO;
import com.hmdp.ai.entity.AiChatLog;
import com.hmdp.ai.mapper.AiChatLogMapper;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * AI 探店助手可观测性埋点、转化追踪、用户反馈与脱敏 Badcase 回流服务
 */
@Slf4j
@Service
public class AiInsightsService {

    private static final Pattern PHONE_PATTERN = Pattern.compile("(?<!\\d)(1[3-9]\\d)(\\d{4})(\\d{4})(?!\\d)");
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("MM-dd");

    private final AiChatLogMapper aiChatLogMapper;
    private final ObjectMapper objectMapper;

    public AiInsightsService(AiChatLogMapper aiChatLogMapper, ObjectMapper objectMapper) {
        this.aiChatLogMapper = aiChatLogMapper;
        this.objectMapper = objectMapper;
    }

    /**
     * 落库单轮问答埋点（失败仅记日志，绝不影响正常问答响应）
     */
    public void recordChatLog(AiChatLog chatLog) {
        if (chatLog == null || !StringUtils.hasText(chatLog.getMessageId())) {
            return;
        }
        try {
            aiChatLogMapper.insert(chatLog);
        } catch (Exception e) {
            log.warn("写入 AI 问答埋点失败，messageId={}，原因：{}", chatLog.getMessageId(), e.getMessage());
        }
    }

    /**
     * 提交用户点赞 / 点踩及归因标签（严格校验 messageId 归属当前登录用户）
     */
    public boolean submitFeedback(Long userId, AiFeedbackDTO dto) {
        if (userId == null || dto == null || !StringUtils.hasText(dto.getMessageId())) {
            throw new IllegalArgumentException("反馈参数不完整");
        }
        int fb = dto.getFeedback() != null ? dto.getFeedback() : 0;
        if (fb != -1 && fb != 0 && fb != 1) {
            throw new IllegalArgumentException("反馈类型仅支持 1(赞)、-1(踩) 或 0(取消)");
        }
        AiChatLog existing = findOwnedLog(userId, dto.getMessageId().trim());
        if (existing == null) {
            return false;
        }
        AiChatLog update = new AiChatLog();
        update.setId(existing.getId());
        update.setFeedback(fb);
        update.setFeedbackReason(fb == -1 && StringUtils.hasText(dto.getReason()) ? dto.getReason().trim() : null);
        update.setFeedbackComment(fb == -1 && StringUtils.hasText(dto.getComment()) ? dto.getComment().trim() : null);
        aiChatLogMapper.updateById(update);
        return true;
    }

    /**
     * 记录商铺/优惠券推荐卡片点击转化
     */
    public boolean recordCardClick(Long userId, AiCardClickDTO dto) {
        if (userId == null || dto == null || !StringUtils.hasText(dto.getMessageId()) || dto.getShopId() == null) {
            throw new IllegalArgumentException("点击埋点参数不完整");
        }
        AiChatLog existing = findOwnedLog(userId, dto.getMessageId().trim());
        if (existing == null) {
            return false;
        }
        List<Long> clicked = parseLongList(existing.getClickedShopIds());
        clicked.add(dto.getShopId());

        AiChatLog update = new AiChatLog();
        update.setId(existing.getId());
        update.setCardClicks((existing.getCardClicks() != null ? existing.getCardClicks() : 0) + 1);
        update.setClickedShopIds(toJson(clicked));
        aiChatLogMapper.updateById(update);
        return true;
    }

    /**
     * 平台聚合可观测性与产品转化漏斗摘要（脱敏聚合，不暴露任何用户隐私）
     */
    public Map<String, Object> getSummary() {
        List<AiChatLog> logs = aiChatLogMapper.selectList(
                new LambdaQueryWrapper<AiChatLog>().orderByDesc(AiChatLog::getCreateTime).last("LIMIT 1000"));

        int total = logs.size();
        int success = 0;
        int toolHits = 0;
        int ragHits = 0;
        int cardExposed = 0;
        int cardClickedTurns = 0;
        int totalCardClicks = 0;
        int thumbsUp = 0;
        int thumbsDown = 0;

        List<Integer> ttftList = new ArrayList<>();
        List<Integer> totalMsList = new ArrayList<>();
        Map<String, Integer> reasonCounts = new LinkedHashMap<>();
        Map<String, Integer> toolCounts = new LinkedHashMap<>();

        LocalDate today = LocalDate.now();
        Map<String, int[]> dailyBuckets = new LinkedHashMap<>();
        for (int i = 6; i >= 0; i--) {
            dailyBuckets.put(today.minusDays(i).format(DATE_FMT), new int[] { 0, 0, 0 });
        }

        for (AiChatLog item : logs) {
            if ("SUCCESS".equalsIgnoreCase(item.getStatus())) {
                success++;
            }
            List<String> tools = parseStringList(item.getToolsCalled());
            if (!tools.isEmpty()) {
                toolHits++;
                for (String t : tools) {
                    toolCounts.merge(t, 1, Integer::sum);
                }
            }
            List<String> sources = parseStringList(item.getRagSources());
            if (!sources.isEmpty()) {
                ragHits++;
            }
            List<Long> cards = parseLongList(item.getCardShopIds());
            if (!cards.isEmpty()) {
                cardExposed++;
                int clicks = item.getCardClicks() != null ? item.getCardClicks() : 0;
                if (clicks > 0) {
                    cardClickedTurns++;
                    totalCardClicks += clicks;
                }
            }
            int fb = item.getFeedback() != null ? item.getFeedback() : 0;
            if (fb == 1) {
                thumbsUp++;
            } else if (fb == -1) {
                thumbsDown++;
                String reason = StringUtils.hasText(item.getFeedbackReason()) ? item.getFeedbackReason() : "未填写原因";
                reasonCounts.merge(reason, 1, Integer::sum);
            }
            if (item.getTtftMs() != null && item.getTtftMs() > 0) {
                ttftList.add(item.getTtftMs());
            }
            if (item.getTotalMs() != null && item.getTotalMs() > 0) {
                totalMsList.add(item.getTotalMs());
            }
            if (item.getCreateTime() != null) {
                String dayKey = item.getCreateTime().toLocalDate().format(DATE_FMT);
                int[] bucket = dailyBuckets.get(dayKey);
                if (bucket != null) {
                    bucket[0]++;
                    if (item.getCardClicks() != null && item.getCardClicks() > 0) {
                        bucket[1] += item.getCardClicks();
                    }
                    if (fb == -1) {
                        bucket[2]++;
                    }
                }
            }
        }

        int rated = thumbsUp + thumbsDown;
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("totalQueries", total);
        summary.put("successQueries", success);
        summary.put("errorQueries", total - success);
        summary.put("toolHitCount", toolHits);
        summary.put("toolHitRate", ratioPct(toolHits, total));
        summary.put("ragHitCount", ragHits);
        summary.put("ragHitRate", ratioPct(ragHits, total));
        summary.put("cardExposedCount", cardExposed);
        summary.put("cardExposureRate", ratioPct(cardExposed, total));
        summary.put("cardClickedTurns", cardClickedTurns);
        summary.put("totalCardClicks", totalCardClicks);
        summary.put("cardCtr", ratioPct(cardClickedTurns, cardExposed));
        summary.put("thumbsUpCount", thumbsUp);
        summary.put("thumbsDownCount", thumbsDown);
        summary.put("ratedCount", rated);
        summary.put("positiveRate", ratioPct(thumbsUp, rated));
        summary.put("ttftP50Ms", percentile(ttftList, 0.50));
        summary.put("ttftP95Ms", percentile(ttftList, 0.95));
        summary.put("totalP50Ms", percentile(totalMsList, 0.50));
        summary.put("totalP95Ms", percentile(totalMsList, 0.95));

        final int totalThumbsDown = thumbsDown;
        List<Map<String, Object>> reasonBreakdown = reasonCounts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue(Comparator.reverseOrder()))
                .map(e -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("reason", e.getKey());
                    m.put("count", e.getValue());
                    m.put("ratio", ratioPct(e.getValue(), totalThumbsDown));
                    return m;
                }).toList();
        summary.put("reasonBreakdown", reasonBreakdown);

        List<Map<String, Object>> toolBreakdown = toolCounts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue(Comparator.reverseOrder()))
                .map(e -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("tool", e.getKey());
                    m.put("count", e.getValue());
                    return m;
                }).toList();
        summary.put("toolBreakdown", toolBreakdown);

        List<Map<String, Object>> dailyTrend = new ArrayList<>();
        dailyBuckets.forEach((day, bucket) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("date", day);
            m.put("queries", bucket[0]);
            m.put("cardClicks", bucket[1]);
            m.put("thumbsDown", bucket[2]);
            dailyTrend.add(m);
        });
        summary.put("dailyTrend", dailyTrend);
        return summary;
    }

    /**
     * 查询脱敏 Badcase 列表（scope=mine 仅查本人；scope=demo 聚合脱敏展示）
     */
    public List<Map<String, Object>> listBadcases(Long currentUserId, String scope, String reason, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 100));
        LambdaQueryWrapper<AiChatLog> wrapper = new LambdaQueryWrapper<AiChatLog>()
                .eq(AiChatLog::getFeedback, -1)
                .orderByDesc(AiChatLog::getUpdateTime)
                .last("LIMIT " + safeLimit);
        if (!"demo".equalsIgnoreCase(scope) && currentUserId != null) {
            wrapper.eq(AiChatLog::getUserId, currentUserId);
        }
        if (StringUtils.hasText(reason)) {
            wrapper.eq(AiChatLog::getFeedbackReason, reason.trim());
        }
        List<AiChatLog> records = aiChatLogMapper.selectList(wrapper);
        List<Map<String, Object>> out = new ArrayList<>(records.size());
        for (AiChatLog r : records) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("messageId", r.getMessageId());
            item.put("question", maskSensitive(r.getUserQuery()));
            item.put("answer", maskSensitive(truncate(r.getAssistantAnswer(), 400)));
            item.put("feedbackReason", StringUtils.hasText(r.getFeedbackReason()) ? r.getFeedbackReason() : "未填写原因");
            item.put("feedbackComment", maskSensitive(r.getFeedbackComment()));
            item.put("toolsCalled", parseStringList(r.getToolsCalled()));
            item.put("ragSources", parseStringList(r.getRagSources()));
            item.put("ttftMs", r.getTtftMs());
            item.put("totalMs", r.getTotalMs());
            item.put("createTime", r.getCreateTime() != null ? r.getCreateTime().toString() : "");
            out.add(item);
        }
        return out;
    }

    /**
     * 将脱敏 Badcase 导出为评测集兼容的 JSONL 字符串（支持一键回流至 rag-eval）
     */
    public String exportBadcasesJsonl(Long currentUserId, String scope) {
        List<Map<String, Object>> badcases = listBadcases(currentUserId, scope, null, 100);
        StringBuilder sb = new StringBuilder();
        int idx = 1;
        for (Map<String, Object> bc : badcases) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", String.format("BC%02d", idx++));
            row.put("split", "badcase_replay");
            row.put("category", mapReasonToCategory(String.valueOf(bc.get("feedbackReason"))));
            row.put("question", bc.get("question"));
            row.put("badAnswer", bc.get("answer"));
            row.put("feedbackReason", bc.get("feedbackReason"));
            row.put("feedbackComment", bc.get("feedbackComment"));
            row.put("toolsCalled", bc.get("toolsCalled"));
            row.put("ragSources", bc.get("ragSources"));
            row.put("expectedPoints", List.of("待人工补充标准要点后纳入回归集"));
            row.put("sourceMessageId", bc.get("messageId"));
            sb.append(toJson(row)).append('\n');
        }
        return sb.toString();
    }

    private AiChatLog findOwnedLog(Long userId, String messageId) {
        return aiChatLogMapper.selectOne(new LambdaQueryWrapper<AiChatLog>()
                .eq(AiChatLog::getMessageId, messageId)
                .eq(AiChatLog::getUserId, userId)
                .last("LIMIT 1"));
    }

    public String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "[]";
        }
    }

    private List<String> parseStringList(String json) {
        if (!StringUtils.hasText(json)) {
            return new ArrayList<>();
        }
        try {
            List<String> list = objectMapper.readValue(json, new TypeReference<List<String>>() {});
            return list != null ? new ArrayList<>(list) : new ArrayList<>();
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    private List<Long> parseLongList(String json) {
        if (!StringUtils.hasText(json)) {
            return new ArrayList<>();
        }
        try {
            List<Long> list = objectMapper.readValue(json, new TypeReference<List<Long>>() {});
            return list != null ? new ArrayList<>(list) : new ArrayList<>();
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    static String maskSensitive(String text) {
        if (!StringUtils.hasText(text)) {
            return "";
        }
        return PHONE_PATTERN.matcher(text).replaceAll("$1****$3");
    }

    private static String truncate(String text, int maxLen) {
        if (text == null) {
            return "";
        }
        return text.length() <= maxLen ? text : text.substring(0, maxLen) + "...";
    }

    private static double ratioPct(int num, int den) {
        if (den <= 0) {
            return 0.0;
        }
        return Math.round((num * 1000.0) / den) / 10.0;
    }

    private static int percentile(List<Integer> values, double p) {
        if (values.isEmpty()) {
            return 0;
        }
        List<Integer> sorted = values.stream().sorted().toList();
        int idx = Math.min(sorted.size() - 1, Math.max(0, (int) Math.ceil(sorted.size() * p) - 1));
        return sorted.get(idx);
    }

    private static String mapReasonToCategory(String reason) {
        if (reason == null) {
            return "badcase_general";
        }
        if (reason.contains("券")) {
            return "realtime_data";
        }
        if (reason.contains("不准")) {
            return "factual_accuracy";
        }
        if (reason.contains("推荐")) {
            return "recommendation_relevance";
        }
        if (reason.contains("慢")) {
            return "latency_regression";
        }
        return "badcase_general";
    }
}
