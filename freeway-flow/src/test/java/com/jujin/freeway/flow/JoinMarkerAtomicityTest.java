package com.jujin.freeway.flow;

import java.util.ArrayList;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The join decision and the provisional dead-end marker must move as one step.
 *
 * <p>Six branches converging on an INCLUSIVE gateway failed intermittently:
 * {@code FlowException: dead end at node 'gw'} — on a graph that had in fact
 * run to completion. The gateway activated, its successor executed, and the
 * run still reported a dead end.
 *
 * <p>The cause is that the counter and the marker are two structures updated
 * without a common step. A branch that incremented the counter to 5 and was
 * descheduled before writing its provisional marker can resume
 * <em>after</em> the sixth branch incremented to 6, cleared the marker and
 * activated the gateway — writing a stale marker onto a join that had already
 * completed. The end-of-run check then reports the dead end, and its message
 * ("a join gateway never received all its incoming branches") describes a lost
 * branch rather than a bookkeeping order.
 *
 * <p>Repeated rounds because the window is narrow — one interleaving in
 * thousands, which is why it survived as a rare failure instead of a constant
 * one.
 */
class JoinMarkerAtomicityTest {

    private static final int BRANCHES = 6;
    private static final int ROUNDS = 400;

    @Test
    void concurrentBranchesNeverLeaveAStaleDeadEndOnAJoinThatRan() {
        ExecutorService executor = Executors.newFixedThreadPool(BRANCHES);
        try {
            for (int round = 0; round < ROUNDS; round++) {
                AtomicInteger gatewayRuns = new AtomicInteger();
                FlowEngine engine = engine(executor, node -> {
                    if ("gw".equals(node.id())) {
                        gatewayRuns.incrementAndGet();
                    }
                });
                engine.load(graph());
                // Before the fix this throws on some rounds:
                // "dead end at node 'gw' in graph 'parinc'".
                engine.run("parinc", FlowContext.of());
                assertEquals(1, gatewayRuns.get(),
                    "the inclusive gateway must run exactly once, round " + round);
            }
        } finally {
            executor.shutdownNow();
        }
    }

    /**
     * A LOOP without {@code $for} is not a loop for this check — and for the
     * engine either: {@code loopRun} treats it as a plain activity gateway and
     * fans out once, so nothing downstream arrives repeatedly.
     *
     * <p>This is the case the check's first version got wrong in the most
     * damaging direction: it walked every {@code NodeType.LOOP} regardless of
     * {@code $for}, so a graph that used a LOOP as a gateway — a shape the class
     * javadoc explicitly allows — was refused at load while running perfectly
     * well. The judgement is now {@code iterates(node)}, shared with
     * {@code loopRun}, and this is what pins that.
     *
     * <p>The graph is deliberately identical to the rejected one below except
     * that {@code l} has no {@code $for}: same shape, opposite verdict, which is
     * the whole claim.
     */
    @Test
    void aLoopWithoutForIsAGatewaySoItsBranchesShareOneDomain() {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            AtomicInteger joinRuns = new AtomicInteger();
            FlowEngine engine = engine(executor, node -> {
                if ("j".equals(node.id())) {
                    joinRuns.incrementAndGet();
                }
            });
            Graph graph = GraphSpec.create("gatewayshaped", spec -> {
                spec.entry("s");
                spec.addStart("s").linkTo("fork");
                var fork = spec.addParallel("fork").task("@noop");
                fork.linkTo("l");
                fork.linkTo("q");
                spec.addLoop("l").task("@dummy").linkTo("x");   // no $for: a gateway
                spec.addActivity("x").task("@dummy").linkTo("j");
                spec.addActivity("q").task("@dummy").linkTo("j");
                spec.addInclusive("j").task("@dummy").linkTo("e");
                spec.addEnd("e");
            }).create();

            assertDoesNotThrow(() -> engine.load(graph),
                "a LOOP without $for fans out once, so both branches arrive once "
                    + "and the join is countable");
            engine.run("gatewayshaped", FlowContext.of());

            assertEquals(1, joinRuns.get(),
                "one arrival from each branch, so the join fires exactly once");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void aJoinWithBranchesInsideAndOutsideALoopIsRefusedWhenBuilt() {
        // The verdict belongs to the graph, not to one entry point: the graph
        // cannot be constructed at all, so load/eval can never receive it.
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
            JoinMarkerAtomicityTest::loopWithExternalIncomingJoin);

        assertTrue(ex.getMessage().contains("Join 'j'"), ex.getMessage());
        assertTrue(ex.getMessage().contains("iteration domains"), ex.getMessage());
        assertTrue(ex.getMessage().contains("'q' runs once"), ex.getMessage());
        assertTrue(ex.getMessage().contains("loopjoin"), ex.getMessage());
    }

    /**
     * A join fed directly by the LOOP node is countable, and a check that
     * refuses it would be refusing a graph the engine runs perfectly.
     *
     * <p>{@code loopRun} walks the loop's matching successors once per item, so
     * the loop's own outgoing edge arrives once per iteration — exactly like a
     * node deeper in its body. Attributing a branch to the loop that repeats it
     * therefore has to place the LOOP node <em>in its own domain</em>; treating
     * it as "outside" made this load-time rejection while eval succeeded.
     */
    @Test
    void aJoinFedByTheLoopNodeItselfIsAccepted() {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            AtomicInteger joinRuns = new AtomicInteger();
            FlowEngine engine = engine(executor, node -> {
                if ("j".equals(node.id())) {
                    joinRuns.incrementAndGet();
                }
            });
            Graph graph = GraphSpec.create("loopfeedsjoin", spec -> {
                spec.entry("s");
                spec.addStart("s").linkTo("l");
                spec.addLoop("l").putMetadata("$for", "item").putMetadata("$in", List.of(1, 2, 3))
                    .task("@dummy").linkTo("a").linkTo("j");
                spec.addActivity("a").task("@dummy").linkTo("j");
                spec.addInclusive("j").task("@dummy").linkTo("e");
                spec.addEnd("e");
            }).create();

            engine.load(graph);
            engine.run("loopfeedsjoin", FlowContext.of());

            assertEquals(3, joinRuns.get(),
                "one arrival from the loop and one from 'a' per iteration, so "
                    + "the join fires once per item — 3 items, 3 activations");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void deeplyNestedLoopsDoNotMakeJoinDomainValidationCubic() {
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> deepLoopChain(600),
            "join domain validation must reuse each node's loop ancestors instead of "
                + "walking them again for every ancestor pair");
    }

    /** A chain of nested iterating loops feeding two branches of one join. */
    private static Graph deepLoopChain(int depth) {
        return GraphSpec.create("nesteddomains", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("l0");
            for (int i = 0; i < depth; i++) {
                var loop = spec.addLoop("l" + i)
                    .putMetadata("$for", "i")
                    .putMetadata("$in", List.of(1))
                    .task("@dummy");
                loop.linkTo(i + 1 < depth ? "l" + (i + 1) : "fork");
            }
            var fork = spec.addParallel("fork").task("@noop");
            fork.linkTo("a");
            fork.linkTo("b");
            spec.addActivity("a").task("@dummy").linkTo("j");
            spec.addActivity("b").task("@dummy").linkTo("j");
            spec.addInclusive("j").task("@dummy").linkTo("e");
            spec.addEnd("e");
        }).create();
    }

    /**
     * Nested loops must not make the load-time verdict depend on declaration
     * order. A join whose branches live at different nesting levels — the
     * inner loop repeats one side per inner iteration while the outer sibling
     * arrives once — is outside the supported model and refused whichever
     * order the two loops are declared in.
     */
    @Test
    void nestedLoopDeclarationOrderDoesNotChangeTheLoadVerdict() {
        for (String order : List.of("outerFirst", "innerFirst")) {
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> nestedLoops(order),
                "the graph must be refused identically whichever order its two "
                    + "loops are declared in: " + order);
            assertTrue(ex.getMessage().contains("iteration domains"), ex.getMessage());
        }
    }

    /**
     * A join wholly inside one inner loop is still one countable domain: both
     * branches are repeated by the same outer/inner chain, and each inner
     * iteration delivers both arrivals once.
     */
    @Test
    void joinWhollyInsideInnerLoopRunsOncePerInnerIteration() {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            AtomicInteger joinRuns = new AtomicInteger();
            FlowEngine engine = engine(executor, node -> {
                if ("j".equals(node.id())) {
                    joinRuns.incrementAndGet();
                }
            });
            Graph graph = GraphSpec.create("nestedinnerjoin", spec -> {
                spec.entry("s");
                spec.addStart("s").linkTo("outer");
                spec.addLoop("outer").putMetadata("$for", "i")
                    .putMetadata("$in", List.of(1, 2)).task("@dummy").linkTo("inner");
                spec.addLoop("inner").putMetadata("$for", "k")
                    .putMetadata("$in", List.of(10, 20)).task("@dummy").linkTo("fork");
                var fork = spec.addParallel("fork").task("@noop");
                fork.linkTo("a");
                fork.linkTo("b");
                spec.addActivity("a").task("@dummy").linkTo("j");
                spec.addActivity("b").task("@dummy").linkTo("j");
                spec.addInclusive("j").task("@dummy").linkTo("e");
                spec.addEnd("e");
            }).create();

            engine.load(graph);
            engine.run("nestedinnerjoin", FlowContext.of());
            assertEquals(4, joinRuns.get(),
                "two outer iterations x two inner iterations, one activation each");
        } finally {
            executor.shutdownNow();
        }
    }

    private static Graph nestedLoops(String order) {
        return GraphSpec.create("nested" + order, spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("outer");
            if ("innerFirst".equals(order)) {
                spec.addLoop("inner").putMetadata("$for", "k").putMetadata("$in", List.of(7))
                    .task("@dummy").linkTo("a");
                spec.addLoop("outer").putMetadata("$for", "i").putMetadata("$in", List.of(1, 2))
                    .task("@dummy").linkTo("fork");
            } else {
                spec.addLoop("outer").putMetadata("$for", "i").putMetadata("$in", List.of(1, 2))
                    .task("@dummy").linkTo("fork");
                spec.addLoop("inner").putMetadata("$for", "k").putMetadata("$in", List.of(7))
                    .task("@dummy").linkTo("a");
            }
            var fork = spec.addParallel("fork").task("@noop");
            fork.linkTo("inner");
            fork.linkTo("b");
            spec.addActivity("a").task("@dummy").linkTo("j");
            spec.addActivity("b").task("@dummy").linkTo("j");
            spec.addInclusive("j").task("@dummy").linkTo("e");
            spec.addEnd("e");
        }).create();
    }

    /**
     * Two loops that do not enclose one another: each repeats only its own body,
     * so the join's arrival count lines up with neither.
     */
    @Test
    void twoIndependentLoopsFeedingOneJoinIsRejected() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
            JoinMarkerAtomicityTest::twoIndependentLoops);
        assertTrue(ex.getMessage().contains("iteration domains"), ex.getMessage());
        assertTrue(ex.getMessage().contains("'a' repeats per iteration"), ex.getMessage());
    }

    private static Graph twoIndependentLoops() {
        return GraphSpec.create("twoloops", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("fork");
            var fork = spec.addParallel("fork").task("@noop");
            fork.linkTo("l1");
            fork.linkTo("l2");
            spec.addLoop("l1").putMetadata("$for", "i").putMetadata("$in", List.of(1, 2))
                .task("@dummy").linkTo("a");
            spec.addLoop("l2").putMetadata("$for", "j").putMetadata("$in", List.of(3, 4))
                .task("@dummy").linkTo("b");
            spec.addActivity("a").task("@dummy").linkTo("j");
            spec.addActivity("b").task("@dummy").linkTo("j");
            spec.addInclusive("j").task("@dummy").linkTo("e");
            spec.addEnd("e");
        }).create();
    }

    /**
     * Sibling loops whose bodies overlap: {@code a} is repeated by both, so no
     * single domain describes it and the join cannot be counted — whichever loop
     * the document happens to declare first.
     *
     * <p>This is the shape that used to slip through when a loop's claim on a
     * node was awarded to the first loop examined: declaring {@code l2} first let
     * it claim {@code a}, both of {@code j}'s branches then read as {@code l2},
     * and an uncountable graph loaded. The verdict has to be a property of the
     * graph, so both declaration orders are asserted, and both must refuse.
     */
    @Test
    void siblingLoopsSharingANodeAreRejectedWhicheverOrderTheyAreDeclared() {
        for (String first : List.of("l1", "l2")) {
            String second = "l1".equals(first) ? "l2" : "l1";
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> sharedDownstreamLoopBodies(first, second),
                "declaring '" + first + "' first must not let an uncountable "
                    + "join be built");
            assertTrue(ex.getMessage().contains("iteration domains"), ex.getMessage());
            assertTrue(ex.getMessage().contains("'a' repeats per iteration"),
                "must name the shared node: " + ex.getMessage());
        }
    }

    private static Graph sharedDownstreamLoopBodies(String first, String second) {
        return GraphSpec.create("sharedbody", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("fork");
            var fork = spec.addParallel("fork").task("@noop");
            fork.linkTo("l1");
            fork.linkTo("l2");
            for (String loop : List.of(first, second)) {
                if ("l1".equals(loop)) {
                    spec.addLoop("l1").putMetadata("$for", "i").putMetadata("$in", List.of(1, 2))
                        .task("@dummy").linkTo("a");
                } else {
                    spec.addLoop("l2").putMetadata("$for", "j").putMetadata("$in", List.of(3, 4))
                        .task("@dummy").linkTo("a").linkTo("b");
                }
            }
            spec.addActivity("a").task("@dummy").linkTo("j");
            spec.addActivity("b").task("@dummy").linkTo("j");
            spec.addInclusive("j").task("@dummy").linkTo("e");
            spec.addEnd("e");
        }).create();
    }

    @Test
    void aJoinWhoseBranchesAreAllInsideTheLoopIsAccepted() {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            AtomicInteger joinRuns = new AtomicInteger();
            FlowEngine engine = engine(executor, node -> {
                if ("j".equals(node.id())) {
                    joinRuns.incrementAndGet();
                }
            });
            engine.load(joinInsideLoopBody());
            engine.run("loopjoinok", FlowContext.of());

            // The count matters as much as the absence of a load-time throw:
            // "accepted" alone would still pass if the join never activated.
            assertEquals(2, joinRuns.get(),
                "both branches are in the body, so each iteration delivers the two "
                    + "arrivals the join waits for — once per iteration");
        } finally {
            executor.shutdownNow();
        }
    }

    private static Graph loopWithExternalIncomingJoin() {
        return GraphSpec.create("loopjoin", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("p");
            // Two paths out of the entry: the loop body, and a branch outside it.
            var fork = spec.addParallel("p").task("@noop");
            fork.linkTo("l");
            fork.linkTo("q");
            spec.addLoop("l").putMetadata("$for", "item").putMetadata("$in", List.of(1, 2))
                .task("@dummy").linkTo("a");
            spec.addActivity("a").task("@dummy").linkTo("j");
            spec.addActivity("q").task("@dummy").linkTo("j");
            spec.addInclusive("j").task("@dummy").linkTo("end");
            spec.addEnd("end");
        }).create();
    }

    private static Graph joinInsideLoopBody() {
        return GraphSpec.create("loopjoinok", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("l");
            // Both of the join's branches live in the body, so each iteration
            // delivers exactly the two arrivals it waits for.
            spec.addLoop("l").putMetadata("$for", "item").putMetadata("$in", List.of(1, 2))
                .task("@dummy").linkTo("f");
            var fork = spec.addParallel("f").task("@noop");
            fork.linkTo("a");
            fork.linkTo("q");
            spec.addActivity("a").task("@dummy").linkTo("j");
            spec.addActivity("q").task("@dummy").linkTo("j");
            spec.addInclusive("j").task("@dummy").linkTo("end");
            spec.addEnd("end");
        }).create();
    }

    private static Graph graph() {
        List<String> branchIds = new ArrayList<>();
        for (int i = 0; i < BRANCHES; i++) {
            branchIds.add(String.valueOf((char) ('a' + i)));
        }
        return GraphSpec.create("parinc", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("p");
            var fork = spec.addParallel("p").task("@noop");
            for (String id : branchIds) {
                fork.linkTo(id);
            }
            for (String id : branchIds) {
                spec.addActivity(id).task("@dummy").linkTo("gw");
            }
            spec.addInclusive("gw").task("@dummy").linkTo("end");
            spec.addEnd("end");
        }).create();
    }

    private static FlowEngine engine(ExecutorService executor, Consumer<Node> body) {
        return FlowEngine.create(Map.of("default", new FlowDriver() {
            @Override
            public ExecutorService executor() {
                return executor;
            }

            @Override
            public boolean handleCondition(
                    FlowExecution evaluation, ConditionDesc condition) throws Throwable {
                return ExprEvaluator.evalCondition(
                    condition.description(), evaluation.context().data());
            }

            @Override
            public void handleTask(FlowExecution evaluation, TaskDesc task) throws Throwable {
                if (!task.isEmpty()) {
                    body.accept(task.node());
                }
            }
        }));
    }
}
