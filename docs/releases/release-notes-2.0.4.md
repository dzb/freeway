# Freeway 2.0.4 Release Notes

> Version: 2.0.4 (2026-12-15) | Highlight: **correctness and boundary consolidation across every core module, rotating TLS consistency, and a cross-platform test suite with no skips.**

2.0.4 collects the deferred-correctness fixes, the full-module audit sweep and
the boundary-consolidation refactors since 2.0.3. The release hardens container
initialization cleanup, HTTP/2 framing and shutdown, SQL dialect rendering and
lexing, Flow subgraph isolation, mesh/RPC lifecycle, rotating TLS material, and
makes both previously platform-gated tests run on Linux, macOS and Windows.

## Highlights

### IoC lifecycle and composition cleanup

When field injection or `@PostConstruct` fails, the container now tears down
the constructed instance (`@PreDestroy`, then `AutoCloseable.close`) exactly
once for singleton, `PROTOTYPE` and `BOUNDARY` scopes, suppressing cleanup
failures under the original failure and never caching the failed instance.
Teardown keeps the remaining cleanup step even when one step throws, nested
provider failures clean only the failing instance, and a failed alias of an
already-published singleton leaves the live target intact. Composition
construction/initialization failures tear down already-constructed
contributions and targets. Constructor/provider allocation failures remain the
binding author's responsibility; no public lifecycle tracking type was added.

Lifecycle callback validation now follows real Java override visibility rules
(private and cross-package package-private same-named methods are distinct
callbacks, not overrides). Provider-returned instances already managed by the
container initialize once.

### HTTP and HTTP/2

- HTTP/2 HPACK finishes decoding a header block after a header-list overflow so
  the dynamic table remains synchronized for subsequent streams.
- HTTP/2 `Content-Length` is enforced without the hidden fixed-length wrapper
  swallowing extra bytes, and response header encoding failures happen before
  the stream is marked committed.
- Bodyless responses (HEAD/204/205/304) carry `END_STREAM` on HEADERS instead of
  emitting an empty DATA frame; skipped response streams and channels close,
  and a response completing after a peer `RST_STREAM` emits no frames on the
  dead stream.
- HEAD+gzip advertises the compressed `Content-Length`; compressible identity
  responses carry `Vary: Accept-Encoding`; a handler returning without writing a
  response commits an empty response instead of hanging HTTP/1.1; WebSocket
  subprotocol failures return HTTP 500 before the 101 head is written.
- Shutdown closes idle keep-alive, WebSocket and drained HTTP/2 connections
  promptly instead of waiting out the full grace window.
- HTTP/2 trailers on older open streams are accepted, headers after `END_STREAM`
  reset only that stream, and the idle timeout re-arms after the last stream
  closes.

### SQL, database and pool

- Nested `Sql` renders with the outer dialect in every fragment/value/where/
  join/set/having position; compound queries render operands with the requested
  dialect; dialect lexer flags cover nested block comments and MySQL executable
  comments in parsing and statement splitting.
- JOIN completion is tracked structurally rather than by scanning raw strings;
  quoted identifiers escape embedded quote characters; MySQL double-quoted
  backslash escapes do not terminate the string early.
- `MigrationRunner.isDuplicateKey` trusts a non-null non-duplicate SQLState
  instead of guessing from message text.
- Pool idle connection creation is serialized with close, preventing stranded
  connections in a closed pool.
- Named batch rows are all validated and generated keys retain their JDBC type;
  return arrays are independent; SQLite/H2 dialect edges and migration
  checksums behave consistently.

### Flow

- Subgraph dead-end checks are filtered by graph id, so a parent's provisional
  join marker cannot fail a child graph; subgraph completion no longer clears
  parent event-bus subscriptions.
- Loop conditions report dead paths to joins, join branches must share the same
  loop nesting chain, duplicate/late tokens remain outside the single-token
  model, and nested loop merge state is isolated per branch.
- `BigDecimal`/`BigInteger` comparisons stay exact; `Stepper` avoids integer
  overflow at extreme bounds.

### Cloud, RPC, mesh and TLS

- Mesh outbound sends serialize per socket to respect the JDK WebSocket's
  one-outstanding-send rule; hello/ack require protocol version 1.
- RPC shutdown interrupts blocked synchronous callers after the grace deadline;
  caller-bounded timeouts do not open the circuit breaker; stale discovery
  reads are throttled instead of issuing a backend wait per request.
- Object-storage scratch uploads live outside buckets (and the scratch bucket
  name is reserved); object storage stays path/symlink safe.
- Membership heartbeat re-registration is serialized with `stop()` so a shutdown
  cannot be undone by an in-flight renew; readiness gates re-arm after lease
  loss.
- Rotating TLS key/trust managers pin one material generation per handshake and
  key-manager aliases carry that generation, keeping certificate chain and
  private key on the same snapshot even if a rotation lands mid-handshake;
  trust checks resolve extended/fallback delegates from one snapshot.
- `freeway.cloud.rpc.retry.max-attempts` now counts **total attempts including
  the first**, matching `@RemotePolicy.maxAttempts` and
  `RpcHttpClient.call(..., maxAttempts)`. The default is `4` (initial + 3
  retries), preserving the effective previous maximum; `1` disables retry and
  values below `1` fail startup unless `resilience=off`.

### Commons, boot and configuration

- Deferred-action registration is atomic with `ScopeSession` close; `Defer`
  execution preserves error types and ordering guarantees.
- JSON null coercion honors a caller-supplied `Coercer`.
- A deleted watched config directory no longer stops the watcher for other
  directories; the watcher closes its `WatchService` on exit.
- Runtime shutdown continues closing hooks, config and container even when an
  earlier phase throws `Error`, accumulating failures.

### Boundary consolidation

- `SqlTextParser` moved from `com.jujin.freeway.db.util` to
  `com.jujin.freeway.db`.
- `FlowDriverDefault` takes a non-IoC `HandlerResolver`; `FlowModule` supplies
  the container-backed resolver.
- Cloud identity moved to `CloudKeys` and
  `com.jujin.freeway.cloud.identity`; RPC resilience/ejection keys are owned by
  `RpcModule.ConfigKeys`; `TracePropagation` is the public trace seam. Feature
  modules no longer use `CloudModule` as a vocabulary bundle;
  `CloudHookIds.HTTP_SERVER` was removed in favor of `HttpModule.SERVER_HOOK`.
- Test-only dependencies live in Jeno `[deps-dev]`; public and internal API
  budgets cover every stable package; `ExchangeMetaImpl` moved to
  `http.internal`.
- The test suite now runs every test on Linux, macOS and Windows: the config
  unreadable-file test uses POSIX permissions where available and a read-cap
  failure otherwise, and the object-storage backslash test asserts the
  platform-specific key mapping on both Unix and Windows.

## Compatibility

- **Cloud identity and vocabulary moves**: update imports from the old
  `cloud.identity`/bundle locations to `CloudKeys`,
  `com.jujin.freeway.cloud.identity` (`HttpServiceDeclaration` and its
  `ConfigKeys`), `RpcModule.ConfigKeys` and `TracePropagation` as described in
  the changelog. `CloudHookIds.HTTP_SERVER` becomes `HttpModule.SERVER_HOOK`.
- **Flow driver assembly**: custom standalone assemblies constructing
  `FlowDriverDefault` pass a `HandlerResolver` instead of a `Container`.
- **SQL parser import**: `com.jujin.freeway.db.util.SqlTextParser` is now
  `com.jujin.freeway.db.SqlTextParser`.
- **RPC retry configuration**: `max-attempts` counts total attempts. Existing
  configurations that meant retries must be incremented by one (the old `3`
  becomes `4` to keep the same behavior); `0` is now invalid unless
  `resilience=off`, and `1` disables retry.
- **IoC failure cleanup**: failed field injection or `@PostConstruct` now runs
  `@PreDestroy` and `AutoCloseable.close` on the partially constructed
  instance; allocation failures remain the provider/constructor author's
  responsibility.
- **HTTP handler completion**: a handler that returns without committing a
  response now commits an empty `200` response on all transports instead of
  leaving HTTP/1.1 clients waiting.
- Java: 25+. The Jeno repository is the primary release channel; Maven Central
  publication remains manual and may differ byte-for-byte.

## Verification

- `jeno build` and `jeno test` (all seven modules, Jeno cascade):
  **2,893 tests, 0 failures, 0 skipped** on Windows; Linux/macOS run the POSIX
  branch of the config permission test with the same test count.
- `ci/release-gate.sh 2.0.4` passes after the version bump and lockfile refresh.
- The tag pipeline runs the seven-module Jeno cascade, the in-repo demos, the
  freeway-ext adapter build, documentation checks, then publishes the immutable
  Jeno repository to `gh-pages`, smoke-consumes it from Pages, and creates the
  GitHub Release with the offline repository tarball.
