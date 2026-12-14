package com.jujin.freeway.cloud.context;

import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * W3C Trace Context wire helpers shared by HTTP, messaging and the event mesh.
 *
 * <p>Encodes the current {@link TraceContext} as {@code traceparent} /
 * {@code tracestate} headers and decodes both from inbound headers. This is
 * the public propagation seam; the per-transport codecs compose it instead of
 * reaching into the context implementation.</p>
 */
public final class TracePropagation {

    public static final String TRACEPARENT = "traceparent";
    public static final String TRACESTATE = "tracestate";

    private static final Logger LOG = LoggerFactory.getLogger(TracePropagation.class);

    private TracePropagation() {}

    /** Adds the current trace headers to {@code headers}, if a trace is present. */
    public static void encode(InvocationContext ctx, Map<String, String> headers) {
        TraceContext trace = ctx.trace();
        if (trace != null) {
            headers.put(TRACEPARENT, trace.toTraceparent());
            if (!trace.traceState().isEmpty()) {
                headers.put(TRACESTATE, trace.traceState());
            }
        }
    }

    /**
     * The trace decoded from W3C headers, or an all-unset context when the
     * headers carry no valid trace. A malformed {@code tracestate} is dropped
     * rather than failing the request.
     */
    public static InvocationContext decode(Map<String, String> headers) {
        TraceContext trace = TraceContext.fromTraceparent(headers.get(TRACEPARENT))
            .map(t -> t.withTraceState(inboundTraceState(headers)))
            .orElse(null);
        return InvocationContext.of(trace, null, null);
    }

    private static String inboundTraceState(Map<String, String> headers) {
        String state = headers.get(TRACESTATE);
        if (state == null || state.isBlank()) {
            return "";
        }
        String trimmed = state.trim();
        if (!TraceContext.isValidTraceState(trimmed)) {
            LOG.debug("Dropping malformed tracestate header ({} chars)", trimmed.length());
            return "";
        }
        return trimmed;
    }
}
