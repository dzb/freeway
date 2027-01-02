# Design Decisions

Key architectural decisions and the reasoning behind them.

## Striped Lock for Singleton Concurrency

**Status: superseded twice.** Stripes were collapsed back to one
`REALIZE_LOCK` soon after (cross-stripe deadlock when two singletons depend on each other), and
the "self-consistency" batch then made cached dispatch lock-free outright: a realized singleton is
published into the CHM before any reader can see it, so `realize()` answers cache hits before the
lock and `REALIZE_LOCK` now serializes only first-time construction plus the close seal. Kept as
the trajectory that taught us the hot path was the problem.

**Decision (original):** Replace `synchronized (targetCache)` with 64-way striped locking for singleton creation in `ServiceRuntime.realize()`.

**Why:** The global lock serialized all singleton creation, creating a bottleneck during startup (dense service creation) and lazy-load concurrency. Channeling contention to 64 stripes via `key.hashCode() & STRIPE_MASK` provides per-key serialization without global serialization.

**Key constraint:** `synchronized` (reentrant) over `ConcurrentHashMap.computeIfAbsent`. `computeIfAbsent` throws "Recursive update" on reentrant calls for the same key, which occurs with proxy-based lazy resolution in circular dependency scenarios. `synchronized` is inherently reentrant.

```java
Object lock = lockStripes[key.hashCode() & STRIPE_MASK];
synchronized (lock) {
    Object cached = targetCache.get(key);
    if (cached == null) {
        cached = binding.directInstance();
        targetCache.put(key, cached);
    }
    return binding.type().cast(cached);
}
```

**See also:** `ServiceRuntime.java:80-91` (`freeway-ioc`)

---

## Shutdown Exception Aggregation

**Decision:** Accumulate all shutdown-phase exceptions into a single `RuntimeException` with suppressed exceptions. Always print to stderr unconditionally, then rethrow.

**Why:** Shutdown involves multiple sequential steps (publish lifecycle event → stop hooks → close container → log). A failure in an earlier step should not prevent later steps from running. Previously, early shutdown exceptions silently swallowed later failures. The new approach:

- Each step wraps its exception via `accumulate()` (null-safe suppression chaining)
- After all steps, `failure.printStackTrace(System.err)` outputs everything (SLF4J may be unavailable during shutdown)
- Rethrows the aggregated failure so callers know shutdown was incomplete
- Sets `state = FAILED` on error

**See also:** `AppRuntimeDefault.close()`

---

## Flow-state trace: the one dual-shape read that stays

**Status: superseded.** The v3 redesign deleted `FlowTrace`, `NodeRecord` and the pause/resume
machinery outright (replay-and-skip is not durability, and `FlowContext.toJson()` is now
diagnostics-only), so the dual-shape read it defended no longer exists.

**Decision (original):** `FlowContextImpl` reads the serialized `trace` field as an object, and — only if that
fails — as a JSON **string** containing the object.

**Why:** the string shape is what earlier versions wrote into flow-state documents. Those documents
live outside the framework (persisted by applications, handed between nodes), so this is not API
compatibility but data that already exists: the same category as a migration table holding rows
written by an older release. Both shapes are read, and the object shape is written.

**Removal condition:** when no deployment can still hold a pre-1.5.2 state document. Until then the
branch stays, and the graph-definition side deliberately has no such branch (v1 documents are
rejected, never converted).

## AST Caching for ExprEvaluator

**Decision:** Cache compiled expression ASTs in a `LinkedHashMap` LRU cache (max 512 entries, access
order) wrapped in `Collections.synchronizedMap`. A `ReentrantReadWriteLock` was tried first and
**removed**: with `accessOrder=true` every read is a structural modification (the entry moves in the
linked list), so a shared read lock is unsound — the cache corrupted under concurrency. `synchronizedMap`
serializes the whole operation and is the honest shape for an LRU.

**Why:** The flow engine evaluates the same condition expression repeatedly across graph traversals. Previously, every `evalCondition()` call re-parsed the expression from scratch. The cache stores the AST after first parse; subsequent evaluations skip parsing entirely.

```java
private static final Map<String, AstNode> CACHE = new LinkedHashMap<>(512, 0.75f, true) {
    protected boolean removeEldestEntry(Map.Entry<String, AstNode> eldest) {
        return size() > 512;
    }
};
```

The `match()` method contains a fix where operator characters (like `!`) skip ident-boundary validation — `!isIdentStart(token.charAt(0))` prevents `!active` from being incorrectly rejected. `ExprEvaluator.validate(expr)` runs the same compilation without evaluation, which is how the graph builder compiles every `when` at build time.

**See also:** `ExprEvaluator.java` (`freeway-flow`)

---

## HTTP Body/Multipart Size Limits

**Decision:** Add `maxBodySize` (default 10MB) to `HttpServerConfig` and `maxPartSize` to `MultipartForm.parse()`.

**Why:** Without size limits, large HTTP bodies or multipart uploads can cause OOM by consuming all available heap. The limit is applied at the read boundary: the server rejects bodies exceeding the configured maximum before buffering them entirely.

```java
public static final long DEFAULT_MAX_BODY_SIZE = 10 * 1024 * 1024L; // 10MB
```

When exceeded, a `BodyTooLargeException` is thrown and mapped by the built-in `ErrorMapper` default to a 413 `ErrorResponse` (the server writes it).

**See also:** `HttpServerConfig.java`, `MultipartForm.java` (`freeway-http`)

---

## Container API: Remove `inject()`, Add `create()`

**Decision:** `Container.inject(Object)` was removed. `Container.create(Class<T>)` added as the public API.

**Why:** `inject()` was a "half measure" encouraging `new X() + container.inject(x)` — an anti-pattern where the caller manages part of the lifecycle and the container manages the rest. `create()` provides a clean contract: constructor injection + field injection, **no lifecycle callbacks** — `@PostConstruct` belongs to the managed path (this entry originally listed it; corrected in 1.5.6, see the note under *PendingHandler* below) — caller owns the lifecycle, no caching, no container management. The name `create()` was chosen over `instantiate()` as more idiomatic.

Final Container API: `get(Class)`, `get(Class, String)`, `extension(Class)`, `create(Class)`, `close()`.

**See also:** `Container.java` (`freeway-ioc`)

---

## Route Record: Remove `handlerType` Field

**Decision:** The `Route` record went from 4 fields to 3 (`method`, `path`, `handler`). The `handlerType` field and its accessor were removed.

**Why:** The 4-field version created an awkward "either handler or handlerType" invariant that shifted validation complexity into every consumer. By moving class-based lazy resolution into `PendingHandler` (a `RouteHandler` wrapper), the record itself has no special cases — it always carries a resolved `RouteHandler`. Factory methods like `Route.get("/path", MyHandler.class)` internally create `new PendingHandler(MyHandler.class)`.

**See also:** `Route.java`, `PendingHandler.java` (`freeway-http`)

---

## RouteIndex: Remove Container Dependency

**Decision:** `RouteIndex` constructor no longer accepts a `Container` parameter. Container-dependent resolution of lazy handlers moved to `HttpModule`'s provider function.

**Why:** `RouteIndex` is a pure data structure (trie-based path matcher) — it should not know about IoC. The Container dependency was leaked into it because class-based handlers needed resolution during construction. The fix:

1. `HttpModule` binds `RouteIndex` via a provider function
2. The provider resolves all `PendingHandler` instances by calling
   `lh.resolve(() -> c.create(lh.handlerType()))` — a supplier, so the route
   package still does not name the container
3. Expands `RouteGroup` contributions once and passes the final, resolved routes to
   `new RouteIndex(routes)` (same shape as `WebSocketIndex`)

This keeps the IoC dependency boundary at the Module level, identical to the `freeway-db` pattern.

**See also:** `HttpModule`'s `RouteIndex` binding and `resolveHandler`, `RouteIndex`, `PendingHandler`

---

## Class-Based Contribution Via `Contribution.addDeferred(Class)`

**Decision:** `binder.contribute(T).addDeferred(MyImpl.class)` defers instantiation and injection until after all bindings are registered.

**Why:** When `addDeferred(Class)` is called during `bind()`, the container's bindings are not yet fully registered — so `container.create(implClass)` would fail if `MyImpl` depends on bindings from the same module. The solution defers instantiation until after **every** module's `bind()` has run — a contributed class may depend on services declared by any module regardless of declaration order:

```java
List<Runnable> pendingCreates = new ArrayList<>();

// In addDeferred(Class):
pendingCreates.add(() -> {
    V instance = container.create(implClass);
    deferred.apply(ext.add(id, instance));
});

// Bindings are registered per module (flushPending), then after the last
// module's bind() the class contributions drain (ContributionStore.constructEntries):
for (var action : pendingCreates) action.run();
```

The auto-generated id uses snake_case from the class name (`MyHandler` → `"my_handler"`). `DeferredOrdering` stores `before/after` ordering constraints during `addDeferred(Class)` and applies them to the real `Ordering` at flush time.

**See also:** `BinderImpl.java`, `Contribution.java` (`freeway-ioc`)

---

## Three-Layer Architecture

```
freeway-commons         zero deps
 ├─ freeway-ioc         depends on commons
 │   ├─ freeway-http    depends on ioc + commons
 │   └─ freeway-flow    depends on ioc + commons
 └─ freeway-db          depends on commons (ioc optional)
```

**Decision:** `freeway-db` makes IoC optional — it is independently usable with only `freeway-commons`. `DbModule` bridges it to the container.

**Why:** A database access layer should be testable standalone and usable in non-IoC contexts. The IoC integration is contained entirely in `DbModule` — a gateway module that wires standalone DB types to IoC scopes/configuration. `freeway-http` follows the same pattern: `HttpModule` is the sole IoC-aware entry point; the rest of `freeway-http` has no dependency on `freeway-ioc`.

---

## `.primary()` for Implementation Selection

**Decision:** Default implementations are bound without `.primary()`. Alternative implementations are bound with `.primary()` for automatic selection.

**Why:** Avoids config keys for engine/pool/dialect selection. Adding the extension module to the classpath is sufficient — the container resolves the `.primary()` binding automatically. Same pattern across:

- HTTP engine: `FreewayHttpEngine` (built-in, no `.primary()`) vs `UndertowEngine` (with `.primary()`)
- Connection pool: `PoolDefault` (built-in) vs `HikariPool` (with `.primary()`)
- DB dialect: selection is by id, not `.primary()`; custom dialects bind under their `dialectId()`

---

## PendingHandler Resolution Strategy

**Status: renamed from `LazyHandler`, and the index check restored.** The
mechanism is unchanged; the name and one missing check are not.

**Why rename.** The old name claimed laziness the implementation never had:
`HttpModule` resolves every class-based route while building the `RouteIndex`
(its provider, reached at startup via `HttpServer`), so there is no match-time
resolution path. That was not only inaccurate — it had a cost. `WebSocketIndex`
refuses an unresolved endpoint when its index is built; `RouteIndex` had no
such check, so the same mistake surfaced on the first matching request from
inside dispatch, naming only a class. One index had the check and the other
did not, and the likeliest reason is that "lazy" made the check look
unnecessary. `PendingHandler` states the two phases and claims nothing about
when they happen.

**The check, restored.** `RouteIndex` now refuses a class route that reached it
unresolved, naming the route, the class, who normally resolves it, and the way
out — the same rule `WebSocketIndex` applies to endpoints. An index built by
hand is still supported: the caller who holds the container resolves each
wrapper before indexing, and `expand()` must be called once, so the expansion
that is resolved is the expansion that is indexed.

**The instance is caller-owned.** `HttpModule` builds handlers with
`Container.create`, which resolves constructor and `@Inject` dependencies but
runs **no** `@PostConstruct`** — the handler is a singleton whose lifetime is
the server's, so lifecycle belongs with a binding. Earlier text here said the
instance was created "with `@PostConstruct`"; that stopped being true when
`create` became `new` plus dependency resolution.

**Decision:** `PendingHandler.resolve()` uses DCL (double-checked locking) with `volatile`, and takes a `Supplier<RouteHandler>` — the route package never sees the container, so `HttpModule` supplies the factory.

```java
RouteHandler resolve(Supplier<RouteHandler> factory) {
    RouteHandler h = resolved;
    if (h == null) {
        synchronized (this) {
            h = resolved;
            if (h == null) {
                resolved = h = factory.get();
            }
        }
    }
    return h;
}
```

**Why:** DCL provides thread-safe lazy initialization with minimal overhead on the fast path (a single volatile read). `resolve()` is public but only called during module wiring (by `HttpModule`), not on the request path. The `handle()` method throws if `resolved` is null — this is a programming error guard (must call `resolve()` before handling) rather than a fallback.

**See also:** `PendingHandler.java`

---

## DeferredOrdering: Bridge bind() → drain()

**Decision:** A lightweight `DeferredOrdering` stores `before/after` ordering constraints during `bind()` and applies them post-instantiation.

**Why:** `addDeferred(Class)` defers instantiation until after all modules have bound (`ContributionStore.constructEntries()`), but the caller specifies ordering at `bind()` time. `DeferredOrdering` captures those ordering constraints eagerly and replays them onto the real `Ordering` (from `ext.add(id, instance)`) once the instance is created. This matches `Extension.Entry`'s behavior (append-only `before`/`after` lists). After composition the stores are sealed, so a deferred handle used later fails loudly instead of buffering constraints nothing will replay.

**See also:** `ContributionStore.DeferredOrdering`

---

## Utility Naming Convention

**Decision:** Framework-provided implementations use the naming convention `XDefault` (e.g. `AppRuntimeDefault`, `JsonCodecDefault`, `RequestContextDefault`, `CoercerDefault`).

**Why:** `XDefault` keeps the interface name dominant in alphabetized lists and imports. The name reads as "the default X" rather than "a default of X." The alternative `DefaultX` was rejected because it submerges the interface name.

---

## Flow Single Canonical Graph Spec

**Decision:** `Graph` is built exclusively from the canonical `GraphSpec` blueprint (`id/title/driver/version/entry/meta/nodes/links`). The legacy solon-flow v1 `layout` format (per-node embedded `link`, implicit auto-linking, `when`/`condition` aliases) was removed; `Graph.fromText()` accepts only the canonical shape and `Graph.toMap()`/`toJson()` serialize it.

**Why:** v1's auto-linking and auto-generated ids made the graph topology a function of array order — the same definition could produce different graphs. The canonical `(V, E)` representation is order-independent, declares exactly one entry, validates every link reference, and computes BFS reachability at `create()` time. Removing the v1 adapter deleted ~560 lines and eliminated the dual-format surface.

```
JSON → GraphSpec.normalize() → new Graph
```

**See also:** `GraphSpec.java`, `NodeSpec.java`, `LinkSpec.java` (`freeway-flow`)

---

## Flow Driver Extension Point

**Decision:** `FlowDriver` is a contributed extension point (`binder.contribute(FlowDriver.class)`).
`FlowModule` creates `FlowDriverDefault` with a container-backed
`HandlerResolver` (the `FlowContainer` adapter seam was deleted with v3);
custom drivers are contributed by id. Graphs select their driver via the
`"driver"` field (null/"" → `"default"`). The engine receives a plain
`Map<String, FlowDriver>`, assembled by `FlowModule` via `Extension.asMap()`.

**Why:** `FlowEngineDefault` receives a plain map and does not perform container
lookup itself, while users keep the standard Freeway extension mechanism. The
`Extension.asMap()` bridge converts named contributions into a plain map at the
module boundary. Custom drivers can be registered via `add("custom", driver)`
or `add(MyDriver.class)` (auto-instantiated via `container.create()`).

**See also:** `FlowModule.java`, `FlowEngineDefault.java`, `Extension.asMap()` (`freeway-flow`, `freeway-ioc`)

---

## Entry Node Type Preservation

**Decision:** `Graph.doAddNode()` does NOT force the entry node to `NodeType.START`. The entry node keeps its original type; execution starts from that node regardless.

**Why:** The previous behavior (promote entry→START) silently dropped task/loop behavior when the entry pointed to a non-START node. With type preservation, the frontier walk dispatches to the entry's actual type — an entry ACTIVITY runs its task, an entry LOOP iterates. This was the root cause of the (then-named) `loopNodeViaV2` test returning 0 executions when 4 were expected; it survives as `loopNodeViaEntry`.

**See also:** `Graph.java:doAddNode()` (`freeway-flow`)

---

## GraphSpec Cache Invalidation via owner.touch()

**Decision:** `NodeSpec` and `LinkSpec` carry a package-private `owner` reference back to `GraphSpec`. Every setter calls `touch()` → `owner.invalidate()`, which clears the cached BFS order. Normalization runs fresh on each `create()`/`toMap()` call.

**Why:** Extracting the inner classes broke the implicit cache invalidation (inner classes had direct access). The `touch()` pattern restores it without exposing internals — `owner` is package-private, `touch()` is private, `invalidate()` is package-private. This guarantees that `create()` after any mutation always sees the correct graph state.

**See also:** `GraphSpec.java`, `NodeSpec.java`, `LinkSpec.java` (`freeway-flow`)

---

## unreachable nodes in serialization

**Decision:** `nodesInCompileOrder()` returns all nodes — BFS-reachable first, then unreachable appended. `toMap()` and `toJson()` serialize the complete node set.

**Why:** The previous implementation only returned BFS-reachable nodes, causing unreachable nodes to silently disappear from JSON output. This broke round-trip fidelity — a graph loaded from JSON, modified, and re-serialized would lose nodes. The new approach preserves all nodes while keeping the compilation order optimized for reachable paths.

**See also:** `GraphSpec.java:nodesInCompileOrder()` (`freeway-flow`)

---

## Subgraph Driver Re-resolution

**Decision:** `FlowExecution.runGraph()` calls `engine.driver(graph)` to resolve the subgraph's own driver, rather than reusing the parent's.

**Why:** Subgraphs define their own `"driver"` field. Blindly propagating the parent's driver meant subgraphs with custom drivers would silently use the wrong one. The fix creates a new `FlowExecution` with the correctly resolved driver. The same `ExecState` instance is shared between parent and subgraph, while the subgraph invocation gets its own scope token for join/loop/dead-end bookkeeping.

**See also:** `FlowExecution.java:runGraph()` (`freeway-flow`)

---

## Exception Wrapping Strategy

**Decision:** `FlowEngineDefault.task_exec()` and `condition_test()` propagate `IllegalStateException` and `IllegalArgumentException` unwrapped. All other non-`FlowException` throwables are wrapped in `FlowException`.

**Why:** Configuration errors (no container for `@name`, unknown driver id) carry clear diagnostic messages. Wrapping them in a generic `FlowException("The task handle failed: g / a")` buried the root cause. The stratification preserves diagnostic clarity for setup errors while still wrapping unexpected runtime failures with graph context.

**See also:** `FlowEngineDefault.java:task_exec()`, `FlowDriverDefault.java:resolveHandler()` (`freeway-flow`)

---

## FlowOptions Defensive Copy

**Status: superseded.** The v3 redesign deleted `FlowOptions` entirely — the interceptor chain is
contributed as an `Extension<FlowInterceptor>` and frozen at load, so there is no per-eval mutable
list to copy and the accumulation bug class this worked around is structurally gone.

**Decision (original):** `FlowEngineDefault.run()` always creates a new `FlowOptions` instance. If a non-null `options` is passed, its interceptor list is copied to the new instance before adding engine-level interceptors.

**Why:** `FlowOptions.DEFAULT` is a public static singleton. The previous code mutating it via `options.interceptorAdd(interceptorList)` caused interceptor accumulation across multiple `eval()` calls sharing the same `DEFAULT` instance.

**See also:** `FlowEngineDefault.java:run()` (`freeway-flow`)

---

## Gateway Dead-End Detection

**Decision:** A run that never reaches its END node now fails loudly. Three gateway dead ends — an EXCLUSIVE node that matched no condition and has no default link, and INCLUSIVE/PARALLEL joins that never received all their incoming branches — are recorded on `ExecState` and surfaced as a `FlowException` when the evaluation completes. Previously such runs reported "success" with execution silently stopped short of END.

**Why:** A graph that stops mid-way is a workflow defect; silently returning success hid it from callers and tests. The mechanism:

- `ExecState` keeps a concurrent `Set<DeadEnd>` keyed per `(graphId, nodeId)`. An EXCLUSIVE node records a dead end when it matches no condition and has no default link (still logged as a warning). Joins record a *provisional* dead end each time they are entered but cannot activate; the final branch clears it. In 1.5.6 that increment → decide → mark/clear transition was collapsed into one step under the join node's own monitor (`ExecState.join`, with `joinReset` for a LOOP re-arm): the count and the marker used to live in two structures, so a branch preempted between them could re-mark a join that had already activated and report a dead end for a graph that ran to completion.
- The completion check in `run()` throws `FlowException("Graph '...' did not complete: dead end at node '...'")`, naming the stuck node and graph. **Exemption:** a run ended via `stop()` is not a dead end (stopping is intentional); an interceptor veto that never proceeds simply records nothing. v1/v2-era `interrupt()` and resume-replay exemptions retired with those mechanisms.
- Sub-graph evals share the parent's `ExecState` (passed through `FlowExecution.runGraph()`), but each invocation carries its own scope token. Join counters, loop claims and dead-end markers are keyed by `(scope, graph, node)`, so concurrent or repeated subgraph calls are isolated; a child dead end fails its own `engine.run` and propagates as an exception to the caller.

**See also:** `ExecState.java:DeadEnd` / `ExecState.join` / `ExecState.joinReset`, `FlowEngineDefault.java:run()` / `exclusiveOut()` / `joinArrived()` (`freeway-flow`)

---

## Expression Short-Circuit Evaluation

**Decision:** `&&` / `||` (and `and` / `or`) evaluate the right operand lazily: `false && (x - 1)` yields `false` without evaluating `(x - 1)`.

**Why:** The previous implementation evaluated both operands eagerly before applying the boolean operator, so a guarded expression like `flag && data.count > 0` could throw on `null` data even when `flag` was false. Short-circuiting matches conventional boolean semantics and makes guards safe. All other operators stay eager.

**See also:** `ExprEvaluator.java:BinaryOp.eval()` (`freeway-flow`)

---

## Unary Minus Support

**Decision:** The expression grammar now supports unary minus (`-x`, `-(a+b)`, `--x`) and unary plus, in addition to `!` / `not`. Unary minus is type-preserving for the boxed numerics: `-5` stays an `Integer`, `-9223372036854775807` stays an exact `Long` (no double rounding), `-1.5` stays a `Double`. Non-numeric operands throw `FlowException("Cannot negate non-numeric value: ...")` — the same error family as binary subtraction.

**Why:** Signed values previously had to be encoded as `0 - x` or parenthesized expressions. Unary chains recurse without passing through `primary()`, so they count against the same nesting-depth budget (`MAX_NESTING_DEPTH`) as `!`, keeping the recursion guard intact.

**See also:** `ExprEvaluator.java:UnaryOp.eval()` / `negate()` (`freeway-flow`)

---

## Mixed Number/String Comparison

**Decision:** Comparing a `Number` with a `String` (e.g. a JSON value like `"score":"90"` against a numeric literal) compares numerically when the string parses as a number — `"10" > 9` is `true`, and `"10" == 10` holds. Non-numeric strings fall back to lexicographic `compareTo` ordering (and to plain equality for `==`), keeping the pure-string and pure-number paths untouched.

**Why:** JSON data arrives as strings; without this, `"10" > 9` compared lexicographically (where `"10" < "9"` is `true`), silently inverting the intended ordering. Parsing tries `Long` first (exact, no precision loss), then `Double`, and returns `null` for non-numeric strings so callers can fall back to the previous behavior.

**See also:** `ExprEvaluator.java:cmp()` / `eq()` / `parseNumericString()` (`freeway-flow`)

---

## Atomic $for LOOP Claim

**Decision:** A `$for` LOOP node is claimed atomically per `(graph, node)` under a per-loop monitor; the claim is held for the whole evaluation, including after an empty or completed iteration. The LOOP node's data/task runs before `$in` is resolved, and two PARALLEL branches reaching the same loop — before, during, or after the first branch completes — cannot both run it: only the claiming branch runs the task and body, later arrivals skip the whole node. Re-entry that is legitimate is explicit: nested LOOP claims are reset at each enclosing iteration start, and a new sub-graph invocation gets a fresh scope token (and therefore fresh claims).

**Why:** Popping an exhausted iterator made a completed run look unclaimed, so a sibling branch arriving later (or any second arrival when `$in` was empty) re-ran the loop and duplicated its side effects. Keeping the claim until an explicit scope reset preserves one activation per loop entry while still letting an outer loop iteration or repeated sub-graph call run the inner loop again.

**See also:** `FlowEngineDefault.java:loopRun()` / `ExecState.claimLoop()` / `resetLoop()` / `resetLoops()` (`freeway-flow`)

---

## Loop-Body Join Counter Reset

**Decision:** At the start of every `$for` iteration, the engine resets the INCLUSIVE/PARALLEL join counters (and their provisional dead-ends) for every join node inside the loop body, plus the claims of nested iterating LOOP nodes. Both sets are discovered in one traversal and cached per (graph, loop node) per evaluation in `ExecState.loopBody`.

**Why:** Join counters are keyed per (graph, node) and only activation resets them. A fork-join inside a loop body that received fewer arrivals than expected in one iteration would carry that residue into the next — the next iteration could falsely activate early, or twice. Resetting per iteration makes each iteration start from a clean count and re-record a dead end only if the join is still short.

**See also:** `FlowEngineDefault.java:resetLoopBody()` / `loopBody()` / `ExecState.loopBody()` (`freeway-flow`)

---

## Parallel Join Runs After Branch Merge

**Decision:** A PARALLEL fork's branch walks stop at a convergence gateway
(an INCLUSIVE or PARALLEL join reachable from more than one of the fork's
branch roots). The last arrival queues the gateway on the fork boundary;
after every branch scope has committed, the fork coordinator runs the gateway
and its downstream in the fork's parent frame. A join reachable from only one
branch root is internal to that branch and keeps running inside its scope.
Nested forks compose: an inner fork's continuation inherits the outer boundary,
so a gateway shared with an enclosing fork stays deferred to that outer fork.

**Why:** Executing the gateway inside the last arriving branch's frame hid
every sibling's committed write behind that branch's fork-time snapshot; the
join and its successors read stale data and post-join writes could falsely
conflict with a sibling key. Stopping each branch at the convergence boundary
lets every branch commit first, so the merged view is what the gateway and
downstream observe.

**See also:** `FlowEngineDefault.java:parallelOut()` / `runDeferredJoins()` /
`parallelJoinBoundaries()` (`freeway-flow`)

---

## Flow Token Model: Single-Token DAG

**Decision:** Flow executes a single-token DAG per evaluation and per loop
iteration unit. Each link carries at most one token, and a join (INCLUSIVE or
PARALLEL with more than one incoming link) receives exactly one arrival from
each incoming link per activation unit. Graph validation enforces the shape
where it can: every branch of a join must be repeated by exactly the same chain
of iterating loops (all inside the same loop nesting chain, or all outside every
loop), and a nested loop that repeats only one side of a join is refused at
build time. A conditional link that is not taken is a dead path and is reported
to every reachable join (`skipAhead`), including conditions on a LOOP node's own
outgoing links.

**Why:** A join waits for `prevLinks().size()` arrivals; its counter and reset
policy are correct only when that count matches one token per branch per
activation unit. A branch repeated by a different loop — including an inner loop
on one side of an outer-loop sibling — arrives a different number of times, and
no reset policy can satisfy both sides. Duplicate or late token arrivals (for
example from a reconvergent path without a join, or an out-of-model nested-loop
shape) are explicitly outside the supported model: they are neither absorbed nor
replayed as a second downstream run. One model with a clear supported shape is
smaller and more predictable than a join state machine trying to infer intent
from extra tokens.

**See also:** `JoinDomains.java`, `FlowEngineDefault.java:loopRun()` /
`skipAhead()`, `ExecState.java:join()` (`freeway-flow`)

---

## Sub-Graph Per-Eval Interceptor Inheritance

**Status: superseded.** The problem it solved (per-eval interceptors missing sub-graph nodes, and
the double-merge hazard) is dissolved by v3's shape: there is exactly one interceptor chain per
engine, frozen at load, and `runGraph()`'s nested eval runs the same chain — every node of parent
and child is visited exactly once by construction.

**Decision (original):** Sub-graph evals inherit the caller's per-eval interceptors: `FlowExecution.runGraph()` stores the raw per-eval `FlowOptions` on the parent evaluation (`evalOptions`) and re-passes it to the sub-eval, so per-eval interceptors (`interceptFlow` / `onNodeStart` / `onNodeEnd`) cover sub-graph nodes too.

**Why:** Previously a sub-graph call lost the caller's per-eval interceptors — nodes inside the sub-graph ran with only engine-level interceptors. Only the *raw* options are propagated: each eval merges the engine-level interceptor list itself, so nested evals never run engine-level interceptors twice.

**See also:** `FlowExecution.java:runGraph()` / `evalOptions()`, `FlowEngineDefault.java:run()` (`freeway-flow`)

---

## Graph.fromText Version Gate

**Decision:** `Graph.fromText()` routes through `GraphSpec.fromText()` so it shares the same version gate as `GraphSpec`: only canonical current-version documents (since v3: `version=3` with `nodes` and `links`; v1 `layout` and v2 are rejected outright — no converters) load; anything else fails with the same clear `IllegalArgumentException` (naming the version field and any missing keys).

**Why:** The previous path (`GraphSpec.fromDom` directly) skipped the version check, so `Graph.fromText()` could accept non-canonical documents that `GraphSpec` rejected — the two entry points disagreed about what "a valid graph definition" means.

**See also:** `Graph.java:fromText()`, `GraphSpec.java:fromText()` (`freeway-flow`)

---

## FlowContext.putAll Null Filtering

**Status: reversed by the v3 redesign.** Silently dropping a null write meant `put(k, null)` left
the old value readable — the LOOP code had to work around it with `remove()`, the classic sign the
primitive was wrong. `put`/`putAll` now treat a null value as a clear: the key reads back null and
disappears from `containsKey` (the branch-layer sentinel stores the clearing inside a buffer).

**Decision (original):** `FlowContext.putAll(map)` skipped `null` values — consistent with `put()`, which did not store `null`.

**Why:** `Map.putAll` semantics would store a `null` value for a key, creating entries that `put()` would never create and that downstream readers must defensively handle. Unifying the two paths makes batch and single-key population behave identically.

**See also:** `FlowContext.java:putAll()`, `FlowContextImpl.java:putAll()` (`freeway-flow`)

---

## Design Philosophy

A summary of the project's architectural values as established in this session:

- **Small explicit APIs over future-proof abstractions.** Start with what's needed. Don't abstract for hypothetical future requirements.
- **Module as the IoC boundary.** IoC dependencies should not leak into the module's main codebase — they belong in the Module integration class.
- **Constructor injection for framework internals**, field injection acceptable for app code and config values.
- **No classpath scanning, no bytecode weaving.** Everything is explicit in `bind()`.
- **Records for value types.** `Route`, `HttpServerConfig`, `HttpServerConfig.Ssl` are records with compact constructors for validation.
- **Fail early and noisily.** Validation exceptions during construction, `BodyTooLargeException` during oversized request handling, shutdown exceptions always surfaced.
