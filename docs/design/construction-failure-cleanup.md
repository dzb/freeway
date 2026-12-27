# Construction Failure Cleanup Contract

**Status:** implemented — no new public lifecycle type or annotation.  
**Related audit:** [deferred-correctness-audit.md](deferred-correctness-audit.md) §4.1.

## 1. The gap

A managed binding owns an instance only after construction has returned it.
Construction can fail at the points below; the first three leave no
container-visible instance, while the last two do and receive the teardown
defined by this contract:

| Failure point | Does an instance exist? | Container reference? | Cleanup contract |
|---|---:|---:|---|
| Constructor throws (`new`, `to(Class)`) | no | no | none — constructor's problem |
| Provider throws before returning (`to(c -> ...)`) | depends on provider | no | none |
| Provider returns null | no | no | none (fails with a clear error) |
| Field injection (`@Inject`) throws after construction | yes (partially injected) | yes, locally | container runs `@PreDestroy` then `close` once; never cached, deferred contribution evicted |
| `@PostConstruct` throws | yes (constructed and injected) | yes, locally | container runs `@PreDestroy` then `close` once; never cached, deferred contribution evicted |

Dependencies realized during a failed attempt are **not** the failed instance's
resources: they are cached singletons owned by their own bindings and receive
their lifecycle at container close (or scope exit). Rolling them back on failure
would double-close shared services and break unrelated consumers. That part of
the current behaviour is intentional and stays unchanged.

The gap is the failed binding's **own** resources. When no instance reaches the
container, Java cannot expose a failed constructor's `this`, so the container
cannot invoke `@PreDestroy` or `AutoCloseable.close` on it; allocation owns
that failure. When the instance does exist locally (initialization failure),
the container can clean it up, and this contract makes that cleanup explicit.

Without a stated contract, callers cannot tell whether the framework will clean
up on their behalf or whether they must do it themselves. The two halves below
make ownership explicit at the boundary where it changes hands.

## 2. Ownership boundary

**The container owns an instance — and therefore its lifecycle — from the first
moment the instance exists and is visible to the framework.** Ownership does not
wait for publication into the service cache.

This gives three rules:

1. **Allocation owns its own failure.** While a constructor, `to(Class)`
   constructor call, or provider lambda is still running, no instance exists yet
   (or the provider has not returned it). If it throws, it must release any
   resource it acquired before rethrowing. This is a contract on binding
   authors, not a framework cleanup promise: a failed `new` leaves no object to
   run `@PreDestroy` on.
2. **The container owns initialization failure.** Once `new` / the provider has
   returned an instance, the container owns it even before initialization
   finishes. If field injection or `@PostConstruct` throws, the container runs
   teardown on that instance (the same teardown sequence as shutdown:
   `@PreDestroy`, then `AutoCloseable.close`), at most once, and suppresses a
   teardown failure under the original initialization failure. The instance is
   never cached; a deferred contribution already published for composition is
   evicted from its extension point when its initialization fails.
3. **Caller-owned instances remain caller-owned.** `Container.create(Class)`
   and `Container.create(Class, Binding)` run no `@PostConstruct` and no
   cleanup, as today; a caller that constructs manually owns resource cleanup on
   every path, including failure.

### What "same teardown sequence" means

For an initialization failure the container uses the same ordered cleanup as
`Shutdown`:

1. invoke `@PreDestroy` (if present);
2. close `AutoCloseable` (if implemented);
3. catch each failure individually, run the remaining step, and attach cleanup
   failures as suppressed exceptions of the primary exception;
4. never invoke `@PreDestroy` twice, even if a proxy or a shared provider
   instance was also materialized by another realization in progress.

Dependencies realized while evaluating constructor arguments, `@Inject` fields,
or `@PostConstruct` stay alive and owned by their bindings.

## 3. No tracking helper: allocation failure stays ordinary Java

An earlier draft proposed a `ConstructionScope` helper that binding authors
would open and register resources into during allocation. That proposal is
rejected.

The container already owns the object lifecycle: an object constructed by the
container is a managed object, and `@PostConstruct` / `@PreDestroy` /
`AutoCloseable` are the single lifecycle vocabulary. A `ConstructionScope`
would introduce a **second, manual lifecycle rule** beside that vocabulary: a
tracking call, a commit point, and an ownership-transfer moment that every
binding author would have to learn and remember. It would also be unable to
help the case it was meant for unless the binding author opted into it, so it
would add a public concept without closing the constructor-gap automatically.
If such a helper ever became necessary inside framework code, it would be a
private implementation detail (plain `try/finally` is already the internal
form); it must not appear in the user-facing IoC surface.

The contract instead keeps the lifecycle boundary at the only point the
container can observe: **the instance returned by construction**.

- **Binding authors:** keep constructors and providers free of resources whose
  cleanup they cannot guarantee, or release them with ordinary Java
  `try/catch` before rethrowing. Where a service needs resources, acquire them
  in `@PostConstruct` (or a provider that returns them to the container) so the
  container owns the instance and its lifecycle.
- **Framework:** never tracks individual acquisitions or guesses which fields
  are resources. It cleans up exactly the instances it received and failed to
  initialize, using the existing lifecycle callbacks.
- **No new public types or annotations.** The only observable change is that
  initialization failure now tears down the created instance instead of
  dropping it.

### Rejected alternatives

- **`ConstructionScope` / resource-tracking helper** as a public or internal
  lifecycle concept: adds a second contract beside container-managed lifecycle
  and forces manual registration; users should see only `@PostConstruct`,
  `@PreDestroy` and `AutoCloseable`.
- **Reflection or bytecode to obtain a failed constructor's `this`.** Unsafe,
  breaks encapsulation, and conflicts with the no-bytecode-weaving rule.
- **Factory methods returning a handle type** (`Construction<T>` /
  `Resource<T>`). Forces every binding API to carry a second return channel and
  changes the binding surface for one failure path.
- **Automatic rollback of dependencies realized during a failed attempt.**
  Wrong ownership: those are shared singletons with their own lifecycle and may
  already be held by other consumers.
- **Running `@PreDestroy` before initialization completes.** Cleanup must only
  run on the steps the container actually reached; an instance whose
  constructor never finished has no valid lifecycle state to destroy.

## 4. Initialization-failure cleanup mechanics

`BindingImpl.directInstance()` calls `materialize(created, this)`, which wraps
`container.initialize(value, owner)` only to add the usual "Unable to
initialize" exception frame; there is no `destroyAfterFailedInitialize`
wrapper. Cleanup lives in `ContainerImpl.initialize(instance, owner)`, the
shared path every realization and contribution factory already goes through.

When field injection or `@PostConstruct` throws, `initialize`:

1. releases the contribution's initialization claim (if it was one), marks
   that contribution terminally failed, evicts it from its extension point and
   removes it from the constructed-target list, so a later deferred drain
   cannot initialize or destroy it a second time;
2. leaves an instance that is already a live singleton target alone — another
   binding still owns it;
3. otherwise calls `Shutdown.destroyFailedInitialization(instance, ex)` once,
   which invokes `@PreDestroy` then `AutoCloseable.close` and attaches cleanup
   failures as suppressed exceptions of `ex`;
4. records the failed identity only while composition is still in progress.
   `ContainerImpl.destroyCompositionFailure` re-snapshots constructed
   contributions and realized singleton targets in bounded rounds, so a service
   created by a cleanup callback is destroyed too. After successful composition
   the identity set is cleared and a failed lazy or prototype realization is not
   retained until `close()`.

Because the failed instance never enters `targetCache`, `Shutdown` will not
see it as a live target later. Re-resolving a failed contribution through its
binding throws instead of re-publishing the destroyed instance; its successful
siblings remain owned normally.

`Container.create(Class)` does not call `initialize`, so this path does not
change its caller-owned contract.

### Edge cases

- **Teardown throwing**: an `@PreDestroy` failure (including an `Error`) does
  not skip `AutoCloseable.close`; both cleanup failures are attached as
  suppressed exceptions of the original initialization failure.
- **Nested provider failures**: when a provider resolves another service that
  fails initialization, the inner instance is torn down once and the failure
  propagates; the outer provider never returned an instance, so there is
  nothing else to clean. If the provider catches the failure and returns a
  healthy outer instance, that instance has the normal lifecycle. A dependency
  realized successfully before the outer failure stays owned by its own binding
  and is cleaned at container close.
- **Cleanup resolving another failing service**: a nested initialization
  failure raised inside `@PreDestroy` is suppressed under the original failure,
  and the failed instance's `AutoCloseable.close` still runs.
- **Shared provider instance**: if a provider returns an instance the container
  has already published as a singleton under another binding, a failed second
  realization does not destroy that live target; its lifecycle remains with the
  existing owner and it is torn down once at container close.
- **Memoized failed instances**: a contribution whose initialization failed is
  terminally failed and re-resolution throws; for an ordinary binding, a
  provider that returns the same instance again after the container destroyed
  it is outside the contract and must return a fresh instance for a retry.

## 5. Tests required

1. Constructor that opens a resource and throws before returning: the binder's
   documented allocation contract is verified by a test proving the container
   does **not** call `@PreDestroy`/`close` on a non-existent instance and that
   dependencies realized before the failure remain owned and receive lifecycle
   at container close.
2. Provider that throws before returning: same as (1).
3. Provider that returns an instance whose `@PostConstruct` throws: the
   container invokes `@PreDestroy` then `close` exactly once, suppresses a
   cleanup failure under the initialization failure, and does not cache or
   publish the instance.
4. Field-injection failure (a failing `@Inject` field) after construction: same
   cleanup as (3).
5. `@PostConstruct` failure on a PROTOTYPE and on a BOUNDARY service: cleanup
   runs on the local instance; no shared singleton is touched.
6. A `@PreDestroy` that throws does not skip `AutoCloseable.close`, and both
   failures are suppressed under the initialization failure.
7. `Container.create(Class)` failure after construction: no lifecycle callback
   runs (caller-owned contract unchanged).

## 6. Resolved decisions

- Initialization-failure cleanup applies to **all container-initialized
  scopes** — singleton, PROTOTYPE and BOUNDARY — through the shared
  `ContainerImpl.initialize` failure path before publication into any cache.
- `@PostConstruct` / field-injection failure runs the **full teardown**
  (`@PreDestroy` then `AutoCloseable.close`), symmetric with container close.
- No `ConstructionScope` or other tracking helper is exposed; constructors and
  providers own allocation failure with ordinary Java cleanup, and the
  framework owns the instance from the moment construction returns it.
