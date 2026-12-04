package com.novel.system.service.chapter;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Token 预算服务（TokenBudgetService）的边界条件测试：
 * 零/极小/极大模型上限、空预算截断、未知段落取值、预算回收的零回收与全额回收。
 */
class TokenBudgetServiceBoundaryTest {

    private final TokenBudgetService service = new TokenBudgetService();

    @Test
    void zeroModelMaxToken_noNegativeAllocations() {
        TokenBudgetService.TokenBudget budget = service.calculateBudget(0);

        assertEquals(0, budget.getTotalTokens());
        budget.getAllocation().forEach((k, v) ->
                assertTrue(v >= 0, "零上限时任何段落预算都不应为负: " + k + " = " + v));
        assertEquals(0, budget.getAllocated("output"), "零上限时输出空间应为 0");
    }

    @Test
    void singleTokenModelMaxToken_allocationsStayNonNegative() {
        TokenBudgetService.TokenBudget budget = service.calculateBudget(1);

        budget.getAllocation().forEach((k, v) ->
                assertTrue(v >= 0, "1 token 上限时不允许出现负预算: " + k + " = " + v));
        assertTrue(budget.getAllocated("output") >= 0);
    }

    @Test
    void extremeModelMaxToken_outputReservesAtLeastThirtyPercentOfUsable() {
        // 上限 32768：可用 = 80%，输出段按 39% 预留（注释承诺至少 30%）
        int maxToken = 32768;
        TokenBudgetService.TokenBudget budget = service.calculateBudget(maxToken);
        int usable = (int) (maxToken * 0.80);

        assertTrue(budget.getAllocated("output") >= usable * 0.30,
                "输出空间至少保留可用预算的 30%，实际 " + budget.getAllocated("output"));
        int total = budget.getAllocation().values().stream().mapToInt(Integer::intValue).sum();
        assertTrue(total <= usable + 1, "总分配不应超过可用预算（浮点截断容差 1）: " + total);
        assertTrue(budget.getAllocation().size() >= 11, "11 个命名段落必须全部出现在分配表里");
    }

    @Test
    void unknownSection_getAllocatedReturnsZero() {
        TokenBudgetService.TokenBudget budget = service.calculateBudget(4096);
        assertEquals(0, budget.getAllocated("不存在的段落"), "未知段落必须返回 0 而不是 NPE");
    }

    @Test
    void truncateToBudget_nullAndEmptyText_returnEmptyString() {
        assertEquals("", service.truncateToBudget(null, 100));
        assertEquals("", service.truncateToBudget("", 100));
    }

    @Test
    void truncateToBudget_textWithinBudget_returnedUnchanged() {
        String text = "第一句。第二句。";
        assertEquals(text, service.truncateToBudget(text, 1000));
    }

    @Test
    void truncateToBudget_zeroBudget_markerPresentAndShort() {
        String longText = "这是一个很长的段落。" .repeat(200);
        String truncated = service.truncateToBudget(longText, 0);

        assertNotNull(truncated);
        assertTrue(truncated.contains("[TRUNCATED]"), "零预算截断必须留下截断标记");
        assertTrue(truncated.length() < 64, "零预算时结果只能是标记本身: '" + truncated + "'");
    }

    @Test
    void reclaimUnusedBudget_emptyActualUsage_noReclaimHappens() {
        TokenBudgetService.TokenBudget budget = service.calculateBudget(4096);
        int outputBefore = budget.getAllocated("output");

        TokenBudgetService.TokenBudget after = service.reclaimUnusedBudget(budget, new HashMap<>());

        assertEquals(outputBefore, after.getAllocated("output"),
                "实际用量缺省=已分配，不应产生任何回收");
    }

    @Test
    void reclaimUnusedBudget_partialUsage_movesUnusedToOutput() {
        TokenBudgetService.TokenBudget budget = service.calculateBudget(8192);
        int storyStateAllocated = budget.getAllocated("storyState");
        int outputBefore = budget.getAllocated("output");
        assertTrue(storyStateAllocated > 0, "8192 上限下 storyState 应有非零预算，便于断言回收量");

        Map<String, Integer> usage = new HashMap<>();
        usage.put("storyState", 0); // 一个 token 都没用

        TokenBudgetService.TokenBudget after = service.reclaimUnusedBudget(budget, usage);

        assertEquals(0, after.getAllocated("storyState"), "未使用部分应被清零");
        assertEquals(outputBefore + storyStateAllocated, after.getAllocated("output"),
                "回收量必须全额转移到输出空间");
    }

    @Test
    void getDefaultBudget_isConsistentWithEightKConfig() {
        TokenBudgetService.TokenBudget def = service.getDefaultBudget();
        TokenBudgetService.TokenBudget explicit = service.calculateBudget(8192);

        assertEquals(8192, def.getTotalTokens());
        assertEquals(explicit.getAllocated("output"), def.getAllocated("output"));
    }
}
