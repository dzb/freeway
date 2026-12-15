# Freeway 2.0.5 Release Notes

> Version: 2.0.5 (2026-12-15) | Highlight: **safety, performance and documentation consistency across every core module, with a complete regression-test pass and an unpinned latest-Jeno toolchain policy.**

2.0.5 collects both audit rounds since 2.0.4. The release hardens lock and
resource ownership, HTTP framing and WebSocket output, schema and pool
lifecycle, Flow parallel isolation, event-mesh admission and RPC path safety;
reduces hot-path allocations; and aligns the documentation with the current
implementations.

## Highlights

### Commons, IoC and boot

- `ScopeSession` runs cache factories and cleanup callbacks outside the
  session monitor, avoiding cross-worker deadlocks; `AppRuntimeDefault.close()`
  invokes lifecycle callbacks outside the runtime monitor.
- Exact decimal/big-integer coercion rejects inputs longer than 1,000
  characters instead of attempting super-linear parsing.
- Logging fixes: reentrant `JULEnhancer.configure()` no longer attaches the
  default file handler twice; archived compression tasks register before
  queuing so purge cannot delete a source; the shared compressor shutdown hook
  is removed only with the last handler; Freeway-created console handlers
  inherit the root level when `console.level` is unset; `F2_`/`f2_` env aliases
  are honored by the logging bootstrap.
- Malformed UTF-8 configuration files fail instead of being replaced with
  `U+FFFD`; UTF-8 BOM is stripped from `.properties` files.
- Contribution initialization is claimed atomically so provider-returned
  contributions run `@PostConstruct` once; closed containers release lifecycle
  identity sets and failure tracking; explicit-id `List`/`Map`/`Supplier`
  injection runs scope validation; repeated marker checks no longer throw.
- `ServiceRuntime` target ownership is O(1) via an identity index.

### Database

- `Schema.validate` fails closed on table/column/index introspection errors;
  `Schema.ensure`/`validate` deduplicate identical entity definitions and reject
  conflicting definitions for one table.
- `Database.ping()` invalidates an unhealthy connection instead of returning it
  to idle; `MigrationRunner` scans jar roots without closing cached `JarFile`
  handles.
- Parameter-count error messages no longer echo bind values.
- `Sql.with()` validates CTE names/columns, rejects `WITH` on compound queries
  instead of silently dropping the clause, and `Sql` equality includes bind
  arguments.
- Pool idle cleanup claims expired connections before dialing replacements
  (no `maxSize` overshoot), and `close()` no longer holds the lifecycle lock
  across cleaner join.
- Row mapping caches column resolution for the current `ResultSet`, avoiding
  per-row metadata signature allocation.

### Flow

- `$for` LOOP claims persist until an enclosing iteration or sub-graph
  invocation resets them, preventing double runs after completion or with an
  empty `$in`; `$in` resolves after the LOOP node's data/task.
- PARALLEL merge branches use fork-time snapshots, so inline and concurrent
  sibling writes share the same conflict baseline and isolated reads.
- Recursive/depth-exceeded `#graph` calls fail with `FlowException`; the
  dead-path reachability cache is bounded; mixed integral/floating comparisons
  keep exact precision above 2^53.

### HTTP, HTTP/2 and WebSocket

- Committed response write failures mark HTTP/1 connections non-reusable and
  reset HTTP/2 streams; streamed response sources are always closed.
- HTTP/2 sends response HEADERS before waiting for the DATA flow-control window;
  reset/abort states are rechecked under the connection lock; malformed requests
  use `PROTOCOL_ERROR`; strict Host and Content-Length validation matches
  HTTP/1.1; HPACK decoding keeps the dynamic table synchronized and bounds
  lengths against integer overflow.
- TLS connections enable `autoClose` on the wrapped socket, preventing raw
  socket leaks.
- WebSocket binary fragmentation no longer backs up over arbitrary
  continuation bytes; oversized batched text is fragmented under the batch
  lock; streaming gzip closes its compressor; SSE failure paths release
  heartbeat, pump and output resources.
- Response `Connection` handling reads every field value; per-request metric
  label and `HeaderStore` key computations avoid redundant allocations.

### Cloud, RPC, readiness and storage

- Event-mesh handshake completion and timeout are serialized; failed mesh
  startup closes the connector, discovery source and hub; dropped peers cannot
  be resurrected by an in-flight dial.
- Mesh timeouts must be positive; hello origin length and subscription prefix
  count/length are bounded; partial batch writes count only the unsent tail as
  dropped; inbound mesh acks are sent before registration.
- RPC paths reject `.`/`..` segments; caller-bounded timeouts and shutdown races
  settle in-flight calls correctly; negative TLS reload intervals are rejected
  and sub-millisecond intervals are honored.
- Readiness probes recover from pre-start cancellation; member startup
  compensates registrations and retries readiness-gate setup; metrics
  registration failures roll back series-budget admission; tracer close
  restores context when metrics throw.
- Secret rotation keeps the previous generation on malformed or empty parses;
  reserved object-storage bucket aliases are rejected case-insensitively and
  on Windows trailing-dot/space forms.

### Toolchain and documentation

- The repository and CI no longer pin a Jeno version; `ci/install-jeno.sh`
  checks the installed CLI against the latest release metadata and installs the
  latest release only when Jeno is missing or outdated.
- `docs/README.md` documents toolchain inspection, `jeno --json build` metadata,
  `META-INF/jeno/version.properties`, and why Jeno has no `build-info`
  subcommand; configuration, module, design and API documentation were aligned
  with the implementation (including `CHANGELOG` section ordering).

## Compatibility

- `Sql.with()` validates CTE identifiers and rejects compound `WITH` queries.
- `Schema.validate` now throws `SqlException` when introspection cannot verify
  the schema instead of returning an empty drift list.
- `RpcPaths` rejects `.` / `..` mapping or method segments.
- Flow PARALLEL branches use fork-time snapshots; conflict detection is now
  deterministic for inline and concurrent branches.
- Malformed UTF-8 configuration files are rejected rather than silently
  containing replacement characters.
- Java: 25+. The Jeno repository is the primary release channel; Maven Central
  publication remains manual and may differ byte-for-byte.

## Verification

- `jeno build` and `jeno test` (all seven modules): **2,910 tests, 0 failures,
  0 skipped** on Windows.
- `ci/release-gate.sh 2.0.5` passes after the version bump and lockfile refresh.
- The tag pipeline runs the seven-module Jeno cascade, in-repo demos, the
  freeway-ext adapter build, documentation checks, publishes the immutable Jeno
  repository to `gh-pages`, smoke-consumes it from Pages, and creates the GitHub
  Release with the offline repository tarball.
