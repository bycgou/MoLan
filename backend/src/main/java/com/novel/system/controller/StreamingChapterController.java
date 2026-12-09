package com.novel.system.controller;

import com.novel.system.config.RedisKeyProvider;
import com.novel.system.ai.chain.ValidationService;
import com.novel.system.ai.chain.ValidationRequest;
import com.novel.system.ai.chain.ValidationResult;
import com.novel.system.entity.mysql.NovelBase;
import com.novel.system.entity.mysql.NovelChapter;
import com.novel.system.entity.mysql.NovelStyleBinding;
import com.novel.system.mapper.NovelBaseMapper;
import com.novel.system.mapper.NovelChapterMapper;
import com.novel.system.mapper.NovelStyleBindingMapper;
import com.novel.system.ai.graph.AgentExecutionResult;
import com.novel.system.ai.graph.Mode;
import com.novel.system.service.chapter.ChapterPostProcessService;
import com.novel.system.service.chapter.ChapterSaveService;
import com.novel.system.service.chapter.ChapterVersionService;
import com.novel.system.service.chapter.MultiAgentNovelService;
import com.novel.system.service.story.StoryStateService;
import com.novel.system.ai.chain.ChapterGenerationChain;
import com.novel.system.service.quota.QuotaDecision;
import com.novel.system.service.quota.QuotaService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import com.novel.system.dto.response.ApiResponse;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * SSE 流式写作控制器
 * 通过 GraphRunner(FAST) 执行 arc_check → outline → writing → self_review → summary → post_process
 * WritingNode 通过 SseEmitter 逐token输出
 */
@Slf4j
@RestController
@RequestMapping("/chapter")
@RequiredArgsConstructor
public class StreamingChapterController {

    private final StringRedisTemplate redisTemplate;
    private final RedisKeyProvider redisKeys;
    private final NovelBaseMapper novelBaseMapper;
    private final NovelChapterMapper novelChapterMapper;
    private final NovelStyleBindingMapper novelStyleBindingMapper;
    private final ChapterSaveService chapterSaveService;
    private final ValidationService validationService;
    private final ChapterPostProcessService chapterPostProcessService;
    private final ChapterVersionService chapterVersionService;
    private final StoryStateService storyStateService;
    private final ChapterGenerationChain chapterGenerationChain;
    private final MultiAgentNovelService multiAgentNovelService;
    private final com.novel.system.service.quota.QuotaService quotaService;
    private final ObjectMapper objectMapper;
    private final Executor securityContextIoExecutor;

    // 防重复提交：跟踪正在执行的流式生成任务
    private final java.util.concurrent.ConcurrentHashMap<String, Boolean> activeStreams = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 流式写作请求
     */
    @Data
    public static class StreamWriteRequest {
        private String novelId;
        private Integer chapterNum;
        private String outline;
        private String contextPrompt;
        private String llmConfigId;
        private String styleCardId;
        private String userInstruction;
        /**
         * 写作模式：FAST / STREAMING / FULL。留空时沿用默认推导
         * （有 SSE 通道走 STREAMING，否则走 FULL）。
         */
        private String mode;
    }

    /**
     * 解析写作模式；非法值忽略，回落默认推导。
     */
    private Mode parseMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Mode.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            log.warn("未知的写作模式 {}，回落到默认模式", raw);
            return null;
        }
    }

    /**
     * SSE 流式写作 — 默认以 Mode.STREAMING 执行；请求体可显式指定 FAST / FULL
     */
    @PostMapping(value = "/stream-write", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamWrite(@RequestBody StreamWriteRequest request,
                                  HttpServletRequest httpRequest) {
        // 防重复提交：同一小说+章节同时只能有一个流式生成
        String streamKey = request.getNovelId() + ":" + request.getChapterNum();
        if (activeStreams.putIfAbsent(streamKey, Boolean.TRUE) != null) {
            log.warn("重复的流式生成请求被拒绝: {}", streamKey);
            SseEmitter rejectEmitter = new SseEmitter(1000L);
            try {
                rejectEmitter.send(SseEmitter.event().name("error").data("该章节正在生成中，请勿重复提交"));
                rejectEmitter.complete();
            } catch (Exception ignored) {}
            return rejectEmitter;
        }

        // 按用户维度的配额校验：当日生成次数 + 并发任务上限
        String userId = (String) httpRequest.getAttribute("userId");
        QuotaDecision quota = quotaService.acquire(userId);
        if (!quota.allowed()) {
            activeStreams.remove(streamKey);
            log.warn("生成请求被配额拒绝: userId={}, reason={}", userId, quota.reason());
            SseEmitter deniedEmitter = new SseEmitter(1000L);
            try {
                deniedEmitter.send(SseEmitter.event().name("error").data(quota.reason()));
                deniedEmitter.complete();
            } catch (Exception ignored) {}
            return deniedEmitter;
        }

        SseEmitter emitter = new SseEmitter(600_000L); // 10min 超时

        // 客户端断开取消标志：超时或连接异常时设置，GraphRunner 会在每个节点检查此标志
        AtomicBoolean cancelFlag = new AtomicBoolean(false);

        emitter.onTimeout(() -> {
            log.warn("SSE流式写作超时: novelId={}, chapter={}", request.getNovelId(), request.getChapterNum());
            cancelFlag.set(true);
            try {
                emitter.send(SseEmitter.event().name("error").data("生成超时，已生成的内容可能已保存，请刷新查看"));
            } catch (Exception ignored) {}
            emitter.complete();
        });

        emitter.onError(e -> {
            log.warn("SSE流式写作连接异常: novelId={}, error={}", request.getNovelId(), e.getMessage());
            cancelFlag.set(true);
        });

        String cancelKey = redisKeys.cancel() + request.getNovelId();

        CompletableFuture.runAsync(() -> {
            try {
                redisTemplate.delete(cancelKey);

                // 重写场景 — 保存版本快照
                try {
                    NovelChapter existingChapter = novelChapterMapper.selectByNovelIdAndChapterNum(
                            request.getNovelId(), request.getChapterNum());
                    if (existingChapter != null && existingChapter.getContent() != null
                            && existingChapter.getWordCount() != null && existingChapter.getWordCount() > 0) {
                        chapterVersionService.saveSnapshot(existingChapter);
                        log.info("已保存章节版本快照: novelId={}, chapterNum={}", request.getNovelId(), request.getChapterNum());
                    }
                } catch (Exception e) {
                    log.warn("保存版本快照失败，继续生成: {}", e.getMessage());
                }

                // 获取小说信息（用于后续验证）
                NovelBase novel = novelBaseMapper.selectById(request.getNovelId());
                if (novel == null) {
                    emitter.completeWithError(new RuntimeException("小说不存在: " + request.getNovelId()));
                    return;
                }

                // 解析 styleCardId（如果前端未提供）
                String effectiveStyleCardId = request.getStyleCardId();
                if (effectiveStyleCardId == null || effectiveStyleCardId.isEmpty()) {
                    NovelStyleBinding binding = novelStyleBindingMapper.selectByNovelId(request.getNovelId());
                    if (binding != null && binding.getCardId() != null) {
                        effectiveStyleCardId = binding.getCardId();
                    }
                }

                // 通过 GraphRunner 执行，WritingNode 会流式输出到 emitter
                String finalStyleCardId = effectiveStyleCardId;
                Mode requestedMode = parseMode(request.getMode());
                log.info("流式生成写作模式: {}", requestedMode == null ? "默认" : requestedMode);
                AgentExecutionResult result = multiAgentNovelService.writeChapterStreaming(
                        request.getNovelId(),
                        request.getChapterNum(),
                        request.getOutline(),
                        finalStyleCardId,
                        request.getLlmConfigId(),
                        emitter,
                        cancelFlag,
                        requestedMode);

                // Graph 执行完成（WritingNode 流式已结束），获取结果
                // 注意：GraphRunner 是同步的，writeChapterStreaming 返回时流式已完成
                // 此时需要做验证、保存、后处理

                // 获取 novel 最新状态（GraphRunner 可能已更新）
                novel = novelBaseMapper.selectById(request.getNovelId());

                // 检查是否实际生成了内容 — WritingNode 失败时 Graph 仍会走完，但内容为空
                // 注意：errors 中可能包含非致命警告（如"卷级编排缺失"），不能仅凭 errors 判断失败
                boolean hasContent = result != null && result.getContent() != null && !result.getContent().isEmpty();
                if (hasContent) {
                    // 有内容：发送 complete 事件（errors 只是非致命警告）
                    if (result != null && !result.getErrors().isEmpty()) {
                        log.warn("流式生成成功但有非致命警告: {}", result.getErrors());
                    }
                    try {
                        emitter.send(SseEmitter.event().name("complete").data(""));
                        emitter.complete();
                    } catch (Exception sendEx) {
                        log.warn("发送complete事件失败: {}", sendEx.getMessage());
                        try { emitter.complete(); } catch (Exception ignored) {}
                    }
                } else {
                    // 内容为空：说明 WritingNode 或后续节点失败，发送 error 事件
                    String errorDetail = (result != null && !result.getErrors().isEmpty())
                            ? String.join("; ", result.getErrors())
                            : "正文生成失败，未产生任何内容";
                    log.error("流式生成完成但内容为空: novelId={}, chapter={}, errors={}",
                            request.getNovelId(), request.getChapterNum(), errorDetail);
                    try {
                        emitter.send(SseEmitter.event().name("error")
                                .data("生成失败: " + errorDetail));
                        emitter.complete();
                    } catch (Exception sendEx) {
                        log.warn("发送error事件失败: {}", sendEx.getMessage());
                        try { emitter.complete(); } catch (Exception ignored) {}
                    }
                }

            } catch (Exception e) {
                log.error("流式写作失败: {}", e.getMessage(), e);
                try {
                    emitter.send(SseEmitter.event().name("error").data("生成失败: " + e.getMessage()));
                } catch (Exception ignored) {}
                try { emitter.complete(); } catch (Exception ignored) {}
            } finally {
                activeStreams.remove(streamKey);
                quotaService.release(userId);
            }
        }, securityContextIoExecutor);

        return emitter;
    }

    /**
     * 取消写作
     */
    @PostMapping("/cancel")
    public ApiResponse<Void> cancelWriting(@RequestParam String novelId) {
        redisTemplate.opsForValue().set(redisKeys.cancel() + novelId, "1", 10, TimeUnit.MINUTES);
        return ApiResponse.success(null);
    }

    /**
     * 保存流式生成的内容（取消后或校验失败后手动保存）
     */
    @PostMapping("/stream-save")
    public ApiResponse<Map<String, Object>> streamSave(@RequestBody Map<String, String> payload) {
        String novelId = payload.get("novelId");
        Integer chapterNum = Integer.parseInt(payload.get("chapterNum"));
        String content = payload.get("content");
        String outline = payload.getOrDefault("outline", "");
        String llmConfigId = payload.get("llmConfigId");

        if (novelId == null || content == null || content.isEmpty()) {
            return ApiResponse.error("内容不能为空");
        }

        // 生成摘要
        String summaryContent = "";
        try {
            String summaryJson = chapterGenerationChain.executeSummaryChain(
                novelId, chapterNum, content, outline, llmConfigId);
            if (summaryJson != null && !summaryJson.isEmpty()) {
                summaryContent = summaryJson.length() > 300
                    ? summaryJson.substring(0, 300) : summaryJson;
            }
        } catch (Exception e) {
            log.warn("生成摘要失败: {}", e.getMessage());
        }

        int wordCount = content.replaceAll("\\s+", "").length();
        chapterSaveService.saveGenerationResult(
                novelId, chapterNum,
                "第" + chapterNum + "章",
                outline, content, wordCount,
                "", summaryContent, null, "", "");

        log.info("流式内容手动保存成功, 小说ID: {}, 章节号: {}, 字数: {}", novelId, chapterNum, wordCount);
        return ApiResponse.success(Map.of("success", true, "wordCount", wordCount));
    }
}
