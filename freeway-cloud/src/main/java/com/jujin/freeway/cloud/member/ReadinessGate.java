package com.jujin.freeway.cloud.member;

import com.jujin.freeway.cloud.discovery.ReadinessAwareRegistry;
import com.jujin.freeway.cloud.discovery.ServiceInstance;
import com.jujin.freeway.cloud.health.CloudHealthContributor;
import com.jujin.freeway.ioc.Container;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Holds a starting instance out of rotation until its dependencies say it can
 * serve: the instances are published as <em>not ready</em>, every contributed
 * {@link CloudHealthContributor} is re-asked until it passes, and only then does
 * the readiness bit flip.
 *
 * <p>It is a separate state machine on purpose — it has its own start, its own
 * end and its own retry, and the registry lifecycle hook would otherwise carry
 * two lifecycles in one class. The wait runs off the startup thread: a
 * dependency that is still warming must not block the boot. A failed check is
 * retried rather than reported as ready, and a throwing check counts as a
 * failure, not as a crash of the gate.</p>
 *
 * <p>An application with no contributors is ready the moment it is registered —
 * the behaviour before the gate existed, kept deliberately: the gate must not
 * make an ordinary fast-starting service wait for a signal that does not
 * exist. The same holds when the contributed checks already pass at boot: the
 * first evaluation is synchronous, and a healthy process is left exactly as it
 * registered. Marking it not-ready would open a window in which a ready
 * instance is undiscoverable — the cost this gate exists to prevent, paid by a
 * service that had nothing to wait for. That is why {@link #arm} answers
 * {@code null} in both cases instead of an inert gate.</p>
 */
final class ReadinessGate implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(ReadinessGate.class);

    /** How often a warming dependency is re-asked. */
    private static final Duration RETRY = Duration.ofSeconds(1);
    /** Bound on waiting for a closing gate thread before deregistration proceeds. */
    private static final long CLOSE_JOIN_MILLIS = 2_000;

    private final List<CloudHealthContributor> checks;
    private final ReadinessAwareRegistry registry;
    private final List<ServiceInstance> instances;
    private final MemberState state;
    private final Duration retry;
    private volatile Thread runner;
    /** Set by close(); the loop checks it so a gate closed before start() can
     *  never flip readiness afterwards. */
    private final AtomicBoolean closed = new AtomicBoolean();

    private ReadinessGate(List<CloudHealthContributor> checks, ReadinessAwareRegistry registry,
                          List<ServiceInstance> instances, MemberState state, Duration retry) {
        this.checks = List.copyOf(checks);
        this.registry = registry;
        this.instances = List.copyOf(instances);
        this.state = state;
        this.retry = retry;
    }

    /**
     * Arms a gate for {@code instances}, publishing them as not-ready first.
     *
     * @return {@code null} when the application contributed no readiness checks:
     *     there is nothing to wait for, and a gate would only delay an
     *     instance that is in fact ready
     */
    static ReadinessGate arm(Container container, ReadinessAwareRegistry registry,
                             List<ServiceInstance> instances, MemberState state) {
        return arm(container.extension(CloudHealthContributor.class).all(),
            registry, instances, state);
    }

    static ReadinessGate arm(List<CloudHealthContributor> checks,
                             ReadinessAwareRegistry registry,
                             List<ServiceInstance> instances, MemberState state) {
        if (checks.isEmpty() || instances.isEmpty()) {
            return null;
        }
        ReadinessGate gate = new ReadinessGate(checks, registry, instances, state, RETRY);
        if (gate.allHealthy()) {
            // Everything is already healthy at boot: there is nothing to wait
            // for. The instance was registered as starting (the hook knows a
            // gate will arm before it registers), so the one write that makes
            // it discoverable belongs here — returning without it would leave
            // a perfectly ready process invisible until its next heartbeat.
            for (ServiceInstance instance : instances) {
                registry.markReady(instance, true);
            }
            return null;
        }
        for (ServiceInstance instance : instances) {
            registry.markReady(instance, false);
        }
        return gate;
    }

    /** Whether every contributor currently answers healthy. */
    boolean ready() {
        return allHealthy();
    }

    /** Whether a waiting gate thread is still running. */
    boolean isWaiting() {
        Thread thread = runner;
        return !closed.get() && thread != null && thread.isAlive();
    }

    void start() {
        if (closed.get()) {
            return;
        }
        Thread thread = Thread.ofVirtual().name("cloud-registry-readiness").unstarted(this::await);
        runner = thread;
        thread.start();
    }

    private void await() {
        try {
            while (!closed.get() && !Thread.currentThread().isInterrupted()) {
                if (allHealthy()) {
                    // close() may have won while the (possibly slow) checks ran:
                    // a closed gate must never flip readiness after stop() began
                    // deregistering the instance.
                    if (closed.get() || Thread.currentThread().isInterrupted()) {
                        return;
                    }
                    for (ServiceInstance instance : instances) {
                        if (closed.get() || Thread.currentThread().isInterrupted()) {
                            return;
                        }
                        registry.markReady(instance, true);
                    }
                    LOG.info("Readiness gate passed — {} instance(s) published as ready",
                        instances.size());
                    return;
                }
                try {
                    Thread.sleep(retry.toMillis());
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        } finally {
            if (runner == Thread.currentThread()) {
                runner = null;
            }
        }
    }

    /** Every contributor must answer healthy; a throwing check is a failed one. */
    private boolean allHealthy() {
        return allHealthy(checks, state);
    }

    /** The same check used by the heartbeat when it must choose a health to publish. */
    static boolean allHealthy(List<CloudHealthContributor> checks, MemberState state) {
        boolean healthy = true;
        for (CloudHealthContributor check : checks) {
            try {
                if (!check.check().healthy()) {
                    healthy = false;
                    break;
                }
            } catch (RuntimeException failed) {
                LOG.debug("Readiness check '{}' threw — treating as not ready: {}",
                    check.name(), failed.getMessage());
                healthy = false;
                break;
            }
        }
        state.readinessChecked(healthy);
        return healthy;
    }

    @Override
    public void close() {
        closed.set(true);
        Thread thread = runner;
        runner = null;
        if (thread != null && thread != Thread.currentThread()) {
            thread.interrupt();
            try {
                thread.join(CLOSE_JOIN_MILLIS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
