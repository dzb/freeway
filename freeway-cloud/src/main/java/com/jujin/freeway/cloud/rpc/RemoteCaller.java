package com.jujin.freeway.cloud.rpc;

import com.jujin.freeway.cloud.rpc.internal.RpcPaths;
import com.jujin.freeway.commons.json.JsonCodec;
import com.jujin.freeway.http.MediaTypes;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Consumer-side transport for remote invocation: turns a
 * {@code mapping.method} call into one request over {@link RpcHttpClient}.
 *
 * <p>Wire shape (see docs/design/cloud.md §5.2):
 * {@code POST /rpc/{mapping}/{method}} with the positional arguments as a
 * JSON array. A 200 carries the return value as JSON; business failures of
 * the remote handler map to 4xx plus the {@code X-RPC-Exception} /
 * {@code X-RPC-Message} headers and surface as
 * {@link RemoteInvocationException}; everything else reuses the transport
 * failure semantics of {@link RpcException} — with one refinement: since
 * the wire verb is POST (non-idempotent), ambiguous outcomes (timeout,
 * mid-flight I/O, 5xx) are retried only for operations marked
 * {@link Idempotent} (or when the explicit invoke overload says so).
 * Unmarked operations fail after the first ambiguous outcome, because the
 * remote handler may already have applied it.</p>
 *
 * <p>{@link RemoteProxyFactory} builds typed clients on top of this class;
 * applications that need a named target, a per-call budget or an explicit
 * idempotency verdict can use it directly.</p>
 */
public final class RemoteCaller {

    /** Protocol version stamp sent on every request; server rejects others. */
    public static final String VERSION_HEADER = "X-RPC-Version";
    /** Wire protocol version; server rejects other values. */
    public static final String VERSION = "1";
    /** Fully-qualified name of the exception thrown by the remote handler. */
    public static final String EXCEPTION_CLASS_HEADER = "X-RPC-Exception";
    /** URL-encoded exception message from the remote handler. */
    public static final String EXCEPTION_MESSAGE_HEADER = "X-RPC-Message";
    private static final String CONTENT_TYPE = MediaTypes.JSON;

    private final RpcHttpClient http;
    private final JsonCodec codec;

    public RemoteCaller(RpcHttpClient http, JsonCodec codec) {
        this.http = Objects.requireNonNull(http, "http");
        this.codec = Objects.requireNonNull(codec, "codec");
    }

    /**
     * Invokes the remote handler registered for {@code mapping + "." + method}
     * in the target service. The operation is treated as non-idempotent:
     * ambiguous transport outcomes are not replayed — mark the operation
     * safe via the {@link Idempotent}-aware overload.
     *
     * @param serviceId  discovery id of the target service
     * @param mapping    call-topic prefix (e.g. {@code "user"})
     * @param method     call-topic suffix (e.g. {@code "getUser"}); both are
     *                   restricted to {@code [A-Za-z0-9_.]} — this is a wire
     *                   path segment, not free text
     * @param args       positional arguments, JSON-encoded element-wise;
     *                   {@code null} means empty list
     * @param returnType expected answer type (JSON-deserialized); {@code Void}
     *                   or {@code void.class} for handlers that return nothing
     * @return the deserialized reply ({@code null} when the body is empty)
     */
    public <T> T invoke(
        String serviceId,
        String mapping,
        String method,
        List<?> args,
        Class<T> returnType
    ) throws RpcException {
        return invoke(serviceId, mapping, method, args, returnType, null, false);
    }

    /**
     * As {@link #invoke(String, String, String, List, Class)} with a per-call
     * deadline. {@code null}/{@code Duration.ZERO} uses the transport's
     * configured request timeout; a shorter value narrows the wait via the
     * async transport surface ({@code callAsync} + {@code orTimeout}).
     */
    public <T> T invoke(
        String serviceId,
        String mapping,
        String method,
        List<?> args,
        Class<T> returnType,
        java.time.Duration timeout
    ) throws RpcException {
        return invoke(serviceId, mapping, method, args, returnType, timeout, false);
    }

    /**
     * As {@link #invoke(String, String, String, List, Class, Duration)} with
     * an explicit replay-safety verdict. {@code idempotent=true} lets the
     * resilience loop replay ambiguous outcomes (timeout, mid-flight I/O,
     * 5xx) — use it for handlers that safely re-execute; keep the default
     * for handlers that must not.
     */
    public <T> T invoke(
        String serviceId,
        String mapping,
        String method,
        List<?> args,
        Class<T> returnType,
        java.time.Duration timeout,
        boolean idempotent
    ) throws RpcException {
        return invoke(serviceId, mapping, method, args, returnType, timeout, idempotent, 0);
    }

    /**
     * As {@link #invoke(String, String, String, List, Class, java.time.Duration, boolean)}
     * with a per-call total-attempt cap ({@code 0} = client Retryer;
     * {@code 1} = no retry). {@link RemoteProxyFactory} passes the value read
     * from {@link RemotePolicy}.
     */
    public <T> T invoke(
        String serviceId,
        String mapping,
        String method,
        List<?> args,
        Class<T> returnType,
        java.time.Duration timeout,
        boolean idempotent,
        int maxAttempts
    ) throws RpcException {
        return invokeTyped(serviceId, mapping, method, args, returnType, timeout, idempotent, maxAttempts);
    }

    <T> T invokeTyped(String serviceId, String mapping, String method, List<?> args,
            java.lang.reflect.Type returnType, java.time.Duration timeout,
            boolean idempotent, int maxAttempts) {
        if (maxAttempts < 0) {
            throw new IllegalArgumentException("maxAttempts must be >= 0: " + maxAttempts);
        }
        RpcPaths.validateSegment(mapping, "mapping");
        RpcPaths.validateSegment(method, "method");
        List<?> positional = args == null ? List.of() : args;

        // Element-wise encoding keeps the wire independent of any envelope:
        // each arg serializes to exactly one JSON value, the array wraps them.
        List<String> encoded = new ArrayList<>(positional.size());
        for (Object arg : positional) {
            encoded.add(arg == null ? "null" : codec.toJson(arg));
        }
        String body = "[" + String.join(",", encoded) + "]";

        RpcRequest request = new RpcRequest("POST",
            RpcPaths.endpoint(mapping, method),
            java.util.Map.of(
                "Content-Type", CONTENT_TYPE,
                VERSION_HEADER, VERSION),
            body.getBytes(StandardCharsets.UTF_8))
            .withIdempotent(idempotent);
        RpcResponse response;
        try {
            if (timeout != null && !timeout.isZero() && !timeout.isNegative()) {
                // The deadline rides into the orchestration itself: without it
                // the retry loop keeps working after the caller has given up.
                response = http.callAsync(serviceId, request, timeout, maxAttempts)
                    .orTimeout(timeout.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS)
                    .join();
            } else {
                response = http.call(serviceId, request, maxAttempts);
            }
        } catch (java.util.concurrent.CompletionException ce) {
            // orTimeout deadline → uniform timeout semantics
            if (ce.getCause() instanceof java.util.concurrent.TimeoutException) {
                throw RpcException.timeout(serviceId, ce.getCause());
            }
            throw ce.getCause() instanceof RuntimeException re ? re : ce;
        }
        if (!response.isSuccess()) {
            throw businessException(serviceId, response);
        }
        byte[] reply = response.body();
        if (reply == null || reply.length == 0 || returnType == void.class
            || returnType == Void.class) {
            return null;
        }
        try {
            String json = new String(reply, StandardCharsets.UTF_8);
            if (returnType instanceof Class<?> raw) {
                @SuppressWarnings("unchecked")
                T result = (T) codec.fromJson(json, raw);
                return result;
            }
            return codec.fromJson(json, returnType);
        } catch (RuntimeException e) {
            throw RpcException.unreadableReply(
                "Service '" + serviceId + "' returned an unreadable "
                    + returnType.getTypeName() + ": " + e.getMessage(), e);
        }
    }

    /**
     * Business failure inside the remote handler: deterministic and therefore
     * never retryable — unlike transport failures, replaying it cannot help.
     */
    private RpcException businessException(String serviceId, RpcResponse response) {
        String exClass = header(response, EXCEPTION_CLASS_HEADER);
        if (exClass != null) {
            // Layer 1 — decode and sanitize at this single call site: the same
            // cleaned values feed the outer message AND the
            // RemoteInvocationException cause, so no level of the printed
            // chain can carry a peer-crafted control character (log-line
            // forgery) or unbounded text. Layer 2 — the exception constructor
            // re-sanitizes (idempotent), so a site that builds it from raw
            // wire values is clean too. decode() degrades undecodable values
            // to their raw text, which is why sanitizing runs afterwards.
            exClass = sanitizePeerText(decode(exClass));
            String message = sanitizePeerText(decode(java.util.Objects.requireNonNullElse(
                header(response, EXCEPTION_MESSAGE_HEADER), "")));
            return RpcException.business(
                "Remote handler '" + exClass + "' on '" + serviceId + "' failed"
                    + (message.isEmpty() ? "" : ": " + message),
                response.status(),
                new RemoteInvocationException(exClass, message));
        }
        // Only the server-authored reject reason is echoed — never the whole
        // header map, which routinely carries tokens and cookies into logs.
        var reason = header(response, "X-RPC-Reject-Reason");
        throw RpcException.rejected(
            "Service '" + serviceId + "' rejected rpc call"
                + (reason == null ? "" : ": " + sanitizePeerText(decode(reason))),
            response.status(), null);
    }

    /**
     * Peer-authored text bound for exception messages (and therefore logs):
     * stripped of control characters — decoded escapes could otherwise forge
     * log lines — and length-capped so a hostile peer cannot bloat the log.
     * Also applied inside {@link RemoteInvocationException}, so wire-derived
     * values are clean by construction no matter which call site builds one.
     */
    static String sanitizePeerText(String value) {
        String cleaned = value.replaceAll("\\p{Cntrl}", "");
        return cleaned.length() > 200 ? cleaned.substring(0, 200) + "..." : cleaned;
    }

    /**
     * Wire values are form-encoded. A peer can send a malformed escape (a bare
     * {@code %}) and URLDecoder throws on it — that must not change the
     * failure type callers see, so an undecodable value degrades to its raw
     * text instead of escaping as an IllegalArgumentException.
     */
    private static String decode(String value) {
        try {
            return java.net.URLDecoder.decode(value, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException malformed) {
            return value;
        }
    }

    private static String header(RpcResponse response, String name) {
        // Wire headers arrive lower-cased (JDK HttpClient normalizes);
        // match case-insensitively so the constant names stay readable.
        for (var entry : response.headers().entrySet()) {
            if (entry.getKey().equalsIgnoreCase(name) && !entry.getValue().isEmpty()) {
                return entry.getValue().get(0);
            }
        }
        return null;
    }
}
