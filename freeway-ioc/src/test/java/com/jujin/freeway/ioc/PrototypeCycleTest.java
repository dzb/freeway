package com.jujin.freeway.ioc;

import com.jujin.freeway.ioc.annotation.Inject;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PROTOTYPE construction must use the same circular-dependency guard as the
 * singleton and boundary paths; a non-cached scope must not recurse to
 * StackOverflowError.
 */
class PrototypeCycleTest {

    static final class SelfCycle {
        @Inject
        SelfCycle(SelfCycle self) {
        }
    }

    interface Api {
        void use();
    }

    static final class ApiImpl implements Api {
        @Inject
        ApiImpl(Api other) {
            other.use();
        }

        @Override
        public void use() {
        }
    }

    @Test
    void prototypeConstructorCycleReportsCircularDependency() {
        try (Container container = Freeway.create(binder ->
            binder.bind(SelfCycle.class).to(SelfCycle.class).scope(Scope.PROTOTYPE))) {
            RuntimeException failure = assertThrows(RuntimeException.class,
                () -> container.get(SelfCycle.class));
            assertCauseContains(failure, "Circular dependency detected");
        }
    }

    @Test
    void advisedPrototypeConstructorCycleReportsCircularDependency() {
        try (Container container = Freeway.create(binder ->
            binder.bind(Api.class).to(ApiImpl.class)
                .scope(Scope.PROTOTYPE)
                .advise(advisor -> advisor.wrap(
                    invocation -> true,
                    invocation -> invocation.proceed()
                )))) {
            Api api = container.get(Api.class);
            RuntimeException failure = assertThrows(RuntimeException.class, api::use);
            assertCauseContains(failure, "Circular dependency detected");
        }
    }

    private static void assertCauseContains(Throwable thrown, String fragment) {
        boolean found = false;
        for (Throwable cause = thrown; cause != null; cause = cause.getCause()) {
            if (cause.getMessage() != null && cause.getMessage().contains(fragment)) {
                found = true;
                break;
            }
        }
        assertTrue(found, "expected a cause containing '" + fragment + "', got: " + thrown);
    }
}
