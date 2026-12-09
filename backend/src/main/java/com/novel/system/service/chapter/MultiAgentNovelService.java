package com.novel.system.service.chapter;

import com.novel.system.ai.graph.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

@Slf4j
@Service
public class MultiAgentNovelService {

    private final GraphRunner runner;

    public MultiAgentNovelService(
            ArcOrchestrationNode arcCheck,
            OutlineNode outline,
            CluePlanningNode cluePlan,
            CharacterPlanningNode charPlan,
            WorldValidatorNode worldValidate,
            IdeaSelectionNode ideaSelect,
            WritingNode writing,
            SelfReviewNode selfReview,
            DeslopCheckNode deslopCheck,
            ContinuityValidationNode continuityValidation,
            ValidationNode validation,
            QualityScoringNode qualityScoring,
            AuditRouterNode auditRouter,
            SummaryNode summary,
            PostProcessNode postProcess,
            AuthorAgent authorAgent,
            FactLockViolationNode factLockViolationNode,
            @org.springframework.beans.factory.annotation.Autowired(required = false) StateCheckpointService checkpointService) {

        GraphDefinition definition = GraphDefinition.builder()
                .edge("arc_check", "outline")
                .edge("outline", "clue_planning", Mode.FULL)
                .edge("outline", "writing", Mode.FAST)
                .edge("outline", "writing", Mode.STREAMING)
                .fanOut("outline", List.of("clue_planning", "character_planning"), Mode.FULL, MergeStrategy.chapterPlanMerge())
                .fanIn(List.of("clue_planning", "character_planning"), "world_validate", Mode.FULL)
                .edge("world_validate", "idea_select", Mode.FULL)
                .edge("idea_select", "writing", Mode.FULL)
                .edge("writing", "deslop_check")
                .conditionalEdge("deslop_check", "writing",
                        s -> "REWRITE".equals(s.getDeslopDecision()))
                .edge("deslop_check", "self_review")
                .conditionalEdge("self_review", "writing",
                        s -> s.getDraftContent() != null
                                && s.getDraftContent().getSeverity() == NovelAgentState.Severity.HIGH
                                && s.getWriteRetryCount() < 2)
                .conditionalEdge("self_review", "summary", s -> s.getMode() == Mode.FAST)
                .conditionalEdge("self_review", "continuity_validation", s -> s.getMode() == Mode.FULL || s.getMode() == Mode.STREAMING)
                .edge("continuity_validation", "validation", Mode.FULL)
                .edge("continuity_validation", "summary", Mode.STREAMING)
                .edge("validation", "quality_scoring", Mode.FULL)
                .edge("quality_scoring", "audit_router", Mode.FULL)
                .conditionalEdge("audit_router", "fact_lock_violation",
                        s -> "PASS".equals(s.getAuditDecision()), Mode.FULL)
                .edge("fact_lock_violation", "summary")
                .conditionalEdge("audit_router", "outline",
                        s -> "REPLAN".equals(s.getAuditDecision()), Mode.FULL)
                .conditionalEdge("audit_router", "writing",
                        s -> "REWRITE".equals(s.getAuditDecision()), Mode.FULL)
                .edge("summary", "post_process")
                .checkpoint("outline")
                .checkpoint("writing")
                .checkpoint("audit_router")
                .retryPolicy("outline", 2, "summary")
                // writing 预算耗尽时不能直接跳到 summary：那会绕过唯一的一致性校验
                // （fact_lock_violation），导致本章被静默强制放行。改走 fact_lock_violation，
                // 由它做完事实校验后再经既有 edge 收尾。
                .retryPolicy("writing", 3, "fact_lock_violation")
                // audit_router 与 writing 同类缺陷：第 3 次被进入时若兜底到 summary，
                // 会跳过最后一次一致性校验（fact_lock_violation）。对称改为走 fact_lock_violation。
                .retryPolicy("audit_router", 2, "fact_lock_violation")
                .build();

        this.runner = new GraphRunner(definition);
        runner.register(arcCheck);
        runner.register(outline);
        runner.register(cluePlan);
        runner.register(charPlan);
        runner.register(worldValidate);
        runner.register(ideaSelect);
        runner.register(writing);
        runner.register(selfReview);
        runner.register(deslopCheck);
        runner.register(continuityValidation);
        runner.register(validation);
        runner.register(qualityScoring);
        runner.register(auditRouter);
        runner.register(summary);
        runner.register(postProcess);
        runner.register(factLockViolationNode);

        // NodeExecutor 统一管理 AuthorAgent 拦截 + 检查点
        NodeExecutor nodeExecutor = new NodeExecutor(authorAgent, checkpointService, definition);
        runner.setNodeExecutor(nodeExecutor);
        runner.setCheckpointService(checkpointService);
    }

    public AgentExecutionResult writeChapter(String novelId, int chapterNum,
                                              String userIntent, String styleCardId,
                                              String llmConfigId) throws Exception {
        return doWriteChapter(novelId, chapterNum, userIntent, styleCardId, llmConfigId, null, null);
    }

    /**
     * 流式写章节：通过 SseEmitter 逐token输出，使用 Mode.STREAMING 跳过 planning 但保留轻量校验。
     */
    public AgentExecutionResult writeChapterStreaming(String novelId, int chapterNum,
                                                       String userIntent, String styleCardId,
                                                       String llmConfigId,
                                                       SseEmitter sseEmitter) throws Exception {
        return doWriteChapter(novelId, chapterNum, userIntent, styleCardId, llmConfigId, sseEmitter, null);
    }

    /**
     * 流式写章节（带取消标志）：客户端断开时通过 cancelFlag 终止 Graph 执行。
     */
    public AgentExecutionResult writeChapterStreaming(String novelId, int chapterNum,
                                                       String userIntent, String styleCardId,
                                                       String llmConfigId,
                                                       SseEmitter sseEmitter,
                                                       AtomicBoolean cancelFlag) throws Exception {
        return doWriteChapter(novelId, chapterNum, userIntent, styleCardId, llmConfigId, sseEmitter, cancelFlag);
    }

    /**
     * 流式写章节（显式指定写作模式）。
     * requestedMode 为 null 时沿用默认推导：有 SSE 通道走 STREAMING，否则走 FULL。
     */
    public AgentExecutionResult writeChapterStreaming(String novelId, int chapterNum,
                                                       String userIntent, String styleCardId,
                                                       String llmConfigId,
                                                       SseEmitter sseEmitter,
                                                       AtomicBoolean cancelFlag,
                                                       Mode requestedMode) throws Exception {
        return doWriteChapter(novelId, chapterNum, userIntent, styleCardId, llmConfigId,
                sseEmitter, cancelFlag, requestedMode);
    }

    private AgentExecutionResult doWriteChapter(String novelId, int chapterNum,
                                                 String userIntent, String styleCardId,
                                                 String llmConfigId,
                                                 SseEmitter sseEmitter,
                                                 AtomicBoolean cancelFlag) throws Exception {
        return doWriteChapter(novelId, chapterNum, userIntent, styleCardId, llmConfigId,
                sseEmitter, cancelFlag, null);
    }

    private AgentExecutionResult doWriteChapter(String novelId, int chapterNum,
                                                 String userIntent, String styleCardId,
                                                 String llmConfigId,
                                                 SseEmitter sseEmitter,
                                                 AtomicBoolean cancelFlag,
                                                 Mode requestedMode) throws Exception {
        long startTime = System.currentTimeMillis();

        NovelAgentState.NovelAgentStateBuilder stateBuilder = NovelAgentState.builder()
                .novelId(novelId)
                .chapterNum(chapterNum)
                .userIntent(userIntent)
                .styleCardId(styleCardId)
                .llmConfigId(llmConfigId);
        if (sseEmitter != null) {
            stateBuilder.sseEmitter(sseEmitter);
        }
        if (cancelFlag != null) {
            stateBuilder.cancelFlag(cancelFlag);
        }
        NovelAgentState state = stateBuilder.build();

        // FAST mode:   arc_check -> outline -> writing -> self_review -> summary -> post_process
        // STREAMING:   arc_check -> outline -> writing -> self_review -> continuity_validation -> summary -> post_process
        // FULL mode:   adds clue_planning + character_planning + world_validate + idea_select + validation + quality_scoring + audit_router
        Mode mode = requestedMode != null ? requestedMode
                : (sseEmitter != null ? Mode.STREAMING : Mode.FULL);
        NovelAgentState finalState = runner.execute(state, mode);

        long elapsed = System.currentTimeMillis() - startTime;

        NovelAgentState.FinalResult result = finalState.getFinalResult();
        return AgentExecutionResult.builder()
                .content(result != null ? result.getFinalContent() : "")
                .wordCount(result != null ? result.getWordCount() : 0)
                .qualityScore(result != null ? result.getQualityScore() : 0)
                .chapterId(result != null ? result.getChapterId() : null)
                .executionTrace(finalState.getExecutionTrace().stream()
                        .map(r -> r.nodeName() + (r.metadata() != null && r.metadata().containsKey("message")
                                ? "(" + r.metadata().get("message") + ")" : ""))
                        .collect(Collectors.toList()))
                .errors(finalState.getErrors().stream()
                        .map(e -> e.nodeName() != null ? e.nodeName() + ": " + e.message() : e.message())
                        .collect(Collectors.toList()))
                .elapsedMs(elapsed)
                .build();
    }
}
