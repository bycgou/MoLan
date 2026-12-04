package com.novel.system.service.chapter;

import com.novel.system.ai.rag.RagService;
import com.novel.system.entity.mysql.NovelBase;
import com.novel.system.entity.mysql.NovelChapter;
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
import org.springframework.dao.DuplicateKeyException;

import java.util.concurrent.Executor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * 章节幂等落库（ChapterSaveService.saveToMySQL）的边界条件测试：
 * 已存在章节走更新、并发 DuplicateKey 兜底更新、冲突后查不到行则重抛、
 * 小说行缺失不炸、零字数边界。
 */
@ExtendWith(MockitoExtension.class)
class ChapterSaveServiceIdempotencyTest {

    private static final String NOVEL_ID = "novel-idem";
    private static final int CHAPTER = 3;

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
    @Mock
    private Executor ioTaskExecutor;

    private ChapterSaveService service;

    @BeforeEach
    void setUp() {
        service = new ChapterSaveService(novelBaseMapper, novelChapterMapper, ragService,
                novelGraphRepository, storyStateService, arcSummaryService, ioTaskExecutor);
    }

    private NovelBase novel() {
        NovelBase novel = new NovelBase();
        novel.setNovelId(NOVEL_ID);
        novel.setWordCount(100);
        novel.setChapterCount(2);
        return novel;
    }

    @Test
    void existingChapter_updatesInsteadOfInsert() {
        NovelChapter existing = new NovelChapter();
        existing.setChapterId("exist-id");
        when(novelChapterMapper.selectByNovelIdAndChapterNum(NOVEL_ID, CHAPTER)).thenReturn(existing);
        when(novelBaseMapper.selectById(NOVEL_ID)).thenReturn(novel());

        service.saveToMySQL(NOVEL_ID, CHAPTER, "第3章", "大纲", "正文", 120, "", "", "", "");

        verify(novelChapterMapper, never()).insert(any(NovelChapter.class));
        ArgumentCaptor<NovelChapter> captor = ArgumentCaptor.forClass(NovelChapter.class);
        verify(novelChapterMapper).updateById(captor.capture());
        assertEquals("exist-id", captor.getValue().getChapterId(), "更新必须复用既有章节主键");
        assertEquals("正文", captor.getValue().getContent());
    }

    @Test
    void concurrentInsertConflict_fallsBackToUpdateWithRacedRowId() {
        // 先查无、插入撞唯一键、再查拿到并发行 → 改为更新并发行
        NovelChapter raced = new NovelChapter();
        raced.setChapterId("raced-id");
        when(novelChapterMapper.selectByNovelIdAndChapterNum(NOVEL_ID, CHAPTER))
                .thenReturn(null)
                .thenReturn(raced);
        doThrow(new DuplicateKeyException("duplicate key on uk_novel_chapter"))
                .when(novelChapterMapper).insert(any(NovelChapter.class));
        when(novelBaseMapper.selectById(NOVEL_ID)).thenReturn(novel());

        assertDoesNotThrow(() ->
                service.saveToMySQL(NOVEL_ID, CHAPTER, "第3章", "大纲", "正文", 120, "", "", "", ""));

        verify(novelChapterMapper).insert(any(NovelChapter.class));
        ArgumentCaptor<NovelChapter> captor = ArgumentCaptor.forClass(NovelChapter.class);
        verify(novelChapterMapper).updateById(captor.capture());
        assertEquals("raced-id", captor.getValue().getChapterId(), "冲突兜底必须更新并发写入的那一行");
    }

    @Test
    void concurrentInsertConflictButRacedRowMissing_rethrows() {
        // 撞了唯一键却查不到行（被删/隔离级别）→ 不能静默丢数据，必须抛出
        when(novelChapterMapper.selectByNovelIdAndChapterNum(NOVEL_ID, CHAPTER)).thenReturn(null);
        doThrow(new DuplicateKeyException("duplicate key"))
                .when(novelChapterMapper).insert(any(NovelChapter.class));

        assertThrows(DuplicateKeyException.class, () ->
                service.saveToMySQL(NOVEL_ID, CHAPTER, "第3章", "大纲", "正文", 120, "", "", "", ""));

        verify(novelChapterMapper, never()).updateById(any(NovelChapter.class));
    }

    @Test
    void novelRowMissing_wordCountUpdateSkippedWithoutException() {
        when(novelChapterMapper.selectByNovelIdAndChapterNum(NOVEL_ID, CHAPTER)).thenReturn(null);
        when(novelBaseMapper.selectById(NOVEL_ID)).thenReturn(null);

        assertDoesNotThrow(() ->
                service.saveToMySQL(NOVEL_ID, CHAPTER, "第3章", "大纲", "正文", 120, "", "", "", ""));

        verify(novelBaseMapper, never()).updateById(any(NovelBase.class));
        verify(novelChapterMapper).insert(any(NovelChapter.class));
    }

    @Test
    void zeroWordCountAndNullishFields_persistWithoutArithmeticError() {
        // 边界：字数 0、用户意图/钩子为 null —— 不应在字数累加或字段拼接上抛 NPE
        when(novelChapterMapper.selectByNovelIdAndChapterNum(NOVEL_ID, CHAPTER)).thenReturn(null);
        when(novelBaseMapper.selectById(NOVEL_ID)).thenReturn(novel());

        assertDoesNotThrow(() ->
                service.saveToMySQL(NOVEL_ID, CHAPTER, "第3章", null, "", 0, null, null, null, null));

        ArgumentCaptor<NovelChapter> captor = ArgumentCaptor.forClass(NovelChapter.class);
        verify(novelChapterMapper).insert(captor.capture());
        assertEquals(0, captor.getValue().getWordCount());
        verify(novelBaseMapper).updateById(argThat((NovelBase n) ->
                n.getWordCount() == 100 && n.getChapterCount() == Math.max(2, CHAPTER)));
    }
}
