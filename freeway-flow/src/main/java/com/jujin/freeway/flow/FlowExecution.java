package com.jujin.freeway.flow;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The state of one execution in flight: which graph and context are being
 * run, which driver resolves their tasks, and the {@link ExecState} joining
 * them. Custom drivers and {@code #subgraph} calls receive one of these;
 * everything on it is the current run, never the definition.
 *
 * <p>A {@link #copy(Graph)} switches the graph (and optionally the context)
 * while keeping the execution alive and its invocation scope intact. Each
 * sub-graph call gets its own invocation scope inside the shared
 * {@link ExecState}, so concurrent calls of the same child graph cannot share
 * join counts, loop claims or dead-end markers.</p>
 */
public final class FlowExecution {
    private final Graph graph;
    private final FlowEngine engine;
    private final FlowDriver driver;
    private final FlowContext context;
    final ExecState execState;
    /** Identity token for this graph activation's join/loop/dead-end state. */
    private final Object scope;
    /** True when this execution runs a sub-graph (created by {@link #runGraph}). */
    private final boolean subgraphExecution;
    /** Graphs whose END node was reached in this execution. */
    private final Set<String> graphEnded = ConcurrentHashMap.newKeySet();
    /**
     * The sub-graph call chain of this execution, outermost first. It is an
     * immutable value so parallel branches inherit it independently and a
     * worker thread cannot lose the parent chain.
     */
    private final List<String> subgraphChain;
    private static final int MAX_SUBGRAPH_DEPTH = 64;

    public FlowExecution(Graph graph, FlowEngine engine, FlowDriver driver,
            FlowContext context) {
        this(graph, engine, driver, context, new ExecState(), false,
            List.of(Objects.requireNonNull(graph, "graph").id()), new Object());
    }

    private FlowExecution(Graph graph, FlowEngine engine, FlowDriver driver,
            FlowContext context, ExecState execState, boolean subgraphExecution,
            List<String> subgraphChain, Object scope) {
        this.graph = Objects.requireNonNull(graph, "graph");
        this.engine = Objects.requireNonNull(engine, "engine");
        this.driver = Objects.requireNonNull(driver, "driver");
        this.context = Objects.requireNonNull(context, "context");
        this.execState = Objects.requireNonNull(execState, "execState");
        this.subgraphExecution = subgraphExecution;
        this.subgraphChain = List.copyOf(subgraphChain);
        this.scope = Objects.requireNonNull(scope, "scope");
    }

    /** The same evaluation continued on another graph, sharing the run state. */
    public FlowExecution copy(Graph graphNew) {
        return new FlowExecution(graphNew, engine, driver, context, execState,
            subgraphExecution, subgraphChain, scope);
    }

    /** The same evaluation continued on another graph and context (e.g. a
     *  sub-graph run with isolated variables). */
    public FlowExecution copy(Graph graphNew, FlowContext contextNew) {
        return new FlowExecution(graphNew, engine, driver, contextNew, execState,
            subgraphExecution, subgraphChain, scope);
    }

    public Graph graph() { return graph; }
    public FlowEngine engine() { return engine; }
    public FlowDriver driver() { return driver; }
    public FlowContext context() { return context; }

    // --- sub-graph ---

    /**
     * Runs a sub-graph as part of this execution: the sub-graph resolves
     * its own driver, shares this run's execution state under a fresh
     * invocation scope, and must reach its END — a sub-graph that stops early
     * is a {@link FlowException} at the calling node, not a silent success.
     */
    public void runGraph(Graph graph) {
        Objects.requireNonNull(graph, "graph");
        if (subgraphChain.contains(graph.id())) {
            List<String> cycle = new ArrayList<>(subgraphChain);
            cycle.add(graph.id());
            throw new FlowException(
                "Recursive #graph call cycle detected for graph '" + graph.id()
                    + "': " + String.join(" -> ", cycle));
        }
        if (subgraphChain.size() - 1 >= MAX_SUBGRAPH_DEPTH) {
            throw new FlowException(
                "Sub-graph call depth limit exceeded (" + MAX_SUBGRAPH_DEPTH
                    + ") while calling graph '" + graph.id() + "'");
        }
        List<String> childChain = new ArrayList<>(subgraphChain);
        childChain.add(graph.id());
        // A new invocation gets its own scope, so repeated/concurrent calls
        // start with fresh loop claims and join counters, while parallel
        // branches inside this invocation still share one scope each.
        FlowExecution subExecution = new FlowExecution(
            graph, engine, engine.driver(graph), context, execState, true,
            childChain, new Object());
        engine.run(graph, subExecution);
        if (!isStopped() && !subExecution.isGraphEnded(graph.id())) {
            throw new FlowException(
                "Sub-graph '" + graph.id() + "' did not reach its END node "
                    + "(a gateway took no branch, or an interceptor stopped "
                    + "the sub-run) — the calling flow cannot continue");
        }
    }

    // --- run control ---

    /** Ends the run at the next node boundary (intentional early completion). */
    public void stop() {
        context.stop();
    }

    public boolean isStopped() {
        return context.isStopped();
    }

    // --- engine-internal ---

    ExecState execState() { return execState; }

    /** Identity token scoping this invocation's join/loop/dead-end state. */
    Object scope() { return scope; }

    /** True when this execution runs a sub-graph (created by {@link #runGraph}). */
    boolean isSubgraphExecution() { return subgraphExecution; }

    /** Marks a graph as having reached its END node (see the END dispatch). */
    void markEnded(Graph graph) {
        graphEnded.add(graph.id());
    }

    boolean isGraphEnded(String graphId) {
        return graphEnded.contains(graphId);
    }
}
