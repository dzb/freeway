package com.jujin.freeway.flow;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Per-evaluation working state of a {@link FlowExecution}: join counters,
 * loop iterators and dead-end marks. A fresh instance belongs to one
 * top-level evaluation; sub-graph calls share it so a stuck sub-graph
 * propagates to its caller.
 *
 * <p>Everything here is keyed by (invocation scope, graph, node) and owned by
 * the engine: each top-level run and each sub-graph invocation gets its own
 * scope, so concurrent invocations of the same graph cannot share join counts,
 * loop claims or dead-end markers. Custom drivers and handlers observe the
 * flow through {@link FlowContext}, not by writing into this state — there is
 * no shared string-keyed bag for a key collision to corrupt.</p>
 */
final class ExecState {
    /**
     * A gateway node the execution got stuck at: an EXCLUSIVE node that
     * matched no condition and has no default link, or an INCLUSIVE/PARALLEL
     * join that never received all its incoming branches. Keyed per
     * (graph, node) so a join that later activates can clear only its own
     * entry without losing a dead-end recorded by a sibling branch.
     */
    public record DeadEnd(String graphId, String nodeId) {}

    /** Identity key for one graph activation's join/loop bookkeeping. */
    private record StateKey(Object scope, Graph graph, String nodeId) {}

    /** Dead-end marker including the invocation scope that recorded it. */
    private record DeadEndKey(Object scope, String graphId, String nodeId) {}

    private final Set<DeadEndKey> deadEnds = ConcurrentHashMap.newKeySet();
    private final Map<StateKey, AtomicInteger> counts = new ConcurrentHashMap<>();
    /**
     * Dead-path skips per join: the incoming links reported dead so far. A set,
     * because several skipped paths can converge on the same incoming flow —
     * that flow is absent once, no matter how many dead tokens reached it.
     */
    private final Map<StateKey, Set<Link>> skips = new ConcurrentHashMap<>();
    /** Joins whose real arrival was completed by a skip, awaiting their run. */
    private final Set<StateKey> awakened = ConcurrentHashMap.newKeySet();
    private final Map<StateKey, Object> loopLocks = new ConcurrentHashMap<>();
    private final Set<StateKey> claimedLoops = ConcurrentHashMap.newKeySet();
    private final Map<StateKey, LoopBody> loopBodies = new ConcurrentHashMap<>();

    // --- dead-end tracking ---

    /**
     * Records that execution could not continue past the given node (see
     * {@link DeadEnd}). The engine throws a {@code FlowException} at eval
     * completion if a dead-end remains while the run finished without stop.
     *
     * <p>For a join gateway this is a <em>provisional</em> wait, and clearing
     * it is deliberately not offered as a separate operation: the marker and
     * the arrival counter have to move together, so both live in {@link #join}.
     */
    void deadEnd(Object scope, Graph graph, String nodeId) {
        deadEnds.add(new DeadEndKey(scope, graph.id(), nodeId));
    }

    /**
     * First recorded dead-end in the given graph, or {@code null} when that
     * graph completed without getting stuck. Filtering by graph keeps a
     * parent's provisional join marker out of a sub-graph's completion check
     * (and vice versa) while both share the execution state.
     */
    DeadEnd deadEnd(Object scope, String graphId) {
        for (DeadEndKey deadEnd : deadEnds) {
            if (deadEnd.scope() == scope && deadEnd.graphId().equals(graphId)) {
                return new DeadEnd(deadEnd.graphId(), deadEnd.nodeId());
            }
        }
        return null;
    }

    // --- join counters ---

    /**
     * One arriving branch at a join gateway (INCLUSIVE, or a PARALLEL node
     * with more than one incoming link), and the whole join transition with
     * it: count in, and either activate or record the provisional dead-end
     * that says "not everyone has arrived yet".
     *
     * <p>All of it happens under the node's own monitor because the counter
     * and the dead-end set are <em>two</em> structures, and updating one and
     * then the other is not a step. A branch that counted itself in and was
     * descheduled before writing its provisional marker can otherwise resume
     * after the arrival that completed the join already cleared the marker,
     * writing a stale dead-end onto a gateway that has already run. The run
     * then completes and still reports "a join gateway never received all its
     * incoming branches" — describing a lost branch where nothing was lost.
     *
     * @return {@code true} when this arrival completed the join; the caller
     *         runs the gateway exactly once. The counter re-arms here so a
     *         fork-join inside a LOOP body works again on the next iteration.
     */
    boolean join(Object scope, Graph graph, String nodeId, int expected) {
        StateKey key = new StateKey(scope, graph, nodeId);
        DeadEndKey deadEnd = new DeadEndKey(scope, graph.id(), nodeId);
        AtomicInteger counter = counter(key);
        synchronized (counter) {
            if (awakened.remove(key)) {
                // A dead-path skip completed this join while the real token had
                // already arrived: consume that completion and run the gateway.
                counter.set(0);
                skips.remove(key);
                deadEnds.remove(deadEnd);
                return true;
            }
            int skipped = skipped(key);
            int arrived = counter.incrementAndGet();
            if (arrived + skipped >= expected) {
                counter.set(0);
                skips.remove(key);
                deadEnds.remove(deadEnd);
                return true;
            }
            deadEnds.add(deadEnd);
            return false;
        }
    }

    /**
     * One dead-path arrival: a conditional fork did not take the branch that
     * ends at this join, so that incoming flow can never carry a token. It is
     * accounted exactly like a real arrival, except that a join with no real
     * arrival at all must never activate (absence is not a token).
     *
     * @return true when this skip completed a join whose real token had already
     *         arrived; the caller runs the gateway
     */
    boolean joinSkipped(Object scope, Graph graph, String nodeId, int expected, Link incoming) {
        StateKey key = new StateKey(scope, graph, nodeId);
        DeadEndKey deadEnd = new DeadEndKey(scope, graph.id(), nodeId);
        AtomicInteger counter = counter(key);
        synchronized (counter) {
            Set<Link> dead = skips.computeIfAbsent(key, k -> ConcurrentHashMap.newKeySet());
            if (!dead.add(incoming)) {
                return false; // this incoming flow was already accounted as absent
            }
            int skipped = dead.size();
            if (skipped > expected) {
                throw new IllegalStateException(
                    "Dead-path accounting over-counted join '" + graph.id() + "/" + nodeId
                        + "': " + skipped
                        + " skipped incoming flows for " + expected + " branches — a skipped"
                        + " conditional path reached a join outside its own scope");
            }
            int arrived = counter.get();
            if (arrived > 0 && arrived + skipped >= expected) {
                awakened.add(key);
                counter.set(0);
                skips.remove(key);
                deadEnds.remove(deadEnd);
                return true;
            }
            if (skipped >= expected) {
                // Every incoming flow is dead: no token can reach the gateway.
                deadEnds.add(deadEnd);
            }
            return false;
        }
    }

    private int skipped(StateKey key) {
        Set<Link> dead = skips.get(key);
        return dead == null ? 0 : dead.size();
    }

    /**
     * Re-arm a body join for the next LOOP iteration. Takes the same monitor
     * as {@link #join} so a reset cannot interleave with a branch arriving at
     * a join that a nested parallel inside the body is still feeding.
     */
    void joinReset(Object scope, Graph graph, String nodeId) {
        StateKey key = new StateKey(scope, graph, nodeId);
        AtomicInteger counter = counter(key);
        synchronized (counter) {
            counter.set(0);
            skips.remove(key);
            awakened.remove(key);
            deadEnds.remove(new DeadEndKey(scope, graph.id(), nodeId));
        }
    }

    private AtomicInteger counter(StateKey key) {
        return counts.computeIfAbsent(key, k -> new AtomicInteger(0));
    }

    // --- loop bookkeeping ---

    /**
     * Atomically claims a {@code $for} LOOP node for this activation. The
     * claim remains in place after the loop finishes: a sibling PARALLEL
     * branch arriving later still skips the node instead of re-running it.
     * Re-entry inside an enclosing LOOP's next iteration or a new sub-graph
     * invocation is re-armed explicitly via {@link #resetLoop} /
     * {@link #resetLoops}.
     */
    boolean claimLoop(Object scope, Graph graph, String nodeId) {
        StateKey key = new StateKey(scope, graph, nodeId);
        Object lock = loopLocks.computeIfAbsent(key, k -> new Object());
        synchronized (lock) {
            return claimedLoops.add(key);
        }
    }

    void resetLoop(Object scope, Graph graph, String nodeId) {
        StateKey key = new StateKey(scope, graph, nodeId);
        Object lock = loopLocks.get(key);
        if (lock == null) {
            return;
        }
        synchronized (lock) {
            claimedLoops.remove(key);
        }
    }

    /**
     * Graph nodes inside a LOOP body that need per-iteration re-arming:
     * multi-input joins (their counters) and nested iterating LOOPs (their
     * claims). Computed once per (graph, loop node) per evaluation.
     */
    record LoopBody(List<String> joins, List<String> loops) {}

    LoopBody loopBody(Object scope, Graph graph, String nodeId, Supplier<LoopBody> compute) {
        return loopBodies.computeIfAbsent(new StateKey(scope, graph, nodeId), k -> compute.get());
    }
}
