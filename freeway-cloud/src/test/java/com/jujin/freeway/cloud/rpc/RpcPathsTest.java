package com.jujin.freeway.cloud.rpc;

import com.jujin.freeway.cloud.rpc.internal.RpcPaths;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RpcPathsTest {
    @Test
    void dotPathSegmentsAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> RpcPaths.validateSegment(".", "mapping"));
        assertThrows(IllegalArgumentException.class, () -> RpcPaths.validateSegment("..", "method"));
        assertThrows(IllegalArgumentException.class, () -> RpcPaths.validateSegment("...", "method"));
        assertEquals("/rpc/orders/create", RpcPaths.endpoint("orders", "create"));
    }
}
