package com.novel.system.ai.graph;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 扇出合并策略（MergeStrategy）的边界条件测试：
 * 空分支集合、单分支、null 章节计划、字段部分缺失。
 */
class MergeStrategyBoundaryTest {

    private static NovelAgentState state(String novelId) {
        return NovelAgentState.builder()
                .novelId(novelId)
                .chapterNum(1)
                .build();
    }

    @Test
    void defaultStrategy_emptyResults_returnsBaseStateUnchanged() {
        NovelAgentState base = state("n1");
        NovelAgentState merged = MergeStrategy.defaultStrategy().merge(base, List.of());

        assertEquals(base.getExecutionTrace(), merged.getExecutionTrace());
        assertEquals(base.getErrors(), merged.getErrors());
        assertEquals(base.getLlmCalls(), merged.getLlmCalls());
    }

    @Test
    void defaultStrategy_singleBranch_accumulatesExactlyOnce() {
        NovelAgentState base = state("n1");
        NovelAgentState branch = state("n1").toBuilder()
                .auditDecision("PASS")
                .build();

        NovelAgentState merged = MergeStrategy.defaultStrategy().merge(base, List.of(branch));

        assertEquals(base.getExecutionTrace().size() + branch.getExecutionTrace().size(),
                merged.getExecutionTrace().size(), "单分支的轨迹应恰好累加一次");
    }

    @Test
    void chapterPlanMerge_allBranchPlansNull_doesNotThrowAndKeepsBasePlan() {
        NovelAgentState base = state("n1").toBuilder()
                .chapterPlan(NovelAgentState.ChapterPlan.builder()
                        .title("基础章纲")
                        .build())
                .build();
        NovelAgentState nullPlanBranch = state("n1"); // chapterPlan == null

        NovelAgentState merged = assertDoesNotThrow(
                () -> MergeStrategy.chapterPlanMerge().merge(base, List.of(nullPlanBranch)));

        assertNotNull(merged.getChapterPlan());
        assertEquals("基础章纲", merged.getChapterPlan().getTitle());
    }

    @Test
    void chapterPlanMerge_partialFields_mergesClueAndCharacterSeparately() {
        NovelAgentState base = state("n1");
        NovelAgentState clueBranch = state("n1").toBuilder()
                .chapterPlan(NovelAgentState.ChapterPlan.builder()
                        .clueActions(List.of(NovelAgentState.ClueAction.builder()
                                .clueId("clue-1").action("PLANT").build()))
                        .build())
                .build();
        NovelAgentState charBranch = state("n1").toBuilder()
                .chapterPlan(NovelAgentState.ChapterPlan.builder()
                        .characterActions(List.of(NovelAgentState.CharacterAction.builder()
                                .characterName("林述").role("PROTAGONIST").build()))
                        .build())
                .build();

        NovelAgentState merged = MergeStrategy.chapterPlanMerge()
                .merge(base, List.of(clueBranch, charBranch));

        assertNotNull(merged.getChapterPlan());
        assertEquals(1, merged.getChapterPlan().getClueActions().size());
        assertEquals("clue-1", merged.getChapterPlan().getClueActions().get(0).getClueId());
        assertEquals(1, merged.getChapterPlan().getCharacterActions().size());
        assertEquals("林述", merged.getChapterPlan().getCharacterActions().get(0).getCharacterName());
    }

    @Test
    void chapterPlanMerge_laterBranchOverwritesEarlierForSameField() {
        // 合并语义约定：同一字段被多个分支写入时，后遍历的覆盖先遍历的
        NovelAgentState base = state("n1");
        NovelAgentState first = state("n1").toBuilder()
                .chapterPlan(NovelAgentState.ChapterPlan.builder()
                        .clueActions(List.of(NovelAgentState.ClueAction.builder()
                                .clueId("old").action("PLANT").build()))
                        .build())
                .build();
        NovelAgentState second = state("n1").toBuilder()
                .chapterPlan(NovelAgentState.ChapterPlan.builder()
                        .clueActions(List.of(NovelAgentState.ClueAction.builder()
                                .clueId("new").action("RESOLVE").build()))
                        .build())
                .build();

        NovelAgentState merged = MergeStrategy.chapterPlanMerge()
                .merge(base, List.of(first, second));

        assertEquals("new", merged.getChapterPlan().getClueActions().get(0).getClueId(),
                "后遍历分支应覆盖先遍历分支的同名字段");
    }
}
