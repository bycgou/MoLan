package com.novel.system.ai.chain;

import com.novel.system.ai.tool.NovelToolProvider;
import com.novel.system.config.LangChainConfig;
import com.novel.system.entity.mysql.LlmConfig;
import com.novel.system.service.llm.LlmConfigService;
import com.novel.system.service.style.StyleCardService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 章节生成链（ChapterGenerationChain）的边界条件测试：
 * 无可用模型配置（空集合）、maxTokens 低于下限（极小值/空值）、
 * 摘要截断的 null/恰好阈值/超阈值、关键段落提取的无匹配/全空白。
 */
@ExtendWith(MockitoExtension.class)
class ChapterGenerationChainBoundaryTest {

    private static final String NOVEL_ID = "novel-chain";

    @Mock
    private LangChainConfig langChainConfig;
    @Mock
    private LlmConfigService llmConfigService;
    @Mock
    private NovelToolProvider toolProvider;
    @Mock
    private StyleCardService styleCardService;

    private ChapterGenerationChain chain;

    @BeforeEach
    void setUp() {
        chain = new ChapterGenerationChain(langChainConfig, llmConfigService, toolProvider, styleCardService);
    }

    private LlmConfig activeConfig(int maxTokens) {
        LlmConfig c = new LlmConfig();
        c.setConfigId("cfg-1");
        c.setConfigName("t");
        c.setApiKey("k");
        c.setBaseUrl("http://x");
        c.setModelName("m");
        c.setMaxTokens(maxTokens);
        return c;
    }

    // ---------- 无可用模型配置（空配置集合） ----------

    @Test
    void executeOutlineChain_noConfigAvailable_throwsConfigMissing() {
        when(llmConfigService.getAnyActiveConfig("all")).thenReturn(null);

        RuntimeException ex = assertThrows(RuntimeException.class, () ->
                chain.executeOutlineChain(NOVEL_ID, 1, "ctx", null));

        assertTrue(ex.getMessage().contains("未找到可用的模型配置"));
    }

    @Test
    void executeOutlineChain_explicitConfigIdButMissing_throwsConfigMissing() {
        when(llmConfigService.getConfigById("ghost")).thenReturn(null);

        RuntimeException ex = assertThrows(RuntimeException.class, () ->
                chain.executeOutlineChain(NOVEL_ID, 1, "ctx", "ghost"));

        assertTrue(ex.getMessage().contains("未找到可用的模型配置"));
    }

    @Test
    void executeSummaryChain_noConfigAvailable_throwsConfigMissing() {
        when(llmConfigService.getAnyActiveConfig("all")).thenReturn(null);

        RuntimeException ex = assertThrows(RuntimeException.class, () ->
                chain.executeSummaryChain(NOVEL_ID, 1, "正文", "章纲", null));

        assertTrue(ex.getMessage().contains("未找到可用的模型配置"));
    }

    @Test
    void executeWritingChain_noStyleCardNoConfigAvailable_throwsConfigMissing() {
        when(llmConfigService.getAnyActiveConfig("all")).thenReturn(null);

        RuntimeException ex = assertThrows(RuntimeException.class, () ->
                chain.executeWritingChain(NOVEL_ID, 1, "章纲", "ctx", null, null));

        assertTrue(ex.getMessage().contains("未找到可用的模型配置"));
    }

    // ---------- maxTokens 低于下限 / 恰好 / 空值 ----------

    @Test
    void modelMaxTokensBelowMinimum_copiedConfigRaisedToMinimum() throws Exception {
        LlmConfig original = activeConfig(4096);
        when(llmConfigService.getConfigById("cfg-1")).thenReturn(original);
        when(langChainConfig.createChatModel(any(LlmConfig.class),
                eq(LangChainConfig.TaskType.STRUCTURED))).thenReturn(org.mockito.Mockito.mock(
                dev.langchain4j.model.chat.ChatModel.class));

        invokeGetModelWithMinTokens("cfg-1", LangChainConfig.TaskType.STRUCTURED, 16384);

        ArgumentCaptor<LlmConfig> captor = ArgumentCaptor.forClass(LlmConfig.class);
        verify(langChainConfig).createChatModel(captor.capture(), eq(LangChainConfig.TaskType.STRUCTURED));
        LlmConfig passed = captor.getValue();
        assertNotSame(original, passed);
        assertEquals(16384, passed.getMaxTokens());
        assertEquals("cfg-1_min16384", passed.getConfigId());
        // 原配置不被修改
        assertEquals(4096, original.getMaxTokens());
    }

    @Test
    void modelMaxTokensAtOrAboveMinimum_usesOriginalInstance() throws Exception {
        LlmConfig original = activeConfig(32768);
        when(llmConfigService.getConfigById("cfg-1")).thenReturn(original);
        when(langChainConfig.createChatModel(any(LlmConfig.class),
                eq(LangChainConfig.TaskType.STRUCTURED))).thenReturn(org.mockito.Mockito.mock(
                dev.langchain4j.model.chat.ChatModel.class));

        invokeGetModelWithMinTokens("cfg-1", LangChainConfig.TaskType.STRUCTURED, 16384);

        ArgumentCaptor<LlmConfig> captor = ArgumentCaptor.forClass(LlmConfig.class);
        verify(langChainConfig).createChatModel(captor.capture(), eq(LangChainConfig.TaskType.STRUCTURED));
        assertSame(original, captor.getValue());
    }

    @Test
    void modelMaxTokensNull_treatedAsBelowMinimum() throws Exception {
        LlmConfig original = activeConfig(0);
        original.setMaxTokens(null);
        when(llmConfigService.getConfigById("cfg-1")).thenReturn(original);
        when(langChainConfig.createChatModel(any(LlmConfig.class),
                eq(LangChainConfig.TaskType.CREATIVE))).thenReturn(org.mockito.Mockito.mock(
                dev.langchain4j.model.chat.ChatModel.class));

        invokeGetModelWithMinTokens("cfg-1", LangChainConfig.TaskType.CREATIVE, 8192);

        ArgumentCaptor<LlmConfig> captor = ArgumentCaptor.forClass(LlmConfig.class);
        verify(langChainConfig).createChatModel(captor.capture(), eq(LangChainConfig.TaskType.CREATIVE));
        assertEquals(8192, captor.getValue().getMaxTokens());
    }

    // ---------- 摘要截断 truncateForSummary ----------

    @Test
    void truncateForSummary_null_returnsNull() throws Exception {
        assertNull(invokeTruncateForSummary(null));
    }

    @Test
    void truncateForSummary_atOrBelowFourThousand_returnsUnchanged() throws Exception {
        String content = "字".repeat(4000);
        assertSame(content, invokeTruncateForSummary(content));
    }

    @Test
    void truncateForSummary_justOverThreshold_keepsHeadAndTail() throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append("HEADMARK");
        while (sb.length() < 4001) sb.append('填');
        sb.append("TAILMARK");
        String content = sb.toString();

        String truncated = (String) invokeTruncateForSummary(content);

        assertTrue(truncated.startsWith("HEADMARK"));
        assertTrue(truncated.endsWith("TAILMARK"));
        assertTrue(truncated.contains("...(中间关键段落)..."));
        // 头尾 1500×2 + 中段上限 1000 + 分隔符，结果不会膨胀超过该上界
        assertTrue(truncated.length() <= 1500 + 1500 + 1000 + 64);
    }

    // ---------- 关键段落提取 extractKeyParagraphs ----------

    @Test
    void extractKeyParagraphs_singleOversizedParagraph_fallsBackToHeadSubstring() throws Exception {
        String section = "长".repeat(300); // 无换行、非对话、超 maxLen
        String result = (String) invokeExtractKeyParagraphs(section, 100);
        assertEquals(section.substring(0, 100), result);
    }

    @Test
    void extractKeyParagraphs_allBlankParagraphs_fallsBackToHeadSubstring() throws Exception {
        String section = "\n\n   \n\n";
        String result = (String) invokeExtractKeyParagraphs(section, 100);
        assertEquals(section.substring(0, Math.min(100, section.length())), result);
    }

    @Test
    void extractKeyParagraphs_keepsDialogueAndShortSkipsOversized() throws Exception {
        String longPara = "长".repeat(200);
        String section = String.join("\n", longPara, "「走。」", "短段落。");
        String result = (String) invokeExtractKeyParagraphs(section, 100);
        assertTrue(result.contains("「走。」"));
        assertTrue(result.contains("短段落。"));
        assertFalse(result.contains(longPara));
    }

    // ---------- 反射工具 ----------

    private Object invokeGetModelWithMinTokens(String configId, LangChainConfig.TaskType task, int minTokens)
            throws Exception {
        Method m = ChapterGenerationChain.class.getDeclaredMethod(
                "getModelWithMinTokens", String.class, LangChainConfig.TaskType.class, int.class);
        m.setAccessible(true);
        return m.invoke(chain, configId, task, minTokens);
    }

    private Object invokeTruncateForSummary(String content) throws Exception {
        Method m = ChapterGenerationChain.class.getDeclaredMethod("truncateForSummary", String.class);
        m.setAccessible(true);
        return m.invoke(chain, content);
    }

    private Object invokeExtractKeyParagraphs(String section, int maxLen) throws Exception {
        Method m = ChapterGenerationChain.class.getDeclaredMethod("extractKeyParagraphs", String.class, int.class);
        m.setAccessible(true);
        return m.invoke(chain, section, maxLen);
    }
}
