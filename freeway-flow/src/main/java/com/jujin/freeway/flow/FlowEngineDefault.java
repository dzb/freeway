package com.jujin.freeway.flow;

import com.jujin.freeway.commons.util.ContextCarrier;
import com.jujin.freeway.flow.internal.FlowContextImpl;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The default {@link FlowEngine}: an iterative interpreter of the v3 DAG.
 *
 * <p>Each evaluation walks a frontier (an explicit work stack) from the
 * graph's START: a node runs, its matched successors join the frontier, and
 * the walk repeats. Nothing recurses per node — a 10,000-node chain costs no
 * more JVM stack than a 10-node one — and nesting exists only where the
 * author created it (loop iterations, sequential parallel branches,
 * sub-graph calls), never as an artifact of path length.</p>
 *
 * <p>The seven node semantics, each pinned by {@code FlowEngineTest}:
 * <ul>
 *   <li><b>START</b> — entry; fires its hooks and advances along matched links.</li>
 *   <li><b>END</b> — marks the graph as completed; a run without it that was
 *       not stopped on purpose fails the execution.</li>
 *   <li><b>ACTIVITY</b> — writes its {@code data}, runs its task, fans out.</li>
 *   <li><b>EXCLUSIVE</b> — exactly one branch: first matching condition, else
 *       the default link; matching nothing is a dead end, reported loudly.</li>
 *   <li><b>INCLUSIVE</b> — join then fan: waits for the incoming flows that
 *       are <em>active</em> (branches a conditional fork did not take are
 *       accounted as dead paths, so the join does not wait for them), then
 *       routes all matching links.</li>
 *   <li><b>PARALLEL</b> — join then fork: branches run on the driver's
 *       executor (or inline without one); {@code join: "merge"} (default)
 *       isolates each branch's writes and merges them with conflict
 *       detection, {@code join: "shared"} opts out.</li>
 *   <li><b>LOOP</b> — with {@code $for}/{@code $in} it iterates its body
 *       sequentially per item, re-arming body joins each iteration; without
 *       {@code $for} it is a plain activity gateway.</li>
 * </ul>
 * Failure taxonomy is deliberate: configuration errors (unknown graph, bad
 * reference, ambiguous handler) propagate as {@link IllegalArgumentException}
 * or {@link IllegalStateException}; execution failures surface as
 * {@link FlowException}.</p>
 */
public final class FlowEngineDefault implements FlowEngine {

    private static final Logger LOG = LoggerFactory.getLogger(FlowEngineDefault.class);

    /**
     * Upper bound for LOOP iterations driven by {@code $in}: iterations run
     * sequentially, so a misconfigured or unbounded collection would otherwise
     * spin here forever.
     */
    static final int MAX_LOOP_ITERATIONS = 100_000;

    private final Map<String, Graph> graphMap = new ConcurrentHashMap<>();
    /** Lazy dead-path destinations per graph instance and skipped link target node. */
    private static final int MAX_CACHED_GRAPH_VIEWS = 256;
    private final Map<Graph, Map<String, List<SkipDest>>> skipTargets =
        new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(
                    Map.Entry<Graph, Map<String, List<SkipDest>>> eldest) {
                return size() > MAX_CACHED_GRAPH_VIEWS;
            }
        };
    /**
     * Joins closing more than one branch of a PARALLEL fork, cached per graph
     * and fork node. Branch walks stop at these gateways so the gateway and
     * everything after it run only once every branch has committed its scope.
     */
    private final Map<Graph, Map<String, Set<Node>>> parallelJoins =
        new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(
                    Map.Entry<Graph, Map<String, Set<Node>>> eldest) {
                return size() > MAX_CACHED_GRAPH_VIEWS;
            }
        };
    private final Map<String, FlowDriver> drivers;
    private final List<FlowInterceptor> interceptors;
    /** The module-level exit, or null for a standalone engine (see FlowEngine). */
    private final BiConsumer<String, Object> eventSink;
    /** Ambient-context carrier for parallel branch workers, or null. */
    private final ContextCarrier contextCarrier;

    public FlowEngineDefault(Map<String, FlowDriver> drivers,
            List<FlowInterceptor> interceptors) {
        this(drivers, interceptors, null, null);
    }

    public FlowEngineDefault(Map<String, FlowDriver> drivers,
            List<FlowInterceptor> interceptors, BiConsumer<String, Object> eventSink) {
        this(drivers, interceptors, eventSink, null);
    }

    public FlowEngineDefault(Map<String, FlowDriver> drivers,
            List<FlowInterceptor> interceptors, BiConsumer<String, Object> eventSink,
            ContextCarrier contextCarrier) {
        this.drivers = Map.copyOf(Objects.requireNonNull(drivers, "drivers"));
        this.interceptors = List.copyOf(Objects.requireNonNull(interceptors, "interceptors"));
        this.eventSink = eventSink;
        this.contextCarrier = contextCarrier;
    }

    @Override
    public FlowDriver driver(Graph graph) {
        Objects.requireNonNull(graph, "graph is null");
        String driverName = graph.driver();
        final String lookup = (driverName == null || driverName.isBlank()) ? "default" : driverName;
        FlowDriver driver = drivers.get(lookup);
        if (driver == null) {
            throw new IllegalArgumentException(
                "No driver found for: '" + lookup + "'. " +
                "Register drivers via FlowEngine.create(Map.of(\"id\", driver)) or " +
                "binder.contribute(FlowDriver.class).add(id, driver)");
        }
        return driver;
    }

    // --- graph management ---

    @Override
    public void load(Graph graph) {
        String id = Objects.requireNonNull(graph, "graph").id();
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("Graph id must not be blank");
        }
        // putIfAbsent decides atomically: a race cannot double-register.
        if (graphMap.putIfAbsent(id, graph) != null) {
            throw new IllegalArgumentException("Graph already loaded: " + id);
        }
    }

    @Override
    public void unload(String graphId) {
        Graph removed = graphMap.remove(graphId);
        if (removed != null) {
            synchronized (skipTargets) {
                skipTargets.remove(removed);
            }
            synchronized (parallelJoins) {
                parallelJoins.remove(removed);
            }
        }
    }

    @Override
    public Collection<Graph> graphs() {
        // A snapshot: a live view would let a caller's iteration see graphs
        // load/unload mid-flight.
        return List.copyOf(graphMap.values());
    }

    @Override
    public Optional<Graph> find(String graphId) { return Optional.ofNullable(graphMap.get(graphId)); }

    // --- eval ---

    @Override
    public void run(Graph graph, FlowContext context) throws FlowException {
        Objects.requireNonNull(context, "context");
        // The caller owns the context. A fresh top-level run clears stale
        // subscriptions, but it does not write a stop flag into an arbitrary
        // FlowContext implementation: pass a fresh context for a fresh run.
        FlowExecution execution = new FlowExecution(graph, this, driver(graph), context);
        run(graph, execution);
    }

    @Override
    public void run(Graph graph, FlowExecution execution) throws FlowException {
        boolean topLevel = !execution.isSubgraphExecution();
        if (topLevel) {
            execution.context().eventBus().clear();
            // The sink is the engine's, the bus is the context's: a reused
            // context takes the sink of the engine running it now.
            execution.context().eventBus().forwardTo(eventSink);
        }
        try {
            // Whether the chain ever proceeded past the interceptors: a veto that
            // never proceeds leaves the graph un-run, which is legal (see below).
            var started = new boolean[1];
            FlowInterceptor.FlowChain walk = () -> {
                started[0] = true;
                this.walk(execution, graph.start(), null);
            };
            runChain(0, execution.context(), graph, walk);

            // A gateway dead end (EXCLUSIVE with no match/default, or a join that
            // never received all its branches) must not report success: the graph
            // never reached its END node. Stopped runs are exempt — stopping is
            // intentional. The check also covers a no-op chain: an interceptor
            // that never proceeds leaves the graph un-run, which is indistinguish-
            // able from a veto and therefore legal.
            if (!execution.isStopped()) {
                ExecState.DeadEnd deadEnd = execution.execState()
                    .deadEnd(execution.scope(), graph.id());
                if (deadEnd != null) {
                    throw new FlowException(
                        "Graph '" + graph.id() + "' did not complete: dead end at node '"
                            + deadEnd.nodeId() + "' in graph '" + deadEnd.graphId()
                            + "' (an EXCLUSIVE node matched no condition/default link, "
                            + "or a join gateway never received all its incoming branches)"
                    );
                }
                if (started[0] && !execution.isGraphEnded(graph.id())) {
                    // A graph with no END, or an END nothing reaches, otherwise
                    // reports success: the same silent fake-success this method
                    // already refuses for a dead end.
                    throw new FlowException(
                        "Graph '" + graph.id() + "' did not complete: no END node was reached"
                            + " — every run must end at the graph's END"
                    );
                }
            }
        } finally {
            // Every top-level termination path drops flow-scoped subscriptions,
            // including stopped/failed runs. A sub-graph shares its caller's
            // bus; clearing here would wipe the parent's live subscriptions.
            if (topLevel) {
                execution.context().eventBus().clear();
            }
        }
    }

    private void runChain(int index, FlowContext context, Graph graph,
            FlowInterceptor.FlowChain leaf) throws FlowException {
        if (index >= interceptors.size()) {
            leaf.proceed();
            return;
        }
        interceptors.get(index).interceptFlow(
            context, graph, () -> runChain(index + 1, context, graph, leaf));
    }

    // --- the frontier walk ---

    /**
     * One PARALLEL fork's convergence boundary. Branch walks record an
     * activated gateway here instead of running it inside the arriving
     * branch's frame; the fork runs it after every branch has committed.
     * Boundaries nest because an inner fork runs inside an outer branch: a
     * gateway reachable from more than one branch of the outermost fork
     * belongs to that outermost boundary.
     */
    private record JoinBoundary(Set<Node> joins, Queue<Node> deferred, JoinBoundary outer) {}

    /**
     * The boundary owning {@code node}, or null when the node is not a fork
     * convergence gateway. Walk from inner to outer and keep the last match:
     * a join shared across nested forks must wait for the outermost fork.
     */
    private static JoinBoundary boundaryFor(JoinBoundary boundary, Node node) {
        JoinBoundary owner = null;
        for (JoinBoundary current = boundary; current != null; current = current.outer) {
            if (current.joins.contains(node)) {
                owner = current;
            }
        }
        return owner;
    }

    private void walk(FlowExecution execution, Node entry, JoinBoundary boundary)
            throws FlowException {
        ArrayDeque<Node> frontier = new ArrayDeque<>();
        if (entry != null) {
            frontier.push(entry);
        }
        walkFrontier(execution, frontier, boundary);
    }

    private void walkFrontier(FlowExecution execution, ArrayDeque<Node> frontier,
            JoinBoundary boundary) throws FlowException {
        while (!frontier.isEmpty()) {
            Node node = frontier.pop();
            if (execution.isStopped()) {
                return;
            }
            switch (node.type()) {
                case START -> {
                    if (runNode(execution, node, null)) fanOut(execution, node, frontier);
                }
                case END -> {
                    runNode(execution, node, () -> {
                        execution.markEnded(node.graph());
                        return true;
                    });
                }
                case ACTIVITY -> {
                    if (taskExec(execution, node)) fanOut(execution, node, frontier);
                }
                case EXCLUSIVE -> {
                    if (taskExec(execution, node)) exclusiveOut(execution, node, frontier);
                }
                case INCLUSIVE -> {
                    if (deferAtBoundary(execution, node, boundary)) {
                        // counted; the owning fork runs it after merge
                    } else if (joinArrived(execution, node) && taskExec(execution, node)) {
                        fanOut(execution, node, frontier);
                    }
                }
                case PARALLEL -> {
                    if (deferAtBoundary(execution, node, boundary)) {
                        // counted; the owning fork runs it after merge
                    } else if (joinArrived(execution, node) && taskExec(execution, node)) {
                        parallelOut(execution, node, boundary);
                    }
                }
                case LOOP -> loopRun(execution, node, frontier, boundary);
            }
        }
    }

    /**
     * Counts arrival at a fork convergence gateway without running it. The
     * activation is queued on the boundary that owns it; the arriving branch
     * returns, commits its scope, and the fork coordinator runs the gateway
     * in the parent frame once every branch is merged.
     */
    private boolean deferAtBoundary(FlowExecution execution, Node node,
            JoinBoundary boundary) {
        if (boundary == null) {
            return false;
        }
        JoinBoundary owner = boundaryFor(boundary, node);
        if (owner == null) {
            return false;
        }
        if (joinArrived(execution, node)) {
            owner.deferred.add(node);
        }
        return true;
    }

    /** The work a node performs between its start and end hooks. */
    @FunctionalInterface
    private interface NodeAction {
        /** Returns false when the run stopped and must not continue. */
        boolean run() throws FlowException;
    }

    /**
     * Runs one node's action inside the hook pair with exactly-one-end
     * pairing: a start that returns false (stopped), an action that returns
     * false or throws, and an end hook that throws all still pair the start
     * with one end without masking the original failure.
     */
    private boolean runNode(FlowExecution execution, Node node, NodeAction action)
            throws FlowException {
        boolean ended = false;
        try {
            if (!onNodeStart(execution, node)) return false;
            if (action != null && !action.run()) return false;
            ended = true;
            return onNodeEnd(execution, node);
        } finally {
            if (!ended) {
                try {
                    onNodeEnd(execution, node);
                } catch (Throwable ex) {
                    LOG.warn("onNodeEnd failed after node failure at {}/{}",
                        node.graph().id(), node.id(), ex);
                }
            }
        }
    }

    /** And-fan-out: every link whose condition matches joins the frontier, in link order. */
    private void fanOut(FlowExecution execution, Node node, ArrayDeque<Node> frontier)
            throws FlowException {
        List<Node> matched = new ArrayList<>();
        for (Link link : node.nextLinks()) {
            if (conditionTest(execution, link.when(), true)) {
                matched.add(link.nextNode());
            } else {
                // The branch is not taken: tell the joins it would have fed, so
                // an inclusive join waits for active flows instead of the static
                // in-degree (dead-path elimination).
                skipAhead(execution, link, frontier);
            }
        }
        // Reverse push: the frontier pops in declared link order.
        for (int i = matched.size() - 1; i >= 0; i--) {
            frontier.push(matched.get(i));
        }
    }

    /** Xor-fan-out: first matching link wins; else the default; else dead end. */
    private void exclusiveOut(FlowExecution execution, Node node, ArrayDeque<Node> frontier)
            throws FlowException {
        List<Link> links = node.nextLinks();
        Link defLine = null;
        Link chosen = null;
        for (Link link : links) {
            if (link.when().isEmpty()) {
                if (defLine != null) {
                    LOG.warn(
                        "EXCLUSIVE node '{}/{}' has multiple default (unconditional) links — using the last one",
                        node.graph().id(), node.id()
                    );
                }
                defLine = link;
            } else if (conditionTest(execution, link.when(), false)) {
                chosen = link;
                break;
            }
        }
        if (chosen == null) {
            chosen = defLine;
        }
        if (chosen == null) {
            LOG.warn(
                "EXCLUSIVE node '{}/{}' matched no condition and has no default link — execution stops at this node",
                node.graph().id(), node.id()
            );
            markDeadEnd(execution, node);
            return;
        }
        frontier.push(chosen.nextNode());
        for (Link link : links) {
            if (link != chosen) {
                // Every branch not chosen can never carry a token; its joins
                // must be told, or an INCLUSIVE join waits forever.
                skipAhead(execution, link, frontier);
            }
        }
    }

    /** An inclusive join: waits for the incoming flows that are active. */
    private static boolean isInclusiveJoin(Node node) {
        return node.type() == NodeType.INCLUSIVE && node.prevLinks().size() > 1;
    }

    /** A join gateway of either kind — a dead token never flows past one. */
    private static boolean isAnyJoin(Node node) {
        return (node.type() == NodeType.INCLUSIVE || node.type() == NodeType.PARALLEL)
            && node.prevLinks().size() > 1;
    }

    /**
     * One join a dead path reaches, with the incoming link that is absent.
     * {@code incoming == null} means the join is the skipped link's own target,
     * so the caller supplies the skipped link. Links are identity keys: two
     * conditional links may share the same endpoints but are distinct inputs.
     */
    private record SkipDest(Node node, Link incoming) {}

    /**
     * Propagates a dead token from a branch that will never run: every join it
     * can reach is told one incoming flow is absent. The token stops at the
     * first join on each path (a join never forwards absence) and never revisits
     * a node, so cycles cannot loop the walk. Reachability is cached per graph
     * instance and node: the graph is immutable once loaded.
     */
    private void skipAhead(FlowExecution execution, Link skipped, ArrayDeque<Node> frontier) {
        for (SkipDest dest : skipDestinations(skipped.nextNode())) {
            Link incoming = dest.incoming() == null ? skipped : dest.incoming();
            Node node = dest.node();
            if (execution.execState().joinSkipped(execution.scope(),
                    node.graph(), node.id(), node.prevLinks().size(), incoming)) {
                // The skip completed a join whose real token had already
                // arrived: run the gateway now, on this frontier.
                frontier.push(node);
            }
        }
    }

    /**
     * The joins a dead token from {@code start} reaches, keyed by the incoming
     * flow that will stay empty. Several skipped paths may converge on one
     * incoming flow; the join counts it once, which is why the destination
     * carries the link and not just the node. Cached per graph instance and
     * node: the graph is immutable once loaded.
     *
     * <p>Cost, measured (JDK 25, virtual-thread executor, single run after
     * warmup): one skipped branch over a 1k / 5k / 20k / 50k node tail took
     * 0-1 / 3 / 10 / 20 ms; 100 / 1k / 5k independent forks with one skipped
     * branch each took 1 / 7 / 29 ms. A second run on the same graph is
     * cache-hot (0 / 0 / 0 / 0 and 0 / 4 / 22 ms) — the first run pays the
     * one BFS per skipped-link target, later runs only walk the cached
     * destinations.</p>
     */
    private List<SkipDest> skipDestinations(Node start) {
        Map<String, List<SkipDest>> perGraph;
        synchronized (skipTargets) {
            perGraph = skipTargets.computeIfAbsent(
                start.graph(), graph -> new ConcurrentHashMap<>());
        }
        return perGraph.computeIfAbsent(start.id(), id -> computeSkipDestinations(start));
    }

    private static List<SkipDest> computeSkipDestinations(Node start) {
        List<SkipDest> destinations = new ArrayList<>();
        Set<Link> seen = new HashSet<>();
        if (isInclusiveJoin(start)) {
            destinations.add(new SkipDest(start, null));
        } else if (!isAnyJoin(start)) {
            ArrayDeque<Link> queue = new ArrayDeque<>(start.nextLinks());
            while (!queue.isEmpty()) {
                Link link = queue.poll();
                if (!seen.add(link)) {
                    continue;
                }
                Node target = link.nextNode();
                if (isInclusiveJoin(target)) {
                    destinations.add(new SkipDest(target, link));
                } else if (!isAnyJoin(target)) {
                    // A conditional split feeding a PARALLEL join is a
                    // modelling error: that join expects every branch, and
                    // skipping one silently would hide the mistake.
                    queue.addAll(target.nextLinks());
                }
            }
        }
        return List.copyOf(destinations);
    }

    /**
     * Join bookkeeping shared by INCLUSIVE and PARALLEL. The transition
     * itself — count, decide, and the provisional dead-end — lives in
     * {@link ExecState#join}, which holds the node monitor; an earlier arrival
     * records a provisional dead end (cleared on activation) so a run that
     * completes without full arrival fails loudly instead of silently.
     */
    private boolean joinArrived(FlowExecution execution, Node node) {
        return execution.execState().join(execution.scope(),
            node.graph(), node.id(), node.prevLinks().size());
    }

    private void markDeadEnd(FlowExecution execution, Node node) {
        execution.execState().deadEnd(execution.scope(), node.graph(), node.id());
    }

    /** Task lifecycle: hooks around the node's condition-gated data + task. */
    private boolean taskExec(FlowExecution execution, Node node) throws FlowException {
        return runNode(execution, node, () -> {
            if (conditionTest(execution, node.when(), true)) {
                if (!node.data().isEmpty()) {
                    execution.context().putAll(node.data());
                }
                try {
                    execution.driver().handleTask(execution, node.task());
                } catch (FlowException e) {
                    throw e;
                } catch (IllegalStateException | IllegalArgumentException e) {
                    throw e; // configuration errors — preserve original type
                } catch (Throwable e) {
                    throw new FlowException(
                        FlowException.TASK_FAILED + ": " + node.graph().id() + " / " + node.id(), e);
                }
            }
            return !execution.isStopped();
        });
    }

    private boolean onNodeStart(FlowExecution execution, Node node) {
        for (FlowInterceptor interceptor : interceptors) {
            interceptor.onNodeStart(execution.context(), node);
        }
        execution.driver().onNodeStart(execution, node);
        return !execution.isStopped();
    }

    private boolean onNodeEnd(FlowExecution execution, Node node) {
        for (FlowInterceptor interceptor : interceptors) {
            interceptor.onNodeEnd(execution.context(), node);
        }
        execution.driver().onNodeEnd(execution, node);
        return !execution.isStopped();
    }

    private boolean conditionTest(FlowExecution execution, ConditionDesc condition, boolean def)
            throws FlowException {
        if (condition.isEmpty()) return def;
        try {
            return execution.driver().handleCondition(execution, condition);
        } catch (FlowException e) {
            throw e;
        } catch (IllegalStateException | IllegalArgumentException e) {
            throw e; // configuration errors — preserve original type
        } catch (Throwable e) {
            throw new FlowException("The condition handle failed: "
                + condition.graph().id() + " / " + condition.description(), e);
        }
    }

    // --- PARALLEL ---

    private void parallelOut(FlowExecution execution, Node node, JoinBoundary outerBoundary)
            throws FlowException {
        List<Node> branches = node.nextNodes();
        // Convergence gateways stop each branch walk so the gateway and its
        // downstream only run after every branch scope has committed into this
        // fork's parent frame. A join inside one branch only is not here and
        // stays isolated inside that branch.
        JoinBoundary forkBoundary = new JoinBoundary(
            parallelJoinBoundaries(node), new ConcurrentLinkedQueue<>(), outerBoundary);
        boolean shared = "shared".equals(node.metadataAsString("join"));
        List<FlowBranching.Branch> scopes = new ArrayList<>(branches.size());
        if (!shared) {
            if (!(execution.context() instanceof FlowBranching branching)) {
                throw new FlowException(
                    "PARALLEL node '" + node.id() + "' needs a FlowContext implementing "
                        + FlowBranching.class.getName() + "; the supplied context has no "
                        + "branch isolation capability");
            }
            try {
                // Capture every branch's fork-time snapshot before any branch
                // runs or commits, so a fast earlier branch cannot change the
                // baseline a later sibling sees.
                for (int i = 0; i < branches.size(); i++) {
                    scopes.add(branching.beginBranch());
                }
            } catch (RuntimeException | Error failure) {
                for (FlowBranching.Branch scope : scopes) closeBranch(scope);
                throw failure;
            }
        }
        if (execution.driver().executor() == null || branches.size() < 2) {
            // No executor (or nothing to overlap): branches run inline, each
            // still isolated and merged in order.
            for (int i = 0; i < branches.size(); i++) {
                FlowBranching.Branch scope = shared ? null : scopes.get(i);
                try {
                    executeBranch(execution, branches.get(i), scope, shared, forkBoundary);
                } catch (RuntimeException | Error failure) {
                    for (int j = i + 1; j < scopes.size(); j++) {
                        closeBranch(scopes.get(j));
                    }
                    throw failure;
                }
            }
            runDeferredJoins(execution, forkBoundary, outerBoundary);
            return;
        }
        // NESTED PARALLEL HAZARD: the join awaits on the calling thread. A
        // fixed-size pool deadlocks when graphs nest PARALLEL nodes (outer
        // branches occupy all workers while inner branches sit queued). Use a
        // cached/unbounded executor, or size the pool >= worst-case concurrent
        // branches.
        CountDownLatch latch = new CountDownLatch(branches.size());
        // First failure wins (CAS): deterministic error reporting, and the
        // fast-path bail below lets queued branches skip work early.
        AtomicReference<Throwable> errorRef = new AtomicReference<>();
        // The frame is carried by the work: a worker inherits the submitting
        // thread's branch frame, so a nested fork writes into the enclosing
        // branch instead of the root. A top-level fork inherits nothing (root).
        var ctxExecutor = FlowContextImpl.capturing(execution.driver().executor());
        for (int i = 0; i < branches.size(); i++) {
            Node branch = branches.get(i);
            FlowBranching.Branch scope = shared ? null : scopes.get(i);
            try {
                Runnable task = () -> {
                    try {
                        if (errorRef.get() != null) {
                            closeBranch(scope);
                            return;
                        }
                        executeBranch(execution, branch, scope, shared, forkBoundary);
                    } catch (Throwable ex) {
                        errorRef.compareAndSet(null, ex);
                        closeBranch(scope);
                    } finally {
                        latch.countDown();
                    }
                };
                // The carrier restores trace/principal/MDC on the worker; the
                // frame executor above restores the branch scope. Both capture
                // on this submitting thread, so nesting composes.
                ctxExecutor.execute(contextCarrier == null ? task : contextCarrier.capture(task));
            } catch (RuntimeException | Error submissionFailure) {
                // Submission can fail for more than RejectedExecutionException
                // (custom executors, carrier capture failures, shutdown races):
                // close every unscheduled branch scope and release its latch slot
                // before draining the branches that did start.
                closeBranch(scope);
                errorRef.compareAndSet(null, submissionFailure);
                latch.countDown();
                for (int j = i + 1; j < branches.size(); j++) {
                    if (!shared) {
                        closeBranch(scopes.get(j));
                    }
                    latch.countDown();
                }
                break;
            }
        }
        InterruptedException interrupt = null;
        for (;;) {
            try {
                latch.await();
                break;
            } catch (InterruptedException e) {
                // Keep draining started branches before returning: closing their
                // scopes out from under running workers corrupts the context.
                interrupt = e;
            }
        }
        if (interrupt != null) {
            Thread.currentThread().interrupt();
            errorRef.compareAndSet(null,
                new FlowException("Parallel execution interrupted", interrupt));
        }
        Throwable ex = errorRef.get();
        if (ex != null) {
            // Match the inline path's exception-type contract: configuration
            // errors stay distinguishable from execution failures.
            if (ex instanceof FlowException fe) throw fe;
            if (ex instanceof IllegalStateException || ex instanceof IllegalArgumentException) {
                throw (RuntimeException) ex;
            }
            throw new FlowException(ex);
        }
        runDeferredJoins(execution, forkBoundary, outerBoundary);
    }

    /**
     * Runs the gateway activations recorded on {@code boundary}, in arrival
     * order, in the parent frame (all branch scopes have committed). The
     * gateway's task and every node after it run against {@code inherited}:
     * this boundary is consumed, while a gateway still owned by an enclosing
     * fork stays deferred to that fork.
     */
    private void runDeferredJoins(FlowExecution execution, JoinBoundary boundary,
            JoinBoundary inherited) throws FlowException {
        Node join;
        while (!execution.isStopped() && (join = boundary.deferred.poll()) != null) {
            if (!taskExec(execution, join)) {
                continue;
            }
            switch (join.type()) {
                case INCLUSIVE -> {
                    ArrayDeque<Node> frontier = new ArrayDeque<>();
                    fanOut(execution, join, frontier);
                    walkFrontier(execution, frontier, inherited);
                }
                case PARALLEL -> parallelOut(execution, join, inherited);
                default -> throw new IllegalStateException(
                    "Deferred gateway '" + join.id() + "' is not a join node");
            }
        }
    }

    /**
     * The INCLUSIVE/PARALLEL gateways closing more than one branch of this
     * fork: a multi-input join reachable from at least two of the fork's
     * branch roots. A join reachable from only one root is internal to that
     * branch and keeps running there.
     */
    private Set<Node> parallelJoinBoundaries(Node fork) {
        Map<String, Set<Node>> perGraph;
        synchronized (parallelJoins) {
            perGraph = parallelJoins.computeIfAbsent(
                fork.graph(), graph -> new ConcurrentHashMap<>());
        }
        return perGraph.computeIfAbsent(fork.id(), id -> computeParallelJoinBoundaries(fork));
    }

    private static Set<Node> computeParallelJoinBoundaries(Node fork) {
        List<Node> roots = fork.nextNodes();
        if (roots.size() < 2) {
            return Set.of();
        }
        Set<Node> seenOnce = new HashSet<>();
        Set<Node> joins = new HashSet<>();
        for (Node root : roots) {
            Set<Node> visited = new HashSet<>();
            ArrayDeque<Node> queue = new ArrayDeque<>();
            queue.add(root);
            while (!queue.isEmpty()) {
                Node node = queue.poll();
                if (!visited.add(node)) {
                    continue;
                }
                if (isAnyJoin(node) && !seenOnce.add(node)) {
                    joins.add(node);
                }
                for (Link link : node.nextLinks()) {
                    queue.add(link.nextNode());
                }
            }
        }
        return Set.copyOf(joins);
    }

    private static void closeBranch(FlowBranching.Branch scope) {
        if (scope == null) return;
        try {
            scope.close();
        } catch (RuntimeException ignored) {
            // best effort discard of an unused/failed branch scope
        }
    }

    /**
     * One branch of a PARALLEL fork. Unless the fork declares
     * {@code join: "shared"}, the branch runs over its prepared scoped write
     * buffer (a {@code ScopedValue} frame inherited by nested forks) and merges
     * into the parent on clean completion — concurrent branches then cannot
     * race on a key, and a genuine write-write conflict fails the run with both
     * values named. A branch that <em>failed</em> contributes nothing: the scope
     * closes without committing and its partial writes are discarded with it. A
     * branch that stopped ({@code ctx.stop()}) is a legal early end, not a
     * rollback — its writes merged before the stop are kept, exactly as a
     * stopped non-branch walk keeps them.
     */
    private void executeBranch(FlowExecution execution, Node branch,
            FlowBranching.Branch scope, boolean shared, JoinBoundary boundary)
            throws FlowException {
        if (shared) {
            walk(execution, branch, boundary);
            return;
        }
        try (FlowBranching.Branch active = scope) {
            active.run(() -> walk(execution, branch, boundary));
            active.commit();
        }
    }

    // --- LOOP ---

    private void loopRun(FlowExecution execution, Node node, ArrayDeque<Node> frontier,
            JoinBoundary boundary) throws FlowException {
        // The predicate has one home — Node#iterates, shared with the graph
        // check — and the name is read once for the binding below. Deciding
        // "does this loop iterate" in two places is how the check and the
        // executor drift apart.
        if (!node.iterates()) {
            // No $in/$for pair: a plain activity gateway (iteration is undefined).
            if (taskExec(execution, node)) fanOut(execution, node, frontier);
            return;
        }
        String forKey = node.metadataAsString("$for");

        if (!execution.execState().claimLoop(execution.scope(), node.graph(), node.id())) {
            // Claim atomically: a sibling branch converging on this loop — even
            // if it arrives after the first branch finished, or when $in is an
            // empty iterator — skips the whole node.
            return;
        }

        if (!taskExec(execution, node)) return;

        // Resolve $in after node data/task has run, matching the node order
        // (data is written before the task, and the task may populate the key
        // named by $in).
        Iterator<?> iterator = loopIterator(execution, node);

        // Guard against unbounded iteration: a misconfigured $in (e.g. a
        // multi-million-element collection) would otherwise spin here forever.
        int iterations = 0;
        while (iterator.hasNext()) {
            if (execution.isStopped()) {
                // The body stopped mid-iteration; do not advance $for or run
                // the condition again — cancellation owns the next boundary.
                return;
            }
            if (++iterations > MAX_LOOP_ITERATIONS) {
                throw new FlowException(
                    "LOOP iteration limit exceeded (max " + MAX_LOOP_ITERATIONS
                        + ") at graph '" + node.graph().id() + "' / node '" + node.id()
                        + "' — check '$in' for an oversized or unbounded collection"
                );
            }
            execution.context().put(forKey, iterator.next());
            // A new iteration re-enters the body: join counters (and their
            // provisional dead-ends) left by the previous iteration must not
            // leak into this one, and nested LOOPs are re-armed for the next
            // enclosing iteration.
            resetLoopBody(execution, node);
            // The body runs to completion per iteration (a nested walk per
            // matched link), not round-robin across iterations.
            List<Node> body = new ArrayList<>();
            for (Link link : node.nextLinks()) {
                if (conditionTest(execution, link.when(), true)) {
                    body.add(link.nextNode());
                } else {
                    // A loop's unequal conditional link is a dead path just
                    // like a fork's: joins reachable from it must be told so
                    // they do not wait for a branch this iteration never took.
                    skipAhead(execution, link, frontier);
                }
            }
            for (Node member : body) {
                walk(execution, member, boundary);
            }
        }
    }

    /**
     * Resolves the {@code $in} meta into an iterator: a list, an iterable, a
     * context key holding either, or a {@code "start...end"} /
     * {@code "start:end:step"} range string.
     */
    private Iterator<?> loopIterator(FlowExecution execution, Node node) {
        Object inKey = node.metadata("$in");

        Object inObj;
        if (inKey instanceof List) {
            inObj = inKey;
        } else if (inKey instanceof String inKeyStr) {
            if (!inKeyStr.contains(":") && !inKeyStr.contains("...")) {
                inObj = execution.context().getAs(inKeyStr);
            } else {
                inObj = Stepper.from(inKeyStr);
            }
        } else {
            throw new FlowException(
                "Node '" + node.id() + "' has $in=" + inKey
                    + " — expected a list, a context key holding one, or a"
                    + " \"start...end\" / \"start:end:step\" range string"
            );
        }

        if (inObj instanceof Iterator) return (Iterator<?>) inObj;
        if (inObj instanceof Iterable) return ((Iterable<?>) inObj).iterator();
        throw new FlowException(
            "Node '" + node.id() + "' resolves $in=" + inKey + " to "
                + (inObj == null ? "nothing" : inObj.getClass().getName())
                + " — the context key must hold a List/Iterable, or $in must be a"
                + " list literal or a range string"
        );
    }

    /**
     * Re-arms everything a new LOOP-body iteration must start fresh: join
     * counters/provisional dead-ends and nested iterating LOOP claims. Both
     * sets are discovered once per (graph, loop node) per evaluation.
     */
    private void resetLoopBody(FlowExecution execution, Node loopNode) {
        ExecState.LoopBody body = execution.execState().loopBody(
            execution.scope(), loopNode.graph(), loopNode.id(), () -> loopBody(loopNode));
        Graph graph = loopNode.graph();
        for (String joinId : body.joins()) {
            execution.execState().joinReset(execution.scope(), graph, joinId);
        }
        for (String loopId : body.loops()) {
            execution.execState().resetLoop(execution.scope(), graph, loopId);
        }
    }

    /** Joins and nested iterating LOOPs reachable from this LOOP's body. */
    private static ExecState.LoopBody loopBody(Node loopNode) {
        List<String> joins = new ArrayList<>();
        List<String> loops = new ArrayList<>();
        Set<Node> visited = new HashSet<>();
        ArrayDeque<Node> queue = new ArrayDeque<>();
        for (Link link : loopNode.nextLinks()) queue.add(link.nextNode());
        while (!queue.isEmpty()) {
            Node n = queue.poll();
            if (!visited.add(n)) continue;
            if (n == loopNode) continue;               // cycle safety (graphs are DAGs)
            if (n.type() == NodeType.END) continue;    // the body ends at END
            if (isAnyJoin(n)) joins.add(n.id());
            if (n.iterates()) loops.add(n.id());
            for (Link link : n.nextLinks()) queue.add(link.nextNode());
        }
        return new ExecState.LoopBody(List.copyOf(joins), List.copyOf(loops));
    }
}
