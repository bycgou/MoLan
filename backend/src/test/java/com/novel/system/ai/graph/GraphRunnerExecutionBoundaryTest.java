package com.novel.system.ai.graph;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 图编排引擎执行循环（GraphRunner.executeFrom）的边界条件测试。
 *
 * <p>覆盖：单节点图、死循环（MAX_ITERATIONS 熔断）、目标节点未注册、
 * 取消标志、节点异常（SKIP 策略不抛出）、条件边路由、扇出扇入。
 */
class GraphRunnerExecutionBoundaryTest {

    /** GraphRunner.execute 的固定入口节点名（生产图亦以此起步）。 */
    private static final String START = "arc_check";

    /** 记录执行次数的空操作节点。 */
    private static class CountingNode implements NovelGraphNode {
        private final String name;
        private final List<String> visited;
        private final AtomicBoolean throwOnce;

        CountingNode(String name, List<String> visited) {
            this(name, visited, null);
        }

        CountingNode(String name, List<String> visited, AtomicBoolean throwOnce) {
            this.name = name;
            this.visited = visited;
            this.throwOnce = throwOnce;
        }

        @Override
        public String nodeName() {
            return name;
        }

        @Override
        public NovelAgentState apply(NovelAgentState state) {
            visited.add(name);
            if (throwOnce != null && throwOnce.compareAndSet(true, false)) {
                throw new RuntimeException("模拟节点故障: " + name);
            }
            return state;
        }
    }

    private static NovelAgentState baseState() {
        return NovelAgentState.builder()
                .novelId("novel-boundary")
                .chapterNum(1)
                .build();
    }

    @Test
    void singleNodeGraph_executesOnceAndTerminates() {
        GraphDefinition definition = GraphDefinition.builder().build();
        GraphRunner runner = new GraphRunner(definition);
        List<String> visited = new ArrayList<>();
        runner.register(new CountingNode(START, visited));

        NovelAgentState result = runner.execute(baseState(), Mode.FULL);

        assertEquals(List.of(START), visited, "单节点无出边时应只执行一次");
        assertTrue(result.getErrors().isEmpty(), "无故障时不应记录错误: " + result.getErrors());
        assertFalse(result.getExecutionTrace().isEmpty(), "执行轨迹应至少有一条");
    }

    @Test
    void cycleGraph_terminatesByMaxIterationsWithoutHanging() {
        GraphDefinition definition = GraphDefinition.builder()
                .edge(START, "b")
                .edge("b", START)
                .build();
        GraphRunner runner = new GraphRunner(definition);
        List<String> visited = new ArrayList<>();
        runner.register(new CountingNode(START, visited));
        runner.register(new CountingNode("b", visited));

        long start = System.currentTimeMillis();
        NovelAgentState result = runner.execute(baseState(), Mode.FULL);
        long elapsed = System.currentTimeMillis() - start;

        assertTrue(visited.size() <= 21, "MAX_ITERATIONS 熔断后总执行次数有上界，实际 " + visited.size());
        assertTrue(result.getErrors().stream().anyMatch(e -> e.message().contains("Max iterations")),
                "死循环必须以 Max iterations 错误留痕: " + result.getErrors());
        assertTrue(elapsed < 10_000, "熔断应即时生效，不应挂起");
    }

    @Test
    void missingTargetNode_recordsErrorAndStopsInsteadOfNpe() {
        GraphDefinition definition = GraphDefinition.builder()
                .edge(START, "b")
                .build();
        GraphRunner runner = new GraphRunner(definition);
        List<String> visited = new ArrayList<>();
        runner.register(new CountingNode(START, visited));
        // b 未注册

        NovelAgentState result = runner.execute(baseState(), Mode.FULL);

        assertEquals(List.of(START), visited, "未注册目标节点前只应执行已注册的 a");
        assertEquals(1, result.getErrors().size());
        assertTrue(result.getErrors().get(0).message().contains("Node not registered"),
                "错误信息应指出未注册节点: " + result.getErrors().get(0).message());
    }

    @Test
    void preSetCancelFlag_stopsBeforeAnyNodeRuns() {
        GraphDefinition definition = GraphDefinition.builder().build();
        GraphRunner runner = new GraphRunner(definition);
        List<String> visited = new ArrayList<>();
        runner.register(new CountingNode(START, visited));

        NovelAgentState state = baseState().toBuilder()
                .cancelFlag(new AtomicBoolean(true))
                .build();
        runner.execute(state, Mode.FULL);

        assertTrue(visited.isEmpty(), "取消标志已置位时任何节点都不应执行");
    }

    @Test
    void nodeException_recordedAsErrorAndNotPropagated() {
        GraphDefinition definition = GraphDefinition.builder()
                .edge(START, "b")
                .build();
        GraphRunner runner = new GraphRunner(definition);
        List<String> visited = new ArrayList<>();
        AtomicBoolean boom = new AtomicBoolean(true);
        runner.register(new CountingNode(START, visited, boom));
        runner.register(new CountingNode("b", visited));

        NovelAgentState result = assertDoesNotThrow(
                () -> runner.execute(baseState(), Mode.FULL),
                "节点默认错误策略为 SKIP，异常必须被吸收而不是抛出");

        assertEquals(List.of(START, "b"), visited, "SKIP 策略下故障节点被留痕后流程继续到下一节点");
        assertEquals(1, result.getErrors().size());
        assertTrue(result.getErrors().get(0).message().contains("模拟节点故障"));
    }

    @Test
    void conditionalEdge_routesByPredicateBothDirections() {
        GraphDefinition definition = GraphDefinition.builder()
                .conditionalEdge(START, "pass_branch", s -> "PASS".equals(s.getAuditDecision()))
                .conditionalEdge(START, "fail_branch", s -> !"PASS".equals(s.getAuditDecision()))
                .build();

        for (String[] caseAndExpect : new String[][]{
                {"PASS", "pass_branch"},
                {"REWRITE", "fail_branch"},
                {null, "fail_branch"},
        }) {
            GraphRunner runner = new GraphRunner(definition);
            List<String> visited = new ArrayList<>();
            runner.register(new CountingNode(START, visited));
            runner.register(new CountingNode("pass_branch", visited));
            runner.register(new CountingNode("fail_branch", visited));

            NovelAgentState state = baseState().toBuilder()
                    .auditDecision(caseAndExpect[0])
                    .build();
            runner.execute(state, Mode.FULL);

            assertTrue(visited.contains(caseAndExpect[1]),
                    "auditDecision=" + caseAndExpect[0] + " 应路由到 " + caseAndExpect[1] + "，实际 " + visited);
        }
    }

    @Test
    void fanOutRunsAllBranchesAndMergesBeforeFanInTarget() {
        GraphDefinition definition = GraphDefinition.builder()
                .fanOut(START, List.of("b1", "b2"), Mode.FULL, MergeStrategy.defaultStrategy())
                .fanIn(List.of("b1", "b2"), "c", Mode.FULL)
                .build();

        GraphRunner runner = new GraphRunner(definition);
        List<String> visited = new ArrayList<>();
        runner.register(new CountingNode(START, visited));
        runner.register(new CountingNode("b1", visited));
        runner.register(new CountingNode("b2", visited));
        runner.register(new CountingNode("c", visited));

        NovelAgentState result = runner.execute(baseState(), Mode.FULL);

        assertEquals(4, visited.size(), "扇出两个分支 + 扇入目标都应执行，实际 " + visited);
        assertTrue(visited.indexOf("c") > visited.indexOf("b1") && visited.indexOf("c") > visited.indexOf("b2"),
                "扇入目标必须晚于两个分支: " + visited);
        assertTrue(result.getErrors().isEmpty());
    }
}
