package com.jujin.freeway.boot.internal;

import com.jujin.freeway.boot.AppConfig;
import com.jujin.freeway.boot.AppRuntime;
import com.jujin.freeway.boot.AppRuntimeDescription;
import com.jujin.freeway.boot.AppState;
import com.jujin.freeway.boot.event.AppLifecycleEvent;


import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.event.EventBus;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class AppRuntimeDefault implements AppRuntime {

    private static final Logger LOG = LoggerFactory.getLogger(
        AppRuntimeDefault.class
    );
    private final Container container;
    private final AppConfig config;
    /** Drives the container's contributed hooks; a collaborator of this
     *  runtime, not a service anyone else resolves. */
    private final HookLifecycle hooks;
    private volatile AppState state = AppState.CREATED;
    private boolean shutdownAttempted;
    private boolean closeFinished;
    private final List<Runnable> closeActions = new ArrayList<>();

    public AppRuntimeDefault(Container container, AppConfig config) {
        this.container = Objects.requireNonNull(container, "container");
        this.config = Objects.requireNonNull(config, "config");
        this.hooks = new HookLifecycle(container);
    }

    /**
     * Registers a cleanup action that runs once after this runtime has run its
     * first close, whether that close succeeded or failed. When the runtime is
     * already closed the action runs immediately. The launcher uses this to
     * release its JVM shutdown hook instead of pinning a closed application
     * until JVM exit.
     */
    public void onClosed(Runnable action) {
        Objects.requireNonNull(action, "action");
        boolean runNow;
        synchronized (this) {
            runNow = closeFinished;
            if (!runNow) {
                closeActions.add(action);
            }
        }
        if (runNow) {
            action.run();
        }
    }

    @Override
    public AppConfig config() {
        return config;
    }

    @Override
    public AppState state() {
        return state;
    }

    @Override
    public <T> T get(Class<T> type) {
        return container.get(type);
    }

    @Override
    public <T> T get(Class<T> type, String id) {
        return container.get(type, id);
    }

    @Override
    public AppRuntimeDescription describe() {
        return new AppRuntimeDescription(
            state,
            config.profiles(),
            config.keys(),
            container.describe()
        );
    }

    @Override
    public synchronized void start() {
        if (state == AppState.RUNNING) {
            return;
        }
        if (state != AppState.CREATED) {
            throw new IllegalStateException(
                "Application cannot start from state " + state
            );
        }
        state = AppState.STARTING;
        LOG.info("Application starting");
        try {
            hooks.start();
            // A hook may have triggered shutdown (reentrant close()) while
            // startup was still in progress: the nested close() already ran
            // the full shutdown sequence and left the state at STOPPED/FAILED.
            // Do not override it with RUNNING and do not publish AppLifecycleEvent.
            if (shutdownAttempted) {
                LOG.info(
                    "Application start aborted — shutdown requested during hook startup"
                );
                return;
            }
            state = AppState.RUNNING;
            LOG.info("Application started");
            // AppLifecycleEvent is a best-effort "you are up" signal, by design:
            // a subscriber exception is isolated by the EventBus (logged and
            // counted, never propagated), and even a publish-level failure
            // (e.g. a closed bus) is logged below and swallowed. Startup has
            // already succeeded at this point (hooks started, state RUNNING),
            // so the signal must not be able to abort it. Contrast with
            // AppLifecycleEvent in close(), where a publish failure marks
            // shutdown FAILED — shutdown must be reliable, startup is not.
            publish(new AppLifecycleEvent(container, AppState.RUNNING));
        } catch (Throwable ex) {
            // A hook that shut the application down and then threw has already
            // run the whole shutdown sequence, so the state it left (STOPPED,
            // or FAILED if that shutdown itself failed) is the truthful one.
            // Marking FAILED here would contradict close(), which now refuses to
            // run again — state would report a failed startup for an application
            // that is in fact fully shut down. Same reentrancy rule as the
            // shutdownAttempted check above.
            if (!shutdownAttempted) {
                state = AppState.FAILED;
            }
            LOG.error("Application startup failed", ex);
            throw new IllegalStateException("Application startup failed", ex);
        }
    }

    /**
     * Stops the application: publishes {@link AppLifecycleEvent} for {@link AppState#STOPPING}, stops
     * runtime hooks in reverse order, releases the config, closes the
     * container.
     *
     * <p>Design: shutdown is attempted at most once. Even if the first
     * attempt fails (state {@code FAILED}), a repeated {@code close()} is a
     * no-op — re-running it would republish lifecycle event and
     * double-close the container. Resolve shutdown failures at the source.</p>
     *
     * <p>Lifecycle-event failure semantics are intentionally asymmetric:
     * publishing {@link AppLifecycleEvent} for {@link AppState#STOPPING} is a reliability point — a publish
     * failure marks shutdown {@code FAILED} and {@code close()} rethrows.
     * Publishing {@link AppLifecycleEvent} for {@link AppState#RUNNING} during {@link #start()} is
     * best-effort — a failure is logged and startup continues.</p>
     */
    @Override
    public void close() {
        AppState previous;
        synchronized (this) {
            // Once shutdown has been attempted, repeated close() is a no-op even
            // if the first attempt failed (state FAILED) — re-running it would
            // republish lifecycle event and double-close the container.
            if (state == AppState.STOPPED || shutdownAttempted) return;
            shutdownAttempted = true;
            previous = state;
            state = AppState.STOPPING;
        }
        // Lifecycle callbacks and container close run outside the runtime
        // monitor: a callback that joins a worker calling close()/onClosed()
        // must not deadlock on that monitor. Cross-thread close during start
        // is still serialized by start()'s monitor until startup finishes.
        RuntimeException failure = null;
        LOG.info("Application stopping");
        // Lifecycle event and hook stops only make sense for an application
        // that actually ran — a FAILED (startup-aborted) runtime gets no
        // AppLifecycleEvent, but its hooks may have started before the failure
        // and must still be stopped.
        boolean ran = previous == AppState.RUNNING || previous == AppState.STARTING;
        if (ran) {
            // AppLifecycleEvent delivery is a reliability point, by design:
            // shutdown must not silently complete while the stopping signal
            // failed to go out. Any failure to publish — a subscriber
            // exception is normally isolated by the EventBus, but a
            // publish-level failure (e.g. a closed bus) surfaces here — is
            // accumulated and marks the shutdown FAILED below. Contrast with
            // AppLifecycleEvent in start(), which is best-effort and can never
            // abort an already-succeeded startup.
            try {
                container.get(EventBus.class).publishEvent(new AppLifecycleEvent(container, AppState.STOPPING));
            } catch (Throwable ex) {
                failure = accumulate(failure, "Failed to publish AppLifecycleEvent(STOPPING)", ex);
                LOG.warn("Failed to publish AppLifecycleEvent(STOPPING)", ex);
            }
        }
        if (ran || previous == AppState.FAILED) {
            try {
                hooks.stop();
            } catch (Throwable ex) {
                failure = accumulate(failure, "Error during hook shutdown", ex);
                LOG.error("Error during hook shutdown", ex);
            }
        }
        // The runtime owns the config it was handed, so it releases it here:
        // after the hooks (a hook may still read config values while stopping)
        // and before the container. A config failure marks shutdown FAILED like
        // any other, and the config itself makes repeated close() a no-op.
        try {
            config.close();
        } catch (Throwable ex) {
            failure = accumulate(failure, "Error closing config", ex);
            LOG.error("Error closing config", ex);
        }
        try {
            container.close();
        } catch (Throwable ex) {
            failure = accumulate(failure, "Error closing container", ex);
            LOG.error("Error closing container", ex);
        }
        LOG.info("Application stopped");
        List<Runnable> actions;
        synchronized (this) {
            state = failure != null ? AppState.FAILED : AppState.STOPPED;
            closeFinished = true;
            actions = new ArrayList<>(closeActions);
            closeActions.clear();
        }
        for (Runnable action : actions) {
            try {
                action.run();
            } catch (Throwable ex) {
                LOG.warn("Application close action failed", ex);
            }
        }
        if (failure != null) {
            LOG.error("Application shutdown failed", failure);
            throw failure;
        }
    }

    /**
     * Publishes a lifecycle event, logging (never propagating) any failure.
     *
     * <p>Used only for the best-effort startup signal ({@link AppLifecycleEvent} for {@link AppState#RUNNING}):
     * a failure here is logged and startup continues — the event is
     * advisory. The shutdown signal ({@link AppLifecycleEvent} for {@link AppState#STOPPING}) deliberately
     * does NOT use this helper: its publish failure marks shutdown FAILED,
     * because shutdown must be reliable while startup is not.</p>
     */
    private void publish(AppLifecycleEvent event) {
        try {
            container.get(EventBus.class).publishEvent(event);
        } catch (Exception ex) {
            LOG.warn(
                "Failed to publish lifecycle event: {}",
                event.getClass().getSimpleName(),
                ex
            );
        }
    }

    private static RuntimeException accumulate(
        RuntimeException failure, String message, Throwable ex
    ) {
        if (failure == null) return new RuntimeException(message, ex);
        failure.addSuppressed(ex);
        return failure;
    }
}
