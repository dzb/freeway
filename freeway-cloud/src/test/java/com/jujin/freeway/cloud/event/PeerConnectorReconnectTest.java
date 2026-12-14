package com.jujin.freeway.cloud.event;

import com.jujin.freeway.boot.AppRuntime;
import com.jujin.freeway.boot.FreewayApp;
import com.jujin.freeway.cloud.CloudModule.ConfigKeys;
import com.jujin.freeway.cloud.event.internal.PeerAddress;
import com.jujin.freeway.http.HttpModule;
import com.jujin.freeway.http.HttpServer;
import com.jujin.freeway.ioc.ModuleEx;

import java.lang.reflect.Field;
import java.net.ServerSocket;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Outbound reconnect semantics (P1-2): whether a lost outbound session is
 * re-dialed is decided by the hub registry (is the origin still served by a
 * live connection?), never by <em>who</em> closed the transport. A
 * send-failure drop therefore re-dials — the connector must not confuse it
 * with duplicate resolution, where the surviving twin keeps the origin
 * served and no re-dial may happen.
 */
class PeerConnectorReconnectTest {

    private AppRuntime nodeA;
    private AppRuntime nodeB;

    @AfterEach
    void cleanup() {
        if (nodeA != null) {
            nodeA.close();
        }
        if (nodeB != null) {
            nodeB.close();
        }
        System.clearProperty(HttpModule.ConfigKeys.SERVER_PORT);
        System.clearProperty(EventMeshModule.ConfigKeys.EVENT_ENABLED);
        System.clearProperty(EventMeshModule.ConfigKeys.EVENT_PEERS);
        System.clearProperty(EventMeshModule.ConfigKeys.EVENT_TOKEN);
    }

    private static AppRuntime startEventsNode(String peers, String subscriptions) {
        System.setProperty(EventMeshModule.ConfigKeys.EVENT_ENABLED, "true");
        System.setProperty(EventMeshModule.ConfigKeys.EVENT_PEERS, peers);
        // Declared interest shapes the hello pull-prefixes (no-op handlers —
        // these tests assert connection state, never delivery).
        List<com.jujin.freeway.ioc.ModuleEx> mods =
            new java.util.ArrayList<>(List.of(new HttpModule(), new EventMeshModule()));
        for (String prefix : subscriptions.split(",")) {
            if (!prefix.isBlank()) {
                mods.add(binder -> binder.contribute(MeshSubscription.class)
                    .add("test-" + prefix,
                        MeshSubscription.of(prefix, String.class, p -> { })));
            }
        }
        return FreewayApp.run(mods.toArray(new com.jujin.freeway.ioc.ModuleEx[0]));
    }

    private static int port(AppRuntime app) {
        return app.get(HttpServer.class).port();
    }

    /**
     * The broadcast plane's failed-send drop does {@code hub.unregister(peer)}
     * then {@code peer.close()} (MeshEventBus.doPublish) — that exact
     * sequence on the outbound leg must end with the connector dialing again,
     * because after the drop nothing serves that origin anymore. (A real
     * outbound send failure surfaces through the sender's completion stage
     * instead of the synchronous false branch, so the drop sequence is driven
     * directly here — same code path the plane executes.)
     */
    @Test
    void failedSendDropOnOutboundConnectionIsRedialed() throws Exception {
        System.setProperty(HttpModule.ConfigKeys.SERVER_PORT, "0");
        nodeB = startEventsNode("", "greet.");
        int bPort = port(nodeB);
        System.setProperty(HttpModule.ConfigKeys.SERVER_PORT, "0");
        nodeA = startEventsNode("127.0.0.1:" + bPort, "");
        assertTrue(awaitMesh(nodeA, nodeB, 8000), "mesh must establish before the drop");

        PeerHub hubA = nodeA.get(PeerHub.class);
        PeerConnection outbound = hubA.connections().get(0);
        assertTrue(outbound.isOutbound(), "A dialed B, so A's connection must be outbound");

        // MeshEventBus's failed-send branch (unregister + close).
        hubA.unregister(outbound);
        outbound.close();

        assertTrue(awaitMesh(nodeA, nodeB, 8000),
            "the dropped outbound peer must be re-dialed, not lost until restart");
    }

    /**
     * Duplicate resolution (both nodes dial each other) closes the losing
     * session while the surviving twin is registered — that close must NOT
     * trigger a re-dial, or the mesh would reconnect-loop forever. The mesh
     * must settle on one live connection per side and keep it.
     */
    @Test
    void duplicateResolutionCloseDoesNotReconnect() throws Exception {
        int aPort = freePort();
        int bPort = freePort();
        System.setProperty(HttpModule.ConfigKeys.SERVER_PORT, String.valueOf(aPort));
        nodeA = startEventsNode("127.0.0.1:" + bPort, "");
        System.setProperty(HttpModule.ConfigKeys.SERVER_PORT, String.valueOf(bPort));
        nodeB = startEventsNode("127.0.0.1:" + aPort, "");

        assertTrue(awaitStable(nodeA, nodeB, 1500, 12_000),
            "the mesh must converge on one stable connection per side — a duplicate-"
                + "resolution close must not re-dial (A="
                + nodeA.get(PeerHub.class).connections().size()
                + ", B=" + nodeB.get(PeerHub.class).connections().size() + ")");
    }

    /**
     * A peer that answers the socket but rejects the hello must be re-dialed
     * with advancing backoff. Regression: the backoff was reset on socket
     * open, so two token-mismatched nodes dialed each other at full network
     * speed forever — a reconnect storm by design.
     */
    @Test
    void rejectedHandshakeAdvancesBackoffInsteadOfStorming() throws Exception {
        System.setProperty(HttpModule.ConfigKeys.SERVER_PORT, "0");
        System.setProperty(EventMeshModule.ConfigKeys.EVENT_TOKEN, "right");
        nodeB = startEventsNode("", "greet.");
        int bPort = port(nodeB);

        // A wired with the WRONG token and no auto-peers; the connector is
        // standalone so the test can read its pacing state.
        System.setProperty(HttpModule.ConfigKeys.SERVER_PORT, "0");
        System.setProperty(EventMeshModule.ConfigKeys.EVENT_TOKEN, "wrong");
        nodeA = startEventsNode("", "");
        PeerConnector connector = new PeerConnector(nodeA.get(PeerHub.class),
            PeerConnector.Options.defaults().withBackoff(200, 3000));
        try {
            var peer = "127.0.0.1:" + bPort;
            connector.start(List.of(peer));

            long deadline = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < deadline
                    && connector.backoffAttempts(PeerAddress.parse(peer)) == 0) {
                Thread.sleep(25);
            }
            assertTrue(connector.backoffAttempts(PeerAddress.parse(peer)) >= 1,
                "a rejected hello must advance the backoff — socket open is not health");
            assertTrue(nodeA.get(PeerHub.class).connections().isEmpty(),
                "the mismatched mesh must not establish");

            // Pacing bound: with a 200ms base over ~2s of rejection a full-speed
            // storm would register hundreds of attempts; backed off, a handful.
            Thread.sleep(2000);
            int attempts = connector.backoffAttempts(PeerAddress.parse(peer));
            assertTrue(attempts <= 10,
                "re-dials must be paced, got " + attempts + " attempts in ~2s");
        } finally {
            connector.close();
        }
    }

    @Test
    void aSynchronousConnectFailureDoesNotLeakASessionHandler() throws Exception {
        PeerConnector connector = new PeerConnector(new PeerHub(),
            PeerConnector.Options.defaults().withBackoff(20, 50));
        try {
            String badPeer = "bad host:8080";
            connector.start(List.of(badPeer));
            PeerAddress peer = PeerAddress.parse(badPeer);
            long deadline = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < deadline
                    && connector.backoffAttempts(peer) < 2) {
                Thread.sleep(10);
            }
            assertTrue(connector.backoffAttempts(peer) >= 2,
                "the malformed peer must be retried and advance its backoff");

            Field sessions = PeerConnector.class.getDeclaredField("sessions");
            sessions.setAccessible(true);
            assertTrue(((Set<?>) sessions.get(connector)).isEmpty(),
                "a connect that fails before buildAsync must not leave its handler in sessions");
        } finally {
            connector.close();
        }
    }

    // ── helpers ───────────────────────────────────────────────────────────

    /** Waits until both hubs see a registered connection again. */
    private static boolean awaitMesh(AppRuntime a, AppRuntime b, long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (!a.get(PeerHub.class).connections().isEmpty()
                    && !b.get(PeerHub.class).connections().isEmpty()) {
                return true;
            }
            Thread.sleep(50);
        }
        return false;
    }

    /**
     * Waits until both hubs hold exactly one connection and the same
     * connection objects persist for {@code stableMs} — any re-dial after
     * the settle point would replace the registered connection and restart
     * the window.
     */
    private static boolean awaitStable(AppRuntime a, AppRuntime b, long stableMs,
            long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        long stableSince = -1;
        PeerConnection seenA = null;
        PeerConnection seenB = null;
        while (System.currentTimeMillis() < deadline) {
            List<PeerConnection> ca = a.get(PeerHub.class).connections();
            List<PeerConnection> cb = b.get(PeerHub.class).connections();
            long now = System.currentTimeMillis();
            if (ca.size() == 1 && cb.size() == 1) {
                if (stableSince < 0 || ca.get(0) != seenA || cb.get(0) != seenB) {
                    stableSince = now;
                    seenA = ca.get(0);
                    seenB = cb.get(0);
                } else if (now - stableSince >= stableMs) {
                    return true;
                }
            } else {
                stableSince = -1;
                seenA = null;
                seenB = null;
            }
            Thread.sleep(50);
        }
        return false;
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
