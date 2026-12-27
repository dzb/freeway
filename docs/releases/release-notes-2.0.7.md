# Freeway 2.0.7 Release Notes

> Version: 2.0.7 (2026-12-28) | Highlight: **correctness and hardening audit across HTTP/2, SQL, IoC, Cloud, Flow, Commons and release tooling.**

2.0.7 closes the remaining defects and edge cases found by the correctness
audits of the core modules. The release focuses on resource and failure
lifecycle behavior, protocol and SQL edge cases, deterministic cleanup, and
release-version tooling that checks every manifest rather than a subset.

## Highlights

### HTTP, HTTP/2 and metrics

- Connection shutdown aborts unread HTTP/2 uploads immediately, including
  streams already removed from the open-stream map, instead of serial per-stream
  lingers. Skipped stream identifiers are tracked as ranges and the idle-close
  decision is serialized with inbound activity.
- A response that failed before commit is no longer replaced by an empty 200;
  it reports 500 until a replacement commits, and the failure marker survives
  wrapping `HttpExchange` implementations. HTTP/1 closes and HTTP/2 resets an
  uncommitted stream.
- Metrics first-time admission and registration are serialized so failed
  registrations, including a null gauge supplier, release only their own budget
  and name claims.

### SQL, Flow and Commons

- SQL SELECT-head arguments render from recorded placeholder slots; MySQL
  executable comments honor server version and token boundaries (including
  empty comments).
- Double-quoted SQL runs use a dialect capability: ANSI identifiers keep a
  trailing backslash literal, while MySQL's double-quoted string form keeps its
  escapes. The dialect-free `Sql` fragment profile preserves both balanced
  readings, and CTE column lists split only on commas outside identifier quotes.
- Flow subgraph recursion is rejected across PARALLEL workers, and JoinDomain
  validation caches loop ancestors instead of rescanning them cubically.
- Null JSON generic arrays go through the caller's `Coercer`; logging resolves
  custom `freeway.env.prefix` values and F2 aliases through `EnvKeys.lookup`.

### IoC and Cloud

- Failed startup drains services created by cleanup callbacks in bounded
  rounds, failed contributions are terminally marked and evicted, and a
  destroyed contribution cannot be re-published through its binding.
- Cloud HALF_OPEN probes always settle, readiness checks run outside the
  registration lock, `@Local Metrics` resolves the built-in registry, and
  inbound keepalive arming cannot outlive a closing session.
- Local object uploads use same-directory temp files; the reserved
  `.freeway-upload-*.tmp` leaf namespace is hidden from reads/listings and
  bucket names reject non-portable Windows device and path forms.

### Release tooling

`ci/bump-version.sh` and `ci/version_files.py` update exact POM/TOML/README
fields, preserve line endings, validate lockfiles and required internal
artifacts, and reject snapshot-like release versions. CI ext alignment edits
POM fields by tag and remains idempotent, while workflow-dispatch runs stay dry
runs on tag refs.

## Compatibility

- JDK 25+.
- No top-level public types were moved or removed. New capabilities are
  additive: `EnvKeys.lookup`, `Dialect.doubleQuotedStrings`, the explicit
  MySQL server-version dialect form, and the internal keepalive ping result.
- Behavior changes worth reviewing: uncommitted failed responses report 500;
  the local storage upload scratch namespace is reserved; SQL double-quote
  parsing follows the ANSI/MySQL parsing contract above.

## Verification

- 7-module cascade (lock, build, test, package and publish): 7/7 modules green
  (2,947 tests, 0 failures).
- Maven compatibility compile and demo compile pass.
- `ci/release-gate.sh 2.0.7` passes after the version bump and lockfile refresh.
- Tagged release workflow builds the Jeno repository, publishes gh-pages,
  smoke-consumes it from Pages, and creates the GitHub release.
