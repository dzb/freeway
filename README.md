## Freeway 2

[![Version](https://img.shields.io/badge/version-2.0.9-blue)](docs/releases/release-notes-2.0.9.md) [![JDK](https://img.shields.io/badge/JDK-25%2B-orange)](https://jdk.java.net/25/) [![License](https://img.shields.io/badge/license-Apache%202.0-blue)](LICENSE) ![Runtime dependencies](https://img.shields.io/badge/runtime%20deps-0-brightgreen)

A modern, concise, compose-first Java application framework for JDK 25+.
IoC, HTTP, DB, Flow and Cloud are one coherent stack: no classpath scanning, no
bytecode weaving, and no runtime dependencies beyond the SLF4J API.

Freeway is built around one rule: **every shared fact has one owner**. APIs state
their intent, concepts pull their weight, and the framework stays predictable for
both humans and coding agents.

**Latest release: 2.0.9** — [release notes](docs/releases/release-notes-2.0.9.md) · [changelog](CHANGELOG.md)

[Documentation](docs/README.md) · [Quick Start](#quick-start) · [Modules](#modules) · [Changelog](CHANGELOG.md) · [License](#license)

---

### Quick Start

Add only the modules you need. The snippets use `${freeway.version}`; use `2.0.9`
for the current release.

```xml
<dependency>
    <groupId>com.jujin8.freeway</groupId>
    <artifactId>freeway-boot</artifactId>
    <version>${freeway.version}</version>
</dependency>
```

A minimal application:

```java
public final class AppModule implements ModuleEx {
    @Override
    public void bind(Binder binder) {
        binder.bind(Greeter.class).to(GreeterImpl.class);
    }
}

try (AppRuntime runtime = FreewayApp.run(new AppModule())) {
    Greeter greeter = runtime.get(Greeter.class);
    System.out.println(greeter.greet("World"));
}
```

Command-line arguments and discovery are one value object:

```java
FreewayApp.run(Launch.of("--freeway.profile=dev"), new AppModule());
```

Without boot, build just the container:

```java
try (Container container = Freeway.create(
        binder -> binder.bind(Greeter.class).to(GreeterImpl.class))) {
    Greeter greeter = container.get(Greeter.class);
}
```

A web application:

```java
public final class WebApp implements ModuleEx {
    @Override
    public void bind(Binder binder) {
        binder.contribute(Route.class)
            .add(Route.get("/", ctx -> ctx.sendText(200, "Hello Freeway")))
            .add(Route.get("/users/{id}", ctx -> ctx.sendJson(200, Map.of(
                "id", ctx.pathVar("id").orElse(""),
                "name", "Alice"
            ))));
    }

    public static void main(String[] args) {
        FreewayApp.run(Launch.of(args), new HttpModule(), new WebApp());
    }
}
```

```bash
curl http://localhost:8080/           # Hello Freeway
curl http://localhost:8080/users/42   # {"id":"42","name":"Alice"}
```

A runnable REST + DB sample with validation, ORM, transactions and a fat-jar
smoke path lives in [`demo/rest-db`](demo/rest-db/README.md).

### Modules

<table>
  <thead>
    <tr>
      <th align="left" width="210" nowrap>Module</th>
      <th align="left" nowrap>What it provides</th>
    </tr>
  </thead>
  <tbody>
    <tr><td nowrap>freeway-commons</td><td>JSON, coercion, validation, scoped primitives and logging</td></tr>
    <tr><td nowrap>freeway-ioc</td><td>Container and binding DSL, injection, scopes, contributions, AOP, EventBus</td></tr>
    <tr><td nowrap>freeway-boot</td><td>Launcher, config cascade, profiles and runtime lifecycle</td></tr>
    <tr><td nowrap>freeway-http</td><td>Routing, filters, static resources, multipart, SSE and WebSocket</td></tr>
    <tr><td nowrap>freeway-db</td><td>JDBC, ORM, pooling, transactions, schema and migrations</td></tr>
    <tr><td nowrap>freeway-flow</td><td>Graph workflow engine: 7 node types, v3 DAG format, @name tasks</td></tr>
    <tr><td nowrap>freeway-cloud</td><td>Service-membership lifecycle, RPC, event mesh, observability, resilience, health, secrets, storage and static discovery</td></tr>
  </tbody>
</table>

Third-party adapters live in [freeway-ext](https://github.com/dzb/freeway-ext):

<table>
  <thead>
    <tr>
      <th align="left" width="230" nowrap>Module</th>
      <th align="left" nowrap>Purpose</th>
    </tr>
  </thead>
  <tbody>
    <tr><td nowrap>freeway-http-undertow</td><td>Undertow engine adapter</td></tr>
    <tr><td nowrap>freeway-http-jetty</td><td>Jetty 12 engine adapter</td></tr>
    <tr><td nowrap>freeway-db-hikari</td><td>HikariCP pool adapter</td></tr>
    <tr><td nowrap>freeway-cloud-consul</td><td>Consul registry/discovery adapter</td></tr>
    <tr><td nowrap>freeway-mq-kafka</td><td>Kafka durable event plane (KafkaEvents)</td></tr>
  </tbody>
</table>

### Why Freeway

- **Modern** — JDK 25 is the baseline. Freeway uses records, sealed types, pattern switches and `ScopedValue` directly instead of emulating older Java.
- **Concise** — one accurate verb per action. `find` returns `Optional`, `require` throws, `withX` returns a new value, and aliases that do different things under the same name do not exist.
- **Clean** — every fact has one owner. `ResponsePlan` + `HttpTransport` own response execution; `RequestHead` + `RequestViewSupport` own request reads.
- **Composition-only** — extension seams such as `HttpTransport`, `FlowDriver`, `ServiceRegistry` and `ServiceDiscovery` are interfaces; implementations are final and selected by the container.
- **Consistent** — one `find` / `require` contract, one `metadata()` / `putMetadata()` family, one `withX` convention, one `ConfigKeys` per module and one lifecycle.
- **Solid** — safety comes from types and tests. Sealed pattern switches force exhaustive dispatch, and `ErrorMapper` returns data while `HttpServer` owns the only write path.
- **Full-featured** — IoC, boot/config, HTTP, DB/ORM/migrations, Flow and Cloud cover the application lifecycle without a second stack.
- **Agentic-friendly** — `Container.describe()`, `AppRuntime.describe()`, `RouteIndex.descriptions()` and `HttpServer.routeDescriptions()` expose stable metadata; every config key is declared in `ConfigKeys`.

#### Composition, not inheritance

Freeway's object model is interface contracts plus final implementations. To
customize behavior you implement an SPI or contribute an object; you never
subclass a framework class to reach protected state.

The few `extends` clauses in `src/main` are standard-library boundary adapters:
exceptions, stream and collection adapters, TLS managers, logging handlers and
`SubmissionPublisher`. They exist because the standard library requires those
base types.

### Runtime

#### Configuration

The cascade runs lowest to highest:

1. `application.properties`
2. `application.json`
3. `application.toml`
4. `application-{profile}.properties`
5. `application-{profile}.json`
6. `application-{profile}.toml`
7. environment variables — `FREEWAY_DB_URL` → `freeway.db.url`
8. CLI arguments — `--key=value`, `-Dkey=value`

Activate a profile with `--freeway.profile=dev`. The environment prefix is
replaceable (`-Dfreeway.env.prefix=APP_`). Every key is declared in full in its
module's `ConfigKeys` and documented in [docs/configuration.md](docs/configuration.md).

#### Logging

Freeway uses the SLF4J 2 API and ships a JUL-backed provider as the fallback. At
startup it detects an external provider (Logback, Log4j, slf4j-simple) and lets
it win; an explicit `-Dslf4j.provider` is always respected. Configure the
built-in provider with `freeway-logging.properties` on the classpath root or with
`-D` flags:

```properties
freeway.log.level=INFO
freeway.log.console.enabled=true
freeway.log.file=auto
freeway.log.file.rotate=daily
freeway.log.file.max-size=268435456
freeway.log.file.max-history=30
freeway.log.file.compress=true
```

Route named files and per-logger levels with `freeway.log.files` and any
`*.level` key. Full reference:
[docs/reference/logging.properties.reference](docs/reference/logging.properties.reference).

#### Build

Requires JDK 25+.

With **Jeno** (latest release; the primary build and release toolchain):

```bash
jeno init --ws        # once: writes jeno.ws.toml / [ws] (a local file, not committed)
jeno build            # all 7 modules in dependency order, each against its siblings' classes
jeno test             # same order; keeps going after a failing module and summarises
./build.sh           # cold start only: seeds vendor/ so a fresh clone can resolve the
                     # inter-module coordinates (this is what CI runs)
```

Install the latest toolchain from its release installer:

```bash
curl -fsSL https://github.com/dzb/jeno-cargo/releases/latest/download/install.sh -o /tmp/install-jeno.sh
bash /tmp/install-jeno.sh
jeno --version        # confirm the installed latest release
```

`jeno build` compiles every module against the *local* sources of the modules it
depends on; nothing is published in between. `build.sh` exists because
resolution happens before that substitution: a fresh clone has no `vendor/`,
so the first lock of each module needs the previous module's jar on disk.

For the installed CLI version, `jeno --json build` build metadata, the
generated `META-INF/jeno/version.properties`, and why there is no `build-info`
subcommand, see [docs/README.md — Build and toolchain inspection](docs/README.md#build-and-toolchain-inspection).

With **Maven** (the compatibility build for Maven consumers and demos):

```bash
mvn clean test                     # all core tests
mvn -pl freeway-ioc test           # one module
mvn -pl freeway-http -am test      # module plus its dependencies
mvn -Pdemos -DskipTests compile    # compile the in-repo consumers
```

### Consume a release

Each tagged release publishes the same Jeno repository to GitHub Pages at
`https://dzb.github.io/freeway/`. Releases are immutable per module/version;
each module also has an `index.jeno.toml` for `jeno outdated`:

```toml
[limits]
max-depth = 3

[repos.freeway]
type = "jeno"
url = "https://dzb.github.io/freeway/"

[deps]
"freeway-ioc" = "freeway:2.0.9"
```

Raise `max-depth` for the deepest module you consume (boot 4, http 5, cloud 6).

For an offline mirror, download `freeway-repo-2.0.9.tar.gz` from the release,
extract it, and point the same repository at the directory:

```toml
[repos.freeway]
type = "jeno"
url = "/path/to/freeway-repo"
```

The Jeno repository is the primary release channel. Maven Central publishing
is manual and is not part of CI; its bytes may differ from the Pages repository.

### Documentation

The documentation index is [`docs/README.md`](docs/README.md). Highlights:

- [Developer guide](docs/developer-guide.md) — usage for every module
- [Architecture](docs/architecture.md) — boundaries, lifecycle, config internals
- [Configuration keys](docs/configuration.md)
- [Module model](docs/module-system.md)
- [Commons](docs/modules/commons.md) · [DB](docs/modules/db.md) · [Cloud](docs/modules/cloud.md)
- [Flow design](docs/design/flow.md) · [Defer & ScopedCache](docs/design/defer.md) · [Cloud design](docs/design/cloud.md) · [HTTP package boundaries audit](docs/design/http-package-boundaries.md) · [Deferred correctness audit](docs/design/deferred-correctness-audit.md)
- [Design taste](TASTE.md) — the judgment rules behind these APIs
- [Changelog](CHANGELOG.md) · [Release notes](docs/releases/)

Framework comparisons and engineering evaluations are reference-only and live
under [`demo/reference/`](demo/reference/).

### Extensions

Adapters and add-ons live in [freeway-ext](https://github.com/dzb/freeway-ext);
see that repository for module coordinates and versions.

The Maven group id keeps its original `com.jujin8` spelling while Java packages
are `com.jujin.freeway`. Renaming either would break every consumer's build for
no design gain.

### 2.0.9

`2.0.9` closes the audit findings across Commons, IoC, Boot, DB, HTTP and
Cloud: numeric coercion is bounded against exponent blow-ups, scoped cache and
JSON edge cases are corrected, startup/config cleanup preserves the primary
failure, reused DB queries invalidate parameter expansion and expose generated
keys, HTTP request-body close and CORS `Vary` behavior are fixed, and async
RPC deadlines plus mesh snapshot/keepalive lifecycle are tightened. The
[release notes](docs/releases/release-notes-2.0.9.md) list every behavior
change and verification detail.

### 2.0.8

`2.0.8` fixes PARALLEL fork/join context visibility in `freeway-flow`: a
converging join gateway and everything after it now run only after every branch
has merged, so downstream nodes observe all branch writes and post-join updates
no longer conflict with the branch that wrote the key. The release also
converges flow engine internals, keys dead-path accounting by link identity,
and removes redundant model/context/expression code. The
[release notes](docs/releases/release-notes-2.0.8.md) list the behavior changes
and verification details.

### 2.0.7

`2.0.7` collects the correctness and hardening audit across HTTP/2, SQL, IoC,
Cloud, Flow, Commons and release tooling. It closes stream-shutdown and
failed-response gaps, hardens SQL quoting and Flow validation, tightens
IoC/Cloud lifecycle cleanup, and makes version bumping and CI release checks
structural. The [release notes](docs/releases/release-notes-2.0.7.md) list the
behavior changes and verification details.

### 2.0.6

`2.0.6` moves the generic in-memory metrics registry and Prometheus `/metrics`
export into `freeway-http` as `MetricsModule`, so non-cloud HTTP applications
can install observability without depending on `freeway-cloud`. `ObserveModule`
keeps the cloud tracing wiring and bundles `MetricsModule` via `@SubModule`, so
`CloudModule` and `ObserveModule` installs still provide metrics and tracing
together. The [release notes](docs/releases/release-notes-2.0.6.md) list the
breaking import changes and verification details.

### 2.0.5

`2.0.5` is the safety, performance and documentation consistency release. It
closes lock/lifecycle/resource-safety gaps across commons, IoC, boot, HTTP, DB,
Flow and Cloud, adds regression tests for each fix, and aligns configuration,
design and toolchain documentation with the implementation. The
[release notes](docs/releases/release-notes-2.0.5.md) list compatibility points
and verification details.

### 2.0.4

`2.0.4` is a correctness and boundary consolidation release: initialization
failure cleanup, HTTP/2 framing and shutdown, SQL dialect rendering and lexing,
Flow subgraph isolation, mesh/RPC lifecycle hardening, rotating TLS generation
consistency, and a cross-platform test pass make the suite run with no skips on
Linux, macOS and Windows. It also aligns `freeway.cloud.rpc.retry.max-attempts`
with `@RemotePolicy.maxAttempts` as total attempts (default `4`). The
[release notes](docs/releases/release-notes-2.0.4.md) list the compatibility
points and migration details.

### 2.0.3

`2.0.3` is a correctness release: 44 fixes across commons type/coercion,
database column mapping, nested flow state, event matching, SQL batches and
builders, HTTP validators and ranges, discovery/load balancing, object storage
and typed RPC, plus the Jeno toolchain. The [release notes](docs/releases/release-notes-2.0.3.md)
list the compatibility points.

### 2.0.2

`2.0.2` adds TOML as a third configuration format and puts the logging layer on
a quieter footing: provider selection only speaks when it must, `freeway.log.banner`
turns the startup line off, weekly and monthly rotation join daily, and the
default size-rotation threshold moves to 256 MB. A path ending in `.toml` is
parsed as TOML now; the [release notes](docs/releases/release-notes-2.0.2.md)
list the migration points. Releases also publish a Jeno repository to
`https://dzb.github.io/freeway/` — see [Consume a release](#consume-a-release).

### 2.0.1

`2.0.1` is the post-2.0.0 consolidation release: short `f2.*` / `F2.*`
configuration aliases, config-driven static discovery, DNS discovery,
per-instance passive ejection, and the backend-neutral `cloud.member`
vocabulary. The member package and keys are renamed without compatibility
aliases; the [release notes](docs/releases/release-notes-2.0.1.md) list the
migration points.

### 2.0 Refactor

`2.0.0` is an architecture and vocabulary cleanup, not a feature pile-on. The
theme is fewer owners, fewer defaults and fewer ways to express the same fact.
Existing code migrates through compiler errors; no compatibility alias was added.

Key changes:

- `ModuleDeclaration` is the single module-composition value; `ConfigFilePlan` owns configuration file precedence and snapshots.
- `HttpTransport` is the adapter SPI; `ResponsePlan` and sealed `ResponseBody` own response execution and framing.
- `Dialect` owns SQL capabilities; `H2Dialect` no longer inherits `PostgresDialect`.
- `Extension` is read-only, `Scope.BOUNDARY` replaces `Scope.THREAD`, and `JsonCodec` is an IoC capability.
- RPC and event mesh use `Rpc*` / `Mesh*` vocabulary; Fleet lives in freeway-ext.
- `find(...): Optional<T>` is optional lookup, `require(...)` throws, and `withX(...)` returns a new value.

### License

[Apache 2.0](LICENSE)
