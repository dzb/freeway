package com.jujin.freeway.http.metrics;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Label misuse must fail at registration instead of growing the in-memory
 * registry (and the scrape payload) without bound.
 */
class MetricsSeriesBudgetTest {

    @Test
    void exceedingTheBudgetFailsLoudlyAndKeepsExistingSeries() {
        MetricsDefault metrics = new MetricsDefault(2);
        metrics.counter("a").increment();
        metrics.counter("b").increment();

        var failure = assertThrows(IllegalArgumentException.class,
            () -> metrics.counter("c"));
        assertTrue(failure.getMessage().contains("budget"), failure.getMessage());
        assertTrue(failure.getMessage().contains("'c'"), failure.getMessage());

        // Re-registering an admitted set is not a new series.
        metrics.counter("a").increment();
        assertTrue(metrics.prometheusText().contains("a 2"));
    }

    @Test
    void aHistogramLabelSetCountsAsOneMeterSet() {
        MetricsDefault metrics = new MetricsDefault(1);
        metrics.histogram("h", Map.of("route", "/a")).record(1_000);

        assertThrows(IllegalArgumentException.class,
            () -> metrics.histogram("h", Map.of("route", "/b")));
    }

    @Test
    void failedRegistrationReleasesItsBudgetSlot() {
        MetricsDefault metrics = new MetricsDefault(2);
        metrics.counter("a.b").increment();

        // A new key whose rendered name collides with a.b fails registration
        // after admission; it must not consume the second budget slot.
        assertThrows(IllegalArgumentException.class, () -> metrics.counter("a-b"));

        metrics.counter("c").increment();
        assertTrue(metrics.prometheusText().contains("c 1"));
    }

    @Test
    void nullGaugeSupplierDoesNotConsumeBudgetOrNames() {
        MetricsDefault metrics = new MetricsDefault(1);
        assertThrows(NullPointerException.class,
            () -> metrics.gauge("g", (java.util.function.Supplier<Number>) null));

        metrics.counter("ok").increment();
        assertTrue(metrics.prometheusText().contains("ok 1"));
    }
}
