package com.jujin.freeway.cloud.health.internal;

import com.jujin.freeway.cloud.health.CloudHealthContributor;
import com.jujin.freeway.http.HealthResult;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;

import com.jujin.freeway.http.HttpStatus;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code /health/ready} handler: aggregates every {@link CloudHealthContributor}
 * (registry connectivity, key dependencies) — 200 {@code {"status":"ok"}} when
 * all healthy, 503 otherwise.
 */
public final class ReadyHandler implements RouteHandler {


    private static final Logger LOG = LoggerFactory.getLogger(ReadyHandler.class);
    /**
     * Runs each contributor's {@code check()} off the probe thread with a timeout
     * budget. A contributor that blocks (e.g. a stalled registry lookup) must not
     * hang {@code /health/ready} — and pile up probe threads behind it — it must
     * simply mark the probe unhealthy.
     */
    private static final ExecutorService PROBE_EXECUTOR =
        Executors.newVirtualThreadPerTaskExecutor();
    private static final long READINESS_CHECK_TIMEOUT_MS = 2_000;
    private final List<CloudHealthContributor> contributors;
    /**
     * One outstanding check per contributor. A timed-out task is interrupted
     * but may ignore interruption; without this bound every probe would spawn
     * another blocked virtual thread. While the previous check is still
     * running, a new probe reports that contributor unhealthy immediately
     * instead of starting a second task.
     */
    private final Map<String, ProbeSlot> slots = new ConcurrentHashMap<>();

    /**
     * @throws IllegalStateException on duplicate contributor names — a wiring
     *                               error, so it surfaces at construction
     *                               instead of failing every readiness probe
     */
    public ReadyHandler(List<CloudHealthContributor> contributors) {
        Set<String> names = new HashSet<>();
        for (CloudHealthContributor contributor : contributors) {
            if (!names.add(contributor.name())) {
                throw new IllegalStateException(
                    "Duplicate health contributor name '" + contributor.name() + "'");
            }
            slots.put(contributor.name(), new ProbeSlot());
        }
        this.contributors = List.copyOf(contributors);
    }

    private static final class ProbeSlot {
        boolean running;
        boolean started;
        long ticket;
    }

    @Override
    public void handle(HttpExchange ctx) throws Exception {
        Map<String, Object> cloud = new LinkedHashMap<>();
        boolean healthy = true;
        for (CloudHealthContributor contributor : contributors) {
            HealthResult result;
            try {
                result = withTimeout(contributor);
            } catch (Exception ex) {
                // A failing (or over-budget) dependency must mark the probe
                // unhealthy, not take down the whole endpoint (or the k8s
                // readiness probe with it). The reason is logged here, not
                // returned: readiness endpoints are unauthenticated by
                // convention, and an exception message from a dependency check
                // is internal detail.
                LOG.warn("Health contributor '{}' failed or exceeded readiness budget",
                    contributor.name(), ex);
                healthy = false;
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("healthy", false);
                cloud.put(contributor.name(), entry);
                continue;
            }
            healthy &= result.healthy();
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("healthy", result.healthy());
            if (!result.detail().isEmpty()) {
                entry.put("detail", result.detail());
            }
            cloud.put(contributor.name(), entry);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", healthy ? "ok" : "unhealthy");
        body.put("cloud", cloud);
        ctx.sendJson(healthy ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE, body);
    }

    private HealthResult withTimeout(CloudHealthContributor contributor) throws Exception {
        ProbeSlot slot = slots.get(contributor.name());
        Future<HealthResult> future;
        long ticket;
        synchronized (slot) {
            if (slot.running) {
                throw new IllegalStateException(
                    "health contributor '" + contributor.name()
                        + "' still has an outstanding check from an earlier probe");
            }
            slot.running = true;
            slot.started = false;
            ticket = ++slot.ticket;
            long myTicket = ticket;
            try {
                future = PROBE_EXECUTOR.submit(() -> {
                    synchronized (slot) {
                        if (slot.ticket != myTicket) {
                            return null; // cancelled before the task began
                        }
                        slot.started = true;
                    }
                    try {
                        return contributor.check();
                    } finally {
                        synchronized (slot) {
                            if (slot.ticket == myTicket) {
                                slot.running = false;
                                slot.started = false;
                            }
                        }
                    }
                });
            } catch (RejectedExecutionException e) {
                slot.running = false;
                slot.started = false;
                throw e;
            }
        }
        try {
            return future.get(READINESS_CHECK_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            synchronized (slot) {
                if (slot.ticket == ticket && !slot.started) {
                    slot.running = false;
                    slot.ticket++;
                }
            }
            throw new IllegalStateException(
                "health contributor '" + contributor.name()
                    + "' exceeded readiness budget (" + READINESS_CHECK_TIMEOUT_MS + "ms)");
        }
    }
}
