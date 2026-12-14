package com.jujin.freeway.cloud.event;

import com.jujin.freeway.commons.json.JsonCodecDefault;
import com.jujin.freeway.http.websocket.WebSocketListener;
import com.jujin.freeway.http.websocket.WebSocketSession;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Shutdown must unwire the endpoint, close inbound sessions, and guard late connects. */
class PeerHubShutdownTest {

    @Test
    void shutdownUnwiresAndClosesInboundSessionsWithoutNpeOnLateConnects() throws Exception {
        PeerHub hub = new PeerHub();
        MeshEventBus mesh = new MeshEventBus(hub, new JsonCodecDefault(), List.of());
        hub.wire(new PeerHub.Deps(mesh, new JsonCodecDefault()),
            new PeerHub.Options("svc", "inst-1", "", 0, 5_000));

        List<Integer> closed = new CopyOnWriteArrayList<>();
        WebSocketSession session = session(closed);
        WebSocketListener handler = hub.open(session);
        handler.onOpen(session);

        hub.shutdown();

        assertFalse(hub.wired(), "shutdown must stop accepting mesh connections");
        assertTrue(closed.contains(1001),
            "an admitted inbound session must be closed with 1001 going-away, got " + closed);

        List<Integer> lateClosed = new CopyOnWriteArrayList<>();
        WebSocketSession late = session(lateClosed);
        WebSocketListener lateHandler = hub.open(late);
        lateHandler.onOpen(late);
        assertTrue(lateClosed.contains(1013),
            "a connect arriving after shutdown must be refused, got " + lateClosed);
    }

    /** Minimal WebSocketSession fake: records close codes and answers common methods. */
    private static WebSocketSession session(List<Integer> closedCodes) {
        return (WebSocketSession) Proxy.newProxyInstance(
            WebSocketSession.class.getClassLoader(),
            new Class<?>[] {WebSocketSession.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "close" -> {
                    closedCodes.add((Integer) args[0]);
                    yield null;
                }
                case "isOpen" -> closedCodes.isEmpty();
                case "toString" -> "fake-session";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> defaultReturn(method.getReturnType());
            });
    }

    private static Object defaultReturn(Class<?> type) {
        if (type == boolean.class) {
            return false;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        return null;
    }
}
