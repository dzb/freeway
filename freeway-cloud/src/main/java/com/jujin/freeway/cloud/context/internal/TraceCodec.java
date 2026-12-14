package com.jujin.freeway.cloud.context.internal;

import com.jujin.freeway.cloud.context.InvocationContext;
import com.jujin.freeway.cloud.context.ContextCodec;
import com.jujin.freeway.cloud.context.TracePropagation;

import java.util.Map;

/**
 * W3C Trace Context encoding: encodes the current trace as the
 * {@code traceparent} and {@code tracestate} headers, and decodes both from an
 * inbound request. {@code tracestate} is treated as opaque vendor state — it is
 * passed through unchanged, because rewriting it would break the sampling and
 * routing decisions of the tracer that produced it.
 *
 * <p>Extraction is lenient where the wire is untrusted: an invalid
 * {@code tracestate} is dropped (with a debug log) rather than failing the
 * request, while locally constructed contexts reject it in the record's
 * constructor.</p>
 */
public final class TraceCodec implements ContextCodec {

    public static final String HEADER_TRACEPARENT = TracePropagation.TRACEPARENT;
    public static final String HEADER_TRACESTATE = TracePropagation.TRACESTATE;

    @Override
    public void encode(InvocationContext ctx, Map<String, String> headers) {
        TracePropagation.encode(ctx, headers);
    }

    @Override
    public InvocationContext decode(Map<String, String> headers) {
        return TracePropagation.decode(headers);
    }
}
