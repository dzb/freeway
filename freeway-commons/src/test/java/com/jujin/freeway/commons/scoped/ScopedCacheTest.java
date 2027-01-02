package com.jujin.freeway.commons.scoped;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ScopedCacheTest {

    @AfterEach
    void resetCleanup() {
        ScopedCache.resetCleanups();
    }

    // ==================== basic ====================

    @Test
    void getOutsideScopeRunsImmediately() {
        AtomicInteger count = new AtomicInteger();
        ScopedCache.computeIfAbsent("k", count::incrementAndGet);
        assertEquals(1, count.get());
    }

    @Test
    void getOutsideScopeNoCaching() {
        AtomicInteger count = new AtomicInteger();
        ScopedCache.computeIfAbsent("k", count::incrementAndGet);
        ScopedCache.computeIfAbsent("k", count::incrementAndGet);
        assertEquals(2, count.get());
    }

    @Test
    void wrappedExecutorKeepsTheCacheWindowOnTheWorker() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            var wrapped = ScopeSession.wrap(pool);
            ScopedCache.within(() -> {
                Object main = ScopedCache.computeIfAbsent("shared", Object::new);
                FutureTask<Object> task = new FutureTask<>(
                    () -> ScopedCache.computeIfAbsent("shared", Object::new));
                wrapped.execute(task);
                try {
                    assertSame(main, task.get(5, TimeUnit.SECONDS),
                        "the worker must reuse the submitting cache window");
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            });
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void isActiveOutsideScopeReturnsFalse() {
        assertFalse(ScopedCache.isActive());
    }

    @Test
    void currentSessionOutsideReturnsNull() {
        assertSame(null, ScopedCache.currentSession());
    }

    // ==================== within ====================

    @Test
    void getInsideScopeCaches() {
        AtomicInteger count = new AtomicInteger();
        ScopedCache.within(() -> {
            Object first = ScopedCache.computeIfAbsent("k", count::incrementAndGet);
            Object second = ScopedCache.computeIfAbsent("k", count::incrementAndGet);
            assertSame(first, second);
            assertEquals(1, count.get());
            return null;
        });
    }

    @Test
    void getInsideScopeDifferentKeys() {
        AtomicInteger count = new AtomicInteger();
        ScopedCache.within(() -> {
            Object a = ScopedCache.computeIfAbsent("a", count::incrementAndGet);
            Object b = ScopedCache.computeIfAbsent("b", count::incrementAndGet);
            assertNotSame(a, b);
            assertEquals(2, count.get());
            return null;
        });
    }

    @Test
    void getInsideScopeCachesNullValues() {
        AtomicInteger count = new AtomicInteger();
        ScopedCache.within(() -> {
            assertNull(ScopedCache.computeIfAbsent("k", () -> {
                count.incrementAndGet();
                return null;
            }));
            assertNull(ScopedCache.computeIfAbsent("k", () -> {
                count.incrementAndGet();
                return null;
            }));
            assertEquals(1, count.get());
            return null;
        });
    }

    @Test
    void isActiveInsideScopeReturnsTrue() {
        ScopedCache.within(() -> {
            assertTrue(ScopedCache.isActive());
            return null;
        });
        assertFalse(ScopedCache.isActive());
    }

    @Test
    void currentSessionReturnsScopeInside() {
        ScopedCache.within(() -> {
            ScopeSession s = ScopedCache.currentSession();
            assertSame(s, ScopedCache.currentSession());
            return null;
        });
    }

    @Test
    void withinRunnableExecutes() {
        AtomicInteger count = new AtomicInteger();
        ScopedCache.within(() -> count.incrementAndGet());
        assertEquals(1, count.get());
    }

    @Test
    void withinSupplierReturnsValue() {
        int result = ScopedCache.within(() -> 42);
        assertEquals(42, result);
    }

    @Test
    void withinFunctionReturnsValue() {
        int result = ScopedCache.within(scope -> {
            assertSame(scope, ScopedCache.currentSession());
            return 99;
        });
        assertEquals(99, result);
    }

    @Test
    void withinClosesOnException() {
        AtomicInteger created = new AtomicInteger();
        AtomicInteger cleaned = new AtomicInteger();

        ScopedCache.onClose(v -> cleaned.incrementAndGet());

        assertThrows(RuntimeException.class, () ->
            ScopedCache.within(() -> {
                ScopedCache.computeIfAbsent("k", created::incrementAndGet);
                throw new RuntimeException("boom");
            })
        );

        assertEquals(1, created.get());
        assertEquals(1, cleaned.get());
    }

    // ==================== nested ====================

    @Test
    void nestedScopesAreIndependent() {
        AtomicInteger count = new AtomicInteger();
        ScopedCache.within(() -> {
            Object outer = ScopedCache.computeIfAbsent("k", count::incrementAndGet);
            assertEquals(1, count.get());

            ScopedCache.within(() -> {
                Object inner = ScopedCache.computeIfAbsent("k", count::incrementAndGet);
                assertNotSame(outer, inner);
                assertEquals(2, count.get());
                return null;
            });

            // Outer cache still intact
            Object stillOuter = ScopedCache.computeIfAbsent("k", () -> { throw new AssertionError(); });
            assertSame(outer, stillOuter);
            return null;
        });
    }

    @Test
    void nestedScopesCloseIndependently() {
        AtomicInteger cleaned = new AtomicInteger();
        ScopedCache.onClose(v -> cleaned.incrementAndGet());

        ScopedCache.within(() -> {
            ScopedCache.computeIfAbsent("outer", () -> "outer");
            assertEquals(0, cleaned.get());

            ScopedCache.within(() -> {
                ScopedCache.computeIfAbsent("inner", () -> "inner");
                assertEquals(0, cleaned.get());
                return null;
            });

            // Inner closed
            assertEquals(1, cleaned.get());
            return null;
        });

        // Both closed
        assertEquals(2, cleaned.get());
    }

    // ==================== close ====================

    @Test
    void closeIsIdempotent() {
        AtomicInteger cleaned = new AtomicInteger();
        ScopedCache.onClose(v -> cleaned.incrementAndGet());

        ScopedCache.within(scope -> {
            ScopedCache.computeIfAbsent("k", () -> "v");
            scope.closeValues();
            scope.closeValues();
            assertEquals(1, cleaned.get());
            return null;
        });
    }

    @Test
    void getAfterCloseThrows() {
        ScopedCache.within(scope -> {
            scope.closeValues();
            assertThrows(IllegalStateException.class, () ->
                ScopedCache.computeIfAbsent("k", () -> "v")
            );
            return null;
        });
    }

    @Test
    void onCloseHandlerExceptionDoesNotBlockOthers() {
        AtomicInteger secondFired = new AtomicInteger();
        ScopedCache.onClose(v -> { throw new RuntimeException("fail"); });
        ScopedCache.onClose(v -> secondFired.incrementAndGet());

        ScopedCache.within(() -> {
            ScopedCache.computeIfAbsent("k", () -> "v");
            return null;
        });

        assertEquals(1, secondFired.get());
    }

    @Test
    void onCloseHandlerErrorDoesNotBlockOthers() {
        AtomicInteger secondFired = new AtomicInteger();
        ScopedCache.onClose(v -> { throw new Error("fail"); });
        ScopedCache.onClose(v -> secondFired.incrementAndGet());

        ScopedCache.within(() -> {
            ScopedCache.computeIfAbsent("k", () -> "v");
            return null;
        });

        assertEquals(1, secondFired.get());
    }

    @Test
    void identityDedupOnClose() {
        AtomicInteger cleaned = new AtomicInteger();
        ScopedCache.onClose(v -> cleaned.incrementAndGet());

        // Same instance under two different keys
        Object shared = "shared";
        ScopedCache.within(() -> {
            ScopedCache.computeIfAbsent("a", () -> shared);
            ScopedCache.computeIfAbsent("b", () -> shared);
            return null;
        });

        // Cleaned only once — identity dedup
        assertEquals(1, cleaned.get());
    }

    // ==================== multiple handlers ====================

    @Test
    void multipleOnCloseHandlersFire() {
        AtomicInteger first = new AtomicInteger();
        AtomicInteger second = new AtomicInteger();
        ScopedCache.onClose(v -> first.incrementAndGet());
        ScopedCache.onClose(v -> second.incrementAndGet());

        ScopedCache.within(() -> {
            ScopedCache.computeIfAbsent("k", () -> "v");
            return null;
        });

        assertEquals(1, first.get());
        assertEquals(1, second.get());
    }

    @Test
    void onCloseNotCalledWhenNoValuesCached() {
        AtomicInteger cleaned = new AtomicInteger();
        ScopedCache.onClose(v -> cleaned.incrementAndGet());

        ScopedCache.within(() -> null);

        assertEquals(0, cleaned.get());
    }

    @Test
    void nullCacheValueDoesNotBreakOnClose() {
        ScopedCache.onClose(v -> {});
        ScopedCache.within(() -> {
            ScopedCache.computeIfAbsent("nullVal", () -> null);
        });
        // should not throw NPE
    }

    @Test
    void nullCacheValueStillRunsEntryAndGlobalCleanups() {
        AtomicInteger entryCleanups = new AtomicInteger();
        AtomicInteger globalNulls = new AtomicInteger();
        ScopedCache.onClose(v -> {
            if (v == null) globalNulls.incrementAndGet();
        });
        ScopedCache.within(() -> {
            ScopedCache.computeIfAbsent("nullVal", () -> null,
                v -> entryCleanups.incrementAndGet());
        });
        assertEquals(1, entryCleanups.get(),
            "a cached null entry is still an entry whose cleanup runs on scope exit");
        assertEquals(1, globalNulls.get(),
            "global onClose handlers observe cached null values too");
    }

    // ==================== entry cleanup ====================

    @Test
    void entryCleanupRunsOnceOnScopeExit() {
        AtomicInteger cleaned = new AtomicInteger();
        Object[] seen = new Object[1];
        ScopedCache.within(() -> {
            String value = ScopedCache.computeIfAbsent("k", () -> "v", v -> {
                cleaned.incrementAndGet();
                seen[0] = v;
            });
            assertEquals("v", value);
            assertEquals(0, cleaned.get());
            return null;
        });

        assertEquals(1, cleaned.get());
        assertEquals("v", seen[0]);
    }

    @Test
    void entryCleanupSkippedOutsideScope() {
        AtomicInteger cleaned = new AtomicInteger();
        Object value = ScopedCache.computeIfAbsent("k", () -> "v", v -> cleaned.incrementAndGet());

        assertEquals("v", value);
        assertEquals(0, cleaned.get(),
            "outside a scope the caller owns lifecycle: the cleanup never runs");
    }

    @Test
    void sharedValueRunsFirstCleanupOnce() {
        // First registration wins: one instance under two keys runs only the
        // first key's cleanup — the entry-level mirror of the remove()-once
        // membership claim the container side replaces.
        AtomicInteger first = new AtomicInteger();
        AtomicInteger second = new AtomicInteger();
        Object shared = new Object();
        ScopedCache.within(() -> {
            ScopedCache.computeIfAbsent("a", () -> shared, v -> first.incrementAndGet());
            ScopedCache.computeIfAbsent("b", () -> shared, v -> second.incrementAndGet());
            return null;
        });

        assertEquals(1, first.get());
        assertEquals(0, second.get());
    }

    // ====================== Defer / cache convergence ======================

    @Test
    void cacheOpenedInsideActionScopeAttachesAndOutlivesTheInnerBlock() {
        AtomicReference<String> seen = new AtomicReference<>();
        AtomicInteger cleaned = new AtomicInteger();
        Defer.within(() -> {
            ScopedCache.within(() -> {
                ScopedCache.computeIfAbsent("k", () -> "v", v -> cleaned.incrementAndGet());
                Defer.defer(() -> seen.set(ScopedCache.computeIfAbsent("k", () -> "recreated")));
            });
            // Access ends with the block; the value still belongs to the action scope.
            assertFalse(ScopedCache.isActive(), "value access must end with the cache block");
            assertEquals("recreated",
                ScopedCache.computeIfAbsent("k", () -> "recreated"),
                "outside the window get creates uncached instead of reading the action scope");
            assertEquals(0, cleaned.get(), "cleanup must wait for the action scope");
        });
        assertEquals("v", seen.get(),
            "a deferred action must still see the value cached in the inner block");
        assertEquals(1, cleaned.get(), "the value must be cleaned exactly once");
        assertFalse(ScopedCache.isActive());
    }

    @Test
    void actionScopeInsideCacheKeepsTheOuterValuesOpen() {
        AtomicReference<String> seen = new AtomicReference<>();
        ScopedCache.within(() -> {
            ScopedCache.computeIfAbsent("k", () -> "v");
            Defer.within(() ->
                Defer.defer(() -> seen.set(ScopedCache.computeIfAbsent("k", () -> "recreated"))));
        });
        assertEquals("v", seen.get(),
            "an action scope may read values owned by an enclosing cache scope");
    }

    @Test
    void factoryMayWaitOnAnotherWorkerUsingTheSameSession() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Executor wrapped = ScopeSession.wrap(pool);
            var factoryAStarted = new java.util.concurrent.CountDownLatch(1);
            var factoryBDone = new java.util.concurrent.CountDownLatch(1);
            AtomicReference<String> result = new AtomicReference<>();
            ScopedCache.within(() -> {
                var a = new FutureTask<>(() -> ScopedCache.computeIfAbsent("a", () -> {
                    factoryAStarted.countDown();
                    try {
                        assertTrue(factoryBDone.await(5, TimeUnit.SECONDS),
                            "worker B must create its own key while A holds its factory");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(e);
                    }
                    return "A";
                }));
                var b = new FutureTask<>(() -> ScopedCache.computeIfAbsent("b", () -> {
                    try {
                        assertTrue(factoryAStarted.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(e);
                    }
                    factoryBDone.countDown();
                    return "B";
                }));
                wrapped.execute(a);
                wrapped.execute(b);
                try {
                    result.set(a.get(5, TimeUnit.SECONDS) + b.get(5, TimeUnit.SECONDS));
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            });
            assertEquals("AB", result.get());
        } finally {
            pool.shutdownNow();
        }
    }
    @Test
    void failedFactoryKeepsTheKeyGuardUntilQueuedWaitersFinish() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(3);
        Executor wrapped = ScopeSession.wrap(pool);
        java.util.concurrent.CountDownLatch aStarted = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releaseA = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch bStarted = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releaseB = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch cStarted = new java.util.concurrent.CountDownLatch(1);
        try {
            ScopedCache.within(() -> {
                FutureTask<String> a = new FutureTask<>(() -> ScopedCache.computeIfAbsent("k", () -> {
                    aStarted.countDown();
                    try {
                        releaseA.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    throw new IllegalStateException("first factory failed");
                }));
                wrapped.execute(a);
                try {
                    assertTrue(aStarted.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
                FutureTask<String> b = new FutureTask<>(() -> ScopedCache.computeIfAbsent("k", () -> {
                    bStarted.countDown();
                    try {
                        releaseB.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return "B";
                }));
                wrapped.execute(b);
                try {
                    Thread.sleep(100); // let B block on A's guard
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
                releaseA.countDown();
                try {
                    assertTrue(bStarted.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
                FutureTask<String> c = new FutureTask<>(() -> ScopedCache.computeIfAbsent("k", () -> {
                    cStarted.countDown();
                    return "C";
                }));
                wrapped.execute(c);
                try {
                    assertFalse(cStarted.await(200, TimeUnit.MILLISECONDS),
                        "a third caller must wait on the same guard, not race B's factory");
                    releaseB.countDown();
                    assertEquals("B", c.get(5, TimeUnit.SECONDS));
                    assertFalse(cStarted.getCount() == 0,
                        "C must reuse B's cached value instead of running its factory");
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                } catch (java.util.concurrent.ExecutionException e) {
                    throw new AssertionError(e);
                } catch (java.util.concurrent.TimeoutException e) {
                    throw new AssertionError(e);
                }
            });
        } finally {
            releaseA.countDown();
            releaseB.countDown();
            pool.shutdownNow();
        }
    }

}
