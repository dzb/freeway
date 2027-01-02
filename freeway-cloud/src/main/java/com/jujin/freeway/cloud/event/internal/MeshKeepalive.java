package com.jujin.freeway.cloud.event.internal;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Half-open detection for one mesh connection, run by the connection owners
 * (the server's session handler and the connector's session handler) rather
 * than by the transport: the WS engine already answers pings and now reports
 * pongs, but how long a missing pong means "dead" — and what to do about it —
 * is the mesh's policy, because the mesh is what must unregister and re-dial.
 *
 * <p>Two numbers, not one: {@code intervalMillis} is the probe <em>cadence</em>,
 * {@code timeoutMillis} the pong <em>budget</em>. When no probe is in flight a
 * tick sends a ping and records when; while one is in flight further ticks send
 * nothing, and only a budget that expires declares the peer dead. An earlier
 * shape used "previous probe still armed at the next tick" as the timeout,
 * which made the budget equal to the interval — at 50 ms, one JVM pause or
 * dispatch delay was enough to close a healthy loopback link. The budget is
 * derived by {@link #timeoutFor(long)}: three intervals, with a one-second
 * floor for pause-sized stalls.</p>
 *
 * <p>Off by default ({@code freeway.cloud.event.keepalive-ms} unset): liveness
 * probing is traffic, and a deployment that already has TCP keepalive or a
 * service mesh may prefer to pay nothing for a second opinion.</p>
 */
public final class MeshKeepalive implements AutoCloseable {

    /**
     * Result of one ping attempt. {@link #BUSY} means the transport could not
     * take the ping now (a data send holds its lock); it is not evidence that
     * the peer is dead, so the next tick retries instead of arming a pong
     * timeout.
     */
    public enum PingResult {
        SENT,
        BUSY,
        FAILED
    }

    /** Sends one ping, distinguishing a real send from a busy transport. */
    public interface PingSender {
        PingResult ping(String payload);
    }

    /** The timeout budget for an interval: three probes, never under one second. */
    public static long timeoutFor(long intervalMillis) {
        long triple = intervalMillis > Long.MAX_VALUE / 3
            ? Long.MAX_VALUE
            : intervalMillis * 3;
        return Math.max(triple, 1_000);
    }

    private final ScheduledExecutorService scheduler;
    private final PingSender pingSender;
    private final Runnable onTimeout;
    private final long intervalMillis;
    private final long timeoutMillis;
    private final long timeoutNanos;
    private final String payload;
    private final AtomicBoolean awaitingPong = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    /** When the in-flight probe was sent; read only by the tick thread. */
    private long probeSentNanos;
    /** Last successful send, or the start of the keepalive; the busy path
     *  uses it to eventually declare a peer dead when a data send never
     *  releases the transport lock. */
    private long lastSentOrStartNanos;
    /** Volatile so close() can cancel it; a missed cancel would leave a no-op
     *  task firing for the life of the scheduler — one per closed connection. */
    private volatile ScheduledFuture<?> ticker;

    public MeshKeepalive(ScheduledExecutorService scheduler, PingSender pingSender, Runnable onTimeout,
                  long intervalMillis, long timeoutMillis, String payload) {
        if (intervalMillis <= 0) {
            throw new IllegalArgumentException("intervalMillis must be positive");
        }
        this.scheduler = scheduler;
        this.pingSender = pingSender;
        this.onTimeout = onTimeout;
        this.intervalMillis = intervalMillis;
        this.timeoutMillis = Math.max(timeoutMillis, intervalMillis);
        this.timeoutNanos = TimeUnit.MILLISECONDS.toNanos(this.timeoutMillis);
        this.payload = payload;
    }

    public void start() {
        lastSentOrStartNanos = System.nanoTime();
        ScheduledFuture<?> scheduled = scheduler.scheduleWithFixedDelay(
            this::tick, intervalMillis, intervalMillis, TimeUnit.MILLISECONDS);
        ticker = scheduled;
        if (closed.get()) {
            // close() ran between the schedule and the assignment: it saw no
            // future to cancel, so this side has to.
            scheduled.cancel(false);
        }
    }

    /** Called by the owner when a pong arrives: answers the in-flight probe. */
    public void pongReceived() {
        awaitingPong.set(false);
    }

    private void tick() {
        if (closed.get()) {
            return;
        }
        long now = System.nanoTime();
        if (awaitingPong.get()) {
            // One probe in flight — a pong clears it, and only an expired
            // budget declares the peer dead. Do not stack pings.
            if (now - probeSentNanos < timeoutNanos) {
                return;
            }
            fail();
            return;
        }
        if (!awaitingPong.compareAndSet(false, true)) {
            return;
        }
        PingResult result;
        try {
            result = pingSender.ping(payload);
        } catch (RuntimeException e) {
            result = PingResult.FAILED;
        }
        if (result == PingResult.SENT) {
            probeSentNanos = now;
            lastSentOrStartNanos = now;
            return;
        }
        // Not sent: do not leave an impossible pong expected. A transport that
        // refused the probe is dead immediately; a busy transport retries,
        // but a lock that never clears still exceeds the liveness budget.
        awaitingPong.set(false);
        if (result == PingResult.FAILED
                || now - lastSentOrStartNanos >= timeoutNanos) {
            fail();
        }
    }

    private void fail() {
        if (closed.compareAndSet(false, true)) {
            ScheduledFuture<?> current = ticker;
            if (current != null) {
                current.cancel(false);
            }
            onTimeout.run();
        }
    }

    @Override
    public void close() {
        closed.set(true);
        ScheduledFuture<?> current = ticker;
        if (current != null) {
            current.cancel(false);
            ticker = null;
        }
    }
}
