package com.jujin.freeway.flow;

import java.util.ArrayDeque;
import java.util.Iterator;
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
 * <p>Everything here is keyed by (graph, node) and owned by the engine:
 * custom drivers and handlers observe the flow through
 * {@link FlowContext}, not by writing into this state — there is no
 * shared string-keyed bag for a key collision to corrupt.</p>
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

    private final Set<DeadEnd> deadEnds = ConcurrentHashMap.newKeySet();
    private final Map<String, AtomicInteger> counts = new ConcurrentHashMap<>();
    /**
     * Dead-path skips per join: the incoming links reported dead so far. A set,
     * because several skipped paths can converge on the same incoming flow —
     * that flow is absent once, no matter how many dead tokens reached it.
     */
    private final Map<String, Set<String>> skips = new ConcurrentHashMap<>();
    /** Joins whose real arrival was completed by a skip, awaiting their run. */
    private final Set<String> awakened = ConcurrentHashMap.newKeySet();
    private final Map<String, Object> loopLocks = new ConcurrentHashMap<>();
    private final Set<String> claimedLoops = ConcurrentHashMap.newKeySet();
    private final Map<String, List<String>> loopBodyJoins = new ConcurrentHashMap<>();
    private final Map<String, List<String>> loopBodyLoops = new ConcurrentHashMap<>();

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
    public void deadEnd(Graph graph, String nodeId) {
        deadEnds.add(new DeadEnd(graph.id(), nodeId));
    }

    /**
     * First recorded dead-end in the given graph, or {@code null} when that
     * graph completed without getting stuck. Filtering by graph keeps a
     * parent's provisional join marker out of a sub-graph's completion check
     * (and vice versa) while both share the execution state.
     */
    public DeadEnd deadEnd(String graphId) {
        for (DeadEnd deadEnd : deadEnds) {
            if (deadEnd.graphId().equals(graphId)) {
                return deadEnd;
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
    boolean join(Graph graph, String nodeId, int expected) {
        String key = graph.id() + "/" + nodeId;
        AtomicInteger counter = counter(key);
        synchronized (counter) {
            if (awakened.remove(key)) {
                // A dead-path skip completed this join while the real token had
                // already arrived: consume that completion and run the gateway.
                counter.set(0);
                skips.remove(key);
                deadEnds.remove(new DeadEnd(graph.id(), nodeId));
                return true;
            }
            int skipped = skipped(key);
            int arrived = counter.incrementAndGet();
            if (arrived + skipped >= expected) {
                counter.set(0);
                skips.remove(key);
                deadEnds.remove(new DeadEnd(graph.id(), nodeId));
                return true;
            }
            deadEnds.add(new DeadEnd(graph.id(), nodeId));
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
    boolean joinSkipped(Graph graph, String nodeId, int expected, String incoming) {
        String key = graph.id() + "/" + nodeId;
        AtomicInteger counter = counter(key);
        synchronized (counter) {
            Set<String> dead = skips.computeIfAbsent(key, k -> ConcurrentHashMap.newKeySet());
            if (!dead.add(incoming)) {
                return false; // this incoming flow was already accounted as absent
            }
            int skipped = dead.size();
            if (skipped > expected) {
                throw new IllegalStateException(
                    "Dead-path accounting over-counted join '" + key + "': " + skipped
                        + " skipped incoming flows for " + expected + " branches — a skipped"
                        + " conditional path reached a join outside its own scope");
            }
            int arrived = counter.get();
            if (arrived > 0 && arrived + skipped >= expected) {
                awakened.add(key);
                counter.set(0);
                dead.removeAll(dead);
                deadEnds.remove(new DeadEnd(graph.id(), nodeId));
                return true;
            }
            if (skipped >= expected) {
                // Every incoming flow is dead: no token can reach the gateway.
                deadEnds.add(new DeadEnd(graph.id(), nodeId));
            }
            return false;
        }
    }

    private int skipped(String key) {
        Set<String> dead = skips.get(key);
        return dead == null ? 0 : dead.size();
    }

    /**
     * Re-arm a body join for the next LOOP iteration. Takes the same monitor
     * as {@link #join} so a reset cannot interleave with a branch arriving at
     * a join that a nested parallel inside the body is still feeding.
     */
    void joinReset(Graph graph, String nodeId) {
        String key = graph.id() + "/" + nodeId;
        AtomicInteger counter = counter(key);
        synchronized (counter) {
            counter.set(0);
            skips.remove(key);
            awakened.remove(key);
            deadEnds.remove(new DeadEnd(graph.id(), nodeId));
        }
    }

    private AtomicInteger counter(String fullKey) {
        return counts.computeIfAbsent(fullKey, k -> new AtomicInteger(0));
    }

    // --- loop bookkeeping ---

    private static String loopKey(Graph graph, String nodeId) {
        return graph.id() + "/" + nodeId;
    }

    /**
     * Atomically claims a {@code $for} LOOP node for this activation. The
     * claim remains in place after the loop finishes: a sibling PARALLEL
     * branch arriving later still skips the node instead of re-running it.
     * Re-entry inside an enclosing LOOP's next iteration or a new sub-graph
     * invocation is re-armed explicitly via {@link #resetLoop} /
     * {@link #resetLoops}.
     */
    boolean claimLoop(Graph graph, String nodeId) {
        String key = loopKey(graph, nodeId);
        Object lock = loopLocks.computeIfAbsent(key, k -> new Object());
        synchronized (lock) {
            return claimedLoops.add(key);
        }
    }

    void resetLoop(Graph graph, String nodeId) {
        String key = loopKey(graph, nodeId);
        Object lock = loopLocks.get(key);
        if (lock == null) {
            return;
        }
        synchronized (lock) {
            claimedLoops.remove(key);
        }
    }

    void resetLoops(Graph graph) {
        String prefix = graph.id() + "/";
        for (Map.Entry<String, Object> entry : loopLocks.entrySet()) {
            if (entry.getKey().startsWith(prefix)) {
                synchronized (entry.getValue()) {
                    claimedLoops.remove(entry.getKey());
                }
            }
        }
    }

    /**
     * Cached join-node ids inside a LOOP's body, used by the engine to reset
     * join counters at each iteration start. Computed once per
     * (graph, loop node) per evaluation.
     */
    List<String> loopBodyJoins(Graph graph, String nodeId,
            Supplier<List<String>> compute) {
        return loopBodyJoins.computeIfAbsent(loopKey(graph, nodeId),
            k -> compute.get());
    }

    /** Cached nested LOOP ids inside a LOOP's body, reset per outer iteration. */
    List<String> loopBodyLoops(Graph graph, String nodeId,
            Supplier<List<String>> compute) {
        return loopBodyLoops.computeIfAbsent(loopKey(graph, nodeId),
            k -> compute.get());
    }
}
