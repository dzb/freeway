package com.jujin.freeway.cloud.observe;

import com.jujin.freeway.cloud.context.Baggage;
import com.jujin.freeway.cloud.context.InvocationContext;
import com.jujin.freeway.cloud.context.PrincipalContext;
import com.jujin.freeway.cloud.context.TraceContext;
import com.jujin.freeway.cloud.context.internal.TraceCodec;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Observability defaults: in-memory metrics recording and MDC mirroring of
 * trace context (display layer only).
 */
class ObserveTest {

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
    void tracerMirrorsMdcAndRestores() {
        TracerDefault tracer = new TracerDefault();
        try (Tracer.Span span = tracer.start("op")) {
            assertNotNull(MDC.get("traceId"));
            assertNotNull(MDC.get("spanId"));
            assertEquals("op", MDC.get("spanName"));
        }
        assertNull(MDC.get("traceId"), "span close restores the pre-span MDC state");
        assertNull(MDC.get("spanId"));
        assertNull(MDC.get("spanName"), "span close restores the pre-span spanName state");
    }

    @Test
    void spanTracksElapsedDurationAndRecordsItIntoMetrics() throws Exception {
        MetricsDefault reg = new MetricsDefault();
        TracerDefault tracer = new TracerDefault(reg);
        Tracer.Span span = tracer.start("op");
        long live = span.elapsedNanos();
        Thread.sleep(5); // widen the window so elapsed is unambiguous
        assertTrue(span.elapsedNanos() >= live, "elapsed grows while open");
        span.close();

        assertTrue(span.elapsedNanos() >= 5_000_000,
            "duration frozen on close: " + span.elapsedNanos());
        long before = span.elapsedNanos();
        Thread.sleep(2);
        assertEquals(before, span.elapsedNanos(), "frozen after close");
        assertEquals(1, reg.timerCount("tracer.span.duration"),
            "closed spans are recorded into the metrics registry");
    }

    @Test
    void spanDurationIsAvailableWithoutMetricsWiring() throws Exception {
        TracerDefault tracer = new TracerDefault(); // no registry
        Tracer.Span span = tracer.start("op");
        Thread.sleep(2);
        span.close();
        assertTrue(span.elapsedNanos() >= 2_000_000,
            "duration tracking works without a metrics registry: " + span.elapsedNanos());
    }

    @Test
    void nestedSpansChainWithoutScopeAndBindContext() {
        TracerDefault tracer = new TracerDefault();
        try (Tracer.Span outer = tracer.start("outer")) {
            TraceContext outerCtx = InvocationContext.current().orElseThrow().trace();
            assertEquals(outerCtx.traceId(), MDC.get("traceId"));
            try (Tracer.Span inner = tracer.start("inner")) {
                TraceContext innerCtx = InvocationContext.current().orElseThrow().trace();
                assertEquals(outerCtx.traceId(), innerCtx.traceId(),
                    "nested spans share the trace instead of becoming sibling roots");
                assertEquals(outerCtx.spanId(), innerCtx.parentSpanId(),
                    "nested spans chain parent → child");
                // Outbound propagation must see the ambient context (the same
                // lookup RpcHttpClient uses before injecting traceparent).
                Map<String, String> headers = new HashMap<>();
                new TraceCodec().encode(InvocationContext.current().orElseThrow(), headers);
                assertTrue(headers.containsKey(TraceCodec.HEADER_TRACEPARENT),
                    "outbound injection sees the active trace outside any scoped binding");
            }
        }
        assertNull(MDC.get("traceId"), "MDC restored after nested spans close");
        assertTrue(InvocationContext.current().isEmpty(), "ambient context cleared on close");
    }

    @Test
    void invocationContextPropagatesWithinScope() {
        TraceContext trace = TraceContext.root();
        InvocationContext ic = InvocationContext.of(trace, null, null);
        InvocationContext.runWith(ic, () -> {
            assertEquals(trace, InvocationContext.current().orElseThrow().trace());
        });
        assertTrue(InvocationContext.current().isEmpty(), "context not visible outside the scope");
    }

    @Test
    void outOfOrderSpanClosesLeaveNoStaleContext() {
        // Regression: spans restored the snapshot captured at start, so an
        // out-of-order close sequence left a CLOSED span's context installed
        // on the thread forever — the next task on the pooled thread (and its
        // outbound calls) inherited a dead trace/baggage. Closes now recompute
        // the ambient from the live span stack.
        TracerDefault tracer = new TracerDefault();
        Tracer.Span outer = tracer.start("outer");
        Tracer.Span inner = tracer.start("inner");

        outer.close(); // out of order — inner is still open
        assertEquals("inner", MDC.get("spanName"),
            "the innermost still-open span owns the MDC state");
        assertTrue(InvocationContext.current().isPresent(),
            "the ambient stays on the open span");
        inner.close();
        assertTrue(InvocationContext.current().isEmpty(),
            "the last close restores the pre-span ambient");
        assertNull(MDC.get("traceId"), "full unwind restores the pre-span MDC");
        assertNull(MDC.get("spanName"));
    }

    @Test
    void closingSpanFromAnotherThreadIsRefusedAndLeavesOwnerStateIntact() throws Exception {
        TracerDefault tracer = new TracerDefault();
        Tracer.Span span = tracer.start("owner");
        String spanId = MDC.get("spanId");
        var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        Thread worker = new Thread(() -> {
            try {
                span.close();
            } catch (Throwable t) {
                failure.set(t);
            }
        }, "worker");
        worker.start();
        worker.join(5_000);
        assertTrue(failure.get() instanceof IllegalStateException,
            "cross-thread close must fail loudly, got: " + failure.get());
        assertEquals(spanId, MDC.get("spanId"),
            "the owner thread's span state stays intact until it closes the span");
        span.close();
        assertNull(MDC.get("spanId"), "the owner close restores the pre-span MDC");
        assertTrue(InvocationContext.current().isEmpty());
    }

    @Test
    void spanStartInheritsAmbientBaggageAndPrincipal() {
        // Regression: starting a span replaced the ambient with an empty
        // baggage and no principal, silently dropping identity/business
        // context for the span's duration (and for outbound propagation).
        Baggage baggage = Baggage.of(Map.of("tenant", "acme"));
        InvocationContext prior = InvocationContext.of(
            null, PrincipalContext.of("alice", List.of()), baggage);
        TracerDefault tracer = new TracerDefault();
        InvocationContext.runWith(prior, () -> {
            try (Tracer.Span span = tracer.start("op")) {
                InvocationContext current = InvocationContext.current().orElseThrow();
                assertEquals("acme", current.baggage().get("tenant"),
                    "starting a span must not drop ambient baggage");
                assertEquals("alice", current.principal().name(),
                    "starting a span must not drop the ambient principal");
            }
        });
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
