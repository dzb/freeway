package com.jujin.freeway.ioc;
import java.io.ByteArrayOutputStream;
import java.io.NotSerializableException;
import java.io.ObjectOutputStream;
import java.io.Serializable;

import com.jujin.freeway.commons.scoped.ScopedCache;
import com.jujin.freeway.ioc.advisor.MethodInvocation;
import com.jujin.freeway.ioc.annotation.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import static com.jujin.freeway.ioc.FreewayTestSupport.*;

/** ScopeProxyAdvisorTest: split from the former FreewayTest monolith (behavior-preserving move). */
class ScopeProxyAdvisorTest {
    @BeforeEach
    void captureSystemProperties() { FreewayTestSupport.capture(); }

    @AfterEach
    void restoreSystemProperties() { FreewayTestSupport.restore(); }

    @Test
    void standaloneScopedCacheValueIsNotClosedByContainer() {
        Container container = Freeway.create(binder -> {});
        List<AutoCloseable> closed = new ArrayList<>();

        ScopedCache.within(() -> {
            ScopedCache.computeIfAbsent("k", () -> (AutoCloseable) () -> closed.add(null));
        });

        container.close();
        assertTrue(closed.isEmpty(),
            "standalone ScopedCache values must not be closed by the container hook");
    }

    @Test
    void advisedPrototypeKeepsStateAcrossCallsOnSameProxy() {
        // Regression: an advised PROTOTYPE proxy created a NEW target on every
        // method call, so state set on the first call was lost on the second —
        // unlike an unadvised prototype ("one instance per get(), state
        // persists across calls"). The proxy must lazily create ONE target per
        // proxy and reuse it.
        StatefulCounterImpl.created.set(0);
        StatefulCounterImpl.failNextConstruction = false;
        Container container = Freeway.create(binder ->
            binder.bind(StatefulCounter.class)
                  .to(StatefulCounterImpl.class)
                  .scope(Scope.PROTOTYPE)
                  .advise(advisor -> advisor.wrap(inv -> true, MethodInvocation::proceed)));

        StatefulCounter p1 = container.get(StatefulCounter.class);
        p1.bump();
        p1.bump();
        p1.bump();
        assertEquals(3, p1.value(),
            "state set through one proxy must persist across calls on that proxy");

        StatefulCounter p2 = container.get(StatefulCounter.class);
        assertEquals(0, p2.value(), "each get() must yield a fresh instance");
        p2.bump();
        assertEquals(1, p2.value());
        assertEquals(3, p1.value(), "the first proxy's state must be untouched by p2");

        assertEquals(2, StatefulCounterImpl.created.get(),
            "exactly one target per proxy (one per get())");
        container.close();
    }

    @Test
    void advisedPrototypeRetriesFailedConstruction() {
        // A throwing target construction must NOT be cached: the next call on
        // the same proxy retries instead of reusing a failed (or missing) target.
        StatefulCounterImpl.created.set(0);
        StatefulCounterImpl.failNextConstruction = true;
        Container container = Freeway.create(binder ->
            binder.bind(StatefulCounter.class)
                  .to(StatefulCounterImpl.class)
                  .scope(Scope.PROTOTYPE)
                  .advise(advisor -> advisor.wrap(inv -> true, MethodInvocation::proceed)));

        StatefulCounter p1 = container.get(StatefulCounter.class);
        RuntimeException failure = assertThrows(RuntimeException.class, p1::bump,
            "the failed construction must propagate");
        Throwable cause = failure;
        while (cause != null && !(cause instanceof IllegalStateException)) {
            cause = cause.getCause();
        }
        assertInstanceOf(IllegalStateException.class, cause,
            "the simulated construction failure must surface in the cause chain");
        p1.bump();
        assertEquals(1, p1.value(),
            "the next call must retry construction instead of reusing the failed attempt");
        assertEquals(1, StatefulCounterImpl.created.get());
        container.close();
    }

    @Test
    void singletonThroughIndirectInterfaceRejectsBoundaryScopedDependency() {
        // Bind ExtendedServiceImpl under BaseService — an indirect interface.
        // ExtendedServiceImpl extends ExtendedService extends BaseService.
        // findOwnerBinding must walk ExtendedService → BaseService to find the binding.
        Container container = Freeway.create(binder -> {
            binder.bind(BaseService.class).to(ExtendedServiceImpl.class).scope(Scope.SINGLETON);
            binder.bind(BoundaryScopedDep.class).to(BoundaryScopedDep.class).scope(Scope.BOUNDARY);
        });

        // trigger proxy realization via ScopedCache (thread scope)
        assertThrows(RuntimeException.class, () ->
            ScopedCache.within(() -> {
                BaseService svc = container.get(BaseService.class);
                svc.name(); // triggers proxy → realize → scope check
            }));
    }

    @Test
    void singletonThroughInterfaceRejectsBoundaryScopedDependency() {
        Container container = Freeway.create(binder -> {
            binder.bind(SingletonService.class).to(SingletonServiceImpl.class).scope(Scope.SINGLETON);
            binder.bind(BoundaryScopedDep.class).to(BoundaryScopedDep.class).scope(Scope.BOUNDARY);
        });

        assertThrows(RuntimeException.class, () ->
            container.create(ConsumerWithThreadDep.class),
                "Singleton injected with boundary-scoped dep should fail");
    }

    @Test
    void prototypeBindingHonorsAdvice() {
        List<String> calls = new ArrayList<>();
        PrototypeGreeterImpl.created.set(0);
        Container container = Freeway.create(binder ->
            binder.bind(PrototypeGreeter.class)
                  .to(PrototypeGreeterImpl.class)
                  .scope(Scope.PROTOTYPE)
                  .advise(advisor -> advisor.wrap(
                      inv -> true,
                      inv -> {
                          calls.add("advised");
                          return inv.proceed();
                      })));

        PrototypeGreeter g1 = container.get(PrototypeGreeter.class);
        PrototypeGreeter g2 = container.get(PrototypeGreeter.class);
        g1.greet();
        g2.greet();

        assertEquals(List.of("advised", "advised"), calls,
                "advice should fire on every PROTOTYPE resolution");
        assertNotSame(g1, g2, "PROTOTYPE should create new instance each time");
        assertEquals(2, PrototypeGreeterImpl.created.get(),
            "PROTOTYPE+advice proxies must not share one cached target");
    }

    @Test
    void proxyObjectSemanticsAreIdentityBased() {
        // Singleton: every get() returns the SAME proxy.
        Container container = Freeway.create(binder ->
            binder.bind(Greeter.class).to(GreeterImpl.class));
        Greeter g1 = container.get(Greeter.class);
        Greeter g2 = container.get(Greeter.class);
        assertSame(g1, g2, "singleton proxies are cached");

        assertEquals(g1, g1, "a proxy equals itself");
        assertNotEquals(g1, new GreeterImpl(), "a proxy never equals the real implementation");
        assertEquals(System.identityHashCode(g1), g1.hashCode(),
            "hashCode is identity-based");
        assertTrue(g1.toString().contains("Greeter"),
            "toString describes the proxied type, got: " + g1);
        // Proxies extend Proxy (which is Serializable), so
        // instanceof Serializable is true — but serialization fails because
        // the invocation handler is not serializable.
        assertTrue(g1 instanceof Serializable,
            "the Proxy base class is Serializable");
        assertThrows(NotSerializableException.class, () -> {
            try (var out = new ObjectOutputStream(new ByteArrayOutputStream())) {
                out.writeObject(g1);
            }
        }, "serializing a proxy must fail on the non-serializable handler");
        container.close();

        // PROTOTYPE+advice: every get() returns a DISTINCT proxy.
        Container proto = Freeway.create(binder ->
            binder.bind(PrototypeGreeter.class)
                  .to(PrototypeGreeterImpl.class)
                  .scope(Scope.PROTOTYPE)
                  .advise(advisor -> advisor.wrap(inv -> true, MethodInvocation::proceed)));
        PrototypeGreeter p1 = proto.get(PrototypeGreeter.class);
        PrototypeGreeter p2 = proto.get(PrototypeGreeter.class);
        assertNotEquals(p1, p2, "distinct proxies are not equal");
        proto.close();
    }

    @Test
    void adviceChainSupportsMultipleAdvisorsAndShortCircuit() {
        List<String> log = new ArrayList<>();

        Container container = Freeway.create(binder ->
            binder.bind(Greeter.class)
                .to(GreeterImpl.class)
                .advise(advisor -> advisor.wrap(
                    invocation -> invocation.method().getName().equals("greet"),
                    invocation -> {
                        log.add("before-first");
                        try {
                            return invocation.proceed();
                        } finally {
                            log.add("after-first");
                        }
                    }
                ))
                .advise(advisor -> advisor.wrap(
                    invocation -> invocation.method().getName().equals("greet"),
                    invocation -> {
                        log.add("short-circuit");
                        return "short-circuited";
                        // does NOT call proceed() - short circuits
                    }
                ))
        );

        Greeter service = container.get(Greeter.class);
        assertEquals("short-circuited", service.greet());
        // after-first fires because first advisor's proceed() returned after second short-circuited
        assertEquals(List.of("before-first", "short-circuit", "after-first"), log);
        assertEquals(1, GreeterImpl.created.get());
    }

    @Test
    void advisorsCanWrapServiceMethods() {
        AtomicInteger before = new AtomicInteger();
        AtomicInteger after = new AtomicInteger();

        Container container = Freeway.create(binder ->
            binder.bind(Greeter.class)
                .to(GreeterImpl.class)
                .advise(advisor -> advisor.wrap(
                    invocation -> invocation.method().getName().equals("greet"),
                    invocation -> {
                        before.incrementAndGet();
                        try {
                            return invocation.proceed();
                        } finally {
                            after.incrementAndGet();
                        }
                    }
                ))
        );

        Greeter service = container.get(Greeter.class);

        assertTrue(Proxy.isProxyClass(service.getClass()));
        assertEquals("hello", service.greet());
        assertEquals(1, before.get());
        assertEquals(1, after.get());
        assertEquals(1, GreeterImpl.created.get());
    }

    @Test
    void prototypeBindingCreatesNewInstanceEachTime() {
        Container container = Freeway.create(binder ->
            binder.bind(Greeter.class).to(GreeterImpl.class).scope(Scope.PROTOTYPE)
        );

        Greeter one = container.get(Greeter.class);
        Greeter two = container.get(Greeter.class);

        // Prototype: each get() returns a new instance
        assertNotEquals(System.identityHashCode(one), System.identityHashCode(two));
        assertEquals(2, GreeterImpl.created.get());
    }

    @Test
    void singletonProviderReturnsTheCapturedInstance() {
        GreeterImpl bound = new GreeterImpl();
        Container container = Freeway.create(binder ->
            binder.bind(GreeterImpl.class).to(c -> bound)
        );

        assertSame(bound, container.get(GreeterImpl.class));
    }

    @Test
    void scopedBindingReusesWithinScopeAndIsDestroyedOnClose() {
        ScopedCounter.created.set(0);
        ScopedCounter.destroyed.set(0);

        Container container = Freeway.create(binder ->
            binder.bind(ScopedCounter.class).to(ScopedCounter.class).scope(Scope.BOUNDARY)
        );
        ScopeBoundary boundary = container.get(ScopeBoundary.class);

        IllegalStateException noScope = assertThrows(IllegalStateException.class,
            () -> container.get(ScopedCounter.class));
        assertTrue(noScope.getMessage().contains("container.get(ScopeBoundary.class).within"),
            "the message must name the fix, got: " + noScope.getMessage());

        AtomicReference<ScopedCounter> firstHolder = new AtomicReference<>();
        boundary.within(() -> {
            ScopedCounter first = container.get(ScopedCounter.class);
            firstHolder.set(first);
            ScopedCounter second = container.get(ScopedCounter.class);

            assertSame(first, second);
            assertEquals(1, ScopedCounter.created.get());
            assertEquals(0, ScopedCounter.destroyed.get());
        });
        ScopedCounter first = firstHolder.get();

        assertEquals(1, ScopedCounter.destroyed.get());

        boundary.within(() -> {
            ScopedCounter third = container.get(ScopedCounter.class);
            assertNotSame(first, third);
            assertEquals(2, ScopedCounter.created.get());
        });

        assertEquals(2, ScopedCounter.destroyed.get());
    }

    @Test
    void threadScopeKeepsTwoContainersApart() {
        // Regression: the scope cache is process-wide and was keyed by
        // (type, id) alone, so two containers binding the same type under the
        // same id shared ONE value inside a scope.
        Container a = Freeway.create(binder ->
            binder.bind(ScopedCounter.class).to(ScopedCounter.class).scope(Scope.BOUNDARY).id("counter"));
        Container b = Freeway.create(binder ->
            binder.bind(ScopedCounter.class).to(ScopedCounter.class).scope(Scope.BOUNDARY).id("counter"));

        a.get(ScopeBoundary.class).within(() -> assertNotSame(
            a.get(ScopedCounter.class, "counter"),
            b.get(ScopedCounter.class, "counter"),
            "each container realizes its own boundary-scoped value"));
        a.close();
        b.close();
    }

    @Test
    void scopedBindingWithinUsesScopedValue() {
        ScopedCounter.created.set(0);
        ScopedCounter.destroyed.set(0);

        Container container = Freeway.create(binder ->
            binder.bind(ScopedCounter.class).to(ScopedCounter.class).scope(Scope.BOUNDARY)
        );
        ScopeBoundary boundary = container.get(ScopeBoundary.class);

        assertThrows(IllegalStateException.class, () -> container.get(ScopedCounter.class));

        int result = boundary.within(() -> {
            ScopedCounter first = container.get(ScopedCounter.class);
            ScopedCounter second = container.get(ScopedCounter.class);
            assertSame(first, second);
            assertEquals(1, ScopedCounter.created.get());
            assertEquals(0, ScopedCounter.destroyed.get());
            return first.id();
        });

        assertEquals(1, ScopedCounter.destroyed.get());

        boundary.within(() -> {
            ScopedCounter third = container.get(ScopedCounter.class);
            assertEquals(2, ScopedCounter.created.get());
        });

        assertEquals(2, ScopedCounter.destroyed.get());
    }

    @Test
    void scopedValueNestingShadowsOuter() {
        ScopedCounter.created.set(0);
        ScopedCounter.destroyed.set(0);

        Container container = Freeway.create(binder ->
            binder.bind(ScopedCounter.class).to(ScopedCounter.class).scope(Scope.BOUNDARY)
        );
        ScopeBoundary boundary = container.get(ScopeBoundary.class);

        boundary.within(() -> {
            ScopedCounter outer = container.get(ScopedCounter.class);
            assertEquals(1, ScopedCounter.created.get());
            assertEquals(0, ScopedCounter.destroyed.get());

            // Nested within() creates a new scope, shadowing the outer
            boundary.within(() -> {
                ScopedCounter inner = container.get(ScopedCounter.class);
                assertNotSame(outer, inner);
                assertEquals(2, ScopedCounter.created.get());
                assertEquals(0, ScopedCounter.destroyed.get()); // outer not yet destroyed
            });

            assertEquals(1, ScopedCounter.destroyed.get()); // inner destroyed

            // Outer session still alive
            ScopedCounter stillOuter = container.get(ScopedCounter.class);
            assertSame(outer, stillOuter);
        });

        assertEquals(2, ScopedCounter.destroyed.get()); // outer destroyed
    }

    @Test
    void withinPropagatesReturnValue() {
        Container container = Freeway.create(binder ->
            binder.bind(ScopedCounter.class).to(ScopedCounter.class).scope(Scope.BOUNDARY)
        );
        ScopeBoundary boundary = container.get(ScopeBoundary.class);

        ScopedApi api = boundary.within(() -> container.get(ScopedCounter.class));
        assertNotNull(api);
    }

    @Test
    void withinClosesScopeOnException() {
        ScopedCounter.created.set(0);
        ScopedCounter.destroyed.set(0);

        Container container = Freeway.create(binder ->
            binder.bind(ScopedCounter.class).to(ScopedCounter.class).scope(Scope.BOUNDARY)
        );
        ScopeBoundary boundary = container.get(ScopeBoundary.class);

        assertThrows(RuntimeException.class, () ->
            boundary.within(() -> {
                container.get(ScopedCounter.class);
                assertEquals(1, ScopedCounter.created.get());
                throw new RuntimeException("boom");
            })
        );

        // Scope must be closed even though the work threw
        assertEquals(1, ScopedCounter.destroyed.get());
    }

    @Test
    void containerCloseAfterWithinReleasesScopes() {
        ScopedCounter.created.set(0);
        ScopedCounter.destroyed.set(0);

        Container container = Freeway.create(binder ->
            binder.bind(ScopedCounter.class).to(ScopedCounter.class).scope(Scope.BOUNDARY)
        );
        ScopeBoundary boundary = container.get(ScopeBoundary.class);

        boundary.within(() -> {
            container.get(ScopedCounter.class);
        });

        assertEquals(1, ScopedCounter.destroyed.get());

        // Container close should be safe after scopes have been cleaned up
        container.close();
    }

    @Test
    void scopeExitAfterContainerCloseStillRunsLifecycle() {
        // The entry cleanup travels with the cache entry, not the container:
        // closing the container first must not cancel a live scope's lifecycle.
        ScopedCounter.created.set(0);
        ScopedCounter.destroyed.set(0);

        Container container = Freeway.create(binder ->
            binder.bind(ScopedCounter.class).to(ScopedCounter.class).scope(Scope.BOUNDARY)
        );

        ScopedCache.within(() -> {
            container.get(ScopedCounter.class);
            assertEquals(1, ScopedCounter.created.get());
            container.close();
            assertEquals(0, ScopedCounter.destroyed.get());
        });

        assertEquals(1, ScopedCounter.destroyed.get(),
            "scope exit runs the thread value's lifecycle even when the container closed first");
    }

    @Test
    void withinRefusesAfterContainerClose() {
        Container container = Freeway.create(binder ->
            binder.bind(ScopedCounter.class).to(ScopedCounter.class).scope(Scope.BOUNDARY)
        );
        ScopeBoundary boundary = container.get(ScopeBoundary.class);

        container.close();

        assertThrows(IllegalStateException.class, () ->
            boundary.within(() -> null)
        );
    }

    @Test
    void threadScopedProxyRejectsInvocationAfterClose() {
        // Regression: the singleton path throws "Container is closed" from
        // realize() when a proxy obtained before close() is invoked after
        // close, but realizeBoundaryScoped() had no such check — a BOUNDARY proxy
        // silently realized a fresh value after the container was sealed.
        ScopedCounter.created.set(0);
        ScopedCounter.destroyed.set(0);
        Container container = Freeway.create(binder ->
            binder.bind(ScopedApi.class).to(ScopedCounter.class).scope(Scope.BOUNDARY)
        );
        ScopeBoundary boundary = container.get(ScopeBoundary.class);
        ScopedApi api = container.get(ScopedApi.class); // lazy BOUNDARY proxy

        boundary.within(() -> {
            container.close();
            IllegalStateException ex = assertThrows(IllegalStateException.class, api::id,
                "invoking a BOUNDARY proxy after close must throw");
            assertTrue(ex.getMessage().contains("Container is closed"),
                "a BOUNDARY proxy invoked after close must report the sealed container, got: "
                    + ex.getMessage());
        });

        assertEquals(0, ScopedCounter.created.get(),
            "no thread value may be realized after close");
        assertEquals(0, ScopedCounter.destroyed.get());
    }

    /**
     * A {@code get()} racing {@code close()} must never mint a proxy into a
     * cache the seal has already cleared.
     *
     * <p>The bug this pins: {@code get()} was unsynchronized while
     * {@code close()} was not, so a lookup could read the cache as empty, lose
     * the CPU, and — after {@code close()} had drained and cleared everything —
     * mint and publish a fresh proxy into the sealed container. The caller
     * received a live-looking service whose every call throws, and the sealed
     * cache was repopulated behind the seal.
     *
     * <p>What is NOT a bug, and what the assertion must not flag: a proxy the
     * caller obtained <em>before</em> {@code close()} and then invoked after
     * it. That one was legitimately returned while the container was open, and
     * throwing on a post-close call is the contract every other scope already
     * keeps. Warming the cache before the race is therefore what makes the two
     * outcomes distinguishable — without it, a legitimate throw and a leaked
     * mint look identical.
     */
    @Test
    void getRacingCloseNeverPublishesAProxyIntoASealedCache() throws Exception {
        for (int attempt = 0; attempt < 5_000; attempt++) {
            Container container = Freeway.create(binder ->
                binder.bind(CloseRaceApi.class).to(CloseRaceImpl.class));

            var gate = new java.util.concurrent.CountDownLatch(1);
            var outcome = new java.util.concurrent.atomic.AtomicReference<String>();
            Thread reader = new Thread(() -> {
                try {
                    gate.await();
                    // The proxy is obtained and used here, and the two steps
                    // are recorded separately: lumping them into one catch
                    // would report a leaked mint as the correct "closed"
                    // outcome, which is precisely the bug being pinned.
                    CloseRaceApi api = container.get(CloseRaceApi.class);
                    try {
                        outcome.set("used:" + api.value());
                    } catch (RuntimeException afterClose) {
                        // Legitimate: close() may legitimately have completed
                        // between get() and the call. Only a proxy minted
                        // AFTER the seal is a defect, and that one is caught
                        // by the cache-repopulation check below.
                        outcome.set("post-close-call");
                    }
                } catch (IllegalStateException refused) {
                    outcome.set("refused");
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    outcome.set("interrupted");
                }
            });
            reader.start();
            gate.countDown();
            container.close();
            reader.join();

            String result = outcome.get();
            assertTrue("used:value".equals(result)
                    || "post-close-call".equals(result)
                    || "refused".equals(result),
                "unexpected outcome on attempt " + attempt + ": " + result);

            // The real invariant: nothing may be published into a sealed
            // container. If close() finished first, the caches must be empty.
            if ("refused".equals(result) || "post-close-call".equals(result)) {
                assertTrue(proxyCacheIsEmpty(container),
                    "attempt " + attempt + ": close() completed but the proxy "
                        + "cache was repopulated afterwards — a sealed container "
                        + "must not hand out new services (" + result + ")");
            }
        }
    }

    private static boolean proxyCacheIsEmpty(Container container) throws Exception {
        // Walk by name so the test does not need the internal package on its
        // import list — it asserts about container internals, not about types.
        var runtimeField = container.getClass().getDeclaredField("serviceRuntime");
        runtimeField.setAccessible(true);
        Object runtime = runtimeField.get(container);
        var cacheField = runtime.getClass().getDeclaredField("proxyCache");
        cacheField.setAccessible(true);
        return ((java.util.Map<?, ?>) cacheField.get(runtime)).isEmpty();
    }

    public interface CloseRaceApi {
        String value();
    }

    public static final class CloseRaceImpl implements CloseRaceApi {
        @Override
        public String value() {
            return "value";
        }
    }

    @Test
    void singletonCanInjectScopedInterfaceThroughProxy() {
        ScopedCounter.created.set(0);
        ScopedCounter.destroyed.set(0);

        Container container = Freeway.create(
            binder -> {
                binder.bind(ScopedApi.class).to(ScopedCounter.class).scope(Scope.BOUNDARY);
                binder.bind(ScopedSingletonService.class).to(ScopedSingletonService.class);
            }
        );
        ScopeBoundary boundary = container.get(ScopeBoundary.class);

        ScopedSingletonService service = container.get(ScopedSingletonService.class);
        assertTrue(service.proxied());

        int firstId = boundary.within(() -> {
            int id = service.currentId();
            assertEquals(id, service.currentId()); // same scope, same id
            return id;
        });

        int secondId = boundary.within(service::currentId);
        assertNotEquals(firstId, secondId);

        assertEquals(2, ScopedCounter.created.get());
        assertEquals(2, ScopedCounter.destroyed.get());
    }

    @Test
    void singletonRejectsDirectInjectionOfBoundaryScopedConcrete() {
        Container container = Freeway.create(
            binder -> {
                binder.bind(ScopedCounter.class).to(ScopedCounter.class).scope(Scope.BOUNDARY);
                binder.bind(ScopedSingleton.class).to(ScopedSingleton.class);
            }
        );

        RuntimeException ex = assertThrows(RuntimeException.class, () -> container.get(ScopedSingleton.class));
        assertInstanceOf(IllegalStateException.class, ex.getCause());
        assertTrue(ex.getCause().getMessage().contains("cannot directly inject boundary-scoped concrete"),
            "the dedicated scope-compat diagnostic must be reachable even when no scope is open "
                + "(not masked by 'No open scope' from realization)");
    }

    @Test
    void singletonRejectsInjectionOfNotThreadSafeConcrete() {
        Container container = Freeway.create(binder -> {
            binder.bind(UnsafeShared.class).to(UnsafeShared.class);
            binder.bind(SingletonHoldingUnsafe.class).to(SingletonHoldingUnsafe.class);
        });

        RuntimeException ex = assertThrows(RuntimeException.class,
            () -> container.get(SingletonHoldingUnsafe.class));
        assertInstanceOf(IllegalStateException.class, ex.getCause());
        assertTrue(ex.getCause().getMessage().contains("@NotThreadSafe"),
            "a singleton holder must be rejected for @NotThreadSafe deps, got: "
                + ex.getCause().getMessage());
    }

    @Test
    void singletonRejectsNotThreadSafeConcreteBoundByClassOnly() {
        // The other spelling of the same binding: bind(Concrete) with no
        // .to(...) names its implementation right there, so its class-declared
        // markers must be read too. Before this, @NotThreadSafe on that shape
        // was silently dropped and the singleton holder was accepted.
        Container container = Freeway.create(binder -> {
            binder.bind(UnsafeShared.class);
            binder.bind(SingletonHoldingUnsafe.class).to(SingletonHoldingUnsafe.class);
        });

        RuntimeException ex = assertThrows(RuntimeException.class,
            () -> container.get(SingletonHoldingUnsafe.class));
        assertInstanceOf(IllegalStateException.class, ex.getCause());
        assertTrue(ex.getCause().getMessage().contains("@NotThreadSafe"),
            "bind(Concrete) must carry the class-declared marker too, got: "
                + ex.getCause().getMessage());
    }

    @Test
    void singletonRejectsNotThreadSafeConcreteBoundByProvider() {
        Container container = Freeway.create(binder -> {
            binder.bind(UnsafeShared.class).to(c -> new UnsafeShared());
            binder.bind(SingletonHoldingUnsafe.class).to(SingletonHoldingUnsafe.class);
        });

        RuntimeException ex = assertThrows(RuntimeException.class,
            () -> container.get(SingletonHoldingUnsafe.class));
        assertInstanceOf(IllegalStateException.class, ex.getCause());
        assertTrue(ex.getCause().getMessage().contains("@NotThreadSafe"),
            "bind(Concrete).to(provider) must carry the class-declared marker too, got: "
                + ex.getCause().getMessage());
    }

    @Test
    void singletonRejectsNotThreadSafeImplementationBehindInterface() {
        // Regression: validateScopeBeforeResolution returned early for
        // interface targets, so an interface bound to a @NotThreadSafe impl
        // slipped through — yet the singleton proxy caches exactly one target
        // and shares it across threads all the same.
        Container container = Freeway.create(binder -> {
            binder.bind(SharedContract.class).to(UnsafeSharedImpl.class);
            binder.bind(SingletonHoldingUnsafeViaInterface.class)
                .to(SingletonHoldingUnsafeViaInterface.class);
        });

        RuntimeException ex = assertThrows(RuntimeException.class,
            () -> container.get(SingletonHoldingUnsafeViaInterface.class));
        assertInstanceOf(IllegalStateException.class, ex.getCause());
        assertTrue(ex.getCause().getMessage().contains("@NotThreadSafe"),
            "the interface seam must not launder the marker, got: "
                + ex.getCause().getMessage());
    }

    @Test
    void cachedSingletonCallDoesNotQueueBehindUnrelatedRealization() throws Exception {
        // Regression: interface singleton proxies re-entered realize() on
        // every method call and realize() took the (then JVM-wide) realize lock even
        // for a cache hit — so a call on an already-realized singleton of one
        // container blocked behind an unrelated slow constructor of another
        // container (measured ~1.2s for a 500ms sleep). The target is fully
        // published before it lands in the CHM, so a cached read is safe
        // lock-free.
        Container fast = Freeway.create(binder ->
            binder.bind(Greeter.class).to(SafeGreeterImpl.class));
        Greeter greeter = fast.get(Greeter.class);
        greeter.greet(); // warm the target cache

        Container slow = Freeway.create(binder ->
            binder.bind(SlowSingleton.class).to(SlowSingleton.class));
        Thread realizer = new Thread(() -> slow.get(SlowSingleton.class));
        realizer.start();
        try {
            Thread.sleep(50); // the 500ms constructor is now in flight
            long start = System.nanoTime();
            greeter.greet();
            long ms = (System.nanoTime() - start) / 1_000_000;
            assertTrue(ms < 400,
                "cached dispatch must not queue behind an unrelated "
                    + "first-time realization, blocked " + ms + "ms");
        } finally {
            realizer.join();
            fast.close();
            slow.close();
        }
    }

    @Test
    void firstRealizationDoesNotQueueBehindAnotherContainer() throws Exception {
        // Regression: the realize lock was JVM-wide, so a first-time
        // realization in one container waited for an unrelated slow
        // constructor in another (the cached path above was fixed, the lock
        // itself was not). Each container now serializes only its own.
        Container slow = Freeway.create(binder ->
            binder.bind(SlowSingleton.class).to(SlowSingleton.class));
        Container fast = Freeway.create(binder ->
            binder.bind(GreeterImpl.class).to(GreeterImpl.class));
        Thread realizer = new Thread(() -> slow.get(SlowSingleton.class));
        realizer.start();
        try {
            Thread.sleep(50); // the 500ms constructor is now in flight
            long start = System.nanoTime();
            fast.get(GreeterImpl.class);
            long ms = (System.nanoTime() - start) / 1_000_000;
            assertTrue(ms < 400,
                "first-time realization must not queue behind another "
                    + "container's constructor, blocked " + ms + "ms");
        } finally {
            realizer.join();
            fast.close();
            slow.close();
        }
    }

    @Test
    void nullProviderSurfacesAtRealizationNamingTheBinding() {
        // Regression: a provider returning null died as an anonymous
        // NullPointerException inside targetCache.put — no key, no type.
        Container container = Freeway.create(binder ->
            binder.bind(Greeter.class).to(ignored -> null));

        Greeter greeter = container.get(Greeter.class); // lazy proxy, no construction yet
        IllegalStateException ex = assertThrows(IllegalStateException.class,
            () -> greeter.greet());
        assertTrue(ex.getMessage().contains("returned null"),
            "got: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("Greeter"),
            "the message must name the binding, got: " + ex.getMessage());
    }

    @Test
    void multiBoundSingletonOwnerDoesNotEscapeScopeValidation() {
        // The owner binding names its own scope: a singleton binding realized
        // among several bindings of its type is still validated. The old
        // type heuristic swallowed the multi-binding ambiguity as "unknown
        // owner" and skipped validation entirely.
        Container container = Freeway.create(binder -> {
            binder.bind(UnsafeShared.class).to(UnsafeShared.class);
            binder.bind(SingletonHoldingUnsafe.class).to(SingletonHoldingUnsafe.class).id("a");
            binder.bind(SingletonHoldingUnsafe.class).to(SingletonHoldingUnsafe.class).id("b");
        });

        RuntimeException ex = assertThrows(RuntimeException.class,
            () -> container.get(SingletonHoldingUnsafe.class, "a"));
        assertInstanceOf(IllegalStateException.class, ex.getCause());
        assertTrue(ex.getCause().getMessage().contains("@NotThreadSafe"),
            "a realized singleton must be rejected for @NotThreadSafe deps, got: "
                + ex.getCause().getMessage());
        container.close();
    }

    @Test
    void multiBoundPrototypeOwnerIsNotJudgedByItsSingletonInterface() {
        // The mirror case: a prototype binding realized among several bindings
        // of its type must not be judged by a singleton binding of an
        // interface it implements. The old heuristic walked the interface
        // hierarchy once the exact-type lookup went ambiguous and rejected
        // this valid prototype.
        Container container = Freeway.create(binder -> {
            binder.bind(SharedContract.class).to(UnsafeSharedImpl.class);
            binder.bind(PrototypeHoldingUnsafeViaInterface.class)
                .to(PrototypeHoldingUnsafeViaInterface.class)
                .id("a")
                .scope(Scope.PROTOTYPE);
            binder.bind(PrototypeHoldingUnsafeViaInterface.class)
                .to(PrototypeHoldingUnsafeViaInterface.class)
                .id("b");
        });

        assertDoesNotThrow(() -> container.get(PrototypeHoldingUnsafeViaInterface.class, "a"),
            "a prototype holder gets its own instance per resolution — no sharing");
        container.close();
    }

    @Test
    void prototypeHolderMayInjectNotThreadSafeConcrete() {
        Container container = Freeway.create(binder -> {
            binder.bind(UnsafeShared.class).to(UnsafeShared.class);
            binder.bind(PrototypeHoldingUnsafe.class)
                .to(PrototypeHoldingUnsafe.class)
                .scope(Scope.PROTOTYPE);
        });

        assertDoesNotThrow(() -> container.get(PrototypeHoldingUnsafe.class),
            "a prototype holder gets its own instance per resolution — no sharing");
    }

    @Test
    void rejectsAdvisorOnNonInterfaceType() {
        // The failure belongs to the binding call, not to the first lookup: the
        // proxy that applies advice only exists for interfaces, and the binder
        // knows the type then.
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
            Freeway.create(binder ->
                binder.bind(GreeterImpl.class)
                    .to(GreeterImpl.class)
                    .advise(advisor -> advisor.wrap(
                        invocation -> true,
                        invocation -> invocation.proceed()
                    ))
            )
        );
        assertTrue(ex.getMessage().contains("interface"), ex.getMessage());
    }

    @Test
    void boundaryScopeStillClosesWhenPreDestroyThrows() {
        PreDestroyFailingScoped.closed.set(0);
        try (Container container = Freeway.create(binder ->
            binder.bind(PreDestroyFailingScoped.class)
                .to(PreDestroyFailingScoped.class)
                .scope(Scope.BOUNDARY))) {
            container.get(ScopeBoundary.class).within(() -> {
                container.get(PreDestroyFailingScoped.class);
                return null;
            });
        }

        assertEquals(1, PreDestroyFailingScoped.closed.get(),
            "a throwing @PreDestroy must not skip AutoCloseable.close()");
    }

    @Test
    void createValidatesSingletonInterfaceInheritedThroughSuperclass() {
        try (Container container = Freeway.create(binder -> {
            binder.bind(InheritedOwnerApi.class).to(InheritedOwnerBase.class);
            binder.bind(BoundaryScopedDep.class).to(BoundaryScopedDep.class).scope(Scope.BOUNDARY);
        })) {
            RuntimeException failure = assertThrows(RuntimeException.class,
                () -> container.create(InheritedOwnerChild.class));
            Throwable cause = failure;
            boolean found = false;
            while (cause != null) {
                if (cause.getMessage() != null
                        && cause.getMessage().contains("cannot directly inject boundary-scoped concrete")) {
                    found = true;
                    break;
                }
                cause = cause.getCause();
            }
            assertTrue(found,
                "the singleton interface inherited through the superclass must be found, got: "
                    + failure);
        }
    }

    interface InheritedOwnerApi {
    }

    static class InheritedOwnerBase implements InheritedOwnerApi {
    }

    static final class InheritedOwnerChild extends InheritedOwnerBase {
        final BoundaryScopedDep dep;

        @Inject
        InheritedOwnerChild(BoundaryScopedDep dep) {
            this.dep = dep;
        }
    }

    static final class PreDestroyFailingScoped implements AutoCloseable {
        static final AtomicInteger closed = new AtomicInteger();

        @PreDestroy
        void destroy() {
            throw new IllegalStateException("preDestroy failed");
        }

        @Override
        public void close() {
            closed.incrementAndGet();
        }
    }
}
