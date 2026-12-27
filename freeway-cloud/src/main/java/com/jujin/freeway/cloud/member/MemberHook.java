package com.jujin.freeway.cloud.member;

import com.jujin.freeway.cloud.discovery.ReadinessAwareRegistry;
import com.jujin.freeway.cloud.discovery.ServiceDeclaration;
import com.jujin.freeway.cloud.discovery.ServiceHealth;
import com.jujin.freeway.cloud.discovery.ServiceInstance;
import com.jujin.freeway.cloud.discovery.ServiceRegistry;
import com.jujin.freeway.cloud.health.CloudHealthContributor;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.RuntimeHook;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import com.jujin.freeway.ioc.symbol.SymbolSpec;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Service-membership lifecycle hook: runs AFTER {@code freeway.http.server} so
 * {@code host:port} are known. Collects every {@link ServiceDeclaration}
 * contribution, registers each instance and starts the renew heartbeat; on
 * stop, halts the heartbeat and unregisters everything (traffic is removed
 * before the HTTP server shuts down — hooks stop in reverse order).
 *
 * <p>Every heartbeat also verifies that the registry still lists the instance
 * and re-registers it when it does not: an entry lost to eviction (a long
 * pause, a registry restart, an adapter that dropped its lease) would otherwise
 * leave the process running and invisible until someone restarted it. Outcomes
 * are published to {@link MemberState}, which {@code /health/ready} reads —
 * so readiness reflects the registration instead of assuming it.</p>
 */
final class MemberHook implements RuntimeHook {

    private static final Logger LOG = LoggerFactory.getLogger(MemberHook.class);
    private static final Duration RENEW_INTERVAL = Duration.ofSeconds(10);
    /** Raw drain token: {@code auto} (the default) defers to the registry. */
    private static final SymbolSpec<String> SHUTDOWN_DRAIN_RAW = SymbolSpec.of(
        MemberModule.ConfigKeys.MEMBER_SHUTDOWN_DRAIN, String.class,
        MemberModule.ConfigKeys.MEMBER_SHUTDOWN_DRAIN_AUTO, Function.identity());
    /** Explicit drain window — resolved only when the token is not {@code auto}. */
    private static final SymbolSpec<Duration> SHUTDOWN_DRAIN = SymbolSpec.of(
        MemberModule.ConfigKeys.MEMBER_SHUTDOWN_DRAIN, Duration.class,
        MemberModule.ConfigKeys.MEMBER_SHUTDOWN_DRAIN_DEFAULT);

    private final MemberState state;
    private final Duration renewInterval;
    /** Time to keep serving after deregistering (see the config key). */
    private volatile Duration shutdownDrain = Duration.ZERO;
    private final List<ServiceInstance> registered = new CopyOnWriteArrayList<>();
    private volatile ScheduledExecutorService scheduler;
    private volatile ServiceRegistry registryRef;
    /**
     * Set before the heartbeat is stopped in {@link #stop()}. A heartbeat that
     * already passed {@code renew} must not re-register afterwards: the
     * deregistration it would undo happens in the same shutdown, and a revived
     * entry outlives the process until the backend's lease expires.
     */
    private volatile boolean stopped;
    /** Held out of rotation until the contributed checks pass; null when there
     *  are none (an ordinary fast-starting service is ready as registered). */
    private volatile ReadinessGate readinessGate;
    /** True when a re-registered unhealthy instance still needs its gate armed. */
    private volatile boolean readinessGatePending;
    /** Serializes installing/closing gates against the heartbeat and stop(). */
    private final Object gateLock = new Object();
    /** Serializes re-registration against stop()'s deregistration. */
    private final Object registerLock = new Object();
    /** Snapshotted readiness checks; re-arming after a lost lease needs the same list. */
    private volatile List<CloudHealthContributor> healthChecks = List.of();

    public MemberHook(MemberState state) {
        this(state, RENEW_INTERVAL);
    }

    /** Test seam: a shorter cadence than the production 10 seconds. */
    MemberHook(MemberState state, Duration renewInterval) {
        this.state = Objects.requireNonNull(state, "state");
        this.renewInterval = Objects.requireNonNull(renewInterval, "renewInterval");
    }

    @Override
    public void start(Container container) throws Exception {
        ServiceRegistry registry = container.get(ServiceRegistry.class);
        registryRef = registry;
        ReadinessAwareRegistry readinessRegistry = registry.readinessCapability().orElse(null);
        stopped = false;
        readinessGatePending = false;
        healthChecks = List.copyOf(container.extension(CloudHealthContributor.class).all());
        SymbolSource symbols = container.get(SymbolSource.class);
        shutdownDrain = resolveDrain(symbols.resolve(SHUTDOWN_DRAIN_RAW), registry, symbols);
        // Whether a readiness gate will arm is known before the first write:
        // an application with health checks registers as starting, so "in the
        // registry, not in discovery" is one write rather than a window.
        boolean warming = readinessRegistry != null && !healthChecks.isEmpty();
        ServiceHealth initialHealth = warming ? ServiceHealth.starting() : ServiceHealth.up();
        try {
            for (ServiceDeclaration declaration : container.extension(ServiceDeclaration.class).all()) {
                ServiceInstance instance = declaration.resolve(container);
                if (instance == null) {
                    continue; // declaration not applicable this boot
                }
                state.registerAttempt();
                try {
                    if (readinessRegistry != null) {
                        readinessRegistry.register(instance, initialHealth);
                    } else {
                        registry.register(instance);
                    }
                    state.registerSuccess();
                } catch (RuntimeException failed) {
                    state.registerFailure();
                    throw failed;
                }
                registered.add(instance);
                LOG.info("Registered service '{}' instance '{}' at {}", instance.serviceId(),
                    instance.instanceId(), instance.endpoint());
            }
            if (!registered.isEmpty()) {
                if (readinessRegistry != null) {
                    readinessGate = ReadinessGate.arm(healthChecks, readinessRegistry, registered, state);
                    if (readinessGate != null) {
                        readinessGate.start();
                    }
                }
                state.track();
                long intervalMillis = renewInterval.toMillis();
                scheduler = Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().daemon().name("cloud-registry-heartbeat").factory());
                scheduler.scheduleWithFixedDelay(this::heartbeat, intervalMillis, intervalMillis,
                    TimeUnit.MILLISECONDS);
                readinessGatePending = false;
            }
        } catch (RuntimeException ex) {
            // A failed registration or post-registration setup must not leave
            // entries already applied: this boot is failing, so no runtime will
            // ever run stop() for them.
            ReadinessGate gate = readinessGate;
            readinessGate = null;
            if (gate != null) {
                try {
                    gate.close();
                } catch (RuntimeException cleanup) {
                    LOG.warn("Readiness gate close failed while compensating startup: {}",
                        cleanup.getMessage());
                }
            }
            ScheduledExecutorService running = scheduler;
            scheduler = null;
            if (running != null) {
                running.shutdownNow();
            }
            for (ServiceInstance applied : registered) {
                try {
                    registry.unregister(applied);
                } catch (RuntimeException cleanup) {
                    LOG.warn("Unregister failed while compensating a failed startup: {}",
                        cleanup.getMessage());
                }
            }
            registered.clear();
            throw ex;
        }
    }

    /**
     * {@code auto} (the default) asks the bound registry for its propagation
     * window; an adapter answers the window its backend needs, so no deployment
     * has to know the registry's number. An explicit duration always wins, and
     * must be non-negative.
     */
    static Duration resolveDrain(String raw, ServiceRegistry registry, SymbolSource symbols) {
        if (raw == null || raw.isBlank()
                || MemberModule.ConfigKeys.MEMBER_SHUTDOWN_DRAIN_AUTO.equalsIgnoreCase(raw.trim())) {
            Duration answered = registry.drainWindow();
            Duration window = answered == null
                ? MemberModule.ConfigKeys.MEMBER_SHUTDOWN_DRAIN_DEFAULT : answered;
            LOG.info("member.shutdown-drain=auto → {} (answered by {})",
                window, registryName(registry));
            return window;
        }
        Duration explicit = symbols.resolve(SHUTDOWN_DRAIN);
        if (explicit.isNegative()) {
            throw new IllegalArgumentException(MemberModule.ConfigKeys.MEMBER_SHUTDOWN_DRAIN
                + " must not be negative: " + raw);
        }
        LOG.info("member.shutdown-drain={} (explicit)", explicit);
        return explicit;
    }

    /** The registry's own name for the log — a JDK proxy has none worth printing. */
    private static String registryName(ServiceRegistry registry) {
        String name = registry.getClass().getSimpleName();
        return name.isEmpty() || name.startsWith("$") ? "the bound ServiceRegistry" : name;
    }

    /**
     * One heartbeat pass: renew, and re-register whatever the registry no longer
     * holds. The registry's own answer is the verification — asking discovery
     * afterwards would be a second, weaker opinion, and for an adapter backend a
     * second network round trip on every interval. Package-private (not private)
     * so the stop/heartbeat interleaving can be exercised without a scheduler:
     * the test blocks inside {@code renew} while {@code stop()} deregisters,
     * exactly the race {@code stopped} exists for.
     */
    void heartbeat() {
        if (stopped) {
            return;
        }
        ServiceRegistry registry = registryRef;
        if (registry == null) {
            return;
        }
        ReadinessAwareRegistry readinessRegistry = registry.readinessCapability().orElse(null);
        boolean healthy = true;
        for (ServiceInstance instance : registered) {
            boolean stillHeld;
            state.renewAttempt();
            try {
                stillHeld = registry.renew(instance.serviceId(), instance.instanceId());
            } catch (Exception ex) {
                state.renewFailure();
                LOG.warn("Heartbeat renew failed for {} instance {}: {}",
                    instance.serviceId(), instance.instanceId(), ex.getMessage());
                healthy = false;
                continue;
            }
            if (stillHeld) {
                state.renewSuccess();
                if (readinessGatePending && readinessRegistry != null) {
                    try {
                        ensureReadinessGate(readinessRegistry);
                        readinessGatePending = false;
                    } catch (RuntimeException ex) {
                        healthy = false;
                        LOG.warn("Readiness gate setup failed for {} instance {}: {}",
                            instance.serviceId(), instance.instanceId(), ex.getMessage());
                    }
                }
                continue;
            }
            state.renewFailure();
            healthy = false;
            // Readiness checks are application code and may block. They run
            // outside registerLock so stop() can always take the lock and
            // deregister; stopped is re-checked inside the lock before any
            // registration can undo the shutdown.
            boolean checksHealthy = readinessRegistry == null
                || ReadinessGate.allHealthy(healthChecks, state);
            synchronized (registerLock) {
                if (stopped) {
                    // A deregistration is in flight (stop() set the flag before it
                    // stopped the heartbeat) — re-registering now would undo it.
                    continue;
                }
                try {
                    // Re-registration re-publishes the readiness the instance
                    // actually has: a warming instance that lost its lease must not
                    // come back as ready.
                    ServiceHealth health = checksHealthy
                        ? ServiceHealth.up()
                        : ServiceHealth.starting();
                    state.registerAttempt();
                    if (readinessRegistry != null) {
                        readinessRegistry.register(instance, health);
                    } else {
                        registry.register(instance);
                    }
                    state.registerSuccess();
                    if (readinessRegistry != null && !checksHealthy) {
                        // A gate that already passed exited; re-arm it so the
                        // recovered dependency can publish this instance ready
                        // again (an unregistered/warming instance must not remain
                        // permanently out of discovery because its lease was lost
                        // during an unhealthy window). A failure here leaves the
                        // instance registered; remember to retry on heartbeat.
                        readinessGatePending = true;
                        try {
                            ensureReadinessGate(readinessRegistry);
                            readinessGatePending = false;
                        } catch (RuntimeException gateFailure) {
                            LOG.warn("Readiness gate setup failed for {} instance {}: {}",
                                instance.serviceId(), instance.instanceId(),
                                gateFailure.getMessage());
                            healthy = false;
                        }
                    }
                    LOG.warn("Membership for {} instance {} was gone — re-registered",
                        instance.serviceId(), instance.instanceId());
                } catch (Exception ex) {
                    state.registerFailure();
                    LOG.warn("Re-registration failed for {} instance {}: {}",
                        instance.serviceId(), instance.instanceId(), ex.getMessage());
                }
            }
        }
        if (healthy) {
            state.renewed();
        } else {
            state.failed();
        }
    }

    /**
     * Ensures a waiting gate exists for the currently registered instances.
     * Callers hold no gate lock; installation is serialized with stop() so a
     * heartbeat can never start a gate after shutdown closed the lifecycle.
     */
    private void ensureReadinessGate(ReadinessAwareRegistry readinessRegistry) {
        if (stopped) {
            return;
        }
        ReadinessGate fresh;
        synchronized (gateLock) {
            if (stopped) {
                return;
            }
            ReadinessGate current = readinessGate;
            if (current != null && current.isWaiting()) {
                return;
            }
            if (current != null) {
                current.close();
                readinessGate = null;
            }
            fresh = ReadinessGate.arm(
                healthChecks, readinessRegistry, List.copyOf(registered), state);
            if (fresh == null) {
                return;
            }
            readinessGate = fresh;
        }
        fresh.start();
    }

    /**
     * Keeps the process serving after the signals went out. Requests already
     * routed here finish instead of hitting a closed socket — the difference
     * between a rolling update that drops traffic and one that does not.
     */
    private void drain(long drainMillis) {
        if (drainMillis <= 0) {
            return;
        }
        LOG.info("Draining for {} ms before shutdown", drainMillis);
        try {
            Thread.sleep(drainMillis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.warn("Drain interrupted after the signals were sent");
        }
    }

    @Override
    public void stop(Container container) {
        state.drainingStarted();
        // Set before touching the scheduler: a heartbeat already inside renew()
        // must see it and skip the re-registration that would undo the
        // deregistration below.
        stopped = true;
        readinessGatePending = false;
        ReadinessGate gate;
        synchronized (gateLock) {
            gate = readinessGate;
            readinessGate = null;
        }
        if (gate != null) {
            gate.close();
        }
        ScheduledExecutorService s = scheduler;
        if (s != null) {
            s.shutdownNow();
            try {
                s.awaitTermination(2, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            scheduler = null;
        }
        // Signal first, then wait: readiness turns unhealthy and the entry
        // leaves the registry at the same moment, so a probe-driven and a
        // registry-driven load balancer both get the whole window to react.
        if (!registered.isEmpty()) {
            state.draining();
        }
        ServiceRegistry registry;
        try {
            registry = container.get(ServiceRegistry.class);
        } catch (Exception ex) {
            // The container is already dismantling around us: a missing
            // registry is not worth failing the shutdown over — the lease
            // expires on its own.
            LOG.warn("Deregistration skipped: {}", ex.toString());
            registered.clear();
            return;
        }
        synchronized (registerLock) {
            for (ServiceInstance instance : registered) {
                try {
                    registry.unregister(instance);
                    LOG.info("Deregistered service '{}' instance '{}'", instance.serviceId(), instance.instanceId());
                } catch (Exception ex) {
                    LOG.warn("Deregister failed for {} instance {}: {}",
                        instance.serviceId(), instance.instanceId(), ex.getMessage());
                }
            }
            registered.clear();
        }
        drain(shutdownDrain.toMillis());
    }
}
