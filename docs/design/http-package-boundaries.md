# HTTP Package Boundaries Audit

**Status:** deferred — recorded for the next major version; intentionally not
changed in the current line.  
**Snapshot:** repository after commit `237aca65` (2026-12-15).  
**Scope:** `freeway-http/src/main/java` main sources. Tests and `http.internal`
are outside the stability-promise boundary, though the internal seam is noted
where it reflects the same dependency direction.

## 1. Finding

`com.jujin.freeway.http` is both:

1. the stable contract surface (request/response types, `HttpEngine`,
   `HttpTransport`, `HttpPipeline`, `HttpServer`, the exchange seam), and
2. the composition package (`HttpModule` and the assembly helpers that turn
   container contributions into a `HttpPipeline` and a running `HttpServer`).

The public contract types also name feature-package types directly. As a
result, the root package and several feature packages depend on each other:

```
com.jujin.freeway.http
    │  HttpModule, HttpPipeline, HttpServer, HttpRequest, HttpResponse,
    │  HttpTransport, HttpExchangeSupport, ExchangeHandler
    ▼
engine / filter / route / body / websocket / staticfile / sse / event
    ▲
    │  implementations and DSL values import root contracts
engine / filter / route / body / websocket / staticfile
```

This is not a scattered-import accident. It is encoded in public signatures,
so moving only `HttpModule` to a new package would not make the root package a
pure contract package.

## 2. Dependency Evidence

### Root → feature packages

| Target | Root files | What crosses the boundary |
|---|---|---|
| `engine` | `HttpModule` | module wiring constructs `FreewayHttpEngine` |
| `filter` | `HttpModule`, `HttpPipeline`, `HttpServer` | `HttpPipeline` record components and builder methods expose `HttpFilter`, `CorsFilter`, `HealthFilter`, `ErrorMapper`; `HttpModule` wires them |
| `route` | `HttpModule`, `HttpPipeline`, `HttpServer` | `HttpPipeline` exposes `Route`, `RouteIndex`; `HttpServer.routeDescriptions()` returns `RouteIndex.RouteDescription`; `HttpModule` wires route contributions |
| `body` | `HttpRequest`, `HttpExchangeSupport` | `HttpRequest.multipart()` returns `Optional<MultipartForm>` and throws `MultipartException`; the exchange support translates `UnsupportedMediaTypeException` |
| `websocket` | `ExchangeHandler`, `HttpModule`, `HttpPipeline`, `HttpServer` | `ExchangeHandler.matchWebSocket` returns `WebSocketMatch`; `HttpPipeline` exposes the WebSocket index/routes; `HttpServer` exposes WebSocket paths |
| `staticfile` | `HttpModule`, `HttpPipeline`, `HttpServer` | `HttpPipeline` carries `StaticResourceMount`; `HttpServer` consumes mounts |
| `sse` | `HttpExchangeSupport`, `HttpResponse`, `HttpTransport` | `HttpResponse.sse()` and transport/exchange hooks expose `SseEmitter` |
| `event` | `HttpModule`, `HttpServer` | `HttpServer` publishes `HttpExchangeEvent`, `HttpErrorEvent`, `HttpServerStartedEvent`; `HttpModule` wires the event sink/access log |
| `internal` | `HttpExchangeSupport`, `RequestViewSupport` | internal framing/header helpers; `ExchangeMetaImpl`, `ResponseFraming` also point back to root |

The `sse` and `event` packages do not currently import root types; those two
edges are one-way. The bidirectional cycles are with `engine`, `filter`,
`route`, `body`, `websocket`, and `staticfile`.

### Feature packages → root

| Source package | Files importing root contracts | Example |
|---|---|---|
| `engine` | 10 | `FreewayHttpEngine`, `HttpServerHandleImpl`, `HttpTransportImpl`, HTTP/1.x and HTTP/2 session writers |
| `filter` | 6 | `HttpFilter`, `CorsFilter`, `ErrorMapper`, `HealthFilter`, `ScopeFilter`, `HealthCheck` |
| `route` | 3 | `Route`, `RouteHandler`, `PendingHandler` |
| `body` | 1 | `BodyHandler` |
| `websocket` | 3 | `WebSocketIndex`, `WebSocketSession`, `WebSocketSessionSupport` |
| `staticfile` | 1 | `StaticResourceMount` |
| `sse` | 0 | no reverse import |
| `event` | 0 | no reverse import |

These imports are the implementation side of the same contracts: filters
implement `HttpFilter`, engines implement `HttpEngine`/`HttpTransport`, routes
produce `RouteHandler`, WebSocket code works on the exchange seam, and static
files use request/response contracts.

## 3. Why Moving Only `HttpModule` Is Not Enough

`HttpModule` is the composition entry point, and moving it to
`http.module`/`http.compose` would isolate one edge (`http → engine` and the
module's wiring imports). It would **not** remove the contract edges:

- `HttpPipeline` is a public record whose components are `RouteIndex`,
  `WebSocketIndex`, `CorsFilter`, `HealthFilter`, `StaticResourceMount`,
  `HttpFilter`, and `ErrorMapper`.
- `HttpRequest`, `HttpResponse`, `HttpTransport`, and `ExchangeHandler` expose
  multipart, SSE, and WebSocket types in public method signatures.
- `HttpServer` exposes route descriptions and event-sink types.
- `HttpModule` also owns `HttpModule.ConfigKeys`, which configuration classes
  and other modules reference by that qualified name.

Removing those edges requires changing the public contract itself, not merely
moving the binder. That is why this audit is deferred rather than solved as a
packaging cleanup.

## 4. Options for a Future Major Version

### Option A — Extract composition only

Move `HttpModule` (and any future assembly-only helper) to `http.module` or
`http.compose`, leaving the root contracts where they are.

- Smallest mechanical step.
- Does not remove the root ↔ feature-package cycles.
- Useful as an intermediate step, not as a complete answer.

### Option B — Redesign the contract boundary (recommended if the cycle must go)

Decide which types are core contracts and move the feature types they
currently expose into the same stable layer, or replace those signatures with
core-level interfaces. For example:

- define a stable multipart/SSE/route/filter abstraction that does not depend
  on feature-package implementation types, or move the accepted DSL types into
  the core contract package;
- separate the compiled server/assembly factory from the server contract if
  the server's composition responsibilities are moved out of the root;
- move composition (`HttpModule` and helpers) beside the new contract layout.

This is a real public API redesign, not a package rename. It must be planned
as a major-version change with a full migration note and API-budget update.

### Option C — Keep the current package graph (current decision)

Treat the root and its feature packages as one mutually dependent public API
layer until a major version. Keep the package paths stable; prevent accidental
new cycles through review and, if useful, a package-graph snapshot check.

This is the current decision. The cycle is documented here so a future
maintainer does not re-discover it as a surprise or perform a half-migration
that moves only `HttpModule` and calls the problem solved.

## 5. Impact and Migration Checklist

Any Option A/B change must account for:

- **Public API break:** `HttpModule`, `HttpPipeline`, `HttpServer`,
  `HttpRequest`, `HttpResponse`, `HttpTransport`, `ExchangeHandler`, and the
  feature types are used by applications and ext adapters.
- **Configuration paths:** `HttpModule.ConfigKeys` and `HttpModule.SERVER_HOOK`
  are referenced by `freeway-cloud` and by application code; moving
  `HttpModule` changes those qualified names.
- **Budgets and checks:** update `api/public-surface.txt`,
  `api/http-engine-surface.txt` if the engine boundary shifts, and the
  repository conformance tests.
- **Documentation:** update the root package-info, `docs/architecture.md`,
  `docs/developer-guide.md`, `docs/configuration.md` where package names or
  canonical examples change, and add the migration note to `CHANGELOG.md`.
- **Tests:** the HTTP module has heavy contract coverage (`HttpModuleTest`,
  engine/adapter tests, routes, filters, WebSocket, SSE, static files); run the
  full repository suite, not only HTTP tests.
- **No compatibility shims:** a major-version package move should delete the
  old location and state the fix in the migration note/startup diagnostics
  where configuration or wiring could otherwise silently change.

## 6. Recommendation

Do **not** move `HttpModule` or the feature packages as part of a routine
cleanup. Record the accepted dependency graph above and schedule Option B for
a major release if the HTTP package boundary becomes a maintenance burden.
Until then, the root package's package-info, public API budget, and the current
package layout are the source of truth.
