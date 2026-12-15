package com.jujin.freeway.ioc;

import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.PostConstruct;
import com.jujin.freeway.ioc.annotation.PreDestroy;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The ownership boundary for construction failures: allocation owns its own
 * failure; once the container has an instance, an initialization failure tears
 * it down with the normal lifecycle order and never publishes it.
 */
class ConstructionFailureCleanupTest {

    private static final List<String> events = new CopyOnWriteArrayList<>();
    private static final AtomicInteger ids = new AtomicInteger();
    private static volatile Dependency lastDependency;
    private static volatile boolean postConstructFails;
    private static volatile boolean cleanupFails;

    @BeforeEach
    void reset() {
        events.clear();
        ids.set(0);
        lastDependency = null;
        postConstructFails = false;
        cleanupFails = false;
    }

    @Test
    void constructorFailureLeavesRealizedDependenciesOwnedByTheirBindings() {
        Container container = Freeway.create(binder -> {
            binder.bind(Dependency.class).to(Dependency.class);
            binder.bind(ThrowingConstructor.class).to(ThrowingConstructor.class);
        });
        RuntimeException ex = assertThrows(RuntimeException.class,
            () -> container.get(ThrowingConstructor.class));
        assertTrue(rootMessage(ex).contains("constructor boom"), rootMessage(ex));
        assertNotNull(lastDependency, "the constructor argument was resolved before failing");
        assertTrue(container.get(Dependency.class) == lastDependency,
            "the dependency stays cached and owned by its own binding");
        assertTrue(events.isEmpty(), "nothing was destroyed before container close");

        container.close();
        assertEquals(List.of("dep-pre", "dep-close"), events,
            "the failed binding's dependency still receives its normal lifecycle at close");
    }

    @Test
    void providerFailureLeavesRealizedDependenciesOwnedByTheirBindings() {
        Container container = Freeway.create(binder -> {
            binder.bind(Dependency.class).to(Dependency.class);
            binder.bind(ProviderFailure.class).to(c -> {
                lastDependency = c.get(Dependency.class);
                throw new IllegalStateException("provider boom");
            });
        });
        RuntimeException ex = assertThrows(RuntimeException.class,
            () -> container.get(ProviderFailure.class));
        assertTrue(rootMessage(ex).contains("provider boom"), rootMessage(ex));
        assertTrue(container.get(Dependency.class) == lastDependency);
        container.close();
        assertEquals(List.of("dep-pre", "dep-close"), events);
    }

    @Test
    void postConstructFailureRunsPreDestroyThenCloseOnceAndDoesNotPublish() {
        postConstructFails = true;
        Container container = Freeway.create(binder ->
            binder.bind(PostConstructFailure.class).to(PostConstructFailure.class));

        assertThrows(RuntimeException.class, () -> container.get(PostConstructFailure.class));
        assertEquals(List.of("construct-1", "post-1", "pre-1", "close-1"), events,
            "initialization failure runs the normal teardown exactly once");

        postConstructFails = false;
        PostConstructFailure ok = container.get(PostConstructFailure.class);
        assertEquals(2, ok.id, "the failed instance was not cached; a later get builds a fresh one");
        events.clear();
        ok = container.get(PostConstructFailure.class);
        // Same singleton: no second construction or @PostConstruct.
        assertEquals(2, ok.id);
        assertTrue(events.isEmpty(), "successful cached lookup runs no lifecycle callback");
        container.close();
        assertEquals(List.of("pre-2", "close-2"), events);
    }

    @Test
    void cleanupFailuresAreSuppressedUnderTheInitializationFailure() {
        postConstructFails = true;
        cleanupFails = true;
        Container container = Freeway.create(binder ->
            binder.bind(PostConstructFailure.class).to(PostConstructFailure.class));

        RuntimeException outer = assertThrows(RuntimeException.class,
            () -> container.get(PostConstructFailure.class));
        assertEquals(List.of("construct-1", "post-1", "pre-1", "close-1"), events,
            "a failing @PreDestroy must not skip AutoCloseable.close");
        Throwable initFailure = outer.getCause();
        assertNotNull(initFailure);
        assertEquals(2, initFailure.getSuppressed().length,
            "both cleanup failures are attached to the original initialization failure");
    }

    @Test
    void fieldInjectionFailureCleansUpConstructedInstanceWithoutRunningPostConstruct() {
        Container container = Freeway.create(binder ->
            binder.bind(FieldInjectionFailure.class).to(FieldInjectionFailure.class));

        assertThrows(RuntimeException.class, () -> container.get(FieldInjectionFailure.class));
        assertEquals(List.of("construct", "pre", "close"), events,
            "field-injection failure still tears the constructed instance down; @PostConstruct never ran");
        container.close();
        assertEquals(List.of("construct", "pre", "close"), events,
            "the failed instance never enters the shutdown drain");
    }

    @Test
    void postConstructFailureOnPrototypeCleansEachLocalInstance() {
        Container container = Freeway.create(binder ->
            binder.bind(PrototypeFailure.class).to(PrototypeFailure.class)
                .scope(Scope.PROTOTYPE));

        assertThrows(RuntimeException.class, () -> container.get(PrototypeFailure.class));
        assertThrows(RuntimeException.class, () -> container.get(PrototypeFailure.class));
        assertEquals(List.of(
            "construct-1", "pre-1", "close-1",
            "construct-2", "pre-2", "close-2"), events,
            "prototype failures are cleaned per realization and never cached");
        container.close();
        assertEquals(6, events.size(), "prototype instances are caller-owned after success, not drained");
    }

    @Test
    void postConstructFailureOnBoundaryCleansLocalInstanceOnceAndDoesNotCacheIt() {
        Container container = Freeway.create(binder ->
            binder.bind(BoundaryFailure.class).to(BoundaryFailure.class)
                .scope(Scope.BOUNDARY));
        ScopeBoundary boundary = container.get(ScopeBoundary.class);

        postConstructFails = true;
        boundary.within(() -> assertThrows(RuntimeException.class,
            () -> container.get(BoundaryFailure.class)));
        assertEquals(List.of("construct-1", "pre-1", "close-1"), events,
            "boundary initialization failure cleans the local instance once");

        postConstructFails = false;
        BoundaryFailure ok = boundary.within(() -> container.get(BoundaryFailure.class));
        assertEquals(2, ok.id, "the failed value did not enter the scope cache");
        assertEquals(List.of("construct-1", "pre-1", "close-1",
            "construct-2", "pre-2", "close-2"), events,
            "scope exit cleans the successful value; the failed one was cleaned once at failure");
    }

    @Test
    void containerCreateFailureAfterConstructionRunsNoLifecycleCleanup() {
        Container container = Freeway.create();
        assertThrows(RuntimeException.class,
            () -> container.create(FieldInjectionFailure.class));
        assertEquals(List.of("construct"), events,
            "Container.create is caller-owned: no @PostConstruct and no automatic cleanup");
        container.close();
        assertEquals(List.of("construct"), events);
    }

    private static String rootMessage(Throwable ex) {
        Throwable current = ex;
        while (current.getCause() != null) {
            current = current.getCause();
        }
        return String.valueOf(current.getMessage());
    }

    static class Dependency implements AutoCloseable {
        @PreDestroy
        void destroy() {
            events.add("dep-pre");
        }

        @Override
        public void close() {
            events.add("dep-close");
        }
    }

    static class ThrowingConstructor {
        ThrowingConstructor(Dependency dependency) {
            lastDependency = dependency;
            throw new IllegalStateException("constructor boom");
        }
    }

    static class ProviderFailure {
    }

    interface MissingDependency {
    }

    static class PostConstructFailure implements AutoCloseable {
        final int id = ids.incrementAndGet();

        PostConstructFailure() {
            events.add("construct-" + id);
        }

        @PostConstruct
        void init() {
            events.add("post-" + id);
            if (postConstructFails) {
                throw new IllegalStateException("init boom");
            }
        }

        @PreDestroy
        void destroy() {
            events.add("pre-" + id);
            if (cleanupFails) {
                throw new IllegalStateException("pre boom");
            }
        }

        @Override
        public void close() {
            events.add("close-" + id);
            if (cleanupFails) {
                throw new IllegalStateException("close boom");
            }
        }
    }

    static class FieldInjectionFailure implements AutoCloseable {
        @Inject
        MissingDependency missing;

        FieldInjectionFailure() {
            events.add("construct");
        }

        @PostConstruct
        void init() {
            events.add("post");
        }

        @PreDestroy
        void destroy() {
            events.add("pre");
        }

        @Override
        public void close() {
            events.add("close");
        }
    }

    static class PrototypeFailure implements AutoCloseable {
        final int id = ids.incrementAndGet();

        PrototypeFailure() {
            events.add("construct-" + id);
        }

        @PostConstruct
        void init() {
            throw new IllegalStateException("prototype init boom");
        }

        @PreDestroy
        void destroy() {
            events.add("pre-" + id);
        }

        @Override
        public void close() {
            events.add("close-" + id);
        }
    }

    static class BoundaryFailure implements AutoCloseable {
        final int id = ids.incrementAndGet();

        BoundaryFailure() {
            events.add("construct-" + id);
        }

        @PostConstruct
        void init() {
            if (postConstructFails) {
                throw new IllegalStateException("boundary init boom");
            }
        }

        @PreDestroy
        void destroy() {
            events.add("pre-" + id);
        }

        @Override
        public void close() {
            events.add("close-" + id);
        }
    }
}
