package com.hmdp.ai.controller;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.hmdp.ai.dto.AiCardClickDTO;
import com.hmdp.ai.dto.AiFeedbackDTO;
import com.hmdp.ai.service.AiInsightsService;
import com.hmdp.dto.Result;
import com.hmdp.dto.UserDTO;
import com.hmdp.utils.UserHolder;

import jakarta.validation.Valid;

/**
 * AI 探店助手反馈、卡片点击转化与评测指标看板接口（均需登录访问）
 */
@Validated
@RestController
@RequestMapping("/api/ai")
public class AiInsightsController {

    private final AiInsightsService aiInsightsService;

    public AiInsightsController(AiInsightsService aiInsightsService) {
        this.aiInsightsService = aiInsightsService;
    }

    /**
     * 提交回答点赞 / 点踩及归因标签
     */
    @PostMapping("/feedback")
    public Result submitFeedback(@Valid @RequestBody AiFeedbackDTO dto) {
        Long userId = requireUserId();
        boolean updated = aiInsightsService.submitFeedback(userId, dto);
        if (!updated) {
            return Result.fail("未找到对应的问答记录或无权操作");
        }
        return Result.ok();
    }

    /**
     * 上报推荐商铺 / 优惠券卡片点击转化
     */
    @PostMapping("/card-click")
    public Result recordCardClick(@Valid @RequestBody AiCardClickDTO dto) {
        Long userId = requireUserId();
        boolean updated = aiInsightsService.recordCardClick(userId, dto);
        if (!updated) {
            return Result.fail("未找到对应的问答记录");
        }
        return Result.ok();
    }

    /**
     * 获取平台脱敏聚合指标（总调用、P50/P95 延迟、工具命中率、卡片 CTR、好评率、Badcase 归因分布）
     */
    @GetMapping("/insights/summary")
    public Result summary() {
        requireUserId();
        return Result.ok(aiInsightsService.getSummary());
    }

    /**
     * 获取脱敏 Badcase 明细列表（scope=mine 仅本人 / scope=demo 聚合脱敏演示）
     */
    @GetMapping("/insights/badcases")
    public Result badcases(
            @RequestParam(value = "scope", defaultValue = "demo") String scope,
            @RequestParam(value = "reason", required = false) String reason,
            @RequestParam(value = "limit", defaultValue = "30") int limit) {
        Long userId = requireUserId();
        List<Map<String, Object>> list = aiInsightsService.listBadcases(userId, scope, reason, limit);
        return Result.ok(list);
    }

    /**
     * 一键导出脱敏 Badcase JSONL（兼容 rag-eval 评测集格式）
     */
    @GetMapping(value = "/insights/badcases/export", produces = "application/x-ndjson;charset=utf-8")
    public ResponseEntity<byte[]> exportBadcases(
            @RequestParam(value = "scope", defaultValue = "mine") String scope) {
        Long userId = requireUserId();
        String jsonl = aiInsightsService.exportBadcasesJsonl(userId, scope);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"ai-badcases-export.jsonl\"")
                .contentType(MediaType.parseMediaType("application/x-ndjson;charset=utf-8"))
                .body(jsonl.getBytes(StandardCharsets.UTF_8));
    }

    private Long requireUserId() {
        UserDTO user = UserHolder.getUser();
        if (user == null || user.getId() == null) {
            throw new IllegalStateException("用户未登录");
        }
        return user.getId();
    }
}
