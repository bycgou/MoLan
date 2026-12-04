package com.novel.system.ai.graph;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 七维加权审计（GradedAuditCalculator）的边界条件测试：
 * 空维度配置（除零/缺配置）、阈值恰好命中、单维度极值、SKIP 维度失败不阻断。
 */
class GradedAuditCalculatorBoundaryTest {

    private GradedAuditCalculator calculator;

    @BeforeEach
    void setUp() {
        ValidationConfig config = new ValidationConfig();
        config.setPassThreshold(60.0);
        calculator = new GradedAuditCalculator(config);
    }

    private GradedAuditCalculator withDimensions(Map<String, ValidationConfig.DimensionConfig> dims,
                                                 double threshold) {
        ValidationConfig config = new ValidationConfig();
        config.setPassThreshold(threshold);
        config.setDimensions(dims);
        return new GradedAuditCalculator(config);
    }

    @Test
    void emptyDimensionConfig_zeroWeightsScoreZeroNoException() {
        // 七个维度全部缺配置 → 每个权重 0、severity SKIP，加权分必须为 0 且不抛异常
        GradedAuditCalculator calc = withDimensions(Map.of(), 60.0);
        NovelAgentState.AuditResult audit = allPassAudit(100, 100.0);

        GradedAuditCalculator.GradedResult result =
                assertDoesNotThrow(() -> calc.calculate(audit),
                        "维度配置缺失时不应抛异常（尤其不能除零）");

        assertEquals(0.0, result.getWeightedScore(), 1e-9, "全零权重时加权分必须为 0");
        assertFalse(result.isAllPassed(), "0 分低于阈值 60，不允许放行");
        assertEquals(7, result.getDimensions().size(), "七个维度必须逐条产出结果");
        result.getDimensions().forEach(d -> {
            assertEquals(0.0, d.getWeight(), 1e-9, "缺配置维度权重应为 0: " + d.getDimension());
            assertEquals("SKIP", d.getSeverity());
        });
    }

    @Test
    void weightedScoreExactlyAtThreshold_passes() {
        // 单维度权重 1.0、得分恰好 60.0 → 60.0 >= 60.0，边界应放行
        GradedAuditCalculator calc = withDimensions(
                Map.of("quality", new ValidationConfig.DimensionConfig(1.0,
                        ValidationConfig.Severity.WARNING)), 60.0);
        GradedAuditCalculator.GradedResult pass =
                calc.calculate(NovelAgentState.AuditResult.builder()
                        .oocPassed(true).oocScore(100)
                        .logicPassed(true).settingPassed(true).cluePassed(true).rhythmPassed(true)
                        .qualityPassed(true).qualityScore(60.0)
                        .clueLandingPassed(true)
                        .build());
        assertTrue(pass.isAllPassed(), "加权分恰好等于阈值应放行（>=）");

        GradedAuditCalculator.GradedResult justBelow =
                calc.calculate(NovelAgentState.AuditResult.builder()
                        .oocPassed(true).oocScore(100)
                        .logicPassed(true).settingPassed(true).cluePassed(true).rhythmPassed(true)
                        .qualityPassed(true).qualityScore(59.99)
                        .clueLandingPassed(true)
                        .build());
        assertFalse(justBelow.isAllPassed(), "59.99 低于阈值 60 应拦截");
    }

    @Test
    void extremeScores_allZeroScores_noNegativeResult() {
        GradedAuditCalculator calc = withDimensions(
                Map.of("ooc", new ValidationConfig.DimensionConfig(0.5,
                        ValidationConfig.Severity.FATAL),
                        "quality", new ValidationConfig.DimensionConfig(0.5,
                                ValidationConfig.Severity.WARNING)), 60.0);
        GradedAuditCalculator.GradedResult result = calc.calculate(
                NovelAgentState.AuditResult.builder()
                        .oocPassed(false).oocScore(0)
                        .logicPassed(false).settingPassed(false).cluePassed(false).rhythmPassed(false)
                        .qualityPassed(false).qualityScore(0.0)
                        .clueLandingPassed(false)
                        .build());

        assertEquals(0.0, result.getWeightedScore(), 1e-9);
        assertTrue(result.getFatalFailures().contains("ooc"), "FATAL 维度失败必须进致命清单");
        assertTrue(result.getWarnings().contains("quality"));
        assertFalse(result.isAllPassed());
    }

    @Test
    void extremeScores_hundredScoresWeightSumOneScoresOneHundred() {
        ValidationConfig config = new ValidationConfig();
        config.setPassThreshold(60.0);
        config.setDimensions(Map.of(
                "ooc", new ValidationConfig.DimensionConfig(0.6, ValidationConfig.Severity.FATAL),
                "logic", new ValidationConfig.DimensionConfig(0.4, ValidationConfig.Severity.FATAL)));
        GradedAuditCalculator calc = new GradedAuditCalculator(config);

        GradedAuditCalculator.GradedResult result = calc.calculate(allPassAudit(100, 100.0));

        assertEquals(100.0, result.getWeightedScore(), 1e-9, "权重和为 1、全 100 分时加权分必须恰为 100");
        assertTrue(result.isAllPassed());
    }

    @Test
    void failingSkipDimension_doesNotBlockWhenScoreHighEnough() {
        // ooc 配置为 SKIP 级别：失败时既不算 fatal 也不算 warning，只拉低分数
        GradedAuditCalculator calc = withDimensions(
                Map.of("ooc", new ValidationConfig.DimensionConfig(0.2,
                        ValidationConfig.Severity.SKIP),
                        "logic", new ValidationConfig.DimensionConfig(0.4,
                                ValidationConfig.Severity.WARNING),
                        "setting", new ValidationConfig.DimensionConfig(0.4,
                                ValidationConfig.Severity.WARNING)), 60.0);
        // ooc 失败（0 分*0.2=0），其余全过（100*0.4+100*0.4=80）→ 加权 80 >= 60 且无 fatal
        GradedAuditCalculator.GradedResult result = calc.calculate(
                NovelAgentState.AuditResult.builder()
                        .oocPassed(false).oocScore(0)
                        .logicPassed(true).settingPassed(true).cluePassed(true).rhythmPassed(true)
                        .qualityPassed(true).qualityScore(100.0)
                        .clueLandingPassed(true)
                        .build());

        assertEquals(80.0, result.getWeightedScore(), 1e-9);
        assertTrue(result.getFatalFailures().isEmpty());
        assertTrue(result.getWarnings().isEmpty(), "SKIP 维度失败不应进入 warning 清单");
        assertTrue(result.isAllPassed());
    }

    @Test
    void nullClueLandingIssues_formatsAsPlaceholder() {
        GradedAuditCalculator calc = withDimensions(
                Map.of("clueLanding", new ValidationConfig.DimensionConfig(1.0,
                        ValidationConfig.Severity.WARNING)), 60.0);
        GradedAuditCalculator.GradedResult nullIssues = calc.calculate(
                NovelAgentState.AuditResult.builder()
                        .oocPassed(true).oocScore(100)
                        .logicPassed(true).settingPassed(true).cluePassed(true).rhythmPassed(true)
                        .qualityPassed(true).qualityScore(100.0)
                        .clueLandingPassed(false).clueLandingIssues(null)
                        .build());
        GradedAuditCalculator.GradedResult emptyIssues = calc.calculate(
                NovelAgentState.AuditResult.builder()
                        .oocPassed(true).oocScore(100)
                        .logicPassed(true).settingPassed(true).cluePassed(true).rhythmPassed(true)
                        .qualityPassed(true).qualityScore(100.0)
                        .clueLandingPassed(false)
                        .build());

        assertEquals("无", detailOf(nullIssues, "clueLanding"));
        assertEquals("无", detailOf(emptyIssues, "clueLanding"), "null 与空列表应同样格式化为占位文案");
    }

    private static String detailOf(GradedAuditCalculator.GradedResult result, String dim) {
        return result.getDimensions().stream()
                .filter(d -> d.getDimension().equals(dim))
                .findFirst().orElseThrow()
                .getDetail();
    }

    private static NovelAgentState.AuditResult allPassAudit(int oocScore, double qualityScore) {
        return NovelAgentState.AuditResult.builder()
                .oocPassed(true).oocScore(oocScore)
                .logicPassed(true).settingPassed(true).cluePassed(true).rhythmPassed(true)
                .qualityPassed(true).qualityScore(qualityScore)
                .clueLandingPassed(true)
                .build();
    }
}
