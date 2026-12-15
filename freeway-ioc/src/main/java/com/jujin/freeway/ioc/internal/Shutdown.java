package com.jujin.freeway.ioc.internal;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

import com.jujin.freeway.ioc.event.EventBus;

final class Shutdown {
    /**
     * Upper bound on drain passes; a healthy shutdown stabilizes in 1-2.
     */
    private static final int MAX_DRAIN_ITERATIONS = 10_000;

    private final Map<ServiceKey, Object> targetCache;
    /** Contribution instances are built outside the service target cache. */
    private final Supplier<List<Object>> extraTargets;
    private final Set<Object> preDestroyed = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<Object> closed = Collections.newSetFromMap(new IdentityHashMap<>());
    /**
     * The container-managed {@link EventBus}, closed only after every
     * lifecycle callback has run: {@code @PreDestroy} code may still publish
     * events (the documented "look up services during close" contract), and a
     * bus closed mid-drain would turn those into failures that abort the whole
     * shutdown.
     */
    private final List<EventBus> deferredBuses = new ArrayList<>();

    Shutdown(Map<ServiceKey, Object> targetCache) {
        this(targetCache, List::of);
    }

    Shutdown(Map<ServiceKey, Object> targetCache, Supplier<List<Object>> extraTargets) {
        this.targetCache = Objects.requireNonNull(targetCache, "targetCache");
        this.extraTargets = Objects.requireNonNull(extraTargets, "extraTargets");
    }

    /**
     * Drains lifecycle callbacks until stable: {@code @PreDestroy} callbacks
     * may realize new services (the container stays open during shutdown), and
     * those must receive their own lifecycle callbacks instead of being
     * orphaned after the caches are cleared. Each target is processed once
     * (identity-deduped). The iteration cap guards against a pathological
     * callback chain that realizes a fresh service on every pass.
     *
     * <p>"Still open" is true of this pass and not of the whole shutdown:
     * {@link #drainRemaining} runs after the container has been marked closed,
     * so a callback there cannot resolve anything. See
     * {@link ContainerImpl#close()} for the order.
     *
     * <p>Deliberately does NOT clear the caches or seal the container — the
     * caller does both around a final pass (see {@link ServiceRuntime#seal}),
     * so a realization racing {@code close()} cannot insert a fresh singleton
     * past the last snapshot and escape lifecycle cleanup.
     */
    /** The main drain only: the final drain still runs after it (see seal). */
    RuntimeException drainMain() {
        return drainRemaining(null);
    }

    /**
     * Closes the deferred buses. Must run after the <em>final</em> drain: a
     * target realized concurrently with close still runs its @PreDestroy/close
     * there, and those callbacks may publish.
     */
    RuntimeException closeBuses() {
        RuntimeException failure = null;
        for (EventBus bus : deferredBuses) {
            try {
                bus.close();
            } catch (RuntimeException | Error ex) {
                failure = accumulateFailure(failure,
                    "Unable to close the container-managed EventBus", ex);
            }
        }
        deferredBuses.clear();
        return failure;
    }

    /**
     * Destroys an instance whose initialization ({@code @Inject} fields or
     * {@code @PostConstruct}) failed. The container received the instance from
     * construction, so it owns it from that point even though it was never
     * published into a cache. Teardown uses the same order as container close
     * ({@code @PreDestroy} then {@code AutoCloseable.close}); each failure is
     * attached as a suppressed exception of the primary initialization failure
     * and never skips the other step.
     */
    static void destroyFailedInitialization(Object instance, Throwable primary) {
        try {
            Lifecycle.invokePreDestroy(instance);
        } catch (Throwable ex) {
            suppress(primary, ex);
        }
        if (instance instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Throwable ex) {
                suppress(primary, ex);
            }
        }
    }

    private static void suppress(Throwable primary, Throwable secondary) {
        if (secondary != primary) {
            primary.addSuppressed(secondary);
        }
    }

    /** Test/standalone convenience: main drain plus bus close. */
    RuntimeException close() {
        RuntimeException drained = drainMain();
        RuntimeException buses = closeBuses();
        if (drained == null) {
            return buses;
        }
        if (buses != null) {
            drained.addSuppressed(buses);
        }
        return drained;
    }

    /**
     * Final drain pass for targets realized concurrently with the main drain.
     *
     * <p>Invoked from {@link ServiceRuntime#seal} with the container already
     * marked closed, so the guarantee the later cache clear needs is simply that
     * no realization can add a target after this pass's last snapshot. Targets
     * already processed by {@link #close()} are skipped via the shared dedup
     * sets.
     *
     * <p>The pass must NOT run while holding the realize lock: it invokes user
     * callbacks, and a callback that resolves a service needs the lock.
     */
    RuntimeException drainRemaining(RuntimeException failure) {
        int rounds = 0;
        while (true) {
            failure = drainPreDestroyPhase(failure);
            failure = drainClosePhase(failure);
            boolean allDone = true;
            for (Object target : snapshotTargets()) {
                if (!preDestroyed.contains(target) || !closed.contains(target)) {
                    allDone = false;
                    break;
                }
            }
            if (allDone) {
                return failure;
            }
            if (++rounds > MAX_DRAIN_ITERATIONS) {
                return accumulateFailure(failure,
                    "Container shutdown exceeded the drain iteration limit; "
                        + "remaining targets were skipped", null);
            }
        }
    }

    private RuntimeException drainPreDestroyPhase(RuntimeException failure) {
        int iterations = 0;
        while (true) {
            List<Object> batch = snapshotTargets();
            boolean processedAny = false;
            for (Object value : batch) {
                if (!preDestroyed.add(value)) {
                    continue;
                }
                processedAny = true;
                try {
                    Lifecycle.invokePreDestroy(value);
                } catch (Throwable ex) {
                    // Errors included (AssertionError, OOM, ...): one failing
                    // callback must not abort the drain — closed=true, the
                    // cache clear and the remaining services' cleanup all
                    // depend on drain running to completion. Matches the
                    // ScopeSession/ScopedCache Throwable handling.
                    failure = accumulateFailure(failure,
                        "Unable to invoke @PreDestroy", ex);
                }
            }
            if (!processedAny) {
                return failure;
            }
            if (++iterations > MAX_DRAIN_ITERATIONS) {
                return accumulateFailure(failure,
                    "Container shutdown exceeded the drain iteration limit; "
                        + "remaining targets were skipped", null);
            }
        }
    }

    private RuntimeException drainClosePhase(RuntimeException failure) {
        int iterations = 0;
        while (true) {
            List<Object> batch = new ArrayList<>();
            for (Object value : snapshotTargets()) {
                // Only targets that already ran @PreDestroy are closed here;
                // a service realized by a close() callback waits for the next
                // pre-destroy pass, so its @PreDestroy always precedes close().
                if (preDestroyed.contains(value) && !closed.contains(value)) {
                    batch.add(value);
                }
            }
            if (batch.isEmpty()) {
                return failure;
            }
            boolean processedAny = false;
            for (Object value : batch) {
                if (!closed.add(value)) {
                    continue;
                }
                processedAny = true;
                try {
                    switch (value) {
                        // Bus services outlive the drain (a @PreDestroy may
                        // still publish); arm order is load-bearing and
                        // compiler-checked — AutoCloseable last.
                        case EventBus bus -> deferredBuses.add(bus);
                        case AutoCloseable closeable -> closeable.close();
                        default -> {}
                    }
                } catch (Throwable ex) {
                    failure = accumulateFailure(failure,
                        "Unable to close container-managed resource", ex);
                }
            }
            if (!processedAny) {
                return failure;
            }
            if (++iterations > MAX_DRAIN_ITERATIONS) {
                return accumulateFailure(failure,
                    "Container shutdown exceeded the drain iteration limit; "
                        + "remaining targets were skipped", null);
            }
        }
    }

    /** Releases the drain's identity sets after shutdown has completed. */
    void clear() {
        preDestroyed.clear();
        closed.clear();
        deferredBuses.clear();
    }

    private List<Object> snapshotTargets() {
        List<Object> targets = new ArrayList<>();
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Object value : targetCache.values()) {
            if (seen.add(value)) {
                targets.add(value);
            }
        }
        // Contribution instances never enter ServiceRuntime's cache; include
        // them here so they run through the same phases and identity dedup.
        for (Object value : extraTargets.get()) {
            if (value != null && seen.add(value)) {
                targets.add(value);
            }
        }
        return targets;
    }

    private static RuntimeException accumulateFailure(
        RuntimeException failure,
        String message,
        Throwable ex
    ) {
        if (failure == null) {
            return new RuntimeException(message, ex);
        }
        if (ex != null) {
            failure.addSuppressed(ex);
        }
        return failure;
    }
}
