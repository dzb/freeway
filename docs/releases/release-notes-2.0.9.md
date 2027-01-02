# Freeway 2.0.9 Release Notes

> Version: 2.0.9 (2027-01-02) | Highlight: **audit fixes across Commons, IoC, Boot, DB, HTTP and Cloud.**

2.0.9 closes the highest-confidence root causes found in the core-module
audit. Each fix is paired with a regression test; the public API is unchanged
except for the behavior corrections below.

## Highlights

### Commons

- Integral coercion bounds the decimal magnitude before `BigInteger`
  materialization, so compact exponent spellings such as `1e999999999` fail fast
  instead of allocating huge values.
- `ScopedCache` keeps a key's creation guard after a failed factory so queued
  waiters stay serialized; cached null entries still run entry/global cleanups.
- `JsonWriter` optionals no longer shift pretty indentation or consume JSON
  nesting depth; JSON coercion preserves already-assignable concrete leaves;
  console color auto-detection uses `Console.isTerminal()` on JDK 25.

### IoC, Boot and DB

- Nested IoC realize frames share the one-shot `@PostConstruct` claim, so a
  provider returning a nested prototype does not fire the callback twice.
- `freeway.config.file` extras resolve against the configured work directory;
  missing declared files warn once per path; watcher startup failures cannot
  leak a `WatchService`, and cleanup `Error`s are suppressed rather than masking
  the primary startup failure.
- `Query.execute()` on INSERT returns generated keys; re-binding a reused
  `Query` invalidates cached parameter expansion; PostgreSQL index introspection
  matches mixed-case table names; SQLite declares bracket identifier quoting.

### HTTP and Cloud

- Closing an unread fixed-length or chunked request body no longer closes the
  transport socket before the handler writes its response; abandoned bodies
  still refuse keep-alive reuse. Explicit CORS origin allow-lists always emit
  `Vary: Origin`.
- Async RPC with a null/zero deadline uses the configured request timeout as
  its end-to-end bound; malformed discovered-peer snapshots keep the previous
  roster; a failed mesh keepalive probe cancels its scheduler task.

### Follow-up audit fixes

- **Flow**: recursive subgraph calls are rejected before re-entering the root
  graph; each subgraph invocation has an isolated join/loop/dead-end scope so
  concurrent `#child` calls cannot collide; top-level EventBus subscriptions
  clear on failed/stopped runs; async parallel submission failures close branch
  scopes and drain workers; node-cleanup `Error`s do not mask primary failures;
  programmatic graph authoring validates blank/null ids and node types.
- **IoC**: re-entrant `close()` from a provider does not publish or orphan a
  fresh singleton; built-in `SymbolSource` uses the effective primary `Coercer`;
  concrete provider bindings keep class-declared markers; `@Symbol` values
  coerced to null no longer fall through to service lookup; shared failed
  contributions are evicted from every extension point; async EventBus
  submission racing close is a silent no-op.
- **Boot**: `freeway.config.file` extra `freeway.profile` values are ordinary
  hot-reloadable values without activating profiles; documented base/profile
  precedence no longer warns as duplicate keys; launcher args/name validation
  is immediate.
- **Commons/DB/Cloud**: `getString` rejects object/array shapes; qualified
  identifiers quote schema and table parts independently; cold-start discovery
  failures share the retry throttle.

## Compatibility

- JDK 25+.
- No top-level public types were moved or removed.
- Behavior changes worth reviewing: closing unread request bodies keeps the
  return connection open for the response; an explicit CORS allow-list adds
  `Vary: Origin` on responses without an allowed origin; async RPC null/zero
  deadlines now expire after the configured request timeout.

## Verification

- `jeno build`: all 7 modules compile against sibling classes.
- Module tests: Commons 553, IoC 393, Flow 184, DB 593, Cloud 478 (one local
  port-8080 environment conflict; all new regression tests pass), HTTP 612;
  Boot config/app targeted tests and documentation consistency checks pass
  (full Boot suite is limited by the local pagefile environment).
- `ci/release-gate.sh 2.0.9` passes after version bump and lockfile refresh.
- Tagged release workflow builds the Jeno repository, publishes gh-pages,
  smoke-consumes it from Pages, and creates the GitHub release.
