package com.jujin.freeway.cloud.rpc.internal;

import com.jujin.freeway.cloud.rpc.RemoteCaller;
import com.jujin.freeway.cloud.rpc.RpcEndpoint;

/**
 * Wire-path arithmetic shared by the RPC consumer
 * ({@link RemoteCaller}) and server endpoint ({@code RpcEndpoint}).
 * Kept in one place so the two sides cannot drift apart.
 */
public final class RpcPaths {

    private RpcPaths() {}

    /** The HTTP path for a call topic: {@code /rpc/{mapping}/{method}}. */
    public static String endpoint(String mapping, String method) {
        return "/rpc/" + mapping + "/" + method;
    }

    /** Path variable holding the mapping of an inbound call. */
    public static final String MAPPING_VAR = "mapping";
    /** Path variable holding the method of an inbound call. */
    public static final String METHOD_VAR = "method";

    /**
     * The framework's route: one wildcard pattern serves every declared export,
     * and the export set decides which mappings answer — the alternative
     * (a route per mapping) cannot be contributed at composition time, because
     * the declarations live in modules that may bind later.
     */
    public static final String ROUTE_PATTERN = "/rpc/{" + MAPPING_VAR + "}/{" + METHOD_VAR + "}";

    /**
     * The route pattern for one mapping mounted on its own: used by
     * {@link RpcEndpoint#route} for standalone assembly (an ext engine's
     * {@code RouteIndex}, a custom mount), where the mapping is known at
     * composition time and is therefore a path <i>literal</i>.
     */
    public static String routePattern(String mapping) {
        validateSegment(mapping, "mapping");
        return "/rpc/" + mapping + "/{" + METHOD_VAR + "}";
    }

    /**
     * Rejects anything that could change the shape of the wire path (slash,
     * CR/LF, spaces, non-ASCII). Both sides call this: the consumer before
     * building a request, the exporter before contributing its route.
     */
    public static void validateSegment(String value, String what) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(what + " must not be blank");
        }
        if (".".equals(value) || "..".equals(value)
                || value.chars().allMatch(c -> c == '.')) {
            throw new IllegalArgumentException(
                what + " must not be a dot path segment: '" + value + "'");
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean ok = c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z'
                || c >= '0' && c <= '9' || c == '_' || c == '.';
            if (!ok) {
                throw new IllegalArgumentException(
                    what + " contains invalid character '" + c
                        + "' — allowed: [A-Za-z0-9_.]");
            }
        }
    }
}
