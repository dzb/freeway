package com.jujin.freeway.commons.scoped;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

/**
 * {@link ScopeSession#wrap} makes a scope's binding reachable from another
 * thread: the advice {@code ScopeFilter} gives ("async work must use
 * {@code ContextExecutor}") becomes followable, and a deferred action registered
 * on the worker joins the submitting scope.
 */
class ScopeSessionWrapTest {

    private static final ScopedValue<String> KEY = ScopedValue.newInstance();

    @Test
    void deferredActionFromWorkerJoinsTheSubmittingScope() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Executor wrapped = ScopeSession.wrap(pool);
            AtomicBoolean workerSawScope = new AtomicBoolean();
            AtomicBoolean actionRan = new AtomicBoolean();
            CountDownLatch submitted = new CountDownLatch(1);

            Defer.within(() -> {
                wrapped.execute(() -> {
                    workerSawScope.set(Defer.isActive());
                    Defer.defer(() -> actionRan.set(true));
                    submitted.countDown();
                });
                awaitUnchecked(submitted);
            });

            assertTrue(workerSawScope.get(), "the worker must see the submitting Defer scope");
            assertTrue(actionRan.get(), "an action deferred on the worker runs with the scope");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void outsideAnyScopeNothingIsWrapd() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Executor wrapped = ScopeSession.wrap(pool);
            AtomicBoolean workerSawScope = new AtomicBoolean(true);
            CountDownLatch done = new CountDownLatch(1);

            wrapped.execute(() -> {
                workerSawScope.set(Defer.isActive());
                done.countDown();
            });
            await(done);

            assertFalse(workerSawScope.get(), "no submitting scope means no wrapped scope");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void extraKeysRideAlongWithTheScope() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Executor wrapped = ScopeSession.wrap(pool, KEY);
            AtomicReference<String> seen = new AtomicReference<>();
            CountDownLatch done = new CountDownLatch(1);

            ScopedValue.where(KEY, "frame-1").run(() -> {
                wrapped.execute(() -> {
                    seen.set(KEY.isBound() ? KEY.get() : null);
                    done.countDown();
                });
                awaitUnchecked(done);
            });

            assertEquals("frame-1", seen.get(), "extra keys must reach the worker");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void unboundExtraKeyStaysUnbound() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Executor wrapped = ScopeSession.wrap(pool, KEY);
            AtomicReference<String> seen = new AtomicReference<>("not-run");
            CountDownLatch done = new CountDownLatch(1);

            wrapped.execute(() -> {
                seen.set(KEY.isBound() ? KEY.get() : null);
                done.countDown();
            });
            await(done);

            assertNull(seen.get(), "an unbound extra key must not be bound on the worker");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentScopeCloseDoesNotLoseOrDoubleRunDeferredAction() throws Exception {
        ExecutorService pool = Executors.newCachedThreadPool();
        try {
            for (int round = 0; round < 300; round++) {
                Executor wrapped = ScopeSession.wrap(pool);
                AtomicInteger runs = new AtomicInteger();
                CountDownLatch start = new CountDownLatch(1);
                CountDownLatch finished = new CountDownLatch(1);
                Defer.within(() -> {
                    wrapped.execute(() -> {
                        try {
                            start.await();
                            Defer.defer(runs::incrementAndGet);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        } finally {
                            finished.countDown();
                        }
                    });
                    start.countDown();
                });
                assertTrue(finished.await(5, TimeUnit.SECONDS),
                    "worker did not finish in round " + round);
                assertEquals(1, runs.get(),
                    "the racing defer must run exactly once in round " + round);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static void await(CountDownLatch latch) throws InterruptedException {
        assertTrue(latch.await(5, TimeUnit.SECONDS), "worker did not finish in time");
    }

    private static void awaitUnchecked(CountDownLatch latch) {
        try {
            await(latch);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting for the worker", e);
        }
    }
}
