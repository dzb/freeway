package com.jujin.freeway.http.metrics;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * In-memory metrics registry: recording, Prometheus rendering, labels,
 * histograms, escaping and collision rejection.
 */
class MetricsDefaultTest {

    @Test
    void metricsRegistryRecords() {
        MetricsDefault reg = new MetricsDefault();
        reg.counter("hits").increment();
        reg.counter("hits").add(2);
        assertEquals(3, reg.counterValue("hits"));

        reg.timer("lat").record(Duration.ofMillis(100));
        assertEquals(1, reg.timerCount("lat"));
        assertTrue(reg.timerTotalSeconds("lat") >= 0.1);

        reg.gauge("depth", () -> 42);
        assertEquals(42.0, reg.gaugeValue("depth"));
    }

    @Test
    void prometheusTextRendersAllMeterTypes() {
        MetricsDefault reg = new MetricsDefault();
        reg.counter("hits").add(2);
        reg.timer("lat").record(Duration.ofMillis(100));
        reg.gauge("depth", () -> 42);

        String text = reg.prometheusText();
        assertTrue(text.contains("# TYPE hits counter"));
        assertTrue(text.contains("\nhits 2"));
        assertTrue(text.contains("# TYPE lat_count counter"));
        assertTrue(text.contains("\nlat_count 1"));
        assertTrue(text.contains("# TYPE lat_seconds_total counter"));
        assertTrue(text.contains("\nlat_seconds_total 0.1"));
        assertTrue(text.contains("# TYPE depth gauge"));
        assertTrue(text.contains("\ndepth 42.0"));
    }

    @Test
    void labeledSeriesStaySeparateAndRenderTheirDimensions() {
        MetricsDefault reg = new MetricsDefault();
        reg.counter("hits").increment();
        reg.counter("hits", Map.of("method", "GET")).add(2);
        reg.counter("hits", Map.of("method", "POST")).increment();
        reg.timer("lat", Map.of("method", "GET")).record(Duration.ofMillis(50));

        assertEquals(1, reg.counterValue("hits"));
        assertEquals(2, reg.counterValue("hits", Map.of("method", "GET")));
        assertEquals(1, reg.counterValue("hits", Map.of("method", "POST")));
        assertEquals(1, reg.timerCount("lat", Map.of("method", "GET")));

        String text = reg.prometheusText();
        assertTrue(text.contains("hits 1"));
        assertTrue(text.contains("hits{method=\"GET\"} 2"));
        assertTrue(text.contains("hits{method=\"POST\"} 1"));
        assertTrue(text.contains("lat_count{method=\"GET\"} 1"));
        assertTrue(text.contains("lat_seconds_total{method=\"GET\"} 0.05"));
        assertTrue(text.contains("# TYPE hits counter"));
    }

    @Test
    void histogramRendersCumulativeBucketsAndTorchesTheAverage() {
        MetricsDefault reg = new MetricsDefault();
        reg.histogram("lat", Map.of("route", "/x")).record(Duration.ofMillis(50));

        assertEquals(1, reg.histogramCount("lat", Map.of("route", "/x")));
        assertTrue(reg.histogramTotalSeconds("lat", Map.of("route", "/x")) >= 0.05);

        String text = reg.prometheusText();
        assertTrue(text.contains("lat_bucket{le=\"0.005\",route=\"/x\"} 0"),
            "a 50ms sample is above the 5ms bucket: " + text);
        assertTrue(text.contains("lat_bucket{le=\"0.05\",route=\"/x\"} 1"));
        assertTrue(text.contains("lat_bucket{le=\"+Inf\",route=\"/x\"} 1"));
        assertTrue(text.contains("lat_count{route=\"/x\"} 1"));
        assertTrue(text.contains("lat_sum{route=\"/x\"} 0.05"));
        assertTrue(text.contains("# TYPE lat histogram"));
    }

    @Test
    void labelValuesAreEscapedForTheExposition() {
        MetricsDefault reg = new MetricsDefault();
        reg.counter("hits", Map.of("note", "a\"b\\c\nd")).increment();
        String text = reg.prometheusText();
        assertTrue(text.contains("hits{note=\"a\\\"b\\\\c\\nd\"} 1"), text);
    }

    @Test
    void metricNamesThatRenderIdenticallyAreRejected() {
        // Regression: prometheusName folds '.', '-', '/' onto '_', so
        // differently-named metrics could render duplicate series — a scrape
        // the Prometheus parser rejects wholesale. Registration now fails fast.
        MetricsDefault reg = new MetricsDefault();
        reg.counter("a.b").increment();
        assertThrows(IllegalArgumentException.class, () -> reg.counter("a-b"),
            "sanitized-name collisions within a kind must fail fast");
        assertThrows(IllegalArgumentException.class, () -> reg.gauge("a/b", () -> 1),
            "counter/gauge share the plain-series namespace");
        assertThrows(IllegalArgumentException.class, () -> reg.gauge("a.b", () -> 1),
            "same raw name, different kind — still one plain series");
        reg.timer("a.b").record(Duration.ofMillis(1)); // timers render suffixed series — no collision
        assertThrows(IllegalArgumentException.class, () -> reg.timer("a-b"),
            "sanitized-name collisions within timers must fail fast");

        MetricsDefault fresh = new MetricsDefault();
        fresh.gauge("depth", () -> 1);
        fresh.gauge("depth", () -> 2); // gauge refresh is not a collision

        // A plain meter whose name collides with a timer's rendered suffix
        // must also fail fast: timer("lat") emits lat_count and
        // lat_seconds_total, so a later counter of either name duplicates a
        // sample and invalidates the scrape.
        MetricsDefault suffixed = new MetricsDefault();
        suffixed.timer("lat").record(Duration.ofMillis(1));
        assertThrows(IllegalArgumentException.class,
            () -> suffixed.counter("lat_seconds_total"),
            "timer suffix collisions with a counter must fail fast");
        assertThrows(IllegalArgumentException.class,
            () -> suffixed.counter("lat_count"),
            "timer count-series collisions with a counter must fail fast");

        // A timer registers two suffix series; when the second collides, the
        // first must not be left behind as a stale ownership claim.
        MetricsDefault rollback = new MetricsDefault();
        rollback.counter("foo_seconds_total").increment();
        assertThrows(IllegalArgumentException.class, () -> rollback.timer("foo"),
            "timer suffix collision must fail fast");
        rollback.counter("foo_count").increment(); // must not be blocked by the failed timer
    }

    @Test
    void prometheusFamilyCollisionsAreRejectedEvenWhenLabelsDiffer() {
        // A histogram family declaration (`# TYPE x histogram`) occupies `x`;
        // so does a counter/gauge sample `x`. Labels must not hide the clash.
        MetricsDefault counter = new MetricsDefault();
        counter.counter("x").increment();
        assertThrows(IllegalArgumentException.class, () -> counter.histogram("x"),
            "histogram family x must not coexist with counter x");

        MetricsDefault histogram = new MetricsDefault();
        histogram.histogram("h").record(Duration.ofMillis(1));
        assertThrows(IllegalArgumentException.class, () -> histogram.counter("h"),
            "a plain series must not occupy a histogram family name");
        assertThrows(IllegalArgumentException.class, () -> histogram.counter("h_count"),
            "a plain series must not occupy a histogram sample name");
        assertThrows(IllegalArgumentException.class, () -> histogram.counter("h_bucket"),
            "a plain series must not occupy a histogram bucket name");
        assertThrows(IllegalArgumentException.class, () -> histogram.counter("h_sum"),
            "a plain series must not occupy a histogram sum name");
        assertThrows(IllegalArgumentException.class, () -> histogram.timer("h"),
            "a timer's _count family must not collide with histogram h's _count sample");

        MetricsDefault labeled = new MetricsDefault();
        labeled.counter("a.b", Map.of("route", "/a")).increment();
        assertThrows(IllegalArgumentException.class,
            () -> labeled.gauge("a_b", Map.of("route", "/b"), () -> 1),
            "sanitized family names collide across kinds even with different labels");

        MetricsDefault timer = new MetricsDefault();
        timer.timer("lat").record(Duration.ofMillis(1));
        assertThrows(IllegalArgumentException.class, () -> timer.histogram("lat"),
            "histogram lat's _count sample collides with timer lat's _count family");
    }

    @Test
    void labelNamesRenderingIdenticallyInOneSeriesAreRejected() {
        MetricsDefault reg = new MetricsDefault();
        assertThrows(IllegalArgumentException.class,
            () -> reg.counter("hits", Map.of("a-b", "1", "a_b", "2")),
            "two label names sanitizing to the same Prometheus name must fail fast");
    }

    @Test
    void differentLabelMapsRenderingTheSameSeriesAreRejected() {
        MetricsDefault reg = new MetricsDefault();
        reg.counter("hits", Map.of("a-b", "1")).increment();
        assertThrows(IllegalArgumentException.class,
            () -> reg.counter("hits", Map.of("a_b", "1")).increment(),
            "two raw label maps that render one series must fail fast");
    }
}
