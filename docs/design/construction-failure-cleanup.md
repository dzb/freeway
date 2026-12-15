# Construction Failure Cleanup Contract

**Status:** design proposal — not implemented.  
**Related audit:** [deferred-correctness-audit.md](deferred-correctness-audit.md) §4.1.

## 1. The gap

A managed binding currently owns an instance only after it is published into the
container's caches. Construction can fail at three distinct points, and the
framework has no cleanup contract for the first and third:

| Failure point | Does an instance exist? | Container reference? | Current cleanup |
|---|---:|---:|---|
| Constructor throws (`new`, `to(Class)`) | no | no | none — constructor's problem |
| Provider throws before returning (`to(c -> ...)`) | depends on provider | no | none |
| Provider returns null | no | no | none (fails with a clear error) |
| Field injection (`@Inject`) throws after construction | yes (partially injected) | yes, locally | none — `materialize` does not destroy it |
| `@PostConstruct` throws | yes (constructed and injected) | yes, locally | none — `materialize` does not destroy it |

Dependencies realized during a failed attempt are **not** the failed instance's
resources: they are cached singletons owned by their own bindings and receive
their lifecycle at container close (or scope exit). Rolling them back on failure
would double-close shared services and break unrelated consumers. That part of
the current behaviour is intentional and stays unchanged.

The gap is the failed binding's **own** resources. When no instance reaches the
container, Java cannot expose a failed constructor's `this`, so the container
cannot invoke `@PreDestroy` or `AutoCloseable.close` on it. When the instance
does exist locally (initialization failure), the container *can* clean it up but
currently throws the exception and drops the reference, orphaning resources the
constructor or field injection already acquired.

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
   never published or cached.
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

## 3. Making allocation failure manageable

The allocation rule is easy to state and hard to follow with manual `try/catch`
around every acquisition. The design offers one small, explicit composition
helper rather than constructor magic or bytecode:

### 3.1 Recommended helper: `ConstructionScope` (ioc internal/public utility)

A caller that must acquire resources during allocation can opt into structured
cleanup:

```java
binder.bind(Service.class).to(c -> {
    try (var scope = ConstructionScope.open()) {
        Connection conn = scope.track(openConnection());
        Cache cache = scope.track(new Cache(conn));
        Service service = new Service(conn, cache);
        scope.commit(); // ownership moves to the container's normal lifecycle
        return service;
    }
});
```

- `track(T resource)` returns the resource unchanged and records a close action
  (`AutoCloseable.close`, or a supplied `Runnable` for non-`AutoCloseable`
  resources).
- If the scope exits without `commit()` — any exception thrown by allocation —
  tracked resources close in reverse acquisition order, each independently so a
  failing close cannot skip the rest.
- `commit()` disarms the scope; the returned instance's resources are now owned
  by the container's lifecycle. A resource released by `commit` is released by
  container shutdown/initialization-failure cleanup, not twice.
- Nested scopes are independent; an inner scope committed inside an outer scope
  hands its tracked resources to the outer scope, and an outer failure closes
  them.

`ConstructionScope` is an optional mechanism for bindings that need it. It does
not change the fact that a raw constructor that throws with no scope has no
instance to clean up.

### 3.2 Rejected alternatives

- **Reflection or bytecode to obtain a failed constructor's `this`.** Unsafe,
  breaks encapsulation, and conflicts with the no-bytecode-weaving rule.
- **Factory methods returning a handle type** (`Construction<T>` /
  `Resource<T>`). Forces every binding API to carry a second return channel and
  changes the binding surface for one failure path; a scoped helper gives the
  same guarantee where it is actually needed.
- **Automatic rollback of dependencies realized during a failed attempt.**
  Wrong ownership: those are shared singletons with their own lifecycle and may
  already be held by other consumers.
- **Running `@PreDestroy` before initialization completes.** Cleanup must only
  run on the steps the container actually reached; an instance whose
  constructor never finished has no valid lifecycle state to destroy.

## 4. Initialization-failure cleanup mechanics

`BindingImpl.directInstance()` currently calls `materialize(created, this)`,
which wraps `container.initialize(value, owner)`. The implementation change
belongs here and is localized:

```java
private T materialize(T value, BindingImpl<?> owner) {
    try {
        container.initialize(value, owner);
        return value;
    } catch (Exception ex) {
        destroyAfterFailedInitialize(value, ex);
        throw new RuntimeException("Unable to initialize " + type.getName(), ex);
    }
}
```

`destroyAfterFailedInitialize` runs the lifecycle teardown once (identity-dedup
against the realize scope's post-constructed record is not required for the
instance itself, but the container must not publish it), invokes `@PreDestroy`
then `AutoCloseable.close`, ignores nothing silently, and attaches cleanup
exceptions suppressed to `ex`. Because the instance never enters `targetCache`,
`Shutdown` will not see it later; a `Binder`/contribution factory path that uses
`Container.initialize` directly gets the same wrapper through the shared helper.

`Container.create(Class)` does not call `initialize`, so this path does not
change its caller-owned contract.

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
6. `ConstructionScope`: tracked resources close in reverse order on an exception
   before `commit`, a failing close does not skip the rest, and committed
   resources are not closed by the scope (container shutdown closes them).
7. `Container.create(Class)` failure after construction: no lifecycle callback
   runs (caller-owned contract unchanged).
8. Nested `ConstructionScope` and a failed outer scope closing resources tracked
   through a committed inner scope.

## 6. Open decisions

- Whether `ConstructionScope` should live in `freeway-ioc` public API or only be
  an internal helper for framework bindings; exposing it gives application
  providers the same structured cleanup primitive.
- Whether initialization-failure cleanup belongs in the contract for all
  `PROTOTYPE`/`BOUNDARY` realizations or only managed singletons (the ownership
  rule says all instances the container initializes, but the boundary-scoped
  path runs inside `ScopedCache` and needs a matching failure hook).
- Whether a provider returning a resource that is already `AutoCloseable` should
  be tracked implicitly by the container (rejected in this draft: explicit
  tracking keeps ownership transfer visible).
