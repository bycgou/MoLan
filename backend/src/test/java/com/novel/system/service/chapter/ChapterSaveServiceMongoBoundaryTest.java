package com.novel.system.service.chapter;

import com.novel.system.ai.rag.RagService;
import com.novel.system.entity.mongo.ChapterSummary;
import com.novel.system.entity.mongo.NovelGraph;
import com.novel.system.mapper.NovelBaseMapper;
import com.novel.system.mapper.NovelChapterMapper;
import com.novel.system.repository.mongo.NovelGraphRepository;
import com.novel.system.service.memory.ArcSummaryService;
import com.novel.system.service.story.StoryStateService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 章节落库 Mongo 侧（ChapterSaveService.saveToMongoAsync / 知识图谱增量更新）的边界条件测试：
 * 空摘要、空/缺失角色与关系列表、零字数、已有图谱不重复建节点、关系端点缺失、
 * 各外部写入失败被吞掉不影响主流程。
 */
@ExtendWith(MockitoExtension.class)
class ChapterSaveServiceMongoBoundaryTest {

    private static final String NOVEL_ID = "novel-mongo";
    private static final int CHAPTER = 5;

    @Mock
    private NovelBaseMapper novelBaseMapper;
    @Mock
    private NovelChapterMapper novelChapterMapper;
    @Mock
    private RagService ragService;
    @Mock
    private NovelGraphRepository novelGraphRepository;
    @Mock
    private StoryStateService storyStateService;
    @Mock
    private ArcSummaryService arcSummaryService;

    private ChapterSaveService service;

    @BeforeEach
    void setUp() {
        // 直接执行的 executor：异步阶段同步跑完
        service = new ChapterSaveService(novelBaseMapper, novelChapterMapper, ragService,
                novelGraphRepository, storyStateService, arcSummaryService,
                Runnable::run);
    }

    @Test
    void saveToMongoAsync_nullSummary_skipsGraphButUpdatesStoryStateWithEmptyText() {
        service.saveToMongoAsync(NOVEL_ID, CHAPTER, "标题", "正文", 0, null);

        verify(ragService).saveSummary(null);
        verifyNoInteractions(novelGraphRepository);
        verify(storyStateService).updateAfterChapter(eq(NOVEL_ID), eq(CHAPTER), eq(""), eq("正文"));
    }

    @Test
    void saveToMongoAsync_emptyCharacterAndRelationLists_doesNotTouchGraph() {
        ChapterSummary summary = new ChapterSummary();
        summary.setCharacters(List.of());
        summary.setRelations(List.of());
        summary.setContent("摘要");

        service.saveToMongoAsync(NOVEL_ID, CHAPTER, "标题", "正文", 100, summary);

        verifyNoInteractions(novelGraphRepository);
        verify(storyStateService).updateAfterChapter(eq(NOVEL_ID), eq(CHAPTER), eq("摘要"), eq("正文"));
    }

    @Test
    void saveToMongoAsync_nullCharacterAndRelationLists_treatedAsEmpty() {
        ChapterSummary summary = new ChapterSummary();
        summary.setCharacters(null);
        summary.setRelations(null);
        summary.setContent("摘要");

        assertDoesNotThrow(() ->
                service.saveToMongoAsync(NOVEL_ID, CHAPTER, "标题", "正文", 100, summary));

        verifyNoInteractions(novelGraphRepository);
    }

    @Test
    void saveToMongoAsync_newGraph_createsPersonNodesAndEdge() {
        ChapterSummary summary = new ChapterSummary();
        summary.setCharacters(List.of("林述", "灰七"));
        summary.setRelations(List.of(Map.of("source", "林述", "target", "灰七", "relation", "师徒")));

        when(novelGraphRepository.findById(NOVEL_ID)).thenReturn(Optional.empty());

        service.saveToMongoAsync(NOVEL_ID, CHAPTER, "标题", "正文", 100, summary);

        ArgumentCaptor<NovelGraph> captor = ArgumentCaptor.forClass(NovelGraph.class);
        verify(novelGraphRepository).save(captor.capture());
        NovelGraph saved = captor.getValue();
        assertEquals(2, saved.getNodes().size());
        assertEquals(1, saved.getEdges().size());
        assertEquals("林述", saved.getNodes().get(0).getName());
        assertEquals("person", saved.getNodes().get(0).getType());
        assertEquals("师徒", saved.getEdges().get(0).getRelation());
        assertEquals(CHAPTER, saved.getEdges().get(0).getLastUpdateChapter());
    }

    @Test
    void saveToMongoAsync_existingGraph_noDuplicateNodes_edgeRelationUpdated() {
        NovelGraph existing = new NovelGraph();
        existing.setNovelId(NOVEL_ID);
        NovelGraph.Node node = new NovelGraph.Node();
        node.setId("id-1");
        node.setName("林述");
        node.setType("person");
        existing.setNodes(new java.util.ArrayList<>(List.of(node)));
        NovelGraph.Edge oldEdge = new NovelGraph.Edge();
        oldEdge.setSource("林述");
        oldEdge.setTarget("方远");
        oldEdge.setRelation("旧关系");
        existing.setEdges(new java.util.ArrayList<>(List.of(oldEdge)));

        when(novelGraphRepository.findById(NOVEL_ID)).thenReturn(Optional.of(existing));

        ChapterSummary summary = new ChapterSummary();
        summary.setCharacters(List.of("林述", "方远"));
        summary.setRelations(List.of(Map.of("source", "林述", "target", "方远", "relation", "新关系")));

        service.saveToMongoAsync(NOVEL_ID, CHAPTER, "标题", "正文", 100, summary);

        ArgumentCaptor<NovelGraph> captor = ArgumentCaptor.forClass(NovelGraph.class);
        verify(novelGraphRepository).save(captor.capture());
        NovelGraph saved = captor.getValue();
        // 林述已存在不重复建；方远新建
        assertEquals(2, saved.getNodes().size());
        assertEquals(1, saved.getEdges().size());
        assertEquals("新关系", saved.getEdges().get(0).getRelation());
        assertEquals(CHAPTER, saved.getEdges().get(0).getLastUpdateChapter());
    }

    @Test
    void saveToMongoAsync_relationWithNullEndpoints_noNpeNoEdge() {
        when(novelGraphRepository.findById(NOVEL_ID)).thenReturn(Optional.empty());

        ChapterSummary summary = new ChapterSummary();
        summary.setCharacters(List.of());
        java.util.Map<String, String> rel = new java.util.HashMap<>();
        rel.put("source", "甲");
        rel.put("target", null);
        rel.put("relation", "r");
        summary.setRelations(List.of(rel));

        assertDoesNotThrow(() ->
                service.saveToMongoAsync(NOVEL_ID, CHAPTER, "标题", "正文", 100, summary));

        ArgumentCaptor<NovelGraph> captor = ArgumentCaptor.forClass(NovelGraph.class);
        verify(novelGraphRepository).save(captor.capture());
        assertTrue(captor.getValue().getEdges().isEmpty());
        // source 端自动建 unknown 节点
        assertEquals(1, captor.getValue().getNodes().size());
        assertEquals("甲", captor.getValue().getNodes().get(0).getName());
        assertEquals("unknown", captor.getValue().getNodes().get(0).getType());
    }

    @Test
    void saveToMongoAsync_ragFailure_swallowedStoryStateStillUpdated() {
        org.mockito.Mockito.doThrow(new RuntimeException("vector store down"))
                .when(ragService).saveSummary(any());

        assertDoesNotThrow(() ->
                service.saveToMongoAsync(NOVEL_ID, CHAPTER, "标题", "正文", 100, null));

        verify(storyStateService).updateAfterChapter(eq(NOVEL_ID), eq(CHAPTER), eq(""), eq("正文"));
    }

    @Test
    void saveToMongoAsync_storyStateFailure_swallowed() {
        when(storyStateService.updateAfterChapter(anyString(), anyInt(), anyString(), anyString()))
                .thenThrow(new RuntimeException("story state down"));

        assertDoesNotThrow(() ->
                service.saveToMongoAsync(NOVEL_ID, CHAPTER, "标题", "正文", 100, null));
    }

    @Test
    void saveGenerationResultAsync_mysqlThenMongoBothRun_futureCompletes() {
        when(novelChapterMapper.selectByNovelIdAndChapterNum(NOVEL_ID, CHAPTER)).thenReturn(null);
        when(novelBaseMapper.selectById(NOVEL_ID)).thenReturn(null);

        java.util.concurrent.CompletableFuture<Void> future =
                service.saveGenerationResultAsync(NOVEL_ID, CHAPTER, "标题", "章纲", "正文",
                        0, null, null, null, null, null);

        future.join();
        verify(novelChapterMapper, times(1)).insert(any(com.novel.system.entity.mysql.NovelChapter.class));
        verify(ragService).saveSummary(null);
        verify(storyStateService).updateAfterChapter(eq(NOVEL_ID), eq(CHAPTER), eq(""), eq("正文"));
    }

}
