package com.jujin.freeway.ioc.event;

import com.jujin.freeway.commons.metrics.Metrics;
import com.jujin.freeway.commons.util.ContextCarrier;
import com.jujin.freeway.commons.scoped.Defer;
import com.jujin.freeway.ioc.Container;

import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.RejectedExecutionException;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * In-process event bus with class-based and string-topic subscriptions,
 * optional {@code Defer}-scoped buffering, async dispatch, and reactive
 * streams ({@link #streamEvents(Class)}/{@link #streamTopic(String)}, JDK {@link Flow}).
 *
 * <p><b>The message domain has two channels:</b></p>
 * <ul>
 *   <li>broadcast — {@link #publishEvent(E)}: facts about what happened; topic
 *       grammar is past tense ({@code user.created});</li>
 *   <li>streams — {@link #streamEvents(Class)}/{@link #streamTopic(String)}: a
 *       {@link Flow.Publisher} view over the same subscriptions as
 *       broadcast.</li>
 * </ul>
 * <p>Both share one subscriber registry and one topic grammar. A question
 * that expects a reply is not a fact: it is a method call — in-process
 * through the binding table, across processes through freeway-cloud's
 * typed remote invocation.</p>
 *
 * <p><b>The bus is the in-process plane, and knows no other.</b> A fact
 * that must cross a process boundary is published on the plane that owns
 * the boundary — freeway-cloud's {@code MeshEventBus} for the mesh, an MQ
 * client for durable streams. Whether an event leaves this JVM is visible
 * at the call site, never a property of which modules happen to be loaded.</p>
 *
 * <p><b>Delivery semantics:</b> at-most-once, best-effort. A throwing
 * subscriber is isolated (other subscribers still receive the event) and
 * counted in {@link #stats()}; the event is not retried. Inside a
 * {@code Defer} scope (e.g. a DB transaction), events are buffered and
 * dispatched only after the scope commits — a rollback discards them.
 * Async dispatch ({@link #publishEventAsync(E)}) has no ordering guarantee;
 * {@link #publishEventOrdered(Object)} provides a globally ordered channel. Within one
 * dispatch, module subscribers (composition-time contributions, in their
 * ordering) run first, then runtime subscribers (in subscription order).
 * Runtime subscribers live until {@link #close()} or explicit
 * {@link #unsubscribe}.
 */
public final class EventBus implements AutoCloseable {

    private final EventStats stats;
    private final EventSubscriptionIndex subscriptions;
    private final EventDispatcher dispatcher;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final EventExecutorSupport executors;
    /**
     * Restores the submitting thread's ambient context on the executor
     * thread. Identity when no {@link ContextCarrier} is bound (a bus
     * without the cloud context module dispatches bare, as before).
     * Binding the type more than once without a primary does not fall
     * back to identity: {@code isActiveBindingMarked} raises the same
     * AmbiguousBindingException the binding index reports, so the bus
     * fails loudly at construction instead of dispatching bare.
     */
    private final Function<Runnable, Runnable> contextCarrier;
    /** Live stream subscriptions, closed (and detached) on {@link #close()}. */
    private final EventStreams streams = new EventStreams(this);

    /** Package-private closed probe for {@link EventStreams} subscriptions. */
    boolean isBusClosed() {
        return closed.get();
    }

    /**
     * A bus over its three collaborators, none of which is the container:
     * the {@link Metrics} that observes it, the composition-time
     * {@link EventSubscriber} contributions, and an optional
     * {@link ContextCarrier}. The bus outlives composition and is handed to
     * application code, so it must not hold a container that can reach
     * everything (see {@code AGENTS.md}, "Who may hold the Container").
     *
     * @param carrier the ambient-context carrier, or {@code null} for none
     */
    public EventBus(Metrics metrics, List<EventSubscriber<?>> subscribers,
            ContextCarrier carrier) {
        this.stats = new EventStats(Objects.requireNonNull(metrics, "metrics"));
        // Contributions are sealed by the time the bus is built (the container
        // resolves it lazily, after composition), so the list is the table —
        // no live view, no container handle.
        this.subscriptions = new EventSubscriptionIndex(
            List.copyOf(Objects.requireNonNull(subscribers, "subscribers")));
        this.dispatcher = new EventDispatcher(this, subscriptions, stats);
        this.executors = new EventExecutorSupport(this::requireOpen);
        // Resolved once — dispatch must not pay a lookup per event.
        this.contextCarrier = carrier != null ? carrier::capture : work -> work;
    }

    /**
     * Assembly-point factory (the container's own builtin and tests): takes
     * the three collaborators off a composed container and returns a bus that
     * holds none of it. Application code resolves {@code EventBus} instead.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static EventBus create(Container container) {
        Objects.requireNonNull(container, "container");
        // The extension store is keyed by the raw EventSubscriber class; the
        // entries themselves carry their event type in the instance.
        List<EventSubscriber<?>> subscribers =
            (List) container.extension(EventSubscriber.class).all();
        return new EventBus(
            container.get(Metrics.class),
            subscribers,
            container.isActiveBindingMarked(ContextCarrier.class)
                ? container.get(ContextCarrier.class)
                : null);
    }

    // ==================== class-based publish ====================

    /**
     * Publish an event to all class-matched subscribers (module + runtime).
     *
     * <p>This is the <b>class-event</b> channel: subscribers are matched on
     * the runtime type of {@code event}. In particular,
     * {@code publishEvent("x")} dispatches a {@code String} <em>class event</em> —
     * only subscribers on {@code String.class} (or a supertype) receive it.
     * Topic subscribers registered via {@code subscribeTopic("x", ...)} or
     * {@code EventSubscriber.ofTopic("x", ...)} do <em>not</em> receive it. For
     * string-topic semantics use {@link #publishTopic(String, Object)}.
     *
     * <p>If called inside a {@code Defer} scope (e.g. within a DB transaction),
     * the event is buffered and only published after the scope commits.
     * If no scope is active, the event is published immediately.</p>
     */
    public <E> void publishEvent(E event) {
        Objects.requireNonNull(event, "event");
        requireOpen();
        // DeadEvent always dispatches immediately — it is a diagnostic
        // event that fires when zero subscribers exist, and must not be
        // re-deferred during drain of committed events.
        boolean defer = Defer.isActive() && !(event instanceof DeadEvent);
        deferOrRun(defer, () -> dispatcher.dispatchEvent(event));
    }

    // ==================== string-topic publish ====================

    /**
     * Publish a payload on a string topic. Subscribers registered via
     * {@code EventSubscriber.ofTopic("topic", handler)} or
     * {@code bus.subscribeTopic("topic", handler)} receive it.
     *
     * <p>This is the <b>topic</b> channel: dispatch matches the topic string,
     * not the payload's class. A single-argument {@code publishEvent("x")}
     * dispatches a {@code String} <em>class event</em> that topic subscribers
     * do <em>not</em> receive — use this two-argument form whenever the
     * topic itself carries the routing meaning.</p>
     *
     * <p>The payload may be {@code null} (signal semantics — the topic
     * itself carries the meaning); the topic must not be null.
     *
     * <p>Like {@link #publishEvent(Object)}, respects the active {@code Defer} scope.</p>
     */
    public void publishTopic(String topic, Object payload) {
        Objects.requireNonNull(topic, "topic");
        requireOpen();
        deferOrRun(Defer.isActive(), () -> dispatcher.dispatchTopic(topic, payload));
    }

    /**
     * Runs {@code action} inside the active {@code Defer} scope when asked to
     * defer, immediately otherwise — the one seam where a publish waits for
     * a commit.
     */
    private void deferOrRun(boolean defer, Runnable action) {
        if (defer) {
            Defer.defer(action);
        } else {
            action.run();
        }
    }

    // ==================== async ====================

    /**
     * Sets a custom executor for async dispatch. Defaults to lazily-created
     * virtual threads.
     *
     * <p>Ownership: a caller-supplied executor is <b>never</b> closed by the
     * bus — its lifecycle stays with the installer. Only the bus-created
     * defaults are shut down (bounded wait) on {@link #close()}.</p>
     *
     * <p><b>Deliberately a runtime setter, not a contribution.</b> Everything
     * else that used to be installed on the bus at runtime is a sealed
     * composition-time contribution; an executor is the documented exception
     * because it is a <em>swappable operational handle</em> with its own
     * lifecycle — replaceable while the bus runs, owned (and shut down) by
     * whoever created it. Composition-time data cannot express either half of
     * that. Runtime {@code subscribeEvent}/{@code subscribeTopic} are the other documented post-composition
     * operation.</p>
     */
    public void setAsyncExecutor(Executor executor) {
        requireOpen();
        executors.setAsyncExecutor(executor);
    }

    /** Async version of {@link #publishEvent(Object)}.
     *
     * <p>The submitting thread's ambient async context (see
     * {@link ContextCarrier} — the cloud context module binds the
     * {@code InvocationContext} carrier) is captured here and restored
     * around dispatch on the executor thread. A traceless submit dispatches
     * bare, like the mesh plane's inbound rule. */
    public <E> void publishEventAsync(E event) {
        Objects.requireNonNull(event, "event");
        requireOpen();
        executeDeferred(executors::asyncExecutor, () -> publishEvent(event));
    }

    /** Async version of {@link #publishTopic(String, Object)}. */
    public void publishTopicAsync(String topic, Object payload) {
        Objects.requireNonNull(topic, "topic");
        requireOpen();
        executeDeferred(executors::asyncExecutor, () -> publishTopic(topic, payload));
    }

    // ==================== ordered publish ====================

    /**
     * Publishes an event on the globally ordered channel: events submitted
     * here are dispatched strictly in submission order (single-threaded
     * FIFO), so a sequence of ordered events observes a total order. This is
     * the channel for transaction-outbox-style ordering — events published
     * inside one {@code Defer} scope drain in call order and are dispatched
     * in that same order after the scope commits.
     *
     * <p>Ordering is global <em>inside this JVM</em>: any two ordered events
     * are ordered relative to each other here, but the channel makes no
     * promise past it. Subscriber failures are isolated and counted, never
     * propagated to the submitter.
     */
    public <E> void publishEventOrdered(E event) {
        Objects.requireNonNull(event, "event");
        requireOpen();
        executeDeferred(executors::orderedExecutor, () -> publishEvent(event));
    }

    /**
     * Ordered version of {@link #publishTopic(String, Object)}: topic payloads
     * submitted here dispatch strictly in submission order on the same
     * global ordered channel as {@link #publishEventOrdered(Object)}.
     */
    public void publishTopicOrdered(String topic, Object payload) {
        Objects.requireNonNull(topic, "topic");
        requireOpen();
        executeDeferred(executors::orderedExecutor, () -> publishTopic(topic, payload));
    }

    /**
     * Executes {@code publish} on the executor supplied by {@code exec},
     * buffering it in the active {@code Defer} scope when present.
     *
     * <p>{@code Defer.isActive()} must be evaluated on THIS thread: the
     * executor thread does not inherit the Defer ScopedValue binding, so the
     * guard inside {@code publish} would see no scope and dispatch before
     * commit. The executor is resolved lazily via {@code exec} so the
     * deferred path (which may drain after {@code close()}, e.g. a
     * transaction scope draining during shutdown) never touches
     * {@code executor()}/{@code requireOpen()} — a silent no-op matches the
     * sync path's post-close semantics.
     */
    private void executeDeferred(Supplier<Executor> exec, Runnable publish) {
        // Capture the submitter's ambient context now: neither the Defer
        // drain (commit thread) nor the executor thread inherits it, and the
        // causal claim belongs to the thread that called publish.
        Runnable guarded = contextCarrier.apply(() -> {
            if (closed.get()) {
                return;
            }
            try {
                publish.run();
            } catch (IllegalStateException e) {
                // A task that passed requireOpen() before close() must not
                // surface as a spurious async failure after the bus is gone.
                if (!closed.get()) {
                    throw e;
                }
            }
        });
        if (Defer.isActive()) {
            Defer.defer(() -> {
                if (closed.get()) {
                    return;
                }
                submit(exec, guarded);
            });
            return;
        }
        submit(exec, guarded);
    }

    /** Submits an async dispatch, treating a close-race rejection as a no-op. */
    private void submit(Supplier<Executor> exec, Runnable guarded) {
        try {
            exec.get().execute(guarded);
        } catch (RejectedExecutionException rejected) {
            if (!closed.get()) {
                throw rejected;
            }
        }
    }

    // ==================== reactive streams (JDK Flow) ====================

    /**
     * Streams class-matched events as a JDK {@link Flow.Publisher} — the
     * reactive-streams contract built into the JDK since 9, no external
     * dependency. The publisher is cold-lazy: the underlying bus
     * subscription is created on the first downstream {@code subscribe},
     * so an unconsumed stream holds nothing.
     *
     * <p>Backpressure: downstream demand is honored via
     * {@link java.util.concurrent.SubmissionPublisher}; a consumer that cannot keep up
     * overflow-drops events (non-blocking) rather than stalling bus
     * dispatch for everyone else. Dropped events are logged at debug level.</p>
     *
     * <p>Lifecycle: any downstream {@code cancel()} ends the whole stream —
     * the subscription detaches from the bus and further subscribers see
     * {@code onError}. Fan out by calling {@code streamEvents()} or {@code streamTopic()} once per
     * consumer, not by sharing one publisher instance. Events published
     * inside a {@code Defer} scope reach the stream only after the scope
     * commits, like every other subscription. {@link #close()} completes
     * all live streams with {@code onComplete}.</p>
     *
     * <p>Observability: a live stream is a real subscriber — publishing to
     * a streamed topic emits no {@link DeadEvent}, and {@link #stats()}
     * counts one delivery per event per stream regardless of downstream
     * fan-out (SubmissionPublisher fans out inside the subscription).</p>
     *
     * @param eventType event type to match (with supertypes)
     */
    public <E> Flow.Publisher<E> streamEvents(Class<E> eventType) {
        requireOpen();
        return streams.streamEvents(eventType);
    }

    /**
     * Streams payloads on a string topic as a JDK {@link Flow.Publisher}.
     * Matching is exact (the topic channel), mirroring
     * {@link #subscribeTopic(String, Consumer)} semantics.
     *
     * <p>{@code null} payloads are legal on the topic channel but forbidden
     * by the Flow specification — they are skipped by streams. See
     * {@link #streamEvents(Class)} for backpressure and lifecycle semantics.</p>
     *
     * @param topic topic to match exactly
     */
    public Flow.Publisher<Object> streamTopic(String topic) {
        requireOpen();
        return streams.streamTopic(topic);
    }

    // ==================== stats ====================

    /**
     * Immutable snapshot of cumulative dispatch counters.
     *
     * @param published          user-initiated dispatch attempts (DeadEvent
     *                           diagnostics are counted separately, see below;
     *                           post-close silent no-ops are excluded)
     * @param delivered          successful subscriber deliveries (one per subscriber)
     * @param subscriberFailures throwing subscriber executions
     * @param deadEvents         DeadEvent diagnostics emitted for zero-subscriber events
     * @param streamDrops        events dropped by a slow/absent-demand stream
     *                           consumer (overflow-drop, never blocks dispatch)
     */
    public record Stats(
        long published,
        long delivered,
        long subscriberFailures,
        long deadEvents,
        long streamDrops
    ) {}

    /**
     * Snapshot of cumulative dispatch counters. Useful for operational
     * observability (e.g. "subscriberFailures &gt; 0 for the last N events").
     */
    public Stats stats() {
        return stats.snapshot();
    }

    /** Package-private: {@link EventStreams} counts overflow-drops here. */
    void recordStreamDrop() {
        stats.streamDrop();
    }

    // ==================== class-based runtime subscribe ====================

    public <E> Subscription<E> subscribeEvent(
        Class<E> eventType,
        Consumer<E> handler
    ) {
        requireOpen();
        return subscriptions.subscribeClass(eventType, handler);
    }

    // ==================== string-topic runtime subscribe ====================

    public Subscription<Object> subscribeTopic(
        String topic,
        Consumer<Object> handler
    ) {
        requireOpen();
        return subscriptions.subscribeTopic(topic, handler);
    }

    // ==================== unsubscribe ====================

    public void unsubscribe(Subscription<?> sub) {
        subscriptions.unsubscribe(sub);
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        subscriptions.clearRuntime();
        // Broadcast semantics: post-close publishes are silent no-ops — a
        // fact nobody consumes must not abort shutdown.
        // Complete live streams so downstream subscribers are not left
        // hanging on a dead bus.
        streams.closeAll();
        executors.close();
    }

    private void requireOpen() {
        if (closed.get()) {
            throw new IllegalStateException("EventBus is closed");
        }
    }

    /**
     * Events (or topic payloads) that can signal the publisher to stop
     * processing subsequent subscribers. Published by subscriber in a
     * multi-handler chain to short-circuit remaining handlers. Applies to
     * both channels: class event and string-topic payloads.
     */
    public interface Stoppable {
        void stop();
        boolean isStopped();
    }
}
