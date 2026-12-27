package com.jujin.freeway.ioc.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jujin.freeway.ioc.Freeway;
import com.jujin.freeway.ioc.Scope;
import com.jujin.freeway.ioc.annotation.PostConstruct;
import com.jujin.freeway.ioc.annotation.PreDestroy;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Runtime initialization failures are cleaned once and then not retained. */
class FailedRealizationRetentionTest {

    private static final List<String> events = new CopyOnWriteArrayList<>();

    @BeforeEach
    void reset() {
        events.clear();
    }

    @Test
    void failedPrototypeIsCleanedButNotRetainedUntilClose() throws Exception {
        ContainerImpl container = (ContainerImpl) Freeway.create(binder ->
            binder.bind(FailingPrototype.class).to(FailingPrototype.class)
                .scope(Scope.PROTOTYPE));

        assertThrows(RuntimeException.class, () -> container.get(FailingPrototype.class));
        assertThrows(RuntimeException.class, () -> container.get(FailingPrototype.class));
        assertEquals(List.of("pre", "close", "pre", "close"), events);

        assertTrue(retainedFailures(container).isEmpty(),
            "a failed prototype must not stay pinned in the container until close");
        container.close();
        assertEquals(4, events.size(), "the failed prototypes were not torn down again at close");
    }

    @Test
    void failedLazySingletonIsCleanedButNotRetainedUntilClose() throws Exception {
        ContainerImpl container = (ContainerImpl) Freeway.create(binder ->
            binder.bind(FailingSingleton.class).to(FailingSingleton.class));

        assertThrows(RuntimeException.class, () -> container.get(FailingSingleton.class));
        assertThrows(RuntimeException.class, () -> container.get(FailingSingleton.class));
        assertEquals(List.of("pre", "close", "pre", "close"), events);

        assertTrue(retainedFailures(container).isEmpty(),
            "a failed lazy singleton must not stay pinned in the container until close");
        container.close();
        assertEquals(4, events.size(), "the failed singletons were not torn down again at close");
    }

    private static Set<?> retainedFailures(ContainerImpl container) throws Exception {
        Field field = ContainerImpl.class.getDeclaredField("destroyedOnFailure");
        field.setAccessible(true);
        return (Set<?>) field.get(container);
    }

    static class FailingPrototype implements AutoCloseable {
        @PostConstruct
        void init() {
            throw new IllegalStateException("prototype init boom");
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

    static class FailingSingleton implements AutoCloseable {
        @PostConstruct
        void init() {
            throw new IllegalStateException("singleton init boom");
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
}
