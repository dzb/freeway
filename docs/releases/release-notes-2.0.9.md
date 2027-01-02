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

## Compatibility

- JDK 25+.
- No top-level public types were moved or removed.
- Behavior changes worth reviewing: closing unread request bodies keeps the
  return connection open for the response; an explicit CORS allow-list adds
  `Vary: Origin` on responses without an allowed origin; async RPC null/zero
  deadlines now expire after the configured request timeout.

## Verification

- `jeno build`: all 7 modules compile against sibling classes.
- Module tests: Commons 552, IoC 389, Boot 166, DB 593, HTTP 612, Cloud 477
  (one local port-8080 environment conflict; all new regression tests pass),
  Flow 177.
- `ci/release-gate.sh 2.0.9` passes after version bump and lockfile refresh.
- Tagged release workflow builds the Jeno repository, publishes gh-pages,
  smoke-consumes it from Pages, and creates the GitHub release.
