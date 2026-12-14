package com.jujin.freeway.ioc;

import com.jujin.freeway.commons.coercion.CoerceRule;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Regression coverage for injection-point resolution: record components,
 * Logger + @Symbol, and fields the field plan cannot write.
 */
class InjectionAuditRegressionTest {

    interface Greeter {
        String greet();
    }

    static final class GreeterImpl implements Greeter {
        @Override
        public String greet() {
            return "hi";
        }
    }

    record RecordConfig(
        @Symbol("record.port") int port,
        @Symbol("${record.name:freeway}") String name,
        @Inject Greeter greeter
    ) {
    }

    static final class SymbolLoggerHolder {
        @Symbol("logger.key")
        Logger logger;
    }

    static final class SymbolLoggerConsumer {
        final Logger logger;

        SymbolLoggerConsumer(@Symbol("logger.key") Logger logger) {
            this.logger = logger;
        }
    }

    static final class ConflictingLoggerHolder {
        @Inject
        @Symbol("logger.key")
        Logger logger;
    }

    static final class ConflictingLoggerConsumer {
        final Logger logger;

        ConflictingLoggerConsumer(@Inject @Symbol("logger.key") Logger logger) {
            this.logger = logger;
        }
    }

    static final class TransientInjectField {
        @Inject
        transient Greeter greeter;
    }

    static final class StaticSymbolField {
        @Symbol("logger.key")
        static String value;
    }

    @Test
    void recordComponentsResolveConstructorAnnotationsWithoutFieldInjection() {
        try (Container container = Freeway.create(binder -> {
            binder.contribute(SymbolProvider.class).add(SymbolProvider.of(
                () -> Map.of("record.port", "8080", "record.name", "orders"), 0));
            binder.bind(Greeter.class).to(GreeterImpl.class);
        })) {
            RecordConfig config = container.create(RecordConfig.class);

            assertEquals(8080, config.port());
            assertEquals("orders", config.name());
            assertEquals("hi", config.greeter().greet());
        }
    }

    @Test
    void symbolOnLoggerUsesConfiguredValueForFieldAndConstructor() {
        Logger configured = LoggerFactory.getLogger("configured.logger");
        try (Container container = Freeway.create(binder -> {
            binder.contribute(CoerceRule.class).add(
                new CoerceRule<>(String.class, Logger.class, value -> configured));
            binder.contribute(SymbolProvider.class).add(SymbolProvider.of(
                () -> Map.of("logger.key", "configured.logger"), 0));
        })) {
            assertSame(configured, container.create(SymbolLoggerHolder.class).logger);
            assertSame(configured, container.create(SymbolLoggerConsumer.class).logger);
        }
    }

    @Test
    void loggerStillRejectsInjectAndSymbolTogether() {
        try (Container container = Freeway.create()) {
            RuntimeException field = assertThrows(RuntimeException.class,
                () -> container.create(ConflictingLoggerHolder.class));
            assertCauseContains(field, IllegalArgumentException.class, "Cannot combine");

            RuntimeException constructor = assertThrows(RuntimeException.class,
                () -> container.create(ConflictingLoggerConsumer.class));
            assertCauseContains(constructor, IllegalArgumentException.class, "Cannot combine");
        }
    }

    @Test
    void injectOnTransientOrStaticFieldIsRejectedExplicitly() {
        try (Container container = Freeway.create(
                binder -> binder.bind(Greeter.class).to(GreeterImpl.class))) {
            RuntimeException transientFailure = assertThrows(RuntimeException.class,
                () -> container.create(TransientInjectField.class));
            assertCauseContains(transientFailure, IllegalStateException.class, "transient");

            RuntimeException staticFailure = assertThrows(RuntimeException.class,
                () -> container.create(StaticSymbolField.class));
            assertCauseContains(staticFailure, IllegalStateException.class, "static");
        }
    }

    private static void assertCauseContains(
        Throwable thrown, Class<? extends Throwable> type, String fragment
    ) {
        for (Throwable cause = thrown; cause != null; cause = cause.getCause()) {
            if (type.isInstance(cause)
                    && cause.getMessage() != null
                    && cause.getMessage().contains(fragment)) {
                return;
            }
        }
        throw new AssertionError(
            "expected " + type.getSimpleName() + " containing '" + fragment
                + "', got: " + thrown,
            thrown
        );
    }
}
