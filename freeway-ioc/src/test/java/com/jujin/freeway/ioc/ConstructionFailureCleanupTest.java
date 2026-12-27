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
    void teardownErrorsAreAlsoSuppressedAndDoNotSkipClose() {
        Container container = Freeway.create(binder ->
            binder.bind(TeardownErrorBean.class).to(TeardownErrorBean.class));

        RuntimeException outer = assertThrows(RuntimeException.class,
            () -> container.get(TeardownErrorBean.class));
        assertEquals(List.of("pre", "close"), events,
            "an Error from @PreDestroy must not skip AutoCloseable.close");
        Throwable initFailure = outer.getCause();
        assertNotNull(initFailure);
        assertEquals(2, initFailure.getSuppressed().length,
            "both cleanup Errors are attached to the original initialization failure");
        container.close();
    }

    @Test
    void nestedProviderFailureCleansInnerInstanceAndLeavesNoOuterInstance() {
        Container container = Freeway.create(binder -> {
            binder.bind(InnerFailing.class).to(InnerFailing.class);
            binder.bind(OuterFromProvider.class).to(c -> {
                c.get(InnerFailing.class); // fails; the provider never returns an instance
                events.add("unreachable");
                return new OuterFromProvider();
            });
        });

        RuntimeException ex = assertThrows(RuntimeException.class,
            () -> container.get(OuterFromProvider.class));
        assertTrue(rootMessage(ex).contains("inner init boom"), rootMessage(ex));
        assertEquals(List.of(
            "inner-construct", "inner-post", "inner-pre", "inner-close"), events,
            "the nested failed instance is cleaned once; no outer instance exists to clean");
        container.close();
        assertEquals(4, events.size(), "the failed inner binding was not cached");
    }

    @Test
    void nestedProviderCanCatchInnerFailureAndStillProvideAHealthyOuterInstance() {
        Container container = Freeway.create(binder -> {
            binder.bind(InnerFailing.class).to(InnerFailing.class);
            binder.bind(OuterCaughtProvider.class).to(c -> {
                try {
                    c.get(InnerFailing.class);
                } catch (RuntimeException expected) {
                    events.add("outer-caught");
                }
                return new OuterCaughtProvider();
            });
        });

        OuterCaughtProvider outer = container.get(OuterCaughtProvider.class);
        assertNotNull(outer);
        assertEquals(List.of(
            "inner-construct", "inner-post", "inner-pre", "inner-close",
            "outer-caught", "outer-construct", "outer-post"), events);
        container.close();
        assertEquals(List.of(
            "inner-construct", "inner-post", "inner-pre", "inner-close",
            "outer-caught", "outer-construct", "outer-post", "outer-pre", "outer-close"), events,
            "the substituted outer instance is managed and closed normally");
    }

    @Test
    void outerInitializationFailureKeepsSuccessfullyRealizedDependencyOwned() {
        Container container = Freeway.create(binder -> {
            binder.bind(Dependency.class).to(Dependency.class);
            binder.bind(OuterInitFailure.class).to(OuterInitFailure.class);
        });

        assertThrows(RuntimeException.class, () -> container.get(OuterInitFailure.class));
        assertEquals(List.of("outer-construct", "outer-post", "outer-pre", "outer-close"),
            events, "only the failed outer instance is torn down; its dependency stays live");
        container.close();
        assertEquals(List.of(
            "outer-construct", "outer-post", "outer-pre", "outer-close",
            "dep-pre", "dep-close"), events);
    }

    @Test
    void cleanupResolvingAnotherFailingServiceNestsBothFailures() {
        Container container = Freeway.create(binder -> {
            binder.bind(NestedFailureUnderCleanup.class)
                .to(NestedFailureUnderCleanup.class);
            binder.bind(CleanupCallsFailing.class)
                .to(c -> new CleanupCallsFailing(c));
        });

        RuntimeException outer = assertThrows(RuntimeException.class,
            () -> container.get(CleanupCallsFailing.class));
        assertEquals(List.of(
            "outer-construct", "outer-post", "outer-pre-start",
            "nested-construct", "nested-post", "nested-pre", "nested-close",
            "outer-close"), events,
            "the nested failing service is cleaned, then the outer close still runs");
        Throwable initFailure = outer.getCause();
        assertNotNull(initFailure);
        assertEquals(1, initFailure.getSuppressed().length,
            "the nested failure from @PreDestroy is suppressed under the outer failure");
        assertTrue(rootMessage(initFailure.getSuppressed()[0]).contains("nested init boom"),
            rootMessage(initFailure.getSuppressed()[0]));
    }

    @Test
    void aliasingAnAlreadyPublishedTargetReusesItsInitialization() {
        SharedBean shared = new SharedBean();
        Container container = Freeway.create(binder -> {
            binder.bind(SharedBean.class).id("first").to(c -> shared);
            binder.bind(SharedBean.class).id("second").to(c -> shared);
        });

        assertTrue(container.get(SharedBean.class, "first") == shared);
        events.clear();

        assertTrue(container.get(SharedBean.class, "second") == shared,
            "the second binding resolves to the same live target");
        assertEquals(0, shared.preCount,
            "the live target must not be destroyed while another binding serves it");
        assertEquals(0, shared.closeCount);
        assertEquals(List.of(), events,
            "an already-published target is not re-initialized: one instance, one lifecycle");

        container.close();
        assertEquals(1, shared.preCount, "the shared target is destroyed exactly once at close");
        assertEquals(1, shared.closeCount);
        assertEquals(List.of("shared-pre", "shared-close"), events);
    }

    @Test
    void compositionFailureTearsDownAlreadyConstructedContributions() {
        RuntimeException ex = assertThrows(RuntimeException.class,
            () -> Freeway.create(binder -> {
                binder.contribute(AutoCloseable.class).addDeferred("first", c -> new Leaf());
                binder.contribute(AutoCloseable.class).addDeferred("second", c -> {
                    throw new IllegalStateException("composition boom");
                });
            }));
        assertTrue(rootMessage(ex).contains("composition boom"), rootMessage(ex));
        assertEquals(List.of("leaf-construct", "leaf-pre", "leaf-close"), events,
            "an earlier constructed contribution is torn down when later composition fails");
    }

    @Test
    void compositionInitializationFailureTearsDownEarlierContributionsOnce() {
        RuntimeException ex = assertThrows(RuntimeException.class,
            () -> Freeway.create(binder -> {
                binder.contribute(AutoCloseable.class).addDeferred("first", c -> new Leaf());
                binder.contribute(AutoCloseable.class)
                    .addDeferred("second", c -> new CompositionInitFailure());
            }));
        assertTrue(rootMessage(ex).contains("composition init boom"), rootMessage(ex));
        assertEquals(List.of(
            "leaf-construct", "bad-construct", "bad-post", "bad-pre", "bad-close",
            "leaf-pre", "leaf-close"), events,
            "the failing contribution is torn down once at its failure, then the previously"
                + " initialized one is torn down during composition cleanup");
    }

    @Test
    void compositionCleanupDrainsServicesConstructedByCleanupCallbacks() {
        RuntimeException ex = assertThrows(RuntimeException.class,
            () -> Freeway.create(binder -> {
                binder.bind(SpawnedOnCleanup.class).to(SpawnedOnCleanup.class);
                binder.contribute(AutoCloseable.class).addDeferred("cleaner",
                    c -> new CleanupSpawns(c));
                binder.contribute(AutoCloseable.class).addDeferred("boom", c -> {
                    throw new IllegalStateException("composition boom");
                });
            }));
        assertTrue(rootMessage(ex).contains("composition boom"), rootMessage(ex));
        assertEquals(List.of(
            "cleaner-construct", "cleaner-close",
            "spawned-construct", "spawned-post", "spawned-pre", "spawned-close"), events,
            "a service realized by a cleanup callback is drained in a later cleanup round");
    }

    @Test
    void failedContributionInitializedEarlyIsNotRetriedOrDestroyedAgain() {
        SharedContribution shared = new SharedContribution();
        Container container = Freeway.create(binder -> {
            binder.bind(SharedContribution.class).to(c -> shared);
            binder.contribute(TriggerContribution.class).addDeferred("trigger",
                c -> new TriggerContribution(c));
            binder.contribute(SharedContribution.class).addDeferred("shared", c -> shared);
        });
        assertEquals(List.of(
            "shared-post", "shared-pre", "shared-close", "trigger-caught"), events,
            "an early-caught contribution failure is torn down once");
        assertTrue(container.extension(SharedContribution.class).all().isEmpty(),
            "a failed contribution must be evicted from its extension point");
        RuntimeException retry = assertThrows(RuntimeException.class,
            () -> container.get(SharedContribution.class),
            "a destroyed contribution must not be re-published through its binding");
        assertTrue(rootMessage(retry).contains("failed initialization"), rootMessage(retry));
        assertEquals(List.of(
            "shared-post", "shared-pre", "shared-close", "trigger-caught"), events,
            "re-resolving the failed contribution must not tear it down again");

        events.clear();
        container.close();
        assertEquals(List.of(), events,
            "the failed contribution is neither initialized nor destroyed a second time");
    }

    @Test
    void middleInitializationFailureDuringOuterConstructorResolutionLeavesNoOuterInstance() {
        Container container = Freeway.create(binder -> {
            binder.bind(Leaf.class).to(Leaf.class);
            binder.bind(MiddleFailure.class).to(MiddleFailure.class);
            binder.bind(ConstructorOuter.class).to(ConstructorOuter.class);
        });

        RuntimeException ex = assertThrows(RuntimeException.class,
            () -> container.get(ConstructorOuter.class));
        assertTrue(rootMessage(ex).contains("middle init boom"), rootMessage(ex));
        assertEquals(List.of(
            "leaf-construct", "middle-construct", "middle-post",
            "middle-pre", "middle-close"), events,
            "constructor arguments resolve before outer construction: no outer instance exists,"
                + " the failed middle is cleaned, and the leaf is untouched");
        assertNotNull(container.get(Leaf.class), "the leaf stays cached under its own binding");
        container.close();
        assertEquals(List.of(
            "leaf-construct", "middle-construct", "middle-post",
            "middle-pre", "middle-close", "leaf-pre", "leaf-close"), events);
    }

    @Test
    void middleInitializationFailureDuringOuterFieldInjectionTearsDownConstructedOuter() {
        Container container = Freeway.create(binder -> {
            binder.bind(Leaf.class).to(Leaf.class);
            binder.bind(MiddleFailure.class).to(MiddleFailure.class);
            binder.bind(FieldOuter.class).to(FieldOuter.class);
        });

        RuntimeException ex = assertThrows(RuntimeException.class,
            () -> container.get(FieldOuter.class));
        assertTrue(rootMessage(ex).contains("middle init boom"), rootMessage(ex));
        assertEquals(List.of(
            "outer-construct",
            "leaf-construct", "middle-construct", "middle-post", "middle-pre", "middle-close",
            "outer-pre", "outer-close"), events,
            "the outer instance already exists when field resolution fails, so it is torn down"
                + " after the failed middle while the leaf stays owned");
        container.close();
        assertEquals(List.of(
            "outer-construct",
            "leaf-construct", "middle-construct", "middle-post", "middle-pre", "middle-close",
            "outer-pre", "outer-close", "leaf-pre", "leaf-close"), events);
    }

    @Test
    void middleInitializationFailureDuringOuterPostConstructTearsDownOuter() {
        Container container = Freeway.create(binder -> {
            binder.bind(Leaf.class).to(Leaf.class);
            binder.bind(MiddleFailure.class).to(MiddleFailure.class);
            binder.bind(PostConstructOuter.class).to(c -> new PostConstructOuter(c));
        });

        RuntimeException ex = assertThrows(RuntimeException.class,
            () -> container.get(PostConstructOuter.class));
        assertTrue(rootMessage(ex).contains("middle init boom"), rootMessage(ex));
        assertEquals(List.of(
            "outer-construct", "outer-post-start",
            "leaf-construct", "middle-construct", "middle-post", "middle-pre", "middle-close",
            "outer-pre", "outer-close"), events,
            "outer @PostConstruct failed after resolving the middle, so outer is torn down too");
        container.close();
        assertEquals(List.of(
            "outer-construct", "outer-post-start",
            "leaf-construct", "middle-construct", "middle-post", "middle-pre", "middle-close",
            "outer-pre", "outer-close", "leaf-pre", "leaf-close"), events);
    }

    @Test
    void postConstructErrorFollowsSameCleanupPathAndSuppressionAsException() {
        cleanupFails = true;
        Container container = Freeway.create(binder ->
            binder.bind(PostConstructErrorBean.class).to(PostConstructErrorBean.class));

        RuntimeException outer = assertThrows(RuntimeException.class,
            () -> container.get(PostConstructErrorBean.class));
        assertEquals(List.of("post", "pre", "close"), events,
            "@PostConstruct throwing an Error still runs the full teardown");
        assertTrue(outer.getMessage().contains("Unable to initialize"),
            outer.getMessage());
        Throwable initFailure = outer.getCause();
        assertNotNull(initFailure);
        assertTrue(initFailure.getMessage().contains("@PostConstruct invocation failed"),
            initFailure.getMessage());
        assertTrue(initFailure.getCause() instanceof AssertionError,
            "the original Error is preserved as the cause: " + initFailure.getCause());
        assertEquals(2, initFailure.getSuppressed().length,
            "cleanup failures are suppressed on the same lifecycle wrapper as for a RuntimeException");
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

    static class TeardownErrorBean implements AutoCloseable {
        @PostConstruct
        void init() {
            throw new IllegalStateException("init boom");
        }

        @PreDestroy
        void destroy() {
            events.add("pre");
            throw new AssertionError("pre error");
        }

        @Override
        public void close() {
            events.add("close");
            throw new AssertionError("close error");
        }
    }

    static class InnerFailing implements AutoCloseable {
        InnerFailing() {
            events.add("inner-construct");
        }

        @PostConstruct
        void init() {
            events.add("inner-post");
            throw new IllegalStateException("inner init boom");
        }

        @PreDestroy
        void destroy() {
            events.add("inner-pre");
        }

        @Override
        public void close() {
            events.add("inner-close");
        }
    }

    static class OuterFromProvider {
        OuterFromProvider() {
            events.add("outer-construct");
        }

        @PostConstruct
        void init() {
            events.add("outer-post");
        }
    }

    static class OuterCaughtProvider implements AutoCloseable {
        OuterCaughtProvider() {
            events.add("outer-construct");
        }

        @PostConstruct
        void init() {
            events.add("outer-post");
        }

        @PreDestroy
        void destroy() {
            events.add("outer-pre");
        }

        @Override
        public void close() {
            events.add("outer-close");
        }
    }

    static class OuterInitFailure implements AutoCloseable {
        OuterInitFailure(Dependency dependency) {
            events.add("outer-construct");
        }

        @PostConstruct
        void init() {
            events.add("outer-post");
            throw new IllegalStateException("outer init boom");
        }

        @PreDestroy
        void destroy() {
            events.add("outer-pre");
        }

        @Override
        public void close() {
            events.add("outer-close");
        }
    }

    static class NestedFailureUnderCleanup implements AutoCloseable {
        NestedFailureUnderCleanup() {
            events.add("nested-construct");
        }

        @PostConstruct
        void init() {
            events.add("nested-post");
            throw new IllegalStateException("nested init boom");
        }

        @PreDestroy
        void destroy() {
            events.add("nested-pre");
        }

        @Override
        public void close() {
            events.add("nested-close");
        }
    }

    static class CleanupCallsFailing implements AutoCloseable {
        private final Container container;

        CleanupCallsFailing(Container container) {
            this.container = container;
            events.add("outer-construct");
        }

        @PostConstruct
        void init() {
            events.add("outer-post");
            throw new IllegalStateException("outer init boom");
        }

        @PreDestroy
        void destroy() {
            events.add("outer-pre-start");
            container.get(NestedFailureUnderCleanup.class);
            events.add("outer-pre-end");
        }

        @Override
        public void close() {
            events.add("outer-close");
        }
    }

    static class Leaf implements AutoCloseable {
        Leaf() {
            events.add("leaf-construct");
        }

        @PreDestroy
        void destroy() {
            events.add("leaf-pre");
        }

        @Override
        public void close() {
            events.add("leaf-close");
        }
    }

    static class MiddleFailure implements AutoCloseable {
        MiddleFailure(Leaf leaf) {
            events.add("middle-construct");
        }

        @PostConstruct
        void init() {
            events.add("middle-post");
            throw new IllegalStateException("middle init boom");
        }

        @PreDestroy
        void destroy() {
            events.add("middle-pre");
        }

        @Override
        public void close() {
            events.add("middle-close");
        }
    }

    static class ConstructorOuter {
        ConstructorOuter(MiddleFailure middle) {
            events.add("outer-construct");
        }
    }

    static class FieldOuter implements AutoCloseable {
        @Inject
        MiddleFailure middle;

        FieldOuter() {
            events.add("outer-construct");
        }

        @PostConstruct
        void init() {
            events.add("outer-post");
        }

        @PreDestroy
        void destroy() {
            events.add("outer-pre");
        }

        @Override
        public void close() {
            events.add("outer-close");
        }
    }

    static class PostConstructOuter implements AutoCloseable {
        private final Container container;

        PostConstructOuter(Container container) {
            this.container = container;
            events.add("outer-construct");
        }

        @PostConstruct
        void init() {
            events.add("outer-post-start");
            container.get(MiddleFailure.class);
            events.add("outer-post-end");
        }

        @PreDestroy
        void destroy() {
            events.add("outer-pre");
        }

        @Override
        public void close() {
            events.add("outer-close");
        }
    }

    static class PostConstructErrorBean implements AutoCloseable {
        @PostConstruct
        void init() {
            events.add("post");
            throw new AssertionError("init error");
        }

        @PreDestroy
        void destroy() {
            events.add("pre");
            if (cleanupFails) {
                throw new IllegalStateException("pre boom");
            }
        }

        @Override
        public void close() {
            events.add("close");
            if (cleanupFails) {
                throw new AssertionError("close boom");
            }
        }
    }

    static class CompositionInitFailure implements AutoCloseable {
        CompositionInitFailure() {
            events.add("bad-construct");
        }

        @PostConstruct
        void init() {
            events.add("bad-post");
            throw new IllegalStateException("composition init boom");
        }

        @PreDestroy
        void destroy() {
            events.add("bad-pre");
        }

        @Override
        public void close() {
            events.add("bad-close");
        }
    }

    static class CleanupSpawns implements AutoCloseable {
        private final Container container;

        CleanupSpawns(Container container) {
            this.container = container;
            events.add("cleaner-construct");
        }

        @Override
        public void close() {
            events.add("cleaner-close");
            container.get(SpawnedOnCleanup.class);
        }
    }

    static class SpawnedOnCleanup implements AutoCloseable {
        SpawnedOnCleanup() {
            events.add("spawned-construct");
        }

        @PostConstruct
        void init() {
            events.add("spawned-post");
        }

        @PreDestroy
        void destroy() {
            events.add("spawned-pre");
        }

        @Override
        public void close() {
            events.add("spawned-close");
        }
    }

    static class SharedContribution implements AutoCloseable {
        @PostConstruct
        void init() {
            events.add("shared-post");
            throw new IllegalStateException("shared init boom");
        }

        @PreDestroy
        void destroy() {
            events.add("shared-pre");
        }

        @Override
        public void close() {
            events.add("shared-close");
        }
    }

    static class TriggerContribution {
        private final Container container;

        TriggerContribution(Container container) {
            this.container = container;
        }

        @PostConstruct
        void init() {
            try {
                container.get(SharedContribution.class);
            } catch (RuntimeException expected) {
                events.add("trigger-caught");
            }
        }
    }

    static class SharedBean implements AutoCloseable {
        int postCount;
        int preCount;
        int closeCount;

        @PostConstruct
        void init() {
            postCount++;
            events.add("shared-post-" + postCount);
            if (postCount > 1) {
                throw new IllegalStateException("second init boom");
            }
        }

        @PreDestroy
        void destroy() {
            preCount++;
            events.add("shared-pre");
        }

        @Override
        public void close() {
            closeCount++;
            events.add("shared-close");
        }
    }
}
