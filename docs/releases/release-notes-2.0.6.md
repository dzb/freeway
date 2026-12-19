# Freeway 2.0.6 Release Notes

> Version: 2.0.6 (2026-12-19) | Highlight: **Generic metrics and Prometheus `/metrics` export move into freeway-http.**

Freeway 2.0.6 moves the in-memory metrics registry and Prometheus export out of
`freeway-cloud` into `freeway-http`, so non-cloud HTTP applications can install
observability without depending on the cloud bundle.

## Highlights

### `MetricsModule` in freeway-http

`com.jujin.freeway.http.metrics.MetricsModule` binds the generic in-memory
registry in three roles — the `MetricsDefault` concrete class (singleton), the
`Metrics` SPI (primary, overriding the container's `NoopMetrics`), and the
`MetricsSnapshot` export view — and contributes the Prometheus-text
`GET /metrics` route. It has no cloud or tracing dependency.

`MetricsDefault`, `MetricsSnapshot` and `internal.MetricsHandler` now live under
`com.jujin.freeway.http.metrics`.

### Cloud composition unchanged

`com.jujin.freeway.cloud.observe.ObserveModule` remains the cloud tracing module
(`Tracer`, `TracerDefault`, `TracingFilter`) and bundles `MetricsModule` via
`@SubModule`. Installing `CloudModule` or `ObserveModule` still provides metrics
and tracing together, and `TracingFilter` skips `MetricsModule.METRICS_PATH`.

## Breaking changes

- `MetricsDefault` and `MetricsSnapshot` move from
  `com.jujin.freeway.cloud.observe` to `com.jujin.freeway.http.metrics`.
- `ObserveModule.METRICS_PATH` is removed; use `MetricsModule.METRICS_PATH`.
- To replace the metrics backend, omit `MetricsModule` (and bundles that include
  it) and bind `Metrics` primary with your own `/metrics` route and export view.
  Binding a second primary alongside `MetricsModule` fails loudly at resolution.

## Compatibility

- JDK 25+.
- `freeway-http` gains the metrics module but keeps no cloud dependency;
  `freeway-cloud` continues to depend on `freeway-http` one way.
- API surface budgets and documentation move with the implementation
  (`api/public-surface.txt`, `api/cloud-surface.txt`, `api/internal-surface.txt`).

## Verification

- `./build.sh`: 7/7 modules green (2,912 tests, 0 failures).
- `ci/release-gate.sh 2.0.6` passes after the version bump and lockfile refresh.
- Tagged release workflow builds the Jeno repository, publishes gh-pages, smoke
  consumes it from Pages, and creates the GitHub release.
