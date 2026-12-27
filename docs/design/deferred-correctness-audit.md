# Deferred Correctness Audit

**Status:** partially resolved — see each finding's status. Fixed findings carry
regression tests in their module; 3.3's connection-shutdown path is fixed, with
peer-reset/blocked-writer edge coverage still pending; the
4.1 design proposal is implemented in
[construction-failure-cleanup.md](construction-failure-cleanup.md).  
**Audit baseline:** commit `73e1b399` (2026-12-15); statuses below reflect
subsequent fixes.  
**Scope:** `freeway-flow`, HTTP/2 in `freeway-http`, `freeway-ioc`,
`freeway-cloud` and `freeway-db`.  
**Rule:** a green suite is not evidence that a finding is closed. Each item
needs a focused failing test or deterministic harness before a production
change is attempted.

Related record: [HTTP package boundaries audit](http-package-boundaries.md).

## 1. Summary

| Module | Deferred findings | Risk | Existing nearby coverage |
|---|---|---|---|
| `freeway-flow` | parallel branch isolation and conflict timing; LOOP condition/dead-path interaction; late-arrival rerun; nested loop domain semantics | concurrent frontier bookkeeping, join state and branch write merging | `FlowEngineTest`, `FlowParallelContextTest`, `JoinMarkerAtomicityTest` |
| `freeway-http` | HTTP/2 closed-stream/trailer ordering; idle-timeout re-arm; `DataIn` linger and shutdown blocking writes | wire-level protocol state and shutdown ordering | `Http2ProtocolTest`, `Http2FlowControlTest`, `Http2FrameRobustnessTest` |
| `freeway-ioc` | constructor-failure partial resource cleanup; destruction order for entities completed during close callbacks | lifecycle ownership, locks and concurrent realization | `ContainerCloseTest`, `SealDrainLockTest`, `LifecycleCallbackTest` |
| `freeway-cloud` | `TracerDefault` cross-thread span finish; `ReadyHandler` timeout-check accumulation | thread-local/MDC ownership and unbounded blocked work | `ObserveTest`, `InboundTracingTest`, `HealthEndpointsTest` |
| `freeway-db` | nested `Sql` dialect rendering; nested SQL block comments; MySQL executable comments in statement splitting | dialect/parser meaning changes that can stay syntactically valid | `SqlTest`, `SqlTextParserTest`, `DialectSyntaxTest` |

## 2. Flow: Parallel Isolation and Loop Semantics

### 2.1 Parallel branch isolation and conflict timing

**Status: fixed for the fork-time snapshot.** Each branch now captures its
write frame at fork time, so a sibling cannot observe a write committed later
in another activation and a conflict is detected against that fork-time base.
Regression test
`inlineParallelSiblingConflictSeesForkTimeBaseAndIsolatedReads` in
`FlowEngineTest`; a task that escapes its branch frame is refused by
`FlowParallelContextTest`. Broader interleaving coverage remains useful as
test coverage rather than an open defect.

**Finding:** branch-local writes and conflict timing are the least obvious part
of the PARALLEL model. The engine isolates branch writes through
`FlowContextImpl`'s scoped branch frame and merges them through
`FlowBranching`; the merge order and the exact point at which a conflict is
detected relative to a completing branch, sibling merges and parent writes
have not been exhaustively pinned.

**Why it is deferred:** the current tests prove basic isolation and conflict
detection (`mergeJoinFailsOnConflictingBranchWrites`, nested parallel tests),
but a rewrite can accidentally change observable timing: which branch wins,
whether a partially completed sibling's writes are visible, and whether a
failed enclosing branch discards all nested writes. The frontier and branch
state cross `FlowEngineDefault.parallelOut`, `FlowContextImpl`,
`FlowBranching` and `ExecState`.

**Required before change:** a deterministic interleaving harness with explicit
latch points for branch start, write, merge and parent failure; tests for
conflict on the same key, different keys, `join: "shared"`, nested PARALLEL
fork/join, and an enclosing failure after a nested merge.

### 2.2 LOOP condition and dead-path interaction

**Status: fixed.** `FlowEngineDefault.loopRun` now reports every false outgoing
link condition through `skipAhead`, matching `fanOut`, so a join downstream of a
skipped loop link records the absent flow and can still activate; regression
`loopLinkConditionReportsDeadPathToJoin` in `FlowEngineTest`.

**Finding:** LOOP conditions can make a body path unreachable while the loop
also resets join bookkeeping for its body. The audit flagged the interaction
between condition-driven dead paths and `resetLoopBodyJoins` /
`skipAhead` as needing a complete invariant: a skipped path must neither leave
a join waiting forever nor make a later iteration observe a stale join count.

**Why it is deferred:** `FlowEngineDefault.loopRun`, `skipAhead` and
`resetLoopBodyJoins` share `ExecState`/`JoinArrivals` state. A small fix risks
changing loop termination or dead-path propagation for non-loop joins.

**Required before change:** model-level tests for a conditional path inside a
LOOP, a join with one dead path per iteration, empty/finally conditioned
loops, and a loop body with a nested conditional split feeding a join.

### 2.3 Late-arrival rerun

**Status: closed — outside the supported model.** The Flow model is simplified
to a single-token DAG: every edge carries at most one token per activation
unit, every join waits for exactly one arrival from each incoming link per
iteration unit, and duplicate/late token arrivals are not part of the model.
Graphs or executions that would deliver a late or extra token are unsupported
rather than absorbed or replayed; see the Flow token model entry in
[flow.md](flow.md).

**Finding:** a token that arrives after a join has already passed its arrival
threshold can interact with the rerun path. The audit flagged the case where
the join has fired and a later arrival causes downstream work to be visited
again instead of being absorbed by join state.

**Why it is deferred:** the join transition is atomic, but "already arrived and
advanced" versus "late token" is a state-machine question across
`ExecState.join`, `joinSkipped`, `joinReset` and the frontier loop. A narrow
change can suppress legitimate re-entry from loops or sub-graphs.

**Required before change:** a trace test that records node visits for late
arrivals after normal completion, after a skipped path, and across a loop
iteration boundary; assert exactly-once downstream execution where required.

### 2.4 Nested loop domain semantics

**Status: fixed.** `JoinDomains` now requires every branch of a join to be
repeated by exactly the same chain of iterating loops (and rejects independent
loops sharing a branch); a nested loop repeating only one side is refused at
graph construction. Regression tests
`nestedLoopDeclarationOrderDoesNotChangeTheLoadVerdict` and
`joinWhollyInsideInnerLoopRunsOncePerInnerIteration` in
`JoinMarkerAtomicityTest`. The ancestor-loop set is cached per node, guarded by
`deeplyNestedLoopsDoNotMakeJoinDomainValidationCubic` in the same class.

**Finding:** `JoinDomains` assigns join branches to an outermost loop domain,
and LOOP execution tracks per-loop join stacks/resets. The audit flagged nested
loop domain attribution: a join whose branches live at different nesting
levels must not be accepted or rejected solely by the current outermost-domain
rule, especially when a nested loop can re-repeat only one side.

**Why it is deferred:** domain assignment is a graph-level validation rule,
while runtime resets are execution-level. Changing one without the other can
turn a valid graph into a permanent wait or admit a graph that cannot converge.

**Required before change:** validation tests for mixed outer/inner-loop
branches, joins wholly inside an inner loop, a join outside all loops, and a
join fed by a sub-graph; then runtime tests for each accepted shape.

## 3. HTTP/2: Protocol State and Shutdown Ordering

### 3.1 Closed-stream and trailer ordering

**Status: fixed.** `Http2Connection` no longer rejects a HEADERS block on an
existing stream for having a lower stream id than a newer stream; trailers
after `END_STREAM` reset only that stream, trailers without `END_STREAM` are
rejected, and header blocks on closed streams are decoded to keep HPACK state
in sync before the stream reset. Regression tests
`h2cAcceptsTrailerOnOlderOpenStreamAfterHigherStreamOpened` and
`h2cHeadersAfterEndStreamResetOnlyThatStream` in `Http2ProtocolTest`.

**Finding:** the HTTP/2 connection must decide whether a HEADERS/DATA frame is
a trailer, a new request, or a frame for an already-closed/reset stream. The
audit flagged the ordering state machine around closed streams and trailer
blocks: a trailer with `END_STREAM`, fragmented trailers, late DATA after a
stream reset and a second HEADERS on an existing stream all reach adjacent
branches in `Http2Connection` and `Http2Stream`.

**Why it is deferred:** this is an RFC 9113 stream-state and error-scope rule
(connection error versus stream reset). The existing protocol tests cover
several happy and failure cases, but not the complete transition matrix.
Changing the branch order can turn a legal stream into a connection-level
GOAWAY or hide a protocol violation.

**Required before change:** an explicit stream-state table for idle/open/
half-closed/closed/reset with every frame type, plus wire tests for multiple
streams sharing the connection.

### 3.2 Idle-timeout re-arm

**Status: fixed.** When the stream map drains, `Http2Connection` schedules an
idle check for the configured read timeout that closes the connection unless a
new stream or frame arrives; this covers the last stream closing on a handler
thread while the reader is blocked with timeout 0. Regression test
`h2cConnectionClosesAfterLastStreamFinishesAndIdleTimeoutElapses` in
`Http2ProtocolTest`.

**Finding:** `Http2Connection.updateReadTimeout` arms the socket read timeout
only when the connection has no open streams and runs at frame boundaries.
The audit flagged re-arm behavior across stream transitions (open → close,
half-closed, partially read frame, settings/window updates) and the boundary
where the timeout changes while another stream remains active.

**Why it is deferred:** a wrong re-arm either tears down an active multiplexed
connection or lets an idle connection retain the socket forever. Timing tests
are inherently noisy unless they assert the state transition rather than wall
time.

**Required before change:** an injectable socket/read-timeout seam or state
assertion for `currentSoTimeout`; tests for idle → active → idle, multiple
streams, and close during a blocked read.

### 3.3 `DataIn` linger and shutdown blocking writes

**Status: partially fixed.** Connection shutdown now calls
`Http2Stream.closeForConnectionShutdown()`, which aborts `DataIn` before close
so an unread stream cannot hold shutdown for its 500ms linger. Normal response
completion keeps the bounded linger. The peer-reset and blocked-writer
interleavings below still need focused tests before a broader rewrite.

**Finding:** an already-answered request uses `Http2Stream.DataIn` linger
close (bounded bytes and time) to drain or reset the upload. The audit flagged
the interaction of that linger path with connection/stream shutdown and
blocking writes: shutdown may wait on a writer while the reader is lingering,
or a reset may race the stream's final response write.

**Why it is deferred:** `DataIn.drainBounded`, `Http2Stream.close`,
`Http2ResponseWriter` and connection shutdown share socket, queue and virtual-
thread state. A local fix can leave a stream or connection stuck during
shutdown.

**Required before change:** tests with a blocked uploader, a blocked response
writer, `close()`/shutdown during linger, and a peer that stops reading;
assert bounded shutdown and no leaked worker/stream state.

## 4. IoC: Constructor Failure and Close-Callback Ordering

### 4.1 Partial resource cleanup on constructor failure

**Status: fixed.** `ContainerImpl.initialize` now destroys an instance whose
field injection or `@PostConstruct` fails (`@PreDestroy` then
`AutoCloseable.close`, cleanup failures suppressed under the initialization
failure) across singleton, PROTOTYPE and BOUNDARY scopes without publishing it;
allocation failure remains the constructor/provider's ordinary Java
responsibility. No tracking helper was added. See
[construction-failure-cleanup.md](construction-failure-cleanup.md); regression
coverage in `ConstructionFailureCleanupTest`.

**Finding:** the lifecycle contract begins once a target exists: `Shutdown`
owns realized targets, while a constructor or provider that throws after
acquiring a resource leaves no managed instance to receive `@PreDestroy` or
`AutoCloseable.close()`. Dependencies realized during the failed attempt are
owned by their own bindings, but the partially constructed object's own
resources have no recovery path.

**Why it is deferred:** Java does not expose a failed constructor's `this` for
cleanup; changing this would require an explicit factory/resource policy or a
new construction contract. Doing it inside `ServiceRuntime`/`BindingImpl`
without a contract would create surprising cleanup on exceptions and could
double-close successful dependencies.

**Required before change:** define whether cleanup is the constructor's
responsibility or a new explicit lifecycle contract; tests for constructor
throwing after opening a resource, provider throwing, and a dependency that
was successfully realized before the failure.

### 4.2 Destruction order for entities completed during close callbacks

**Status: fixed.** `Shutdown` now runs `@PreDestroy` and close as alternating
phases until every target has both: a service realized by a `close()` callback
is picked up by the next pre-destroy pass before it is closed, and the loop is
bounded. Regression test
`serviceRealizedInCloseCallbackReceivesPreDestroyBeforeClose` in
`ContainerCloseTest`.

**Finding:** `@PreDestroy` and close callbacks may resolve new services while
the container is closing. `ContainerImpl.close` runs the main drain, seals the
runtime and then runs the final drain; `Shutdown` revisits targets until stable
and defers the `EventBus` close. The audit flagged the exact destruction order
when a callback-created entity completes concurrently with another callback or
with the final seal.

**Why it is deferred:** the current code deliberately runs callbacks outside
the realize lock to avoid deadlocks, and tests cover a callback joining a
worker and a target realized during drain. The remaining ordering surface is a
concurrent completion race with lock/seal boundaries, not a simple callback
test; changing it risks deadlock or double-destroy.

**Required before change:** a model of the lock/seal/drain phases with explicit
concurrent completion points; tests for two callbacks realizing services,
callback-created entity completing during final drain, close from a worker,
and failure accumulation without re-running callbacks.

## 5. Cloud: Tracing and Readiness

### 5.1 `TracerDefault` cross-thread span finish

**Status: fixed by making thread ownership explicit.** A span's ambient context
and MDC mirror belong to its opening thread; closing it from another thread is
refused with `IllegalStateException` instead of leaving stale owner-thread
state or racing the span stack. Async work propagates `InvocationContext` and
opens/closes its own child span on the worker. Regression test
`closingSpanFromAnotherThreadIsRefusedAndLeavesOwnerStateIntact` in
`ObserveTest`.

**Finding:** `TracerDefault` stores an opening-thread frame and MDC snapshot.
`MdcSpan.restoreThreadState` pops the span under the frame lock when closed
from another thread, but intentionally does not restore the closing thread's
ambient context or MDC to the opener's frame; the span's owner state is left
to its own thread. The audit flagged finish/unwind ordering for cross-thread
close (async continuation, worker completion, out-of-order close) and the
metrics timer's close-thread timing.

**Why it is deferred:** thread-local/ambient restoration and MDC ownership are
subtle; a fix can leak stale spans on the opener thread or overwrite another
thread's context. Existing tests cover same-thread spans and basic cross-
thread behavior, not every completion order.

**Required before change:** a deterministic owner/worker handoff test with
ambient context and MDC assertions on both threads; nested spans closed out of
order; close racing with owner-thread span creation; span metrics recorded
once.

### 5.2 `ReadyHandler` timeout-check accumulation

**Status: fixed.** `ReadyHandler` keeps one outstanding check per contributor;
while a timed-out check is still running (for example, a contributor ignoring
interruption), later probes immediately report that contributor unhealthy
instead of spawning another virtual thread. Regression test
`blockedContributorDoesNotAccumulateChecksAcrossProbes` in
`HealthEndpointsTest`.

**Finding:** `ReadyHandler.withTimeout` submits every contributor check to a
virtual-thread executor and cancels on timeout, but a contributor that ignores
interruption or blocks indefinitely can leave one unfinished check per probe.
The audit flagged accumulation of timed-out check futures/threads under
repeated readiness probes and no visible bound on that work.

**Why it is deferred:** the fix needs a policy (per-contributor ownership,
coalescing, admission limit or deadline enforcement) and careful interaction
with cancellation. Changing executor lifetime can break application shutdown or
make readiness behave differently under normal probes.

**Required before change:** tests with a permanently blocking contributor and
repeated `/health/ready` probes; assert bounded outstanding work and a
deterministic unhealthy result; test normal recovery after the contributor
unblocks.

## 6. DB: SQL Rendering and Comment Scanning

### 6.1 Nested `Sql` dialect rendering

**Status: fixed.** Nested `Sql` values remain deferred in value/WHERE/JOIN/
SET/HAVING positions and render with the outer statement's dialect; `args()`
flattens their bind values in placeholder order. Regression test
`nestedQueryRendersWithOuterDialectInEveryFragmentPosition` in `SqlTest`.

**Finding:** `Sql.value` inlines a nested `Sql` as a value (scalar subquery)
through `nested.toSql()` rather than rendering it with the outer dialect,
whereas `renderWithClause` explicitly renders CTE queries with the outer
dialect. The audit flagged nested `Sql` dialect rendering: a dialect-specific
nested query can be rendered with the wrong grammar while the surrounding
statement remains syntactically valid.

**Why it is deferred:** nested value/where/join/CTE rendering has several
entry points, and changing one renderer can alter placeholder order, CTE
visibility or correctly-rendered existing queries. A dialect matrix is needed
before touching it.

**Required before change:** tests that inline a nested `Sql` containing
dialect-specific clauses from each supported dialect, preserving argument
order and parentheses; compare `toSql(dialect)` with the outer statement's
dialect.

### 6.2 Nested SQL block comments

**Status: fixed.** `Dialect.nestedBlockComments()` declares the capability
(PostgreSQL true; others false) and `SqlTextParser.skipBlockComment` tracks
nesting depth when enabled. Regression tests
`postgresNestedBlockCommentsHidePlaceholdersAndSemicolons` and
`mysqlBlockCommentsCloseAtFirstTerminator` in `SqlTextParserTest`.

**Finding:** `SqlTextParser.skipBlockComment` consumes up to the first `*/`.
SQL dialect rules differ on nested block comments (PostgreSQL supports nested
`/* ... */`), so a nested comment can end early and cause placeholders or
statement separators inside the remainder to be treated as real SQL.

**Why it is deferred:** nesting is dialect-dependent and affects both parameter
scanning and statement splitting; a naive depth counter would change behavior
for dialects that do not nest. It needs a dialect capability and a full scan
test matrix.

**Required before change:** dialect-specific nested-comment tests with
placeholders and semicolons, plus a decision on whether non-nesting dialects
reject or treat the remainder differently.

### 6.3 MySQL executable comments in statement splitting

**Status: fixed.** `Dialect.mysqlExecutableComments()` (MySQL true) makes the
scanner see placeholders inside `/*! ... */` as SQL and makes statement
splitting expand executable comments to their content before splitting.
Regression tests `mysqlExecutableCommentContentsAreScannedAsSql` and
`mysqlExecutableCommentSemicolonSplitsAsSql` in `SqlTextParserTest`.

**Finding:** MySQL executable comments (`/*! ... */`) are executed by the
server, but the scanner currently treats the whole region as an ordinary block
comment and skips its contents. A placeholder or semicolon inside an
executable comment can therefore be missed by `SqlTextParser`, producing a
different parameter list or statement split from what MySQL executes.

**Why it is deferred:** executable-comment handling changes the meaning of
real SQL input; it needs a MySQL-mode lexer rule, tests for versioned `/*!NNNNN`
forms and interaction with nested/ordinary comments, and a check of all parser
callers (`Sql`, queries, batching, migrations).

**Required before change:** MySQL-profile tests for `/*! ... */` with
parameters and semicolons, ordinary block comments, and mixed nested forms;
assert parser and splitter agree with MySQL semantics.

## 7. Handling Rule

None of these findings should be "fixed" by a drive-by edit. For each one:

1. add the failing or deterministic harness described above;
2. record the intended contract in the module's design or Javadoc;
3. make the smallest change that preserves unrelated ordering guarantees;
4. run the full suite, not only the module's tests, and add a regression test
   that fails when the fixed invariant is reverted.

Until then, these are known deferred correctness gaps, not closed defects.
