package com.jujin.freeway.flow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jujin.freeway.commons.util.ContextCarrier;
import com.jujin.freeway.flow.internal.FlowContextImpl;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Parallel branch workers inherit the submitting thread's ambient context
 * through the same {@link ContextCarrier} the event bus uses; without it a
 * branch runs bare and loses trace/principal/MDC.
 */
class FlowParallelContextTest {

    @Test
    void runningAnotherContextWithinABranchKeepsTheTwoViewsSeparate() {
        FlowContext first = FlowContext.of().put("value", "first");
        FlowContext second = FlowContext.of().put("value", "second");
        try (var outer = ((FlowBranching) first).beginBranch()) {
            outer.run(() -> {
                first.put("value", "outer");
                assertEquals("second", second.get("value"));
                second.put("own", 1);
                try (var nested = ((FlowBranching) second).beginBranch()) {
                    nested.run(() -> {
                        assertEquals("outer", first.get("value"));
                        second.put("value", "inner");
                        first.put("additional", 2);
                    });
                    nested.commit();
                }
            });
            // Discard first's changes; second committed its own branch.
        }
        assertEquals("first", first.get("value"));
        assertNull(first.get("own"));
        assertNull(first.get("additional"));
        assertEquals("inner", second.get("value"));
        assertEquals(1, second.get("own"));
    }

    @Test
    void nestedCommitSeesTheGrandparentWhenTheParentHasNoOverride() {
        FlowContext context = FlowContext.of().put("stage", 0);
        FlowBranching branching = (FlowBranching) context;
        try (var outer = branching.beginBranch()) {
            outer.run(() -> {
                context.put("stage", 1);
                try (var middle = branching.beginBranch()) {
                    middle.run(() -> {
                        try (var inner = branching.beginBranch()) {
                            inner.run(() -> context.put("stage", 2));
                            inner.commit();
                        }
                    });
                    middle.commit();
                }
            });
            outer.commit();
        }
        assertEquals(2, context.get("stage"));
    }

    @Test
    void dataMapCollectionEditsWriteThroughTheCurrentBranch() {
        FlowContext context = FlowContext.of().put("count", 1).put("unused", 1);
        var entries = context.data().entrySet();
        context.put("added", 5);
        assertTrue(entries.contains(Map.entry("added", 5)));
        try (var branch = ((FlowBranching) context).beginBranch()) {
            branch.run(() -> {
                context.data().replaceAll((k, v) -> k.equals("count") ? 2 : v);
                assertTrue(context.data().keySet().remove("unused"));
                assertEquals(2, context.get("count"));
                assertFalse(context.containsKey("unused"));
            });
        }
        assertEquals(1, context.get("count"));
        assertTrue(context.containsKey("unused"));
    }

    @Test
    void capturedWorkCannotWriteIntoACommittedOrClosedBranchLayer() {
        FlowContextImpl context = new FlowContextImpl();
        List<Runnable> deferred = new ArrayList<>();

        try (FlowBranching.Branch committed = context.beginBranch()) {
            committed.run(() -> {
                context.put("inside", "kept");
                FlowContextImpl.capturing(task -> deferred.add(task))
                    .execute(() -> context.put("late", "value"));
            });
            committed.commit();
        }
        IllegalStateException commitFailure = assertThrows(IllegalStateException.class,
            () -> deferred.forEach(Runnable::run));
        assertTrue(commitFailure.getMessage().contains("late"),
            "the refusal must name the key: " + commitFailure.getMessage());
        assertNull(context.get("late"), "the late write must not reach the root");
        assertEquals("kept", context.get("inside"));

        deferred.clear();
        FlowBranching.Branch discarded = context.beginBranch();
        discarded.run(() -> FlowContextImpl.capturing(task -> deferred.add(task))
            .execute(() -> context.put("late-closed", "value")));
        discarded.close();
        IllegalStateException closeFailure = assertThrows(IllegalStateException.class,
            () -> deferred.forEach(Runnable::run));
        assertTrue(closeFailure.getMessage().contains("late-closed"),
            "the refusal must name the key: " + closeFailure.getMessage());
        assertNull(context.get("late-closed"));
    }

    @Test
    void parallelBranchesInheritTheSubmittingContext() {
        ThreadLocal<String> ambient = new ThreadLocal<>();
        ContextCarrier carrier = work -> {
            String captured = ambient.get();
            return () -> {
                String previous = ambient.get();
                ambient.set(captured);
                try {
                    work.run();
                } finally {
                    if (previous == null) {
                        ambient.remove();
                    } else {
                        ambient.set(previous);
                    }
                }
            };
        };

        ExecutorService executor = Executors.newFixedThreadPool(2);
        List<String> seen = new CopyOnWriteArrayList<>();
        FlowDriver driver = new FlowDriver() {
            @Override
            public boolean handleCondition(FlowExecution execution, ConditionDesc condition) {
                return true;
            }

            @Override
            public void handleTask(FlowExecution execution, TaskDesc task) {
                seen.add(task.node().id() + "=" + ambient.get()
                    + "@" + Thread.currentThread().getName());
            }

            @Override
            public ExecutorService executor() {
                return executor;
            }
        };
        Graph graph = GraphSpec.create("context", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("p");
            spec.addParallel("p").linkTo("a").linkTo("b");
            spec.addActivity("a").task("@noop").linkTo("j");
            spec.addActivity("b").task("@noop").linkTo("j");
            spec.addInclusive("j").linkTo("e");
            spec.addEnd("e");
        }).create();
        FlowEngine engine = FlowEngine.create(
            Map.of("default", driver), List.of(), null, carrier);
        engine.load(graph);

        ambient.set("request");
        try {
            engine.run(graph, FlowContext.of());
        } finally {
            ambient.remove();
            executor.shutdownNow();
        }

        assertTrue(seen.stream().anyMatch(entry -> entry.startsWith("a=request@")),
            "branch a lost the submitting context: " + seen);
        assertTrue(seen.stream().anyMatch(entry -> entry.startsWith("b=request@")),
            "branch b lost the submitting context: " + seen);
    }

    @Test
    void aTaskThreadThatEscapesTheForkIsRefusedInsteadOfWritingTheRoot() {
        // The frame follows the work, not the thread: a branch task that starts
        // its own thread loses it. That thread's write used to land in the root
        // map with no buffer, no conflict check and no error, so the fork's
        // isolation disappeared silently. The write is now refused on the
        // thread that attempted it, and the value never reaches the root.
        ExecutorService executor = Executors.newFixedThreadPool(2);
        AtomicReference<Throwable> fromOwnThread = new AtomicReference<>();
        FlowDriver driver = new FlowDriver() {
            @Override
            public boolean handleCondition(FlowExecution execution, ConditionDesc condition) {
                return true;
            }

            @Override
            public void handleTask(FlowExecution execution, TaskDesc task) {
                if (!"a".equals(task.node().id())) {
                    return;
                }
                // A task that fans out to its own thread has to wait for it;
                // the refusal travels back the way the task does it.
                Thread own = new Thread(() -> {
                    try {
                        execution.context().put("escaped", "from a task thread");
                    } catch (Throwable t) {
                        fromOwnThread.set(t);
                    }
                }, "task-owned-thread");
                own.start();
                try {
                    own.join();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                if (fromOwnThread.get() instanceof RuntimeException refused) {
                    throw refused;
                }
            }

            @Override
            public ExecutorService executor() {
                return executor;
            }
        };
        Graph graph = GraphSpec.create("escaped-write", spec -> {
            spec.entry("s");
            spec.addStart("s").linkTo("p");
            spec.addParallel("p").linkTo("a").linkTo("b");
            spec.addActivity("a").task("@noop").linkTo("j");
            spec.addActivity("b").task("@noop").linkTo("j");
            spec.addInclusive("j").linkTo("e");
            spec.addEnd("e");
        }).create();
        FlowEngine engine = FlowEngine.create(Map.of("default", driver), List.of(), null, null);
        engine.load(graph);
        FlowContext ctx = FlowContext.of();

        RuntimeException failure = assertThrows(RuntimeException.class,
            () -> engine.run(graph, ctx),
            "the refusal must travel back through the task, not vanish");
        boolean named = false;
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (String.valueOf(t.getMessage()).contains("Branch write isolation was lost")) {
                named = true;
            }
        }
        assertTrue(named, "the failure must say what was lost: " + failure);
        assertNull(ctx.get("escaped"),
            "the refused write must not reach the root map");
        executor.shutdownNow();
    }
}
