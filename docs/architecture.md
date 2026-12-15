# Architecture

How Freeway is put together — module boundaries, the framework's internal
contracts, the config cascade mechanics and lifecycle rules. It is the
architecture counterpart of [AGENTS.md](../AGENTS.md), which holds the repo
conventions (build, naming, design rules, testing, commit rules); per-module
*usage* is the [developer guide](developer-guide.md).

Read this when changing framework internals; it is deliberately not
auto-loaded into agent context, so a task that touches module boundaries,
hooks, config resolution or lifecycle should open it.

## Module Dependency Graph

```
freeway-commons         zero deps
 ├─ freeway-ioc         depends on commons
 │   ├─ freeway-boot    depends on ioc + commons
 │   ├─ freeway-http    depends on ioc + commons (boot is test-scope only)
 │   ├─ freeway-flow    depends on ioc + commons (no extra deps)
 │   ├─ freeway-cloud   depends on ioc + commons + http (boot is test-scope only)
 └─ freeway-db          depends on commons (+ ioc, DbModule only)
```

## Architecture Boundaries

- **`Container`** — IoC boundary only: `get(type[, id | markers])`,
  `isActiveBindingMarked`, `extension`, `create` (a factory — full injection without
  caching), `describe`, `close()`.
  Created via `Freeway.create(ModuleEx...)`, `Freeway.create(Class...)`, or
  `Freeway.create(ModuleDeclaration...)`, optionally named — for the startup
  log's root line. `describe()` returns a `RuntimeDescription`: module,
  binding and contribution metadata, never service instances or config values.
- **`AppRuntime`** — application boundary above Container: owns config,
  profiles, startup/shutdown and runtime hooks. Created via
  `FreewayApp.run(Launch, ModuleEx...)`, or through the launcher
  `FreewayApp.create(...).name(...).start()`. `describe()` returns an
  `AppRuntimeDescription` combining runtime state, profile names, config key
  names and the container's `RuntimeDescription`.
- **`ModuleEx`** — declares its bindings in `bind(Binder)`; how it is placed is
  not its concern. A placement is a `ModuleDeclaration`: either a class
  resolved when the container loads, or a configured instance. That type owns
  no-arg instantiation and `@SubModule` metadata once, so the launcher, the
  container and SPI discovery cannot implement class/instance semantics twice.
  Composition has **two sources**, and they are ordered:
  1. the modules handed to the entry point (instances and class declarations, in
     order), always;
  2. the `META-INF/services/com.jujin.freeway.ioc.ModuleEx` providers on the
     classpath, appended after them by `FreewayApp` when `autoDiscovery` is on
     (the default; `FreewayApp.create(...).autoDiscovery(false)` turns it off).
     A provider whose class is already declared — including through a bundle's
     `@SubModule` — is ignored, so the author's declaration always wins. The
     startup log names every discovered module.
  `Freeway.create(...)` (the ioc entry point) performs no discovery: it places
  exactly what it is given. `freeway-http` and `freeway-db` ship SPI files, so
  on `FreewayApp` a classpath with those jars and no explicit placement still
  composes them — a server starts / a database is configured by presence alone.
  The structure behind composition (`ModuleNode`, package-private in
  `ioc.internal`) is internal — it owns the invariants and renders the startup
  log. The supported inspection surface is `Container.describe()` /
  `AppRuntime.describe()`, not the tree type. A module whose class declares
  `@SubModule` is a **bundle**: its
  submodules follow it as static metadata the entry point reads, and any
  submodule can be placed on its own instead. A class is a declaration
  instantiated at load time, an instance a configured module (the only form a
  lambda/anonymous module can take), so composition runs no module constructor
  and the same class declaration can be loaded by more than one container. The
  container resolves and binds the declared modules in pre-order (a module binds
  before the modules it bundles, siblings in declaration order) and validates
  the composition while it is built: the same instance placed twice collapses,
  two declarations of one module class fail with both paths named, cycles are
  refused (through values and through `@SubModule`).
- **`ServiceId`** is intentionally not a public type — service ids are plain
  strings, normalized internally by `ServiceIds`.
- **Scopes** are declared only through `bind().scope(...)`: `SINGLETON`,
  `PROTOTYPE`, `BOUNDARY`. A boundary scope is entered through
  `ScopeBoundary.within(...)`, the `ScopeBoundary` service obtained from the
  container.
- **`Defer` / `ScopedCache`** (`commons.scoped`, built on `ScopedValue`) —
  one `ScopeSession`: `Defer` buffers actions for commit-time drain;
  `ScopedCache` caches key/value pairs with cleanup when the owning session
  closes. Inside a `Defer` action scope a cache scope attaches to it, so values
  live until that action scope closes; the cache view (`CURRENT` scope +
  `CACHE` access window) only opens access during the cache block and the
  action drain. `ScopeSession` is a read-only token; rollback is
  `Defer.rollback()`. IoC's boundary scope is built on the same value scope.
- **`RuntimeHook`** — module-level start/stop extension, contributed through
  `Contribution<RuntimeHook>` and ordered with `before/after`; a reference to
  an unknown hook id fails startup. `HttpModule` contributes the server hook
  under the stable id `"freeway.http.server"`.
- **`.primary()`** — one substitution pattern for engine and pool selection:
  the framework's default binds without `.primary()`, an adapter binds its
  alternative with it, and the container resolves the primary with no config
  key (`FreewayHttpEngine` vs Undertow, `PoolDefault` vs Hikari).
  Dialects are instead selected by id: `DbModule` binds one selected
  `Dialect` service, `freeway.db.dialect` first resolves a user binding with
  that id, then the built-in `Dialect.ofId(...)` catalog, and otherwise the
  JDBC URL selects the id. A custom dialect therefore binds under its own id;
  making several dialect bindings primary would not select one deterministically.
- **Logging** — commons registers a JUL-backed SLF4J provider. At startup
  `LogBootstrap.ensureProvider()` resolves `freeway.log.system` (class-load time,
  `-D`/env only; default `freeway`) and pins `slf4j.provider` when the choice is
  explicit or more than one provider is present; a lone provider needs no pin,
  which keeps SLF4J's own provider-loading INFO line quiet. `freeway` selects
  Freeway's JUL backend even when Logback/Log4j is
  on the classpath, `auto` keeps "external wins, JUL as fallback", and a named
  backend or provider class selects it explicitly (a missing one fails startup).
  A startup report names the active backend and any unselected provider seen on
  the classpath; `-Dslf4j.provider` is the SLF4J-native escape hatch and wins.
  The JUL backend reads the user-provided `freeway-logging.properties` from the
  classpath root (not bundled in the JAR); `-D` values override file values, and
  all defaults are built into code. With a non-JUL backend selected Freeway pins
  the SLF4J binding and leaves `java.util.logging` untouched: no JUL handlers,
  formatters or files are installed, and JDK-internal JUL records are not
  forwarded. Applications that want them in their backend add the standard
  `jul-to-slf4j` bridge themselves. Framework code uses
  `LoggerFactory.getLogger()`; displayed levels use SLF4J names (`WARN`,
  `ERROR`, `DEBUG`, `TRACE`) even for JUL-originated records.
- **HTTP** — `FreewayHttpEngine` (virtual threads, synchronous socket I/O,
  HTTP/1.x + HTTP/2 h2c/h2 + WebSocket + HTTPS) is the only engine type that
  forms public API; everything else in `engine/` and its `http2/`, `ws/`
  sub-packages is an intra-engine contract with no stability promise.
  `HttpServer` orchestrates it (CorsFilter → HealthFilter → custom filters →
  route dispatch, events published through a `Consumer<Object>`), and
  `HttpModule` bridges that consumer to the EventBus while registering the
  engine as default. `HttpModule` is the *only* assembler of `HttpServer`:
  without boot a caller places the module in a lightweight container
  (`Freeway.create(new HttpModule(), …)`) and overrides the `HttpEngine` /
  `HttpServerConfig` bindings with `.primary()` — there is no second wiring to
  drift from the first. The transport verdict is the engine's (`HttpEngine.isSecure()`),
  so `HttpServer.isSecure()` reports what is actually terminating TLS rather than
  re-deriving a config presence rule. Structurally the server has two halves:
  the **assembly half** before start — four anchors: `HttpEngine` (capability),
  `HttpServerConfig` (transport declaration), `HttpPipeline` (handling
  declaration), `HttpServer` (the one derivation) — and the **runtime half**
  during handle: the seam, `ExchangeHandler` (behaviour) + `HttpExchange`
  (data). The two declarations cross the seam in opposite directions: config
  rides `engine.start(config, handler)` down into the engine, the pipeline is
  compiled into the `ExchangeHandler` above it and never crosses intact, and
  `HttpExchange` is where both meet per request (writers partitioned by phase).
  The seam is implemented by composition, not inheritance: every engine
  (built-in, Undertow, Jetty) builds one `HttpTransport` (its request bytes in,
  response bytes out) per request and hands it to the final
  `HttpExchangeSupport`, which implements `HttpExchange` and owns the shared
  policy — status/header validation, `Date`, `Content-Length`, the gzip
  decision, `Vary`, body limiting, JSON/coercion. An adapter plugs in by
  implementing `HttpTransport` (and `WebSocketTransport` for upgrades) and
  composing `WebSocketSessionSupport`; no framework class is subclassed, and
  `ResponseHead` is the immutable snapshot of the response at commit time that
  each transport serializes. The transport also owns the **commit fact**: it
  reports `isCommitted()` immediately before writing the first head byte, so a failed
  file open or stream read before that point can still become a 500, while a
  failure after it is a transport failure and no second head is written. Framing
  (`Content-Length` / `Transfer-Encoding`) belongs to the transport; the support
  never invents it. Route path variables use `:name` or
  `{name}`, with `{name:regex}` for constraints.
- **DB** — `Database` is the entry point: named params (`:name`/`$name`),
  programmatic transactions, built-in pooling, dialect auto-detection from the
  JDBC URL, `DatabaseCatalog` for multi-datasource. Schema (annotation-driven DDL)
  and Migration (versioned SQL) are complementary evolution paths.
- **Flow** — in-JVM graph orchestration (lineage: solon-flow 4.0.2, Apache 2.0;
  schema and semantics are freeway-native): 7 node types
  (START/END/ACTIVITY/EXCLUSIVE/INCLUSIVE/PARALLEL/LOOP), JSON definitions via
  `Graph.fromText(json)` (`version=3`), a hand-written `ExprEvaluator` and
  `FlowEventBus`, PlantUML export, subgraph calls (`#graphId`), contributed
  interceptor chains, and an iterative frontier walk (no path-length stack
  limit). `GraphSpec.create()` is a boot-time gate: cycles, bad references,
  unknown task vocabulary, non-compiling `when` expressions and bad `join`
  declarations all fail the build. Branch writes are isolated by a
  `PARALLEL` node's `join` meta (`merge`, default — with conflict detection —
  or `shared`). Tasks resolve from a closed vocabulary — `@name` (IoC binding
  id) or `#graphId` (nested subflow) — plus a node's `data` field for static
  values; there is no marker/`$meta` string syntax. Execution events leave
  through one optional sink (`FlowEngine.create(..., BiConsumer<String,Object>)`):
  `FlowModule` installs one that publishes each event on the application's
  `EventBus` via `publishTopic("flow." + topic, payload)`, while a standalone
  engine keeps them inside the evaluation. The module runs in-process; it is not a durable
  workflow engine and offers no pause/resume. Zero dependencies beyond
  commons + ioc.

## Injection Annotations

All in `com.jujin.freeway.ioc.annotation`. The framework's reflective machinery
lives in `commons.bean` with a documented site list — see
[reflection.md](reflection.md) before adding a new site.

- `@Inject` — field/constructor/parameter injection; `@Inject("id")` for
  qualified injection.
- `@Symbol("key")` — strict config lookup; a missing key fails.
- `@Symbol("${key:default}")` — expression expansion with optional default.
- `@PostConstruct` / `@PreDestroy` — lifecycle callbacks after injection
  completes and before the instance is destroyed.

`binding.primary()` maps to the `@Primary` marker internally, and the marker is
the only record of "primary": `.primary()`, `@Primary` on the implementation
class and a module-level `@Marker(Primary.class)` select the same binding for a
lookup by type and for a lookup by marker.

## Config Cascade

Every source is a `SymbolProvider` with a declared `order()`; the symbol chain
consults them in ascending order, so precedence is declared rather than derived
from module install order:

| order | tier | source |
|-------|------|--------|
| 0 | CLI args | `--key=value`, `--key value`, `--key` (boolean), `-Dkey=value` |
| 5 | JVM system properties | `-Dkey=value` set before the main class, verbatim keys |
| 10 | environment | `FREEWAY_*` mapped to keys |
| 15 | module-contributed | e.g. the cloud secret store |
| 20 | config files | classpath baseline + filesystem overrides |

**CLI keys are literal:** no prefix is added, dotted or not — `--app.name=foo`
is `app.name`, and a framework key is written in full
(`--freeway.profile=dev`). A positional argument is ignored with a WARN; a bare
`--` / `-D` or a key containing `=` is rejected.

**Files:** each source merges `application.properties` → `application.json` →
`application.toml` → `application-{profile}.properties` → `application-{profile}.json` →
`application-{profile}.toml`, later
winning — inside the profile band the format beats the profile order. Over that
packaged classpath baseline win the same file names in the working directory,
then any files named by the `freeway.config.file` bootstrap key
(comma-separated). That file tier is WatchService-hot-reloaded: the tier is
swapped in place while its `SymbolProvider` reads the live snapshot on every
lookup, so an edit is visible without a restart or a push API. With nothing to
watch — no override file whose directory exists — the tier is simply static.
Profile activation is startup-static.

**Two override files carrying the same key** is a silent override (the later
file wins) whose loser is invisible in either file, so `AppConfigDefault` names
both in a startup WARN — once per key and file pair, so a hot reload does not
repeat it. Shadowing a *packaged* baseline value is not reported: that is what
the file tier is for. Two properties follow for deployments that split config
per module: name the files in the order they should win, and keep each key in
one file.

**Bootstrap keys** configure the cascade itself, so they have exactly two
channels: the JVM system property `-D<key>` (or its `f2.`/`F2.` alias), then
the fixed `FREEWAY_`-spelled environment variable (or its `F2_`/`f2_` alias).
They are `freeway.env.prefix` (default `FREEWAY_`) and `freeway.config.file`;
a value declared in a config file or passed as a CLI argument is ignored and
named in a startup WARN.
`freeway.profile` is *not* bootstrap-only — it is read from the base layers
(files, environment, CLI), while `-Dfreeway.profile` and an extra file named by
`freeway.config.file` set the key without activating a profile.

**Environment mapping:** the prefix is stripped and `_` becomes `.`; every
other character — a hyphen above all — is carried through verbatim, so
`key-store` and `key.store` stay distinct keys. The default `FREEWAY_` maps
into the `freeway.*` namespace (`FREEWAY_HTTP_SERVER_PORT` →
`freeway.http.server.port`); a custom prefix passes through verbatim
(`APP_SERVER_PORT` → `server.port`).

**Reading:** `SymbolSource` is the single read entry, returning raw strings.
Typed reading is explicit post-processing — declare a `SymbolSpec` and parse
the resolved value (`spec.parse(symbols.resolve(spec.key(), null))`, or the
one-step `resolve(spec)`, which parses through the chain's `Coercer`). There is one
chain implementation, and the container builds it with its own system-properties
tier and its own `Coercer`; a caller without a container (an adapter, a test)
assembles the same chain itself and gets the same semantics —
`SymbolSource.of(coercer, SymbolProvider.systemProperties())`. `AppConfig` is
not a reader and exposes no value map: it owns the active profiles, the symbol
sources it contributes (`providers()`) and the hot-reload lifecycle. A module
with a domain-specific source (secrets, ...) contributes a `SymbolProvider`
through `binder.contribute(SymbolProvider.class)` and slots in by declaring its
`order()`.

## Lifecycle notes

- **Composition publishes; final build initializes.** The config layer
  (`SymbolProvider`/`CoerceRule`) is constructed, published and initialized
  first so its providers and rules are final before any consumer exists. Every
  non-config contribution is then constructed and published; only after that
  does the container seal and run field injection plus `@PostConstruct`. A
  contribution's `@PostConstruct` therefore sees the complete set, and a
  service realized from a field-injection chain cannot freeze a partial
  extension view.
- **Extension reads are complete-or-throw.** A container-created store refuses
  `all()`/`asMap()` while any declared contribution of that type is still
  unpublished; inject `Supplier<List<V>>` (or `Supplier<Map<String,V>>`)
  for a read that must be deferred past startup. The config chain is exempt
  because `SymbolSource` reads its providers live.
- `Container.close()` runs `@PreDestroy` before sealing the container, so
  cleanup code can still resolve services; only realized singletons are cleaned
  up (a never-invoked lazy proxy gets no `@PreDestroy`).
- Thread-scope values stay registered after close so scope-exit hooks still
  clean them up.
