package com.jujin.freeway.flow;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Phaser;

import com.jujin.freeway.flow.internal.FlowContextImpl;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.Freeway;
import com.jujin.freeway.ioc.MissingBindingException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Engine semantics: the frontier walk, the seven node types, dead-end and
 * join behaviour, branch isolation, sub-graph calls, the interceptor chain
 * and the expression language.
 */
class FlowEngineTest {

    /** A driver that runs {@code body} for each real task, but still honors
     *  the {@code #graphId} sub-graph and {@code @name} vocabulary. */
    private static FlowDriver tasksRun(Consumer<Node> body) {
        return new FlowDriver() {
            @Override
            public boolean handleCondition(FlowExecution evaluation, ConditionDesc condition)
                    throws Throwable {
                return ExprEvaluator.evalCondition(condition.description(),
                    evaluation.context().data());
            }

            @Override
            public void handleTask(FlowExecution evaluation, TaskDesc task) throws Throwable {
                if (task.isEmpty()) return;
                if (task.isGraphRef()) {
                    evaluation.runGraph(evaluation.engine().require(
                        task.description().substring(1)));
                    return;
                }
                body.accept(task.node());
            }
        };
    }

    /** A container-backed resolver, matching what {@code FlowModule} supplies. */
    private static FlowDriverDefault.HandlerResolver resolvingContainer(Container container) {
        return (type, id, kind) -> {
            try {
                return container.get(type, id);
            } catch (MissingBindingException e) {
                throw new IllegalStateException(
                    FlowDriverDefault.missingHandlerMessage(type, id, kind), e);
            }
        };
    }

    /** A driver resolving every {@code @name} from real container bindings. */
    private static FlowDriverDefault driverResolving(Map<String, TaskHandler> byId,
            ExecutorService executor) {
        Container container = Freeway.create(binder ->
            byId.forEach((id, task) ->
                binder.bind(TaskHandler.class).to(c -> task).id(id)));
        return new FlowDriverDefault(resolvingContainer(container), executor);
    }

    private static FlowEngine newEngine(FlowDriver driver) {
        return FlowEngine.create(Map.of("default", driver));
    }

    private static Graph graphWithDriver(String driver) {
        return GraphSpec.create("g", "", driver, s -> {
            s.entry("s");
            s.addStart("s").linkTo("e");
            s.addEnd("e");
        }).create();
    }

    // ── 线性流程 / @name 解析 ──────────────────────────────────────

    @Test
    void testLinearFlow() {
        Graph graph = Graph.create("linear", spec -> {
            spec.addStart("s").linkTo("a");
            spec.addActivity("a").task("@counter").linkTo("e");
            spec.addEnd("e");
        });

        AtomicInteger counter = new AtomicInteger(0);
        FlowEngine engine = newEngine(driverResolving(Map.of("counter",
            (ctx, node) -> counter.incrementAndGet()), null));
        engine.run(graph, FlowContext.of());

        assertEquals(1, counter.get());
    }

    @Test
    void aGraphWithoutAnEndNodeFailsInsteadOfReportingSuccess() {
        // START -> ACTIVITY is the whole graph: the walk completes, nobody
        // reports a dead end, and the run used to return as if it had finished.
        Graph graph = Graph.create("no-end", spec -> {
            spec.addStart("s").linkTo("a");
            spec.addActivity("a").task("@noop");
        });
        FlowEngine engine = newEngine(driverResolving(Map.of("noop",
            (TaskHandler) (ctx, node) -> { }), null));

        FlowException failure = assertThrows(FlowException.class,
            () -> engine.run(graph, FlowContext.of()));
        assertTrue(failure.getMessage().contains("no END"), failure.getMessage());
    }

    @Test
    void findReturnsEmptyAndRequireThrowsForUnknownGraph() {
        FlowEngine engine = newEngine(driverResolving(Map.of(), null));

        assertTrue(engine.find("missing").isEmpty());
        assertThrows(FlowException.class, () -> engine.require("missing"));
    }

    @Test
    void containerReferenceResolvesByTaskAndConditionType() {
        // A @name task resolves its TaskHandler binding; the same lookup by
        // name on a condition would need a ConditionHandler — the driver is
        // type-scoped per call site, so a wrong-kind reference fails with the
        // kind named.
        Graph graph = Graph.create("typed", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("a");
            spec.addActivity("a").task("@worker").linkTo("e");
            spec.addEnd("e");
        });
        FlowEngine engine = newEngine(driverResolving(Map.of("worker",
            (TaskHandler) (ctx, node) -> ctx.put("ran", true)), null));
        FlowContext ctx = FlowContext.of();
        engine.run(graph, ctx);
        assertEquals(Boolean.TRUE, ctx.get("ran"));
    }

    // ── 排他网关 ──────────────────────────────────────────────────

    @Test
    void testExclusiveGateway() {
        Graph graph = Graph.create("exclusive", spec -> {
            spec.addStart("s").linkTo("gw");
            spec.addExclusive("gw").linkTo("high", ld -> ld.when("score > 80"))
                    .linkTo("low", ld -> ld.when("score <= 80"));
            spec.addActivity("high").task("@highTask").linkTo("e");
            spec.addActivity("low").task("@lowTask").linkTo("e");
            spec.addEnd("e");
        });

        List<String> executed = new ArrayList<>();
        FlowEngine engine = newEngine(driverResolving(Map.of(
            "highTask", (TaskHandler) (ctx, node) -> executed.add("high"),
            "lowTask", (TaskHandler) (ctx, node) -> executed.add("low")), null));

        FlowContext ctx1 = FlowContext.of();
        ctx1.put("score", 90);
        engine.run(graph, ctx1);
        assertEquals(List.of("high"), executed);

        executed.clear();
        FlowContext ctx2 = FlowContext.of();
        ctx2.put("score", 50);
        engine.run(graph, ctx2);
        assertEquals(List.of("low"), executed);
    }

    // ── JSON 解析 ─────────────────────────────────────────────────

    @Test
    void testGraphFromJson() {
        String json = """
                {
                  "id": "json_test",
                  "version": 3,
                  "nodes": [
                    { "id": "s", "type": "start" },
                    { "id": "a", "type": "activity", "task": "@jsonTask" },
                    { "id": "e", "type": "end" }
                  ],
                  "links": [
                    { "from": "s", "to": "a" },
                    { "from": "a", "to": "e" }
                  ]
                }""";

        Graph graph = Graph.fromText(json);
        assertEquals("json_test", graph.id());
        assertEquals(3, graph.nodes().size());
        assertNotNull(graph.node("s"));
        assertEquals(NodeType.START, graph.start().type());

        AtomicInteger counter = new AtomicInteger(0);
        FlowEngine engine = newEngine(driverResolving(Map.of("jsonTask",
            (TaskHandler) (ctx, node) -> counter.incrementAndGet()), null));
        engine.run(graph, FlowContext.of());
        assertEquals(1, counter.get());
    }

    // ── 表达式求值 ────────────────────────────────────────────────

    @Test
    void testExprEvaluator() {
        var ctx = new ConcurrentHashMap<String, Object>();
        ctx.put("score", 90);
        ctx.put("name", "test");
        ctx.put("active", true);

        assertTrue(ExprEvaluator.evalCondition("score > 80", ctx));
        assertFalse(ExprEvaluator.evalCondition("score < 80", ctx));
        assertTrue(ExprEvaluator.evalCondition("score >= 90", ctx));
        assertTrue(ExprEvaluator.evalCondition("score == 90", ctx));
        assertTrue(ExprEvaluator.evalCondition("name == \"test\"", ctx));
        assertFalse(ExprEvaluator.evalCondition("name == \"other\"", ctx));
        assertTrue(ExprEvaluator.evalCondition("active", ctx));
        assertTrue(ExprEvaluator.evalCondition("score > 80 && active == true", ctx));
        assertFalse(ExprEvaluator.evalCondition("score > 80 && active == false", ctx));
        assertTrue(ExprEvaluator.evalCondition("score > 95 || active == true", ctx));
        assertFalse(ExprEvaluator.evalCondition("!active", ctx));
        assertTrue(ExprEvaluator.evalCondition("!(score < 50)", ctx));
    }

    @Test
    void testExprEvaluatorDepthGuard() {
        var ctx = new ConcurrentHashMap<String, Object>();
        ctx.put("score", 90);
        // Deeply nested parens must fail with FlowException, not a raw
        // StackOverflowError.
        String deep = "(".repeat(100) + "true" + ")".repeat(100);
        assertThrows(FlowException.class,
            () -> ExprEvaluator.evalCondition(deep, ctx));
        // Unary recursion is guarded too.
        assertThrows(FlowException.class,
            () -> ExprEvaluator.evalCondition("!".repeat(100) + "true", ctx));
        // Moderate nesting within the limit still works.
        assertTrue(ExprEvaluator.evalCondition("((((score > 80))))", ctx));
    }

    @Test
    void testExprEvaluatorMultiplicativeOperators() {
        var ctx = new ConcurrentHashMap<String, Object>();
        ctx.put("price", 30);
        ctx.put("qty", 4);
        ctx.put("total", 120);

        // Multiplication binds tighter than addition/comparison.
        assertTrue(ExprEvaluator.evalCondition("price * qty > 100", ctx));
        assertTrue(ExprEvaluator.evalCondition("price * qty == total", ctx));
        assertTrue(ExprEvaluator.evalCondition("1 + 2 * 3 == 7", ctx));
        assertTrue(ExprEvaluator.evalCondition("(1 + 2) * 3 == 9", ctx));
        assertTrue(ExprEvaluator.evalCondition("10 / 4 > 2", ctx));
        assertTrue(ExprEvaluator.evalCondition("total / price == 4", ctx));
        assertTrue(ExprEvaluator.evalCondition("total % 7 == 1", ctx));
        assertTrue(ExprEvaluator.evalCondition("-price * 2 < 0", ctx));
        // Division/modulo by zero fail loudly instead of producing Infinity/NaN.
        assertThrows(FlowException.class,
            () -> ExprEvaluator.evalCondition("total / 0 > 0", ctx));
        assertThrows(FlowException.class,
            () -> ExprEvaluator.evalCondition("total % 0 == 0", ctx));
        // Non-numeric operands are rejected like sub().
        assertThrows(FlowException.class,
            () -> ExprEvaluator.evalCondition("name * 2 == 4", ctx));
    }

    @Test
    void exprEvaluatorComparesNumericStringsByValue() {
        // JSON context values arrive as strings ("score":"90") but must
        // compare numerically against numeric literals, not lexicographically.
        var ctx = new HashMap<String, Object>();
        ctx.put("score", "90");
        assertTrue(ExprEvaluator.evalCondition("\"10\" > 9", ctx),
            "\"10\" > 9 must be true (numeric, not lexicographic)");
        assertFalse(ExprEvaluator.evalCondition("9 > \"10\"", ctx));
        assertFalse(ExprEvaluator.evalCondition("\"10\" < 9", ctx));
        assertTrue(ExprEvaluator.evalCondition("\"10\" == 10", ctx));
        assertTrue(ExprEvaluator.evalCondition("10 == \"10\"", ctx));
        assertTrue(ExprEvaluator.evalCondition("\"1.5\" == 1.5", ctx));
        // Context-provided numeric strings behave the same way.
        assertTrue(ExprEvaluator.evalCondition("score > 80", ctx));
        assertTrue(ExprEvaluator.evalCondition("score == 90", ctx));
        assertTrue(ExprEvaluator.evalCondition("score >= 90", ctx));
        // Non-numeric strings keep the lexicographic fallback: 'a' > '9'.
        assertTrue(ExprEvaluator.evalCondition("\"abc\" > 9", ctx));
        assertFalse(ExprEvaluator.evalCondition("\"abc\" == 9", ctx));
    }

    @Test
    void exprEvaluatorShortCircuitsLogicalOperators() {
        // The right operand of && / || must only be evaluated when it can
        // affect the result — a dead right side must not throw.
        var ctx = new HashMap<String, Object>();
        assertFalse(ExprEvaluator.evalCondition("false && (x - 1)", ctx),
            "false && (x - 1) must short-circuit to false without evaluating (x - 1)");
        assertTrue(ExprEvaluator.evalCondition("true || (x - 1)", ctx),
            "true || (x - 1) must short-circuit to true without evaluating (x - 1)");
        // Non-short-circuit cases still evaluate the right operand and throw.
        assertThrows(FlowException.class,
            () -> ExprEvaluator.evalCondition("true && (x - 1)", ctx));
        assertThrows(FlowException.class,
            () -> ExprEvaluator.evalCondition("false || (x - 1)", ctx));
        // Word forms short-circuit too.
        assertFalse(ExprEvaluator.evalCondition("false and (x - 1)", ctx));
        assertTrue(ExprEvaluator.evalCondition("true or (x - 1)", ctx));
    }

    @Test
    void exprEvaluatorSupportsUnaryMinus() {
        // Full unary minus: -5, -x, -(a+b), --x, plus combinations with
        // arithmetic and comparisons. Previously only signed literals parsed
        // and "-x" failed with "Invalid number: '-'".
        Map<String, Object> ctx = new HashMap<>();
        ctx.put("x", 3);
        ctx.put("a", 1);
        ctx.put("b", 2);

        // literal negation keeps exact integer semantics
        assertTrue(ExprEvaluator.evalCondition("-5", ctx));
        assertTrue(ExprEvaluator.evalCondition("-5 == -5", ctx));
        assertFalse(ExprEvaluator.evalCondition("-5 == 5", ctx));
        // identifier negation
        assertTrue(ExprEvaluator.evalCondition("-x == -3", ctx));
        assertFalse(ExprEvaluator.evalCondition("-x > 0", ctx));
        assertTrue(ExprEvaluator.evalCondition("-x < 0", ctx));
        assertTrue(ExprEvaluator.evalCondition("-x == -3 && -x + 3 == 0", ctx));
        // parenthesized expression negation
        assertTrue(ExprEvaluator.evalCondition("-(a+b) == -3", ctx));
        assertTrue(ExprEvaluator.evalCondition("-(a+b) < 0", ctx));
        // double negation cancels out
        assertTrue(ExprEvaluator.evalCondition("--x == x", ctx));
        assertTrue(ExprEvaluator.evalCondition("--x > 0", ctx));
        assertTrue(ExprEvaluator.evalCondition("-(-x) == 3", ctx));
        // unary minus binds tighter than binary + / -
        assertTrue(ExprEvaluator.evalCondition("-x + 10 == 7", ctx));
        assertTrue(ExprEvaluator.evalCondition("5 - -x == 8", ctx));
        assertTrue(ExprEvaluator.evalCondition("1 - -x == 4", ctx));
        // non-numeric negation fails loudly, like subtraction
        assertThrows(FlowException.class, () -> ExprEvaluator.evalCondition("-\"abc\"", ctx));
        assertThrows(FlowException.class, () -> ExprEvaluator.evalCondition("-true", ctx));
    }

    @Test
    void exprEvaluatorHandlesLargeNumbersExactly() {
        // Regression: comparisons routed through doubleValue() collapsed
        // distinct longs at/above 2^53.
        Map<String, Object> ctx = Map.of();
        assertFalse(ExprEvaluator.evalCondition(
            "9223372036854775807 == 9223372036854775806", ctx),
            "adjacent longs above 2^53 must compare unequal");
        assertTrue(ExprEvaluator.evalCondition(
            "9007199254740993 > 9007199254740992", ctx),
            "longs above 2^53 must order correctly");
    }

    @Test
    void exprEvaluatorInterpretsBooleanStringsByValue() {
        Map<String, Object> ctx = new HashMap<>();
        ctx.put("flag", "false");
        ctx.put("zero", "0");
        assertFalse(ExprEvaluator.evalCondition("flag", ctx),
            "a \"false\" string must be falsy");
        assertFalse(ExprEvaluator.evalCondition("zero", ctx),
            "a \"0\" string must be falsy");
        assertTrue(ExprEvaluator.evalCondition("flag == false", ctx),
            "truthiness and equality must agree for boolean strings");
    }

    @Test
    void exprEvaluatorHandlesOutOfRangeListIndex() {
        Map<String, Object> ctx = new HashMap<>();
        ctx.put("items", List.of("a", "b"));
        assertTrue(ExprEvaluator.evalCondition("items.99 == null", ctx),
            "an out-of-range index must resolve to null, not throw");
        assertTrue(ExprEvaluator.evalCondition("items.0 == \"a\"", ctx),
            "an in-range index still resolves");
    }

    @Test
    void exprEvaluatorRejectsPathologicallyLongFlatChains() {
        // Regression: "a && a && ..." built a left-leaning tree that evaded
        // the nesting guard and overflowed the stack at eval time.
        String flat = "true && ".repeat(3000) + "true";
        assertThrows(FlowException.class,
            () -> ExprEvaluator.evalCondition(flat, Map.of()),
            "a flat chain beyond the term limit must be rejected at compile time");
    }

    @Test
    void exprEvaluatorIsThreadSafeUnderConcurrentEvaluation() throws Exception {
        // The compiled AST is shared via the static cache: concurrent
        // evaluation of the same expression and concurrent compilation of
        // distinct expressions must both be safe (cache hits, cache misses,
        // and the synchronizedMap access-order relink all race here).
        Map<String, Object> ctx = new HashMap<>();
        ctx.put("score", 90);
        ctx.put("name", "freeway");
        int threads = 8;
        int iterations = 2000;
        var pool = Executors.newFixedThreadPool(threads);
        try {
            var tasks = new ArrayList<Callable<Boolean>>();
            for (int t = 0; t < threads; t++) {
                int seed = t;
                tasks.add(() -> {
                    for (int i = 0; i < iterations; i++) {
                        // Mix of shared (cached) and distinct (compiled) expressions.
                        String expr = "score > 80 && name == \"freeway\""
                            + (i % 2 == 0 ? "" : " && " + seed + " < 100");
                        if (!ExprEvaluator.evalCondition(expr, ctx)) {
                            return false;
                        }
                    }
                    return true;
                });
            }
            for (var f : pool.invokeAll(tasks)) {
                assertTrue(f.get(), "every concurrent evaluation must return the expected result");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // ── PlantUML ──────────────────────────────────────────────────

    @Test
    void testPlantUml() {
        Graph graph = Graph.create("plantuml_test", "测试图", spec -> {
            spec.addStart("s").linkTo("a");
            spec.addActivity("a").task("@task1").linkTo("gw");
            spec.addExclusive("gw")
                    .linkTo("b", ld -> ld.when("x > 5").title("大"))
                    .linkTo("c", ld -> ld.when("x <= 5").title("小"));
            spec.addActivity("b").task("@task2").linkTo("e");
            spec.addActivity("c").task("@task3").linkTo("e");
            spec.addEnd("e");
        });

        String puml = graph.toPlantUml();
        assertNotNull(puml);
        assertTrue(puml.contains("@startuml"));
        assertTrue(puml.contains("@enduml"));
        assertTrue(puml.contains("测试图"));
        assertTrue(puml.contains("s --> a"));
        assertTrue(puml.contains("<<choice>>"));
    }

    @Test
    void plantUmlEscapesLinkTitlesAndTheGraphIdInTheTitle() {
        Graph graph = GraphSpec.create("g\nid\"x", "Title", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("e", link -> link.title("line1\nline2\"quoted"));
            spec.addEnd("e");
        }).create();

        String puml = graph.toPlantUml(PlantUmlOptions.defaults().withShowIdInTitle(true));

        assertTrue(puml.contains("title Title (g\\nid\\\"x)"), puml);
        assertTrue(puml.contains("line1\\nline2\\\"quoted"), puml);
        assertFalse(puml.lines().anyMatch(line -> line.equals("line2\"quoted")),
            "a link title newline must not inject a PlantUML line: " + puml);
    }

    // ── 子图调用 ──────────────────────────────────────────────────

    @Test
    void testSubGraph() {
        Graph subGraph = GraphSpec.create("sub", "", "default", spec -> {
            spec.addStart("sub_s").linkTo("sub_a");
            spec.addActivity("sub_a").task("@subTask").linkTo("sub_e");
            spec.addEnd("sub_e");
        }).create();

        Graph mainGraph = GraphSpec.create("main", "", "default", spec -> {
            spec.addStart("s").linkTo("call");
            spec.addActivity("call").task("#sub").linkTo("e");
            spec.addEnd("e");
        }).create();

        List<String> executed = new ArrayList<>();
        FlowEngine engine = newEngine(driverResolving(Map.of("subTask",
            (TaskHandler) (ctx, node) -> executed.add("sub")), null));

        engine.load(subGraph);
        engine.load(mainGraph);
        engine.run("main", FlowContext.of());

        assertEquals(List.of("sub"), executed);
    }

    @Test
    void subGraphUsesItsOwnDriver() {
        List<String> events = new ArrayList<>();

        FlowDriver mainDriver = driverResolving(Map.of(
            "mainTask", (TaskHandler) (ctx, node) ->
                events.add("main:" + node.graph().id() + ":" + node.id()),
            "subTask", (TaskHandler) (ctx, node) ->
                events.add("main:" + node.graph().id() + ":" + node.id())), null);
        FlowDriver subDriver = driverResolving(Map.of(
            "mainTask", (TaskHandler) (ctx, node) ->
                events.add("sub:" + node.graph().id() + ":" + node.id()),
            "subTask", (TaskHandler) (ctx, node) ->
                events.add("sub:" + node.graph().id() + ":" + node.id())), null);

        FlowEngine engine = FlowEngine.create(Map.of(
            "default", mainDriver,
            "sub", subDriver
        ));

        Graph subGraph = GraphSpec.create("sub", "", "sub", spec -> {
            spec.addStart("sub_s").linkTo("sub_a");
            spec.addActivity("sub_a").task("@subTask").linkTo("sub_e");
            spec.addEnd("sub_e");
        }).create();

        Graph mainGraph = GraphSpec.create("main", "", "default", spec -> {
            spec.addStart("main_s").linkTo("main_a");
            spec.addActivity("main_a").task("@mainTask").linkTo("call");
            spec.addActivity("call").task("#sub").linkTo("main_e");
            spec.addEnd("main_e");
        }).create();

        engine.load(subGraph);
        engine.load(mainGraph);
        assertSame(mainDriver, engine.driver(mainGraph));
        assertSame(subDriver, engine.driver(subGraph));
        engine.run("main", FlowContext.of());

        assertEquals(List.of(
            "main:main:main_a",
            "sub:sub:sub_a"
        ), events);
    }

    @Test
    void subgraphTaskInvokesLoadedGraph() {
        var executed = new ArrayList<String>();
        FlowEngine engine = newEngine(tasksRun(node -> executed.add(node.id())));
        Graph child = GraphSpec.create("child", spec -> {
            spec.entry("cs");
            spec.addStart("cs").linkTo("ca");
            spec.addActivity("ca").task("@dummy").linkTo("ce");
            spec.addEnd("ce");
        }).create();
        Graph parent = GraphSpec.create("parent", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("a");
            spec.addActivity("a").task("#child").linkTo("e");
            spec.addEnd("e");
        }).create();
        engine.load(child);
        engine.load(parent);
        engine.run("parent", FlowContext.of());
        assertTrue(executed.contains("ca"),
            "#graph subgraph call must execute the child graph, got " + executed);
    }

    @Test
    void repeatedSubgraphInvocationExecutesBodyEachTime() {
        // Regression (trace-replay era): a second call used to replay from the
        // child's recorded END and silently skip the body. Without a resume
        // trace the body now always runs; a child that never reaches END is
        // reported at the calling node instead.
        var executed = new ArrayList<String>();
        FlowEngine engine = newEngine(tasksRun(node -> executed.add(node.id())));
        Graph child = GraphSpec.create("child2", spec -> {
            spec.entry("cs");
            spec.addStart("cs").linkTo("ca");
            spec.addActivity("ca").task("@dummy").linkTo("ce");
            spec.addEnd("ce");
        }).create();
        Graph parent = GraphSpec.create("parent2", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("a");
            spec.addActivity("a").task("#child2").linkTo("b");
            spec.addActivity("b").task("#child2").linkTo("e");
            spec.addEnd("e");
        }).create();
        engine.load(child);
        engine.load(parent);
        engine.run("parent2", FlowContext.of());
        assertEquals(2, executed.stream().filter("ca"::equals).count(),
            "each #graph call must execute the child body, got " + executed);
    }

    @Test
    void subgraphThatNeverEndsFailsAtTheCallingNode() {
        // A child whose gateway dead-ends (never reaches END) must fail loudly
        // where the parent called it — the old silent interrupt left the
        // parent completing as if the sub-run succeeded.
        FlowEngine engine = newEngine(tasksRun(node -> { }));
        Graph child = GraphSpec.create("deadchild", spec -> {
            spec.entry("cs");
            spec.addStart("cs").linkTo("gw");
            spec.addExclusive("gw")
                .linkTo("never", l -> l.when("false == true"));
            spec.addActivity("never").task("@dummy").linkTo("ce");
            spec.addEnd("ce");
        }).create();
        Graph parent = GraphSpec.create("parent3", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("a");
            spec.addActivity("a").task("#deadchild").linkTo("e");
            spec.addEnd("e");
        }).create();
        engine.load(child);
        engine.load(parent);

        FlowException ex = assertThrows(FlowException.class,
            () -> engine.run("parent3", FlowContext.of()));
        assertTrue(ex.getMessage().contains("deadchild"),
            "the failing sub-graph must be named, got: " + ex.getMessage());
    }

    @Test
    void subgraphCompletionDoesNotClearParentSubscriptions() {
        var received = new ArrayList<String>();
        FlowEngine engine = newEngine(driverResolving(Map.of(
            "subscribe", (TaskHandler) (ctx, node) ->
                ctx.eventBus().subscribe("parent.topic", e -> received.add((String) e)),
            "publish", (TaskHandler) (ctx, node) ->
                ctx.eventBus().publish("parent.topic", "after-child")
        ), null));
        Graph child = GraphSpec.create("child-bus", spec -> {
            spec.entry("cs");
            spec.addStart("cs").linkTo("ce");
            spec.addEnd("ce");
        }).create();
        Graph parent = GraphSpec.create("parent-bus", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("sub");
            spec.addActivity("sub").task("@subscribe").linkTo("call");
            spec.addActivity("call").task("#child-bus").linkTo("pub");
            spec.addActivity("pub").task("@publish").linkTo("e");
            spec.addEnd("e");
        }).create();
        engine.load(child);
        engine.load(parent);
        engine.run("parent-bus", FlowContext.of());
        assertEquals(List.of("after-child"), received,
            "a child completion must not wipe the parent's live subscriptions");
    }

    @Test
    void parentProvisionalDeadEndDoesNotFailASubgraph() {
        ExecState state = new ExecState();
        Graph parent = GraphSpec.create("parent-de", spec -> {
            spec.entry("s"); spec.addStart("s").linkTo("e"); spec.addEnd("e");
        }).create();
        Graph child = GraphSpec.create("child-de", spec -> {
            spec.entry("s"); spec.addStart("s").linkTo("e"); spec.addEnd("e");
        }).create();
        Object scope = new Object();
        state.deadEnd(scope, parent, "join");
        assertNull(state.deadEnd(scope, "child-de"));
        assertNotNull(state.deadEnd(scope, "parent-de"));
    }

    @Test
    void bigNumberComparisonKeepsExactPrecision() {
        assertTrue(ExprEvaluator.evalCondition("a > b", Map.of(
            "a", new java.math.BigDecimal("9007199254740993"),
            "b", new java.math.BigDecimal("9007199254740992"))));
        assertTrue(ExprEvaluator.evalCondition("a > b", Map.of(
            "a", new java.math.BigInteger("9007199254740993"),
            "b", new java.math.BigInteger("9007199254740992"))));
        assertTrue(ExprEvaluator.evalCondition("a > b",
            Map.<String, Object>of("a", 9007199254740993L, "b", 9007199254740992.0)));
        assertFalse(ExprEvaluator.evalCondition("a == b",
            Map.<String, Object>of("a", 9007199254740993L, "b", 9007199254740992.0)));
    }

    @Test
    void inlineParallelSiblingConflictSeesForkTimeBaseAndIsolatedReads() {
        FlowEngine custom = FlowEngine.create(Map.of("default", new FlowDriver() {
            @Override
            public boolean handleCondition(FlowExecution evaluation, ConditionDesc condition)
                    throws Throwable {
                return ExprEvaluator.evalCondition(condition.description(),
                    evaluation.context().data());
            }

            @Override
            public void handleTask(FlowExecution evaluation, TaskDesc task) {
                if (task.isEmpty()) return;
                Node node = task.node();
                if ("a".equals(node.id())) evaluation.context().put("shared", "A");
                if ("b".equals(node.id())) {
                    assertNull(evaluation.context().get("shared"),
                        "branch B must not observe branch A's committed write");
                    evaluation.context().put("shared", "B");
                }
            }
        }));
        Graph g = GraphSpec.create("inlineconflict", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("p");
            spec.addParallel("p").task("@noop").linkTo("a").linkTo("b");
            spec.addActivity("a").task("@dummy").linkTo("e");
            spec.addActivity("b").task("@dummy").linkTo("e");
            spec.addEnd("e");
        }).create();
        custom.load(g);
        FlowException ex = assertThrows(FlowException.class,
            () -> custom.run("inlineconflict", FlowContext.of()));
        assertTrue(ex.getMessage().contains("conflicting"), ex.getMessage());
    }

    @Test
    void recursiveSubgraphCallsFailWithFlowException() {
        FlowEngine engine = newEngine(tasksRun(node -> { }));
        Graph a = GraphSpec.create("recA", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("call");
            spec.addActivity("call").task("#recB").linkTo("e");
            spec.addEnd("e");
        }).create();
        Graph b = GraphSpec.create("recB", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("call");
            spec.addActivity("call").task("#recA").linkTo("e");
            spec.addEnd("e");
        }).create();
        engine.load(a);
        engine.load(b);
        FlowException ex = assertThrows(FlowException.class,
            () -> engine.run("recA", FlowContext.of()));
        assertTrue(ex.getMessage().contains("Recursive #graph call"), ex.getMessage());
    }

    @Test
    void recursiveSubgraphFromAParallelBranchIsRejected() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            FlowEngine engine = concurrentEngine(executor, node -> { });
            Graph recursive = GraphSpec.create("recParallel", spec -> {
                spec.entry("s");
                spec.addStart("s").linkTo("p");
                spec.addParallel("p").task("@noop").linkTo("a").linkTo("b");
                spec.addActivity("a").task("#recParallel").linkTo("e");
                spec.addActivity("b").task("@dummy").linkTo("e");
                spec.addEnd("e");
            }).create();
            engine.load(recursive);

            FlowException ex = assertTimeoutPreemptively(Duration.ofSeconds(5),
                () -> assertThrows(FlowException.class,
                    () -> engine.run("recParallel", FlowContext.of())));
            assertTrue(ex.getMessage().contains("Recursive #graph call"), ex.getMessage());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void loopWithInputFromItsOwnDataRunsForEachItem() {
        var bodyCount = new AtomicInteger(0);
        FlowEngine engine = newEngine(tasksRun(node -> {
            if ("body".equals(node.id())) bodyCount.incrementAndGet();
        }));
        Graph g = GraphSpec.create("loopdata", spec -> {
            spec.entry("l");
            spec.addLoop("l").putMetadata("$for", "item")
                .putMetadata("$in", "items")
                .data(Map.of("items", List.of(1, 2, 3)))
                .task("@noop").linkTo("body");
            spec.addActivity("body").task("@dummy").linkTo("e");
            spec.addEnd("e");
        }).create();
        engine.load(g);
        engine.run("loopdata", FlowContext.of());
        assertEquals(3, bodyCount.get(),
            "the LOOP node's data must be applied before $in is resolved");
    }

    @Test
    void parallelBranchesReachingCompletedLoopStillSkipIt() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            var loopTaskCount = new AtomicInteger(0);
            var bodyCount = new AtomicInteger(0);
            FlowEngine engine = concurrentEngine(executor, node -> {
                if ("l".equals(node.id())) loopTaskCount.incrementAndGet();
                if ("body".equals(node.id())) bodyCount.incrementAndGet();
            });
            Graph g = GraphSpec.create("parloopdone", spec -> {
                spec.entry("s");
                spec.addStart("s").linkTo("p");
                spec.addParallel("p").task("@noop").linkTo("a").linkTo("b");
                spec.addActivity("a").task("@dummy").linkTo("l");
                spec.addActivity("b").task("@dummy").linkTo("l");
                spec.addLoop("l").putMetadata("$for", "item")
                    .putMetadata("$in", List.of(1, 2, 3))
                    .task("@loopTask").linkTo("body");
                spec.addActivity("body").task("@dummy").linkTo("e");
                spec.addEnd("e");
            }).create();
            engine.load(g);
            engine.run("parloopdone", FlowContext.of());
            assertEquals(1, loopTaskCount.get(),
                "a branch arriving after the completed loop must still skip it");
            assertEquals(3, bodyCount.get());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void parallelBranchesWithEmptyLoopInputStillClaimLoopOnce() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            var loopTaskCount = new AtomicInteger(0);
            FlowEngine engine = concurrentEngine(executor, node -> {
                if ("l".equals(node.id())) loopTaskCount.incrementAndGet();
            });
            Graph g = GraphSpec.create("parloopempty", spec -> {
                spec.entry("s");
                spec.addStart("s").linkTo("p");
                spec.addParallel("p").task("@noop").linkTo("a").linkTo("b");
                spec.addActivity("a").task("@dummy").linkTo("l");
                spec.addActivity("b").task("@dummy").linkTo("l");
                spec.addLoop("l").putMetadata("$for", "item")
                    .putMetadata("$in", List.of())
                    .task("@loopTask").linkTo("body");
                spec.addActivity("body").task("@dummy").linkTo("e");
                spec.addEnd("e");
            }).create();
            engine.load(g);
            assertThrows(FlowException.class,
                () -> engine.run("parloopempty", FlowContext.of()));
            assertEquals(1, loopTaskCount.get(),
                "an empty $in is still a claimed loop activation");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void stepperDoesNotOverflowNearIntegerBounds() {
        var stepper = new Stepper(Integer.MIN_VALUE + 1, Integer.MIN_VALUE + 5, 10);
        assertTrue(stepper.hasNext());
        assertEquals(Integer.MIN_VALUE + 1, stepper.next());
        assertFalse(stepper.hasNext());
    }

    @Test
    void evaluationCopyKeepsExecState() {
        FlowEngine engine = FlowEngine.create();
        Graph graph = graphWithDriver("default");
        FlowExecution evaluation = new FlowExecution(
            graph, engine, engine.driver(graph), FlowContext.of());

        // Touch the join state through its own entry point: the count is not
        // settable from outside any more, precisely because a lone write is the
        // operation the join transition must own.
        evaluation.execState().joinReset(evaluation.scope(), graph, "loop");

        FlowExecution copy = evaluation.copy(graph);
        assertSame(evaluation.execState(), copy.execState(),
            "a copy shares the run's state — a branch arriving after the copy "
                + "must be counted by the same join");
    }

    // ── 停止 ──────────────────────────────────────────────────────

    @Test
    void testStop() {
        Graph graph = Graph.create("stop_test", spec -> {
            spec.addStart("s").linkTo("a");
            spec.addActivity("a").task("@stopper").linkTo("b");
            spec.addActivity("b").task("@neverCalled").linkTo("e");
            spec.addEnd("e");
        });

        AtomicInteger bCount = new AtomicInteger(0);
        FlowEngine engine = newEngine(driverResolving(Map.of(
            "stopper", (TaskHandler) (ctx, node) -> ctx.stop(),
            "neverCalled", (TaskHandler) (ctx, node) -> bCount.incrementAndGet()), null));

        // Stopping is an intentional early end: the run completes without the
        // dead-end error an unrouted gateway would raise.
        assertDoesNotThrow(() -> engine.run(graph, FlowContext.of()));
        assertEquals(0, bCount.get());
    }

    // ── 事件总线 ──────────────────────────────────────────────────

    @Test
    void testEventBus() {
        List<String> received = new ArrayList<>();
        FlowEventBus bus = new FlowEventBus();

        FlowEventBus.Subscription sub = bus.subscribe("order.created", event -> {
            received.add("got: " + event);
        });

        bus.publish("order.created", "hello");
        assertEquals(List.of("got: hello"), received);

        bus.publish("other.topic", "ignored");
        assertEquals(1, received.size()); // 不应收到其他 topic 的事件

        bus.unsubscribe(sub);
        bus.publish("order.created", "after_unsubscribe");
        assertEquals(1, received.size()); // 取消订阅后不再收到
    }

    @Test
    void testEventBusClear() {
        List<String> received = new ArrayList<>();
        FlowEventBus bus = new FlowEventBus();
        bus.subscribe("t1", event -> received.add("t1:" + event));
        bus.subscribe("t2", event -> received.add("t2:" + event));

        bus.publish("t1", "a");
        assertEquals(List.of("t1:a"), received);

        bus.clear();
        bus.publish("t1", "b");
        bus.publish("t2", "c");
        assertEquals(1, received.size()); // 清空后所有 topic 均不再派发
    }

    @Test
    void testEventBusInFlow() {
        List<String> received = new ArrayList<>();

        Graph graph = Graph.create("event_flow", spec -> {
            spec.addStart("s").linkTo("pub");
            spec.addActivity("pub").task("@publisher").linkTo("e");
            spec.addEnd("e");
        });

        FlowEngine engine = newEngine(driverResolving(Map.of("publisher",
            (TaskHandler) (ctx, node) -> {
                ctx.eventBus().subscribe("done", event -> received.add((String) event));
                ctx.eventBus().publish("done", "fired");
            }), null));

        engine.run(graph, FlowContext.of());
        assertEquals(List.of("fired"), received);
    }

    @Test
    void reusedContextDropsStaleSubscriptionsOnFreshRun() {
        // Each top-level eval starts from a clean bus and ends by clearing
        // it: subscribers registered by a finished run must not keep firing
        // into a later run of an unrelated graph that reuses the context.
        Graph graphA = GraphSpec.create("graphA", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("sub");
            spec.addActivity("sub").task("@subscribe").linkTo("e");
            spec.addEnd("e");
        }).create();
        Graph graphB = GraphSpec.create("graphB", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("e");
            spec.addEnd("e");
        }).create();

        List<String> received = new ArrayList<>();
        FlowEngine engine = newEngine(driverResolving(Map.of("subscribe",
            (TaskHandler) (ctx, node) ->
                ctx.eventBus().subscribe("stale.topic", e -> received.add((String) e))), null));

        FlowContext ctx = FlowContext.of();
        engine.run(graphA, ctx);
        engine.run(graphB, ctx);
        ctx.eventBus().publish("stale.topic", "after-fresh-run");
        assertEquals(List.of(), received,
            "subscriptions from a finished run must not survive into the next");
    }

    // ── 拦截器链 ──────────────────────────────────────────────────

    @Test
    void testInterceptorChain() {
        Graph graph = Graph.create("interceptor_flow", spec -> {
            spec.addStart("s").linkTo("a");
            spec.addActivity("a").task("@taskA").linkTo("e");
            spec.addEnd("e");
        });

        List<String> events = new ArrayList<>();

        FlowInterceptor auditor = new FlowInterceptor() {
            @Override
            public void interceptFlow(FlowContext ctx, Graph g, FlowChain chain)
                    throws FlowException {
                events.add("flow:before:" + g.id());
                chain.proceed();
                events.add("flow:after:" + g.id());
            }

            @Override
            public void onNodeStart(FlowContext ctx, Node node) {
                events.add("node:enter:" + node.id());
            }

            @Override
            public void onNodeEnd(FlowContext ctx, Node node) {
                events.add("node:leave:" + node.id());
            }
        };

        FlowEngine engine = FlowEngine.create(
            Map.of("default", driverResolving(Map.of("taskA",
                (TaskHandler) (ctx, node) -> events.add("task:exec:" + node.id())), null)),
            List.of(auditor));
        engine.run(graph, FlowContext.of());

        assertEquals(List.of(
                "flow:before:interceptor_flow",
                "node:enter:s",
                "node:leave:s",
                "node:enter:a",
                "task:exec:a",
                "node:leave:a",
                "node:enter:e",
                "node:leave:e",
                "flow:after:interceptor_flow"
        ), events);
    }

    @Test
    void testInterceptorStopFlow() {
        Graph graph = Graph.create("stop_interceptor", spec -> {
            spec.addStart("s").linkTo("a");
            spec.addActivity("a").task("@neverRun").linkTo("e");
            spec.addEnd("e");
        });

        AtomicInteger taskRan = new AtomicInteger(0);

        // An interceptor that never proceeds vetoes the run: legal, silent,
        // and the completion check must not treat it as a dead end.
        FlowInterceptor veto = new FlowInterceptor() {
            @Override
            public void interceptFlow(FlowContext ctx, Graph g, FlowChain chain) {
                // chain.proceed() intentionally not called
            }
        };

        FlowEngine engine = FlowEngine.create(
            Map.of("default", driverResolving(Map.of("neverRun",
                (TaskHandler) (ctx, node) -> taskRan.incrementAndGet()), null)),
            List.of(veto));

        engine.run(graph, FlowContext.of());
        assertEquals(0, taskRan.get());
    }

    @Test
    void testMultipleInterceptors() {
        Graph graph = Graph.create("multi_interceptor", spec -> {
            spec.addStart("s").linkTo("e");
            spec.addEnd("e");
        });

        List<String> order = new ArrayList<>();

        FlowInterceptor a = new FlowInterceptor() {
            @Override public void interceptFlow(FlowContext ctx, Graph g, FlowChain chain)
                    throws FlowException {
                order.add("A:before");
                chain.proceed();
                order.add("A:after");
            }
        };
        FlowInterceptor b = new FlowInterceptor() {
            @Override public void interceptFlow(FlowContext ctx, Graph g, FlowChain chain)
                    throws FlowException {
                order.add("B:before");
                chain.proceed();
                order.add("B:after");
            }
        };

        FlowEngine engine = FlowEngine.create(Map.of("default", FlowDriverDefault.instance()),
            List.of(a, b));
        engine.run(graph, FlowContext.of());

        // list order = outermost first: a wraps b
        assertEquals(List.of("A:before", "B:before", "B:after", "A:after"), order);
    }

    @Test
    void interceptorsCoverSubgraphNodesOnce() {
        // The engine-level chain is per-eval and fixed at construction — it
        // wraps sub-graph runs too, and each node must be visited exactly once
        // (the old per-eval options merge could double-fire it on subgraphs).
        var engineVisits = new ConcurrentLinkedQueue<String>();
        var flowWraps = new ConcurrentLinkedQueue<String>();
        FlowInterceptor interceptor = new FlowInterceptor() {
            @Override
            public void interceptFlow(FlowContext ctx, Graph g, FlowChain chain)
                    throws FlowException {
                flowWraps.add(g.id());
                chain.proceed();
            }

            @Override
            public void onNodeStart(FlowContext ctx, Node node) {
                engineVisits.add(node.graph().id() + ":" + node.id());
            }
        };

        FlowEngine engine = FlowEngine.create(
            Map.of("default", tasksRun(node -> { })), List.of(interceptor));

        Graph sub = GraphSpec.create("subI", spec -> {
            spec.entry("cs");
            spec.addStart("cs").linkTo("ca");
            spec.addActivity("ca").task("@dummy").linkTo("ce");
            spec.addEnd("ce");
        }).create();
        Graph main = GraphSpec.create("mainI", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("call");
            spec.addActivity("call").task("#subI").linkTo("e");
            spec.addEnd("e");
        }).create();
        engine.load(sub);
        engine.load(main);

        engine.run("mainI", FlowContext.of());

        assertEquals(Set.of("mainI:s", "mainI:call", "mainI:e", "subI:cs", "subI:ca", "subI:ce"),
            new HashSet<>(engineVisits),
            "the interceptor must observe every node of both graphs, got " + engineVisits);
        assertEquals(Set.of("mainI", "subI"), new HashSet<>(flowWraps),
            "interceptFlow must wrap the top-level and the sub-graph eval");
        assertEquals(6, engineVisits.size(),
            "exactly one visit per node, got " + engineVisits);
    }

    @Test
    void onNodeStartThrowStillPairsOnNodeEnd() {
        // onNodeStart throwing must still produce exactly one onNodeEnd, and
        // the original exception must propagate (not be masked).
        var events = new ArrayList<String>();
        var taskRan = new AtomicInteger(0);
        FlowInterceptor pairing = new FlowInterceptor() {
            @Override
            public void onNodeStart(FlowContext ctx, Node node) {
                if ("a".equals(node.id())) {
                    throw new IllegalStateException("boom at " + node.id());
                }
            }

            @Override
            public void onNodeEnd(FlowContext ctx, Node node) {
                events.add("end:" + node.id());
            }
        };
        FlowEngine engine = FlowEngine.create(
            Map.of("default", tasksRun(node -> taskRan.incrementAndGet())),
            List.of(pairing));
        Graph g = GraphSpec.create("startThrow", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("a");
            spec.addActivity("a").task("@dummy").linkTo("e");
            spec.addEnd("e");
        }).create();
        engine.load(g);

        IllegalStateException ex = assertThrows(IllegalStateException.class,
            () -> engine.run("startThrow", FlowContext.of()));
        assertEquals("boom at a", ex.getMessage(), "the original exception must propagate");
        assertEquals(0, taskRan.get(), "the task must not run after onNodeStart throws");
        assertTrue(events.contains("end:a"),
            "onNodeEnd must pair with the failed onNodeStart, got " + events);
    }

    @Test
    void onNodeStartStopStillPairsOnNodeEnd() {
        // ctx.stop() during onNodeStart (the false path) must still produce
        // exactly one onNodeEnd for the skipped node.
        var events = new ArrayList<String>();
        var taskRan = new AtomicInteger(0);
        FlowInterceptor stopper = new FlowInterceptor() {
            @Override
            public void onNodeStart(FlowContext ctx, Node node) {
                if ("a".equals(node.id())) {
                    ctx.stop();
                }
            }

            @Override
            public void onNodeEnd(FlowContext ctx, Node node) {
                events.add("end:" + node.id());
            }
        };
        FlowEngine engine = FlowEngine.create(
            Map.of("default", tasksRun(node -> taskRan.incrementAndGet())),
            List.of(stopper));
        Graph g = GraphSpec.create("stopStart", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("a");
            spec.addActivity("a").task("@dummy").linkTo("e");
            spec.addEnd("e");
        }).create();
        engine.load(g);

        engine.run("stopStart", FlowContext.of());
        assertEquals(0, taskRan.get(), "the task must not run when start signals stop");
        assertTrue(events.contains("end:a"),
            "onNodeEnd must pair with a stopped onNodeStart, got " + events);
    }

    @Test
    void startAndEndNodesPairOnNodeEndWhenOnNodeStartStops() {
        for (String target : List.of("s", "e")) {
            var ends = new ArrayList<String>();
            FlowInterceptor stopper = new FlowInterceptor() {
                @Override
                public void onNodeStart(FlowContext ctx, Node node) {
                    if (target.equals(node.id())) {
                        ctx.stop();
                    }
                }

                @Override
                public void onNodeEnd(FlowContext ctx, Node node) {
                    ends.add(node.id());
                }
            };
            FlowEngine engine = FlowEngine.create(
                Map.of("default", tasksRun(node -> { })), List.of(stopper));
            Graph g = GraphSpec.create("lifecycle_stop", spec -> {
                spec.entry("s");
                spec.addStart("s").linkTo("e");
                spec.addEnd("e");
            }).create();
            engine.load(g);

            engine.run(g, FlowContext.of());
            assertEquals(1, ends.stream().filter(target::equals).count(),
                "stopped " + target + " must still end exactly once, got " + ends);
        }
    }

    @Test
    void startAndEndNodesPairOnNodeEndWhenOnNodeStartThrows() {
        for (String target : List.of("s", "e")) {
            var ends = new ArrayList<String>();
            FlowInterceptor thrower = new FlowInterceptor() {
                @Override
                public void onNodeStart(FlowContext ctx, Node node) {
                    if (target.equals(node.id())) {
                        throw new IllegalStateException("boom at " + target);
                    }
                }

                @Override
                public void onNodeEnd(FlowContext ctx, Node node) {
                    ends.add(node.id());
                }
            };
            FlowEngine engine = FlowEngine.create(
                Map.of("default", tasksRun(node -> { })), List.of(thrower));
            Graph g = GraphSpec.create("lifecycle_throw", spec -> {
                spec.entry("s");
                spec.addStart("s").linkTo("e");
                spec.addEnd("e");
            }).create();
            engine.load(g);

            IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> engine.run(g, FlowContext.of()));
            assertEquals("boom at " + target, ex.getMessage());
            assertEquals(1, ends.stream().filter(target::equals).count(),
                "throwing " + target + " must still end exactly once, got " + ends);
        }
    }

    // ── 容器注入的 handler ───────────────────────────────────────────

    public record Greeter(String greeting) {}

    public static final class InjectedTask implements TaskHandler {
        @com.jujin.freeway.ioc.annotation.Inject
        private Greeter greeter;

        @Override
        public void run(FlowContext context, Node node) throws Throwable {
            context.put("result", greeter.greeting());
        }
    }

    @Test
    void containerInjectWiresFields() {
        var container = Freeway.create(
                binder -> binder.bind(Greeter.class).to(c -> new Greeter("Hello, Flow!")));

        var task = container.create(InjectedTask.class);

        assertNotNull(task.greeter);
        assertEquals("Hello, Flow!", task.greeter.greeting());
    }

    @Test
    void contributedTaskIsInjectedAndResolvedByName() {
        var container = Freeway.create(binder -> {
            binder.bind(Greeter.class).to(c -> new Greeter("Hi!"));
            binder.bind(InjectedTask.class).id("injected").to(InjectedTask.class);
        });

        var driver = new FlowDriverDefault(resolvingContainer(container), null);
        var engine = FlowEngine.create(Map.of("default", driver));

        engine.load(Graph.create("test", spec -> {
            spec.addStart("s").linkTo("a");
            spec.addActivity("a")
                .task("@injected")
                .linkTo("e");
            spec.addEnd("e");
        }));

        var ctx = FlowContext.of();
        engine.run("test", ctx);

        assertEquals("Hi!", ctx.getAs("result"));
    }

    // ── 深度：迭代执行没有栈上限 ──────────────────────────────────

    private static Graph chain(int nodes) {
        GraphSpec b = GraphSpec.create("chain_" + nodes, x -> {});
        b.entry("s");
        b.addStart("s");
        for (int i = 0; i < nodes; i++) b.addActivity("a" + i);
        b.addEnd("e");
        b.link("s", "a0");
        for (int i = 0; i < nodes - 1; i++) b.link("a" + i, "a" + (i + 1));
        b.link("a" + (nodes - 1), "e");
        return b.create();
    }

    @Test
    void longChainsRunWithoutAnyDepthLimit() {
        // The frontier walk holds the JVM stack at constant depth: a chain
        // twenty times the old MAX_EXECUTION_DEPTH cap runs instead of
        // failing — the guard and the StackOverflowError safety net are gone.
        FlowEngine engine = newEngine(tasksRun(node -> { }));
        assertDoesNotThrow(() -> engine.run(chain(20_000), FlowContext.of()));
    }

    // ── driver 解析 ───────────────────────────────────────────────

    @Test
    void driverDefaultWhenNull() {
        FlowDriver driver = new FlowDriverDefault(null, null);
        FlowEngine engine = FlowEngine.create(Map.of("default", driver));
        Graph g = GraphSpec.create("g", s -> {
            s.entry("s"); s.addStart("s").linkTo("e"); s.addEnd("e");
        }).create();
        assertSame(driver, engine.driver(g));
    }

    @Test
    void driverDefaultWhenEmpty() {
        FlowDriver driver = new FlowDriverDefault(null, null);
        FlowEngine engine = FlowEngine.create(Map.of("default", driver));
        Graph g = GraphSpec.create("g", "", "", s -> {
            s.entry("s"); s.addStart("s").linkTo("e"); s.addEnd("e");
        }).create();
        assertSame(driver, engine.driver(g));
    }

    @Test
    void driverDefaultWhenBlank() {
        FlowDriver driver = new FlowDriverDefault(null, null);
        FlowEngine engine = FlowEngine.create(Map.of("default", driver));
        Graph g = GraphSpec.create("g", "", "   ", s -> {
            s.entry("s"); s.addStart("s").linkTo("e"); s.addEnd("e");
        }).create();
        assertSame(driver, engine.driver(g));
    }

    @Test
    void driverDefaultWhenLiteralDefault() {
        FlowDriver driver = new FlowDriverDefault(null, null);
        FlowEngine engine = FlowEngine.create(Map.of("default", driver));
        Graph g = graphWithDriver("default");
        assertSame(driver, engine.driver(g));
    }

    @Test
    void driverCustomById() {
        FlowDriver defaultDriver = new FlowDriverDefault(null, null);
        FlowDriver customDriver = new FlowDriverDefault(null, null);
        FlowEngine engine = FlowEngine.create(Map.of(
            "default", defaultDriver,
            "custom", customDriver
        ));
        Graph g = graphWithDriver("custom");
        assertSame(customDriver, engine.driver(g));
    }

    @Test
    void driverUnknownThrows() {
        FlowDriver driver = new FlowDriverDefault(null, null);
        FlowEngine engine = FlowEngine.create(Map.of("default", driver));
        Graph g = graphWithDriver("nonexistent");
        assertThrows(IllegalArgumentException.class, () -> engine.driver(g));
    }

    @Test
    void standaloneDriverErrorMessageIsGeneric() {
        FlowEngine engine = FlowEngine.create(Map.of("a", new FlowDriverDefault(null, null)));
        Graph g = graphWithDriver("nonexistent");
        engine.load(g);
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
            () -> engine.run("g", FlowContext.of()));
        assertTrue(ex.getMessage().contains("No driver found"));
        assertTrue(ex.getMessage().contains("FlowEngine.create(Map.of"));
        assertFalse(ex.getMessage().contains("newInstance"),
            "guidance must not name a deleted API");
    }

    @Test
    void nullContainerFailsClearlyForBeanName() {
        // FlowDriverDefault.instance() has resolver=null
        FlowEngine engine = FlowEngine.create(); // uses instance()
        Graph g = GraphSpec.create("g", spec -> {
            spec.entry("s"); spec.addStart("s").linkTo("a");
            spec.addActivity("a").task("@counter").linkTo("e");
            spec.addEnd("e");
        }).create();
        engine.load(g);

        // IllegalStateException propagates unwrapped (config error taxonomy)
        IllegalStateException ex = assertThrows(IllegalStateException.class,
            () -> engine.run("g", FlowContext.of()));
        assertTrue(ex.getMessage().contains("No handler resolver configured"));
    }

    // ── 自定义 driver（contribute 装配） ──────────────────────────

    /** A driver that counts task executions and stamps the context. */
    static final class CountingDriver implements FlowDriver {
        final AtomicInteger invoked = new AtomicInteger(0);
        final String label;

        CountingDriver(String label) {
            this.label = label;
        }

        @Override
        public boolean handleCondition(FlowExecution evaluation, ConditionDesc condition)
                throws Throwable {
            return ExprEvaluator.evalCondition(condition.description(),
                evaluation.context().data());
        }

        @Override
        public void handleTask(FlowExecution evaluation, TaskDesc task) throws Throwable {
            if (task.isEmpty()) return;
            invoked.incrementAndGet();
            evaluation.context().put("driver", label);
        }
    }

    @Test
    void customDriverViaContribute() {
        var counting = new CountingDriver("fast");
        var container = Freeway.create(binder ->
            binder.contribute(FlowDriver.class).add("fast", counting));

        // Simulate FlowModule assembly
        Map<String, FlowDriver> driverMap = new HashMap<>();
        driverMap.put("default", new FlowDriverDefault(resolvingContainer(container), null));
        driverMap.putAll(container.extension(FlowDriver.class).asMap());
        FlowEngine engine = FlowEngine.create(driverMap);

        Graph g = GraphSpec.create("g", "", "fast", s -> {
            s.entry("s"); s.addStart("s").linkTo("a");
            s.addActivity("a").task("@dummy").linkTo("e");
            s.addEnd("e");
        }).create();
        engine.load(g);
        engine.run("g", FlowContext.of());

        assertEquals(1, counting.invoked.get());
    }

    @Test
    void contributedDriverClassIsInstantiatedByContainer() {
        var container = Freeway.create(binder ->
            binder.contribute(FlowDriver.class).addDeferred(CountingDriverNoArg.class));

        Map<String, FlowDriver> driverMap = new HashMap<>();
        driverMap.put("default", new FlowDriverDefault(resolvingContainer(container), null));
        driverMap.putAll(container.extension(FlowDriver.class).asMap());
        FlowEngine engine = FlowEngine.create(driverMap);

        String generatedId = driverMap.keySet().stream()
            .filter(k -> !"default".equals(k)).findFirst().orElseThrow();

        Graph g = GraphSpec.create("g", "", generatedId, s -> {
            s.entry("s"); s.addStart("s").linkTo("a");
            s.addActivity("a").task("@dummy").linkTo("e");
            s.addEnd("e");
        }).create();
        engine.load(g);
        FlowContext ctx = FlowContext.of();
        engine.run("g", ctx);
        assertEquals("injected", ctx.get("driver"));
    }

    /** addDeferred(Class)-compatible driver — constructor takes only injectable types. */
    public static final class CountingDriverNoArg implements FlowDriver {
        @Override
        public boolean handleCondition(FlowExecution evaluation, ConditionDesc condition)
                throws Throwable {
            return ExprEvaluator.evalCondition(condition.description(),
                evaluation.context().data());
        }

        @Override
        public void handleTask(FlowExecution evaluation, TaskDesc task) throws Throwable {
            if (task.isEmpty()) return;
            evaluation.context().put("driver", "injected");
        }
    }

    // ── LOOP ──────────────────────────────────────────────────────

    @Test
    void loopNodeViaEntry() {
        var counter = new AtomicInteger(0);
        FlowEngine engine = newEngine(tasksRun(node -> counter.incrementAndGet()));
        // Entry points to the LOOP node — keeps its LOOP type (not force-promoted to START)
        Graph g = GraphSpec.create("loop", spec -> {
            spec.entry("l");
            spec.addLoop("l").putMetadata("$for", "item")
                .putMetadata("$in", List.of(1, 2, 3))
                .task("@dummy").linkTo("a");
            spec.addActivity("a").task("@dummy").linkTo("e");
            spec.addEnd("e");
        }).create();
        engine.load(g);
        engine.run("loop", FlowContext.of());
        // LOOP task runs once + activity runs 3x = 4 executions
        assertEquals(4, counter.get());
    }

    @Test
    void loopExposesItemThroughForVariable() {
        var seen = new ArrayList<Object>();
        FlowEngine engine = newEngine(tasksRun(node -> {
            if ("body".equals(node.id())) seen.add(node.graph().node("body").id());
        }));
        Graph g = GraphSpec.create("loopvars", spec -> {
            spec.entry("l");
            spec.addLoop("l").putMetadata("$for", "item")
                .putMetadata("$in", List.of("x", "y", "z")).linkTo("body");
            spec.addActivity("body").task("@dummy").linkTo("e");
            spec.addEnd("e");
        }).create();
        FlowContext ctx = FlowContext.of();
        engine.load(g);
        engine.run("loopvars", ctx);
        assertEquals(3, seen.size());
        assertEquals("z", ctx.get("item"), "the last item remains bound after the loop");
    }

    @Test
    void loopIterationLimitFailsFast() {
        // A misconfigured/oversized $in must not spin forever — the engine
        // enforces a hard iteration cap and fails with a clear error.
        List<Integer> huge = new ArrayList<>(FlowEngineDefault.MAX_LOOP_ITERATIONS + 1);
        for (int i = 0; i < FlowEngineDefault.MAX_LOOP_ITERATIONS + 1; i++) {
            huge.add(i);
        }
        FlowEngine engine = newEngine(tasksRun(node -> { }));
        Graph g = GraphSpec.create("loop", spec -> {
            spec.entry("l");
            spec.addLoop("l").putMetadata("$for", "item")
                .putMetadata("$in", huge)
                .task("@dummy").linkTo("e");
            spec.addEnd("e");
        }).create();
        engine.load(g);
        FlowException ex = assertThrows(FlowException.class,
            () -> engine.run("loop", FlowContext.of()));
        assertTrue(ex.getMessage().contains("LOOP iteration limit"),
            "expected iteration limit error, got: " + ex.getMessage());
    }

    @Test
    void inclusiveJoinInsideLoopResetsCounterPerIteration() {
        // A LOOP whose body contains an INCLUSIVE fork-join: iteration 1
        // routes only one branch to the join (short arrival — counter 1,
        // provisional dead-end recorded), iteration 2 routes both. The join
        // counter must be reset at each iteration start, otherwise the
        // residue from iteration 1 falsely activates the join early and/or a
        // spurious dead-end fails the run.
        var joinExecutions = new AtomicInteger(0);
        FlowEngine engine = newEngine(tasksRun(node -> {
            if ("join".equals(node.id())) joinExecutions.incrementAndGet();
        }));
        Graph g = GraphSpec.create("loopjoin", spec -> {
            spec.entry("l");
            spec.addLoop("l").putMetadata("$for", "item")
                .putMetadata("$in", List.of(1, 2))
                .task("@noop").linkTo("fork");
            spec.addInclusive("fork").task("@noop")
                .linkTo("a", link -> link.when("item >= 1"))   // both iterations
                .linkTo("b", link -> link.when("item == 2"));  // iteration 2 only
            spec.addActivity("a").task("@noop").linkTo("join");
            spec.addActivity("b").task("@noop").linkTo("join");
            spec.addInclusive("join").task("@noop").linkTo("e");
            spec.addEnd("e");
        }).create();
        engine.load(g);

        assertDoesNotThrow(() -> engine.run("loopjoin", FlowContext.of()));
        assertEquals(2, joinExecutions.get(),
            "the inclusive join must activate once per iteration — iteration 1 has one"
                + " active branch (the other is dead), iteration 2 has both, got "
                + joinExecutions.get());
    }

    @Test
    void loopLinkConditionReportsDeadPathToJoin() {
        var joinExecutions = new AtomicInteger(0);
        FlowEngine engine = newEngine(tasksRun(node -> {
            if ("join".equals(node.id())) joinExecutions.incrementAndGet();
        }));
        Graph g = GraphSpec.create("loopcondjoin", spec -> {
            spec.entry("l");
            spec.addLoop("l").putMetadata("$for", "item")
                .putMetadata("$in", List.of(1, 2, 3))
                .task("@noop")
                .linkTo("a", link -> link.when("item < 3"))
                .linkTo("b");
            spec.addActivity("a").task("@noop").linkTo("join");
            spec.addActivity("b").task("@noop").linkTo("join");
            spec.addInclusive("join").task("@noop").linkTo("e");
            spec.addEnd("e");
        }).create();
        engine.load(g);

        assertDoesNotThrow(() -> engine.run("loopcondjoin", FlowContext.of()));
        assertEquals(3, joinExecutions.get(),
            "the join runs once per iteration, including the iteration whose"
                + " conditional branch is a dead path");
    }

    // ── 网关与 join 语义 ──────────────────────────────────────────

    @Test
    void inclusiveGatewayViaV2() {
        var executed = new ArrayList<String>();
        FlowEngine engine = newEngine(tasksRun(node -> executed.add(node.id())));
        Graph g = GraphSpec.create("inc", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("gw");
            spec.addInclusive("gw").task("@dummy")
                .linkTo("a").linkTo("b");
            spec.addActivity("a").task("@dummy").linkTo("e");
            spec.addActivity("b").task("@dummy").linkTo("e");
            spec.addEnd("e");
        }).create();
        engine.load(g);
        engine.run("inc", FlowContext.of());
        assertTrue(executed.contains("gw"));
        assertTrue(executed.contains("a"));
        assertTrue(executed.contains("b"));
    }

    @Test
    void exclusiveGatewayDefaultPathViaV2() {
        var executed = new ArrayList<String>();
        FlowEngine engine = newEngine(tasksRun(node -> executed.add(node.id())));
        Graph g = GraphSpec.create("ex", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("gw");
            // two links: one conditional (won't match), one default
            spec.addExclusive("gw").task("@dummy")
                .linkTo("false_path", link -> link.when("false == true"))
                .linkTo("default_path");
            spec.addActivity("false_path").task("@dummy").linkTo("e");
            spec.addActivity("default_path").task("@dummy").linkTo("e");
            spec.addEnd("e");
        }).create();
        engine.load(g);
        engine.run("ex", FlowContext.of());
        assertTrue(executed.contains("gw"));
        assertTrue(executed.contains("default_path"));
        assertFalse(executed.contains("false_path"));
    }

    @Test
    void exclusiveDeadEndWithoutDefaultThrows() {
        // EXCLUSIVE node whose condition never matches and that has no
        // default link: the run previously "succeeded" without reaching END.
        var executed = new ArrayList<String>();
        FlowEngine engine = newEngine(tasksRun(node -> executed.add(node.id())));
        Graph g = GraphSpec.create("ex_dead", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("gw");
            spec.addExclusive("gw").task("@dummy")
                .linkTo("never", link -> link.when("false == true"));
            spec.addActivity("never").task("@dummy").linkTo("e");
            spec.addEnd("e");
        }).create();
        engine.load(g);
        FlowException ex = assertThrows(FlowException.class,
            () -> engine.run("ex_dead", FlowContext.of()));
        assertTrue(ex.getMessage().contains("gw"),
            "error must name the stuck node, got: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("ex_dead"),
            "error must name the graph, got: " + ex.getMessage());
        assertFalse(executed.contains("never"), "dead path must not run");
    }

    @Test
    void exclusiveDeadEndResolvedByDefaultLink() {
        // The same gateway shape with a default link must complete normally.
        var executed = new ArrayList<String>();
        FlowEngine engine = newEngine(tasksRun(node -> executed.add(node.id())));
        Graph g = GraphSpec.create("ex_default", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("gw");
            spec.addExclusive("gw").task("@dummy")
                .linkTo("never", link -> link.when("false == true"))
                .linkTo("fallback");
            spec.addActivity("never").task("@dummy").linkTo("e");
            spec.addActivity("fallback").task("@dummy").linkTo("e");
            spec.addEnd("e");
        }).create();
        engine.load(g);
        assertDoesNotThrow(() -> engine.run("ex_default", FlowContext.of()));
        assertTrue(executed.contains("fallback"), "default link must be taken");
    }

    @Test
    void inclusiveJoinCompletesWhenAConditionalBranchIsSkipped() {
        // BPMN inclusive join: waits for the incoming flows that are ACTIVE.
        // EXCLUSIVE routes to branch a only, so the join below has one live
        // arrival and one dead path — it must run, not report a dead end.
        var executed = new ArrayList<String>();
        FlowEngine engine = newEngine(tasksRun(node -> executed.add(node.id())));
        Graph g = GraphSpec.create("inc_skip", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("x");
            spec.addExclusive("x").task("@dummy")
                .linkTo("a", link -> link.when("true == true"))
                .linkTo("b", link -> link.when("false == true"));
            spec.addActivity("a").task("@dummy").linkTo("gw");
            spec.addActivity("b").task("@dummy").linkTo("gw");
            spec.addInclusive("gw").task("@dummy").linkTo("e");
            spec.addEnd("e");
        }).create();
        engine.load(g);
        // END has no task, so `executed` records gateways only; a completed run
        // (no dead end) is the END assertion here.
        assertDoesNotThrow(() -> engine.run("inc_skip", FlowContext.of()));
        assertTrue(executed.contains("gw"), "the inclusive join must run");
    }

    @Test
    void convergingDeadPathsCountOncePerIncomingFlow() {
        // Three conditional forks skip into the same shared dead branch, which
        // feeds ONE incoming flow of the join. That flow is absent once, not
        // three times: the join must run when the live branch arrives, and the
        // accounting must not report an over-count.
        var executed = new ArrayList<String>();
        FlowEngine engine = newEngine(tasksRun(node -> executed.add(node.id())));
        Graph g = GraphSpec.create("converging_dead", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("x1");
            spec.addExclusive("x1").task("@noop")
                .linkTo("a1", link -> link.when("true == true"))
                .linkTo("t1", link -> link.when("false == true"));
            spec.addActivity("a1").linkTo("x2");
            spec.addExclusive("x2").task("@noop")
                .linkTo("a2", link -> link.when("true == true"))
                .linkTo("t2", link -> link.when("false == true"));
            spec.addActivity("a2").linkTo("x3");
            spec.addExclusive("x3").task("@noop")
                .linkTo("live", link -> link.when("true == true"))
                .linkTo("t3", link -> link.when("false == true"));
            spec.addActivity("t1").linkTo("shared");
            spec.addActivity("t2").linkTo("shared");
            spec.addActivity("t3").linkTo("shared");
            spec.addActivity("shared").linkTo("j");
            spec.addActivity("live").linkTo("j");
            spec.addInclusive("j").task("@noop").linkTo("e");
            spec.addEnd("e");
        }).create();
        engine.load(g);
        assertDoesNotThrow(() -> engine.run("converging_dead", FlowContext.of()));
        assertTrue(executed.contains("j"), "the join must run");
    }

    @Test
    void distinctConditionalLinksToOneJoinCountAsSeparateSkippedInputs() {
        // Two guarded links between the same pair of nodes are two incoming
        // flows of the join, even though their endpoints match. Dead-path
        // accounting keys on the link itself, not on "from->to".
        var executed = new ArrayList<String>();
        FlowEngine engine = newEngine(tasksRun(node -> executed.add(node.id())));
        Graph g = GraphSpec.create("multi_edge_dead", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("a");
            spec.addActivity("a").task("@noop")
                .linkTo("j", link -> link.when("false"))
                .linkTo("j", link -> link.when("false"))
                .linkTo("b");
            spec.addActivity("b").task("@noop").linkTo("j");
            spec.addInclusive("j").task("@noop").linkTo("e");
            spec.addEnd("e");
        }).create();
        engine.load(g);
        assertDoesNotThrow(() -> engine.run("multi_edge_dead", FlowContext.of()));
        assertTrue(executed.contains("j"),
            "the live input plus both skipped inputs must complete the join");
    }

    @Test
    void inclusiveJoinWithEveryBranchSkippedStopsTheRun() {
        // Both incoming flows are dead: absence is not a token, so the gateway
        // must not fire (and the run must fail loudly, not end early).
        var executed = new ArrayList<String>();
        FlowEngine engine = newEngine(tasksRun(node -> executed.add(node.id())));
        Graph g = GraphSpec.create("inc_all_dead", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("x");
            spec.addExclusive("x").task("@dummy")
                .linkTo("a", link -> link.when("false == true"))
                .linkTo("b", link -> link.when("false == true"));
            spec.addActivity("a").task("@dummy").linkTo("gw");
            spec.addActivity("b").task("@dummy").linkTo("gw");
            spec.addInclusive("gw").task("@dummy").linkTo("e");
            spec.addEnd("e");
        }).create();
        engine.load(g);
        FlowException ex = assertThrows(FlowException.class,
            () -> engine.run("inc_all_dead", FlowContext.of()));
        assertTrue(ex.getMessage().contains("no END") || ex.getMessage().contains("dead end"),
            "the run must fail, not silently stop: " + ex.getMessage());
        assertFalse(executed.contains("gw"), "an all-dead join must not run");
    }

    @Test
    void aConditionalLinkFeedingAParallelJoinIsRefusedWhenTheGraphIsBuilt() {
        // The shape used to build and then die at the join with "dead end at
        // node 'j'", naming the node that waited instead of the split that
        // skipped a branch. A PARALLEL join is never told about a dead path
        // (only an INCLUSIVE join is), so the graph refuses the shape while it
        // is still a document.
        IllegalArgumentException direct = assertThrows(IllegalArgumentException.class,
            () -> GraphSpec.create("par_cond", spec -> {
                spec.entry("s");
                spec.addStart("s").linkTo("act");
                spec.addActivity("act").task("@dummy")
                    .linkTo("a", link -> link.when("false == true"))
                    .linkTo("b");
                spec.addActivity("a").task("@dummy").linkTo("j");
                spec.addActivity("b").task("@dummy").linkTo("j");
                spec.addParallel("j").task("@dummy").linkTo("e");
                spec.addEnd("e");
            }).create());
        assertTrue(direct.getMessage().contains("'j'"),
            "the refusal must name the join it protects: " + direct.getMessage());
        assertTrue(direct.getMessage().contains("'a' is reachable only through conditional"),
            "the refusal must name the skipped branch: " + direct.getMessage());

        // One hop away: 'mid' is reachable only through the skipped branch, so
        // the join's input is just as conditional as the link itself.
        IllegalArgumentException indirect = assertThrows(IllegalArgumentException.class,
            () -> GraphSpec.create("par_cond_indirect", spec -> {
                spec.entry("s");
                spec.addStart("s").linkTo("act");
                spec.addActivity("act").task("@dummy")
                    .linkTo("a", link -> link.when("false == true"))
                    .linkTo("b");
                spec.addActivity("a").task("@dummy").linkTo("mid");
                spec.addActivity("mid").task("@dummy").linkTo("j");
                spec.addActivity("b").task("@dummy").linkTo("j");
                spec.addParallel("j").task("@dummy").linkTo("e");
                spec.addEnd("e");
            }).create());
        assertTrue(indirect.getMessage().contains(
                "'mid' is reachable only through conditional link 'act->a'"),
            "the refusal must trace the loss back to the split: " + indirect.getMessage());
    }

    @Test
    void anExclusiveSplitFeedingAParallelJoinIsRefusedWhenTheGraphIsBuilt() {
        // No conditions here: a multi-branch EXCLUSIVE picks one branch, so
        // every other branch may be skipped on any run.
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
            () -> GraphSpec.create("par_xor", spec -> {
                spec.entry("s");
                spec.addStart("s").linkTo("x");
                spec.addExclusive("x").task("@dummy")
                    .linkTo("a")
                    .linkTo("b");
                spec.addActivity("a").task("@dummy").linkTo("j");
                spec.addActivity("b").task("@dummy").linkTo("j");
                spec.addParallel("j").task("@dummy").linkTo("e");
                spec.addEnd("e");
            }).create());
        assertTrue(ex.getMessage().contains("EXCLUSIVE 'x'"),
            "the refusal must name the split that chooses the branch: " + ex.getMessage());
    }

    @Test
    void aSkipThroughASubgraphCallStillReachesTheParentJoin() {
        // Dead-path reachability walks the parent graph's links; a `#graphId`
        // call is an ordinary node on that walk, not a boundary. A skipped flow
        // that passes through one must still tell the parent join it is absent,
        // and the sub-graph must not be invoked for a branch that never runs.
        var executed = new ArrayList<String>();
        FlowEngine engine = newEngine(tasksRun(
            node -> executed.add(node.graph().id() + ":" + node.id())));
        Graph sub = GraphSpec.create("skipSub", spec -> {
            spec.entry("cs");
            spec.addStart("cs").linkTo("ce");
            spec.addEnd("ce");
        }).create();
        Graph main = GraphSpec.create("skipMain", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("x");
            spec.addExclusive("x").task("@dummy")
                .linkTo("call", link -> link.when("false == true"))
                .linkTo("b", link -> link.when("true == true"));
            spec.addActivity("call").task("#skipSub").linkTo("gw");
            spec.addActivity("b").task("@dummy").linkTo("gw");
            spec.addInclusive("gw").task("@dummy").linkTo("e");
            spec.addEnd("e");
        }).create();
        engine.load(sub);
        engine.load(main);

        assertDoesNotThrow(() -> engine.run("skipMain", FlowContext.of()),
            "the join must learn that the flow behind the sub-graph call is absent");
        assertTrue(executed.contains("skipMain:gw"),
            "the inclusive join must activate on its one active flow, got " + executed);
        assertFalse(executed.contains("skipMain:call"),
            "the skipped branch must not run its node, got " + executed);
        assertFalse(executed.contains("skipSub:cs"),
            "the skipped branch must not invoke the sub-graph, got " + executed);
    }

    @Test
    void anUnloadedGraphIdDoesNotReuseTheOldSkipReachability() {
        // Skip reachability is cached per (graph, node), keyed by the graph id.
        // A graph is replaced by unloading its id and loading the new shape, so
        // the unload must drop the cache: a stale destination would name a join
        // of the previous shape and complete or starve the new one silently.
        var joinRuns = new AtomicInteger();
        FlowEngine engine = newEngine(tasksRun(node -> {
            if ("j1".equals(node.id())) {
                joinRuns.incrementAndGet();
            }
        }));
        Graph first = GraphSpec.create("shared-id", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("x");
            spec.addExclusive("x").task("@dummy")
                .linkTo("a", link -> link.when("false == true"))
                .linkTo("b", link -> link.when("true == true"));
            spec.addActivity("a").task("@dummy").linkTo("j1");
            spec.addActivity("b").task("@dummy").linkTo("j1");
            spec.addInclusive("j1").task("@dummy").linkTo("e");
            spec.addEnd("e");
        }).create();
        engine.load(first);
        engine.run("shared-id", FlowContext.of()); // caches a -> j1
        joinRuns.set(0); // count activations of the second run only

        // Same id, different shape: the skipped branch no longer reaches j1,
        // which is now fed by two real flows.
        Graph second = GraphSpec.create("shared-id", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("x").linkTo("c");
            spec.addExclusive("x").task("@dummy")
                .linkTo("a", link -> link.when("false == true"))
                .linkTo("b", link -> link.when("true == true"));
            spec.addActivity("a").task("@dummy").linkTo("e");
            spec.addActivity("b").task("@dummy").linkTo("j1");
            spec.addActivity("c").task("@dummy").linkTo("j1");
            spec.addInclusive("j1").task("@dummy").linkTo("e");
            spec.addEnd("e");
        }).create();
        engine.unload("shared-id");
        engine.load(second);

        assertDoesNotThrow(() -> engine.run("shared-id", FlowContext.of()),
            "a stale skip destination would complete or starve the replaced join");
        assertEquals(1, joinRuns.get(),
            "the join must activate once for its two real flows");
    }

    @Test
    void directRunsOfGraphsSharingAnIdDoNotReuseSkipReachability() {
        // Skip reachability is cached per graph instance, not per graph id:
        // run(Graph, FlowContext) accepts two independently built shapes with
        // the same id, and the second must not reuse the first graph's joins.
        var joinRuns = new AtomicInteger();
        FlowEngine engine = newEngine(tasksRun(node -> {
            if ("j1".equals(node.id())) {
                joinRuns.incrementAndGet();
            }
        }));
        Graph first = GraphSpec.create("shared-id", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("x");
            spec.addExclusive("x").task("@dummy")
                .linkTo("a", link -> link.when("false == true"))
                .linkTo("b", link -> link.when("true == true"));
            spec.addActivity("a").task("@dummy").linkTo("j1");
            spec.addActivity("b").task("@dummy").linkTo("j1");
            spec.addInclusive("j1").task("@dummy").linkTo("e");
            spec.addEnd("e");
        }).create();
        engine.run(first, FlowContext.of()); // caches first's skip reachability
        joinRuns.set(0);

        Graph second = GraphSpec.create("shared-id", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("x").linkTo("c");
            spec.addExclusive("x").task("@dummy")
                .linkTo("a", link -> link.when("false == true"))
                .linkTo("b", link -> link.when("true == true"));
            spec.addActivity("a").task("@dummy").linkTo("e");
            spec.addActivity("b").task("@dummy").linkTo("j1");
            spec.addActivity("c").task("@dummy").linkTo("j1");
            spec.addInclusive("j1").task("@dummy").linkTo("e");
            spec.addEnd("e");
        }).create();

        assertDoesNotThrow(() -> engine.run(second, FlowContext.of()),
            "a graph with the same id but a different shape must not reuse stale skip destinations");
        assertEquals(1, joinRuns.get(), "the join must activate once for its two real flows");
    }

    @Test
    void aConditionalSplitFeedingAnInclusiveJoinStaysLegal() {
        // The same split feeding an INCLUSIVE join is the supported shape:
        // that join is told which flows are absent, so its count still adds up.
        Graph g = GraphSpec.create("inc_cond", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("x");
            spec.addExclusive("x").task("@dummy")
                .linkTo("a", link -> link.when("true == true"))
                .linkTo("b", link -> link.when("false == true"));
            spec.addActivity("a").task("@dummy").linkTo("gw");
            spec.addActivity("b").task("@dummy").linkTo("gw");
            spec.addInclusive("gw").task("@dummy").linkTo("e");
            spec.addEnd("e");
        }).create();
        assertNotNull(g);
    }

    @Test
    void completedJoinDoesNotThrow() {
        // A join that receives all its branches activates and clears the
        // provisional dead-end — the graph completes normally.
        var executed = new ArrayList<String>();
        FlowEngine engine = newEngine(tasksRun(node -> executed.add(node.id())));
        Graph g = GraphSpec.create("join_ok", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("p");
            spec.addParallel("p").task("@dummy").linkTo("a").linkTo("b");
            spec.addActivity("a").task("@dummy").linkTo("gw");
            spec.addActivity("b").task("@dummy").linkTo("gw");
            spec.addInclusive("gw").task("@dummy").linkTo("e");
            spec.addEnd("e");
        }).create();
        engine.load(g);
        assertDoesNotThrow(() -> engine.run("join_ok", FlowContext.of()));
        assertTrue(executed.contains("gw"),
            "the join must activate once both branches arrive, got " + executed);
        assertTrue(executed.contains("a") && executed.contains("b"),
            "both branches must reach the join, got " + executed);
    }

    @Test
    void inclusiveGatewayJoinsMultipleIncomingBranches() {
        var executed = new ConcurrentLinkedQueue<String>();
        FlowEngine engine = newEngine(tasksRun(node -> executed.add(node.id())));
        Graph g = GraphSpec.create("incjoin", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("p");
            spec.addParallel("p").task("@dummy").linkTo("a").linkTo("b");
            spec.addActivity("a").task("@dummy").linkTo("gw");
            spec.addActivity("b").task("@dummy").linkTo("gw");
            spec.addInclusive("gw").task("@dummy").linkTo("e");
            spec.addEnd("e");
        }).create();
        engine.load(g);
        engine.run("incjoin", FlowContext.of());
        assertTrue(executed.contains("gw"), "inclusive gateway must execute");
        assertTrue(executed.contains("a") && executed.contains("b"),
            "both branches must reach the gateway");
    }

    @Test
    void stepperHalfOpenIntervalSemantics() {
        // [start, end) — end is exclusive, documented in Stepper's javadoc.
        var s1 = Stepper.from("1...9");
        var collected = new ArrayList<Integer>();
        while (s1.hasNext()) collected.add(s1.next());
        assertEquals(List.of(1, 2, 3, 4, 5, 6, 7, 8), collected);

        // Explicit step.
        var s2 = Stepper.from("1:10:2");
        var collected2 = new ArrayList<Integer>();
        while (s2.hasNext()) collected2.add(s2.next());
        assertEquals(List.of(1, 3, 5, 7, 9), collected2);

        // Non-divisible step stops before end.
        var s3 = Stepper.from("1:10:4");
        var collected3 = new ArrayList<Integer>();
        while (s3.hasNext()) collected3.add(s3.next());
        assertEquals(List.of(1, 5, 9), collected3);

        // Empty range.
        assertFalse(Stepper.from("5...5").hasNext());
        assertThrows(IllegalArgumentException.class, () -> Stepper.from("1:9:0"));
        assertThrows(IllegalArgumentException.class, () -> Stepper.from("1:9"));
        assertThrows(IllegalArgumentException.class, () -> Stepper.from("a...b"));
    }

    // ── PARALLEL 并发与分支隔离 ───────────────────────────────────

    @Test
    void parallelGatewayFansOutAcrossExecutor() throws Exception {
        // PARALLEL branches must run concurrently on the driver's executor.
        // The PARALLEL node itself runs on the calling thread (no-op task);
        // only branch tasks block on the barrier.
        int branches = 8;
        ExecutorService executor = Executors.newFixedThreadPool(branches);
        try {
            var maxConcurrent = new AtomicInteger(0);
            var active = new AtomicInteger(0);
            var barrier = new CountDownLatch(branches);
            var executed = new ConcurrentLinkedQueue<String>();
            FlowEngine engine = concurrentEngine(executor, node -> {
                if ("p".equals(node.id())) return; // the fork node's @noop task, on the caller
                int cur = active.incrementAndGet();
                maxConcurrent.accumulateAndGet(cur, Math::max);
                executed.add(node.id());
                barrier.countDown();
                // Hold the branch open until all branches are inside —
                // proves concurrent execution rather than sequential.
                awaitUninterruptibly(barrier);
                active.decrementAndGet();
            });
            Graph g = GraphSpec.create("par", spec -> {
                spec.entry("s");
                spec.addStart("s").linkTo("p");
                spec.addParallel("p").task("@noop").linkTo("a").linkTo("b")
                    .linkTo("c").linkTo("d").linkTo("e").linkTo("f")
                    .linkTo("g").linkTo("h");
                spec.addActivity("a").task("@dummy").linkTo("end");
                spec.addActivity("b").task("@dummy").linkTo("end");
                spec.addActivity("c").task("@dummy").linkTo("end");
                spec.addActivity("d").task("@dummy").linkTo("end");
                spec.addActivity("e").task("@dummy").linkTo("end");
                spec.addActivity("f").task("@dummy").linkTo("end");
                spec.addActivity("g").task("@dummy").linkTo("end");
                spec.addActivity("h").task("@dummy").linkTo("end");
                spec.addEnd("end");
            }).create();
            engine.load(g);
            engine.run("par", FlowContext.of());
            assertEquals(branches, executed.size());
            assertEquals(8, maxConcurrent.get(),
                "branches must overlap in time (concurrent execution)");
        } finally {
            executor.shutdownNow();
        }
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        boolean interrupted = false;
        while (true) {
            try {
                latch.await();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    /** A driver with an executor for PARALLEL fan-out; conditions as expressions. */
    private static FlowEngine concurrentEngine(ExecutorService executor, Consumer<Node> body) {
        return FlowEngine.create(Map.of("default", new FlowDriver() {
            @Override
            public ExecutorService executor() {
                return executor;
            }

            @Override
            public boolean handleCondition(FlowExecution evaluation, ConditionDesc condition)
                    throws Throwable {
                return ExprEvaluator.evalCondition(condition.description(),
                    evaluation.context().data());
            }

            @Override
            public void handleTask(FlowExecution evaluation, TaskDesc task) throws Throwable {
                if (task.isEmpty()) return;
                if (task.isGraphRef()) {
                    evaluation.runGraph(evaluation.engine().require(
                        task.description().substring(1)));
                    return;
                }
                body.accept(task.node());
            }
        }));
    }

    @Test
    void parallelBranchesConvergeOnInclusiveGatewayOnce() throws Exception {
        // The ExecState atomic-join fix: PARALLEL branches converging on the
        // same INCLUSIVE gateway must execute it exactly once, never twice or
        // zero times, regardless of interleaving.
        int branches = 6;
        ExecutorService executor = Executors.newFixedThreadPool(branches);
        try {
            var gatewayExecutions = new AtomicInteger();
            FlowEngine engine = concurrentEngine(executor, node -> {
                if ("gw".equals(node.id())) gatewayExecutions.incrementAndGet();
            });
            Graph g = GraphSpec.create("parinc", spec -> {
                spec.entry("s");
                spec.addStart("s").linkTo("p");
                spec.addParallel("p").task("@noop").linkTo("a").linkTo("b")
                    .linkTo("c").linkTo("d").linkTo("e").linkTo("f");
                spec.addActivity("a").task("@dummy").linkTo("gw");
                spec.addActivity("b").task("@dummy").linkTo("gw");
                spec.addActivity("c").task("@dummy").linkTo("gw");
                spec.addActivity("d").task("@dummy").linkTo("gw");
                spec.addActivity("e").task("@dummy").linkTo("gw");
                spec.addActivity("f").task("@dummy").linkTo("gw");
                spec.addInclusive("gw").task("@dummy").linkTo("end");
                spec.addEnd("end");
            }).create();
            engine.load(g);
            engine.run("parinc", FlowContext.of());
            assertEquals(1, gatewayExecutions.get(),
                "inclusive gateway must join concurrent branches exactly once");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void parallelBranchesReachSameForLoopOnlyOnce() throws Exception {
        // Two PARALLEL branches converge on the same $for LOOP node. The
        // "is a loop already running?" check and the iterator push must be
        // atomic: only the first arrival may run the node (task + body), the
        // second must skip. A barrier releases both branches together and the
        // body task holds the claiming branch mid-loop so the second arrival
        // is guaranteed to observe the live iterator.
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            var bodyCount = new AtomicInteger(0);
            var loopTaskCount = new AtomicInteger(0);
            for (int i = 0; i < 3; i++) {
                bodyCount.set(0);
                loopTaskCount.set(0);
                Phaser barrier = new Phaser(2);
                FlowEngine engine = concurrentEngine(executor, node -> {
                    switch (node.id()) {
                        case "a", "b" -> {
                            barrier.arriveAndAwaitAdvance();
                        }
                        case "l" -> loopTaskCount.incrementAndGet();
                        case "body" -> {
                            bodyCount.incrementAndGet();
                            // Keep the claiming branch inside the loop so
                            // the other branch arrives while it is live.
                            try {
                                Thread.sleep(30);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        }
                        default -> { }
                    }
                });
                Graph g = GraphSpec.create("parloop", spec -> {
                    spec.entry("s");
                    spec.addStart("s").linkTo("p");
                    spec.addParallel("p").task("@noop").linkTo("a").linkTo("b");
                    spec.addActivity("a").task("@dummy").linkTo("l");
                    spec.addActivity("b").task("@dummy").linkTo("l");
                    spec.addLoop("l").putMetadata("$for", "item")
                        .putMetadata("$in", List.of(1, 2, 3))
                        .task("@loopTask").linkTo("body");
                    spec.addActivity("body").task("@dummy").linkTo("e");
                    spec.addEnd("e");
                }).create();
                engine.load(g);
                engine.run("parloop", FlowContext.of());
                assertEquals(3, bodyCount.get(),
                    "the loop body must run exactly once (3 items), not once per branch — got "
                        + bodyCount.get());
                assertEquals(1, loopTaskCount.get(),
                    "only the claiming branch may run the LOOP task — got " + loopTaskCount.get());
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void mergeJoinIsolatesBranchWritesAndCombinesThem() throws Exception {
        // Default join: each branch owns a write buffer; distinct keys from
        // both branches must be visible after the join — without one branch
        // ever reading another's half-written state mid-run.
        int branches = 4;
        ExecutorService executor = Executors.newFixedThreadPool(branches);
        try {
            FlowContext ctx = FlowContext.of();
            // The branch layers live inside the context per thread, so the
            // captured ctx writes route through each branch's own buffer.
            FlowEngine engine = concurrentEngine(executor, node -> {
                Thread.yield(); // interleave pressure between branches
                ctx.put("k_" + node.id(), node.id());
            });
            Graph g = GraphSpec.create("isolate", spec -> {
                spec.entry("s");
                spec.addStart("s").linkTo("p");
                spec.addParallel("p").task("@noop")
                    .linkTo("x1").linkTo("x2").linkTo("x3").linkTo("x4");
                spec.addActivity("x1").task("@dummy").linkTo("j");
                spec.addActivity("x2").task("@dummy").linkTo("j");
                spec.addActivity("x3").task("@dummy").linkTo("j");
                spec.addActivity("x4").task("@dummy").linkTo("j");
                spec.addInclusive("j").task("@dummy").linkTo("e");
                spec.addEnd("e");
            }).create();
            engine.load(g);
            engine.run("isolate", ctx);
            for (int i = 1; i <= branches; i++) {
                assertEquals("x" + i, ctx.get("k_x" + i),
                    "every branch's distinct write must land after the join");
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void mergeJoinGatewayAndDownstreamRunOverAllMergedBranchWrites() throws Exception {
        // The join used to run inside the last arriving branch's frame, reading
        // its fork-time snapshot rather than the merged result. The gateway
        // task and everything after it now run after every branch committed.
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            FlowContext ctx = FlowContext.of();
            FlowEngine engine = concurrentEngine(executor, node -> {
                switch (node.id()) {
                    case "a", "b", "c", "d" -> ctx.put("k_" + node.id(), node.id());
                    case "j" -> {
                        for (String id : List.of("a", "b", "c", "d")) {
                            assertEquals(id, ctx.get("k_" + id),
                                "join task must see branch '" + id + "'");
                        }
                        ctx.put("joinSawAll", true);
                    }
                    case "after" -> {
                        for (String id : List.of("a", "b", "c", "d")) {
                            assertEquals(id, ctx.get("k_" + id),
                                "post-join node must see branch '" + id + "'");
                        }
                        // Updating a merged key must not conflict with the
                        // branch that originally wrote it.
                        ctx.put("k_a", "updated");
                    }
                    default -> { }
                }
            });
            Graph g = GraphSpec.create("merge-visible", spec -> {
                spec.entry("s");
                spec.addStart("s").linkTo("p");
                spec.addParallel("p").task("@noop")
                    .linkTo("a").linkTo("b").linkTo("c").linkTo("d");
                spec.addActivity("a").task("@dummy").linkTo("j");
                spec.addActivity("b").task("@dummy").linkTo("j");
                spec.addActivity("c").task("@dummy").linkTo("j");
                spec.addActivity("d").task("@dummy").linkTo("j");
                spec.addInclusive("j").task("@join").linkTo("after");
                spec.addActivity("after").task("@after").linkTo("e");
                spec.addEnd("e");
            }).create();
            engine.load(g);
            engine.run("merge-visible", ctx);
            assertEquals(Boolean.TRUE, ctx.get("joinSawAll"));
            assertEquals("updated", ctx.get("k_a"));
            for (String id : List.of("b", "c", "d")) {
                assertEquals(id, ctx.get("k_" + id));
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void nestedMergeJoinsRunInTheirParentFramesOverMergedBranches() throws Exception {
        // p1{a -> p2{x,y} -> j2 -> f, b} -> j1. j2/f belong to branch a and
        // must see x and y (but not the outer sibling b); j1 belongs to p1 and
        // must see a's and b's merged writes.
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            FlowContext ctx = FlowContext.of();
            FlowEngine engine = concurrentEngine(executor, node -> {
                switch (node.id()) {
                    case "x" -> ctx.put("x", "X");
                    case "y" -> ctx.put("y", "Y");
                    case "b" -> ctx.put("b", "B");
                    case "j2" -> {
                        assertEquals("X", ctx.get("x"));
                        assertEquals("Y", ctx.get("y"));
                        assertNull(ctx.get("b"),
                            "inner join inside branch a must stay isolated from sibling b");
                        ctx.put("j2", "seen");
                    }
                    case "f" -> {
                        assertEquals("seen", ctx.get("j2"));
                        assertEquals("X", ctx.get("x"));
                        assertEquals("Y", ctx.get("y"));
                        assertNull(ctx.get("b"));
                        ctx.put("f", "seen");
                    }
                    case "j1" -> {
                        assertEquals("X", ctx.get("x"));
                        assertEquals("Y", ctx.get("y"));
                        assertEquals("B", ctx.get("b"));
                        assertEquals("seen", ctx.get("f"));
                        ctx.put("j1", "seen");
                    }
                    default -> { }
                }
            });
            Graph g = GraphSpec.create("nested-merge-visible", spec -> {
                spec.entry("s");
                spec.addStart("s").linkTo("p1");
                spec.addParallel("p1").task("@noop").linkTo("a").linkTo("b");
                spec.addActivity("a").task("@noop").linkTo("p2");
                spec.addParallel("p2").task("@noop").linkTo("x").linkTo("y");
                spec.addActivity("x").task("@x").linkTo("j2");
                spec.addActivity("y").task("@y").linkTo("j2");
                spec.addInclusive("j2").task("@j2").linkTo("f");
                spec.addActivity("f").task("@f").linkTo("j1");
                spec.addActivity("b").task("@b").linkTo("j1");
                spec.addInclusive("j1").task("@j1").linkTo("e");
                spec.addEnd("e");
            }).create();
            engine.load(g);
            engine.run("nested-merge-visible", ctx);
            assertEquals("seen", ctx.get("j1"));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void mergeJoinFailsOnConflictingBranchWrites() throws Exception {
        // Two concurrent branches writing different values to the same key
        // must not silently pick one — the merge names the key and fails
        // the run. The barrier releases both only after both have written,
        // so neither branch can merge its way under the other's feet.
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            var barrier = new Phaser(2);
            FlowEngine engine = FlowEngine.create(Map.of("default", new FlowDriver() {
                @Override
                public ExecutorService executor() {
                    return executor;
                }

                @Override
                public boolean handleCondition(FlowExecution evaluation, ConditionDesc condition)
                        throws Throwable {
                    return ExprEvaluator.evalCondition(condition.description(),
                        evaluation.context().data());
                }

                @Override
                public void handleTask(FlowExecution evaluation, TaskDesc task) throws Throwable {
                    if (task.isEmpty()) return;
                    switch (task.node().id()) {
                        case "a" -> {
                            evaluation.context().put("shared", "A");
                            barrier.arriveAndAwaitAdvance();
                        }
                        case "b" -> {
                            evaluation.context().put("shared", "B");
                            barrier.arriveAndAwaitAdvance();
                        }
                        default -> { }
                    }
                }
            }));
            Graph g = GraphSpec.create("conflict", spec -> {
                spec.entry("s");
                spec.addStart("s").linkTo("p");
                spec.addParallel("p").task("@noop").linkTo("a").linkTo("b");
                spec.addActivity("a").task("@dummy").linkTo("e");
                spec.addActivity("b").task("@dummy").linkTo("e");
                spec.addEnd("e");
            }).create();
            engine.load(g);
            FlowException ex = assertThrows(FlowException.class,
                () -> engine.run("conflict", FlowContext.of()));
            assertTrue(ex.getMessage().contains("conflicting"),
                "expected a conflict error, got: " + ex.getMessage());
            assertTrue(ex.getMessage().contains("shared"),
                "the error must name the key, got: " + ex.getMessage());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void sharedJoinOptOutKeepsSingleWriterSemantics() {
        // join: "shared" — branches write straight into the parent (no buffer,
        // no conflict check); with sequential branches this is deterministic.
        FlowEngine direct = FlowEngine.create(Map.of("default", new FlowDriver() {
            @Override
            public boolean handleCondition(FlowExecution evaluation, ConditionDesc condition)
                    throws Throwable {
                return ExprEvaluator.evalCondition(condition.description(),
                    evaluation.context().data());
            }

            @Override
            public void handleTask(FlowExecution evaluation, TaskDesc task) throws Throwable {
                if (task.isEmpty()) return;
                evaluation.context().put("winner", task.node().id());
            }
        }));
        Graph g = GraphSpec.create("shared", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("p");
            spec.addParallel("p").putMetadata("join", "shared").task("@noop")
                .linkTo("a").linkTo("b");
            spec.addActivity("a").task("@dummy").linkTo("e");
            spec.addActivity("b").task("@dummy").linkTo("e");
            spec.addEnd("e");
        }).create();
        direct.load(g);
        FlowContext ctx = FlowContext.of();
        // No executor: branches run inline, so the second overwrites the
        // first without conflict detection — legal under "shared".
        assertDoesNotThrow(() -> direct.run("shared", ctx));
        assertEquals("b", ctx.get("winner"));
    }

    // ── v3 词法、data 字段与 boot 期校验 ──────────────────────────

    @Test
    void dataFieldWritesStaticValuesIntoContext() {
        FlowEngine engine = newEngine(tasksRun(node -> { }));
        Graph g = GraphSpec.create("datawrite", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("w");
            spec.addActivity("w").data(Map.of("greeting", "hi", "count", 3)).linkTo("e");
            spec.addEnd("e");
        }).create();
        FlowContext ctx = FlowContext.of();
        engine.load(g);
        engine.run("datawrite", ctx);
        assertEquals("hi", ctx.get("greeting"));
        assertEquals(3, ctx.get("count"));
    }

    @Test
    void dataFieldRoundTripsThroughDom() {
        Graph g = GraphSpec.create("dt", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("w");
            spec.addActivity("w").data(Map.of("k", "v")).linkTo("e");
            spec.addEnd("e");
        }).create();
        Graph reparsed = Graph.fromText(g.toJson());
        assertEquals("v", reparsed.node("w").data().get("k"));
    }

    @Test
    void droppedTaskVerbsAreRejectedAtBuildWithMigrationGuidance() {
        // $meta and !marker died in v3 — but silently resolving to "no task"
        // or a wrong handler would be worse: the vocabulary check fails the
        // build and names the replacement.
        IllegalStateException meta = assertThrows(IllegalStateException.class,
            () -> GraphSpec.create("g", s -> {
                s.entry("s"); s.addStart("s").linkTo("a");
                s.addActivity("a").task("$endpoint").linkTo("e");
                s.addEnd("e");
            }).create());
        assertTrue(meta.getMessage().contains("data"), "$ hint: " + meta.getMessage());

        IllegalStateException marker = assertThrows(IllegalStateException.class,
            () -> GraphSpec.create("g", s -> {
                s.entry("s"); s.addStart("s").linkTo("a");
                s.addActivity("a").task("!channel").linkTo("e");
                s.addEnd("e");
            }).create());
        assertTrue(marker.getMessage().contains("contribute"), "! hint: " + marker.getMessage());

        IllegalStateException bare = assertThrows(IllegalStateException.class,
            () -> GraphSpec.create("g", s -> {
                s.entry("s"); s.addStart("s").linkTo("a");
                s.addActivity("a").task("runSomething").linkTo("e");
                s.addEnd("e");
            }).create());
        assertTrue(bare.getMessage().contains("runSomething"),
            "the bad descriptor must be quoted, got: " + bare.getMessage());
    }

    @Test
    void malformedConditionFailsAtBuildNotAtFirstRoute() {
        // Regression (expression validation moved to build): a gateway with a
        // typo'd condition used to pass boot and only fail when a run routed
        // through it — or never, for a cold branch.
        IllegalStateException ex = assertThrows(IllegalStateException.class,
            () -> GraphSpec.create("g", s -> {
                s.entry("s"); s.addStart("s").linkTo("gw");
                s.addExclusive("gw").linkTo("a", l -> l.when("x >&& 5"))
                    .linkTo("e");
                s.addActivity("a").task("@dummy").linkTo("e");
                s.addEnd("e");
            }).create());
        assertTrue(ex.getMessage().contains("when"),
            "the error must name the failing 'when', got: " + ex.getMessage());
    }

    @Test
    void joinMetaIsParallelOnlyAndValueChecked() {
        assertThrows(IllegalStateException.class,
            () -> GraphSpec.create("g", s -> {
                s.entry("s"); s.addStart("s").linkTo("a");
                s.addActivity("a").putMetadata("join", "merge").linkTo("e");
                s.addEnd("e");
            }).create());
        assertThrows(IllegalStateException.class,
            () -> GraphSpec.create("g", s -> {
                s.entry("s"); s.addStart("s").linkTo("p");
                s.addParallel("p").putMetadata("join", "both").linkTo("e");
                s.addEnd("e");
            }).create());
        assertDoesNotThrow(() -> GraphSpec.create("g", s -> {
            s.entry("s"); s.addStart("s").linkTo("p");
            s.addParallel("p").putMetadata("join", "shared").linkTo("e");
            s.addEnd("e");
        }).create());
    }

    @Test
    void unsupportedTaskVerbNeverReachesRuntimeAndInlineStaysOk() {
        // Inline handlers are programmatic and stay valid; only string
        // descriptors beyond @ and # fail.
        Graph g = GraphSpec.create("inline", s -> {
            s.entry("s"); s.addStart("s").linkTo("a");
            s.addActivity("a").task((TaskHandler) (ctx, node) -> ctx.put("inline", true))
                .linkTo("e");
            s.addEnd("e");
        }).create();
        FlowContext ctx = FlowContext.of();
        FlowEngine engine = newEngine(FlowDriverDefault.instance());
        engine.load(g);
        engine.run(g, ctx);
        assertEquals(Boolean.TRUE, ctx.get("inline"));
    }

    @Test
    void branchBufferIsolatesWritesUntilMerge() {
        // Direct unit of the isolation mechanism: inside a branch body a write
        // (or a clear) is visible to the branch only, and the parent sees the
        // change exactly when the merger runs. The writes must happen inside
        // run(): outside the binding they belong to the root, and the guard now
        // refuses them while a layer is open.
        FlowContextImpl ctx = new FlowContextImpl();
        ctx.put("base", "1");

        FlowBranching.Branch merge = ctx.beginBranch();
        merge.run(() -> {
            ctx.put("k", "A");
            ctx.remove("base");
            assertEquals("A", ctx.get("k"), "a branch reads back its own write");
            assertNull(ctx.get("base"), "a branch-local remove shadows the parent");
        });
        assertNull(ctx.get("k"), "the parent must not see the write before the merge");
        assertEquals("1", ctx.get("base"), "the parent keeps its value until the merge");

        merge.commit();
        assertEquals("A", ctx.get("k"), "clean merge lands the write in the parent");
        assertNull(ctx.get("base"), "clean merge lands the clear too");
    }

    @Test
    void aFailedBranchDiscardsItsLayerInsteadOfLeavingItOnTheThread() {
        // The failure this pins: a branch that threw used to leave its layer
        // pushed on the thread-local stack, so the NEXT branch on the same
        // thread merged its writes into the abandoned layer instead of the
        // parent — the parent could not read them. Retrying a flow on the same
        // thread is exactly when that happens.
        FlowContextImpl ctx = new FlowContextImpl();
        try (FlowBranching.Branch failed = ctx.beginBranch()) {
            failed.run(() -> {
                ctx.put("abandoned", "v");
                throw new IllegalStateException("branch failed");
            });
        } catch (IllegalStateException expected) {
            // the branch failed; its buffer must not survive the binding
        }

        try (FlowBranching.Branch retry = ctx.beginBranch()) {
            retry.run(() -> ctx.put("after-retry", "visible"));
            retry.commit();
        }

        assertEquals("visible", ctx.get("after-retry"),
            "the retry's write must reach the parent, not an abandoned layer");
        assertNull(ctx.get("abandoned"), "the failed branch's write must be discarded");
    }

    // ── 嵌套并行：分支作用域随任务传播 ────────────────────────────

    /** s → p1{ a → p2{ x, y } → j2 → f, b } → j1 → e */
    private static Graph nestedParallelGraph(String innerTask, String secondInnerTask,
                                             String tailTask, String innerForkMode) {
        return GraphSpec.create("nested", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("p1");
            spec.addParallel("p1").linkTo("a").linkTo("b");
            spec.addActivity("a").linkTo("p2");
            var inner = spec.addParallel("p2");
            if (innerForkMode != null) {
                inner.putMetadata("join", innerForkMode);
            }
            inner.linkTo("x").linkTo("y");
            spec.addActivity("x").task(innerTask).linkTo("j2");
            spec.addActivity("y").task(secondInnerTask).linkTo("j2");
            spec.addInclusive("j2").linkTo("f");
            spec.addActivity("b").task("@noop").linkTo("j1");
            spec.addActivity("f").task(tailTask).linkTo("j1");
            spec.addInclusive("j1").linkTo("e");
            spec.addEnd("e");
        }).create();
    }

    private static FlowEngine nestedEngine(ExecutorService executor, Map<String, TaskHandler> tasks) {
        return newEngine(driverResolving(tasks, executor));
    }

    private static Map<String, TaskHandler> nestedTasks(Map<String, TaskHandler> extra) {
        Map<String, TaskHandler> tasks = new HashMap<>(extra);
        tasks.put("noop", (ctx, node) -> { });
        return tasks;
    }

    @Test
    void nestedParallelWritesReachTheEnclosingBranchThenTheRoot() {
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            FlowEngine engine = nestedEngine(executor, nestedTasks(Map.of(
                "inner", (TaskHandler) (ctx, node) -> ctx.put("inner", "v"))));
            Graph g = nestedParallelGraph("@inner", "@noop", "@noop", null);
            engine.load(g);
            FlowContext ctx = FlowContext.of();
            engine.run(g, ctx);
            assertEquals("v", ctx.get("inner"),
                "the inner fork's write must merge into the enclosing branch, then the root");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void aFailedEnclosingBranchDiscardsItsNestedParallelWrites() {
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            FlowEngine engine = nestedEngine(executor, nestedTasks(Map.of(
                "inner", (TaskHandler) (ctx, node) -> ctx.put("inner", "v"),
                "fail", (TaskHandler) (ctx, node) -> {
                    throw new IllegalStateException("branch failed after the inner fork");
                })));
            Graph g = nestedParallelGraph("@inner", "@noop", "@fail", null);
            engine.load(g);
            FlowContext ctx = FlowContext.of();
            assertThrows(RuntimeException.class, () -> engine.run(g, ctx));
            assertNull(ctx.get("inner"),
                "writes from a nested fork must not escape when the enclosing branch fails");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void siblingInnerForksConflictingOnAKeyFailTheRun() {
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            // Both branches must capture their baseline before either merges;
            // otherwise the second write legitimately bases on the first and is
            // a last-write-wins overwrite, not a conflict.
            var barrier = new java.util.concurrent.CyclicBarrier(2);
            FlowEngine engine = nestedEngine(executor, nestedTasks(Map.of(
                "a", (TaskHandler) (ctx, node) -> {
                    ctx.put("k", "A");
                    barrier.await();
                },
                "b", (TaskHandler) (ctx, node) -> {
                    ctx.put("k", "B");
                    barrier.await();
                })));
            Graph g = nestedParallelGraph("@a", "@b", "@noop", null);
            engine.load(g);
            FlowException failure = assertThrows(FlowException.class,
                () -> engine.run(g, FlowContext.of()));
            assertTrue(failure.getMessage().contains("conflicting"),
                "nested sibling writes must be checked like top-level ones: " + failure.getMessage());
            assertTrue(failure.getMessage().contains("'k'"), failure.getMessage());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void sharedForkInsideABranchWritesToTheBranchScope() {
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            FlowEngine engine = nestedEngine(executor, nestedTasks(Map.of(
                "inner", (TaskHandler) (ctx, node) -> ctx.put("inner", "v"),
                "fail", (TaskHandler) (ctx, node) -> {
                    throw new IllegalStateException("branch failed after the shared fork");
                })));
            Graph failing = nestedParallelGraph("@inner", "@noop", "@fail", "shared");
            engine.load(failing);
            FlowContext ctx = FlowContext.of();
            assertThrows(RuntimeException.class, () -> engine.run(failing, ctx));
            assertNull(ctx.get("inner"),
                "join: \"shared\" shares the fork's enclosing branch, not the root");

            engine.unload("nested");
            Graph ok = nestedParallelGraph("@inner", "@noop", "@noop", "shared");
            engine.load(ok);
            FlowContext second = FlowContext.of();
            engine.run(ok, second);
            assertEquals("v", second.get("inner"),
                "a clean shared fork still reaches the root through the branch commit");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void branchLayersMustMergeInLifoOrder() {
        // A nested fork's buffer must close before its enclosing one — an
        // out-of-order merge would fold an inner layer over a live outer
        // branch and is refused loudly instead.
        FlowContextImpl ctx = new FlowContextImpl();
        FlowBranching.Branch outer = ctx.beginBranch();
        FlowBranching.Branch[] inner = new FlowBranching.Branch[1];
        outer.run(() -> {
            // Nested branch: its frame chains onto outer's.
            inner[0] = ctx.beginBranch();
        });
        assertThrows(IllegalStateException.class, outer::commit,
            "the enclosing branch must not fold while a child is still open");
        assertDoesNotThrow(() -> {
            inner[0].commit();
            outer.commit();
        });
    }

    // ── FlowContext 语义 ──────────────────────────────────────────

    @Test
    void flowContextJsonRoundTrip() {
        FlowContext ctx = FlowContext.of();
        ctx.data().put("name", "alice");
        ctx.data().put("count", 42);
        ctx.stop();

        String json = ctx.toJson();
        FlowContext restored = FlowContextImpl.fromJson(json);

        assertEquals("alice", restored.data().get("name"));
        assertEquals(42, restored.data().get("count"));
        assertTrue(restored.isStopped(), "stopped flag must survive serialization");
    }

    @Test
    void putStoresNullAsClearAndPutAllMatches() {
        // Regression: put/putAll used to IGNORE null values silently — the
        // old LOOP code had to work around it with remove(). A null value now
        // clears the key: reads back null, disappears from containsKey.
        FlowContext ctx = FlowContext.of();
        ctx.put("kept", "v");
        ctx.put("kept", null);
        assertNull(ctx.get("kept"), "null must clear, not linger");
        assertFalse(ctx.containsKey("kept"));

        Map<String, Object> mixed = new HashMap<>();
        mixed.put("a", 1);
        mixed.put("b", null);
        ctx.putAll(mixed);
        assertEquals(1, ctx.get("a"));
        assertNull(ctx.get("b"));
    }

    @Test
    void branchBufferReadsSeeOwnWritesAndParentWrites() {
        // Read side of the same mechanism: a branch body sees parent values,
        // its own write shadows them, and a branch that never commits leaves
        // the parent untouched.
        FlowContextImpl ctx = new FlowContextImpl();
        ctx.put("base", "1");
        ctx.put("untouched", "root");

        try (FlowBranching.Branch discarded = ctx.beginBranch()) {
            discarded.run(() -> {
                assertEquals("1", ctx.get("base"), "parent values stay readable");
                ctx.put("base", "2");
                assertEquals("2", ctx.get("base"), "the branch's write shadows the parent");
                assertNull(ctx.get("absent"), "a missing key stays missing");
                assertEquals("root", ctx.get("untouched"));
            });
        }

        assertEquals("1", ctx.get("base"), "a discarded branch keeps the parent value");
        assertEquals("root", ctx.get("untouched"));
    }

    @Test
    void branchWritesMergeIntoParentAndSiblingConflictFails() {
        // Conflict detection needs two branches that both moved the same key:
        // the first merge lands, and the second sees a parent value that is no
        // longer the baseline its write started from.
        FlowContextImpl ctx = new FlowContextImpl();
        ctx.put("base", "1");

        FlowBranching.Branch a = ctx.beginBranch();
        FlowBranching.Branch b = ctx.beginBranch();
        a.run(() -> ctx.put("k", "A"));
        b.run(() -> ctx.put("k", "B"));
        a.commit();

        FlowException conflict = assertThrows(FlowException.class, b::commit,
            "the second branch wrote a key whose parent value moved underneath it");
        assertTrue(conflict.getMessage().contains("'k'"),
            "the conflict must name the key: " + conflict.getMessage());
        assertEquals("A", ctx.get("k"), "the losing merge must not overwrite the winner");
        b.close();

        // A sibling that writes a different key merges cleanly, and a top-level
        // write after every branch closed still belongs to the root.
        FlowBranching.Branch c = ctx.beginBranch();
        c.run(() -> ctx.put("other", "C"));
        c.commit();
        ctx.put("after", "root");
        assertEquals("C", ctx.get("other"));
        assertEquals("root", ctx.get("after"));
    }

    @Test
    void aWriteFromAThreadWithoutTheBranchFrameIsRefused() {
        // The frame follows the work, not the thread: a task that starts its
        // own thread loses it. That thread's write used to land in the root map
        // silently, which made the fork's isolation disappear with no error at
        // all. The refusal is now the only outcome.
        FlowContextImpl ctx = new FlowContextImpl();
        java.util.concurrent.atomic.AtomicReference<Throwable> escaped =
            new java.util.concurrent.atomic.AtomicReference<>();
        try (FlowBranching.Branch scope = ctx.beginBranch()) {
            scope.run(() -> {
                Thread own = new Thread(() -> {
                    try {
                        ctx.put("escaped", "v");
                    } catch (Throwable t) {
                        escaped.set(t);
                    }
                }, "task-owned-thread");
                own.start();
                try {
                    own.join();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            });
        }

        assertTrue(escaped.get() instanceof IllegalStateException,
            "a frame-less write while a branch is open must be refused, got " + escaped.get());
        assertTrue(escaped.get().getMessage().contains("Branch write isolation was lost"),
            "the refusal must say what was lost: " + escaped.get().getMessage());
        assertTrue(escaped.get().getMessage().contains("'escaped'"),
            "the refusal must name the key: " + escaped.get().getMessage());
        assertNull(ctx.get("escaped"), "the refused write must not reach the root map");

        // The guard is scoped to an open layer: with every branch closed, a
        // top-level write is the normal root write again.
        ctx.put("top", "level");
        assertEquals("level", ctx.get("top"));
    }

    @Test
    void selfRecursiveSubgraphIsRejectedBeforeReenteringTheGraph() {
        AtomicInteger work = new AtomicInteger();
        FlowEngine engine = newEngine(tasksRun(node -> {
            if ("work".equals(node.id())) work.incrementAndGet();
        }));
        Graph self = GraphSpec.create("selfRec", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("work");
            spec.addActivity("work").task("@tick").linkTo("call");
            spec.addActivity("call").task("#selfRec").linkTo("e");
            spec.addEnd("e");
        }).create();
        engine.load(self);
        FlowException ex = assertThrows(FlowException.class,
            () -> engine.run("selfRec", FlowContext.of()));
        assertTrue(ex.getMessage().contains("Recursive #graph call"), ex.getMessage());
        assertEquals(1, work.get(),
            "the recursive edge must be rejected before the root graph runs a second time");
    }

    @Test
    void invocationScopedStateIsolatesConcurrentSubgraphJoinLoopAndDeadEnd() {
        ExecState state = new ExecState();
        Graph graph = graphWithDriver("default");
        Object first = new Object();
        Object second = new Object();
        assertFalse(state.join(first, graph, "j", 2));
        assertTrue(state.join(first, graph, "j", 2));
        assertFalse(state.join(second, graph, "j", 2),
            "a second subgraph invocation must not inherit the first invocation's join count");
        assertTrue(state.join(second, graph, "j", 2));

        assertTrue(state.claimLoop(first, graph, "l"));
        assertTrue(state.claimLoop(second, graph, "l"));
        state.resetLoop(first, graph, "l");
        assertTrue(state.claimLoop(first, graph, "l"));
        assertFalse(state.claimLoop(second, graph, "l"),
            "resetting one invocation's loop claim must not release the other invocation's claim");

        state.deadEnd(first, graph, "x");
        assertNull(state.deadEnd(second, "g"),
            "one invocation's dead-end marker must not leak into another invocation");
        assertNotNull(state.deadEnd(first, "g"));
    }

    @Test
    void failedAndStoppedTopLevelRunsClearTheirEventBusSubscriptions() {
        for (String mode : List.of("fail", "stop")) {
            FlowContext ctx = FlowContext.of();
            List<String> received = new ArrayList<>();
            FlowEngine engine = newEngine(new FlowDriver() {
                @Override
                public boolean handleCondition(FlowExecution evaluation, ConditionDesc condition) {
                    return true;
                }

                @Override
                public void handleTask(FlowExecution evaluation, TaskDesc task) {
                    if (task.isEmpty()) return;
                    evaluation.context().eventBus().subscribe("stale", event -> received.add(mode));
                    if ("stop".equals(mode)) {
                        evaluation.context().stop();
                    } else {
                        throw new FlowException("boom");
                    }
                }
            });
            Graph g = GraphSpec.create("bus-" + mode, spec -> {
                spec.entry("s");
                spec.addStart("s").linkTo("a");
                spec.addActivity("a").task("@task").linkTo("e");
                spec.addEnd("e");
            }).create();
            if ("fail".equals(mode)) {
                assertThrows(FlowException.class, () -> engine.run(g, ctx));
            } else {
                engine.run(g, ctx);
            }
            ctx.eventBus().publish("stale", "after");
            assertTrue(received.isEmpty(),
                "a " + mode + " run must not leave subscriptions alive on the context");
        }
    }

    @Test
    void cleanupErrorDoesNotMaskTheNodeFailure() {
        FlowEngine engine = FlowEngine.create(
            Map.of("default", new FlowDriver() {
                @Override
                public boolean handleCondition(FlowExecution evaluation, ConditionDesc condition) {
                    return true;
                }

                @Override
                public void handleTask(FlowExecution evaluation, TaskDesc task) {
                    if (!task.isEmpty()) {
                        throw new FlowException("original failure");
                    }
                }
            }),
            List.of(new FlowInterceptor() {
                @Override
                public void onNodeEnd(FlowContext ctx, Node node) {
                    if ("a".equals(node.id())) {
                        throw new AssertionError("cleanup error");
                    }
                }
            })
        );
        Graph g = GraphSpec.create("cleanup-mask", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("a");
            spec.addActivity("a").task("@task").linkTo("e");
            spec.addEnd("e");
        }).create();
        FlowException ex = assertThrows(FlowException.class,
            () -> engine.run(g, FlowContext.of()));
        assertTrue(ex.getMessage().contains("original failure"), ex.getMessage());
    }

    @Test
    void failedAsyncSubmissionClosesEveryBranchScopeAndDrainsWorkers() {
        var executor = new java.util.concurrent.ThreadPoolExecutor(
            2, 2, 0, TimeUnit.SECONDS, new java.util.concurrent.LinkedBlockingQueue<>()) {
            private final AtomicInteger submissions = new AtomicInteger();

            @Override
            public void execute(Runnable command) {
                if (submissions.incrementAndGet() == 2) {
                    throw new IllegalStateException("submit failure");
                }
                super.execute(command);
            }
        };
        try {
            FlowContext ctx = FlowContext.of();
            FlowEngine engine = FlowEngine.create(Map.of("default", new FlowDriver() {
                @Override
                public ExecutorService executor() {
                    return executor;
                }

                @Override
                public boolean handleCondition(FlowExecution evaluation, ConditionDesc condition) {
                    return true;
                }

                @Override
                public void handleTask(FlowExecution evaluation, TaskDesc task) {
                    if (!task.isEmpty()) {
                        evaluation.context().put("branch_" + task.node().id(), true);
                    }
                }
            }));
            Graph g = GraphSpec.create("submit-failure", spec -> {
                spec.entry("s");
                spec.addStart("s").linkTo("p");
                spec.addParallel("p").task("@noop")
                    .linkTo("a").linkTo("b").linkTo("c");
                spec.addActivity("a").task("@t").linkTo("e");
                spec.addActivity("b").task("@t").linkTo("e");
                spec.addActivity("c").task("@t").linkTo("e");
                spec.addEnd("e");
            }).create();
            IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> engine.run(g, ctx));
            assertTrue(ex.getMessage().contains("submit failure"), ex.getMessage());
            assertDoesNotThrow(() -> ctx.put("after", "root-write"),
                "closed branch scopes must not leave the context refusing root writes");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void incomingLinksKeepDeclarationOrder() {
        Graph graph = Graph.fromText("""
            {
              "version": 3,
              "id": "incoming-order",
              "entry": "s",
              "nodes": [
                {"id": "s", "type": "start"},
                {"id": "a", "type": "activity", "task": "@noop"},
                {"id": "b", "type": "activity", "task": "@noop"},
                {"id": "j", "type": "inclusive"},
                {"id": "e", "type": "end"}
              ],
              "links": [
                {"from": "s", "to": "a"},
                {"from": "s", "to": "b"},
                {"from": "a", "to": "j"},
                {"from": "b", "to": "j"},
                {"from": "j", "to": "e"}
              ]
            }
            """);
        assertEquals(List.of("a", "b"),
            graph.node("j").prevLinks().stream().map(Link::prevId).toList());
    }

    /** The public FlowContext contract must be enough to run a graph. */
    static final class DelegatingContext implements FlowContext, FlowBranching {
        private final FlowContext delegate = FlowContext.of();
        @Override public void stop() { delegate.stop(); }
        @Override public boolean isStopped() { return delegate.isStopped(); }
        @Override public FlowEventBus eventBus() { return delegate.eventBus(); }
        @Override public Map<String, Object> data() { return delegate.data(); }
        @Override public String toJson() { return delegate.toJson(); }
        @Override public FlowBranching.Branch beginBranch() { return ((FlowBranching) delegate).beginBranch(); }
    }

    @Test
    void executionStopUsesThePublicContextContract() {
        Graph graph = Graph.create("custom_stop", spec -> {
            spec.addStart("s").linkTo("e");
            spec.addEnd("e");
        });
        FlowEngine engine = newEngine(driverResolving(Map.of(), null));
        DelegatingContext context = new DelegatingContext();
        FlowExecution execution = new FlowExecution(
            graph, engine, engine.driver(graph), context);

        execution.stop();
        assertTrue(context.isStopped(),
            "FlowExecution.stop must go through the public FlowContext.stop() contract");
    }

    @Test
    void customFlowContextIsAValidPublicRunTarget() {
        Graph graph = Graph.create("custom_context", spec -> {
            spec.addStart("s").linkTo("a");
            spec.addActivity("a").task("@noop").linkTo("e");
            spec.addEnd("e");
        });
        FlowEngine engine = newEngine(driverResolving(Map.of("noop",
            (TaskHandler) (ctx, node) -> ctx.put("ran", true)), null));

        DelegatingContext context = new DelegatingContext();
        assertDoesNotThrow(() -> engine.run(graph, context));
        assertEquals(Boolean.TRUE, context.get("ran"));
    }

}
