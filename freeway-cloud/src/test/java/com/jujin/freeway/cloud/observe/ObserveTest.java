package com.jujin.freeway.cloud.observe;

import com.jujin.freeway.cloud.context.Baggage;
import com.jujin.freeway.cloud.context.InvocationContext;
import com.jujin.freeway.cloud.context.PrincipalContext;
import com.jujin.freeway.cloud.context.TraceContext;
import com.jujin.freeway.cloud.context.internal.TraceCodec;
import com.jujin.freeway.http.metrics.MetricsDefault;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tracing defaults: MDC mirroring of trace context (display layer only) and
 * span duration recording into the configured metrics registry.
 */
class ObserveTest {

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
}
