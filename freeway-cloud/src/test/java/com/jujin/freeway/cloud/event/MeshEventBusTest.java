package com.jujin.freeway.cloud.event;

import com.jujin.freeway.cloud.CloudModule.ConfigKeys;
import com.jujin.freeway.cloud.CloudModule;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jujin.freeway.boot.AppRuntime;
import com.jujin.freeway.boot.FreewayApp;
import com.jujin.freeway.commons.json.JsonCodecDefault;
import com.jujin.freeway.commons.scoped.Defer;
import com.jujin.freeway.http.HttpModule;
import com.jujin.freeway.ioc.ModuleEx;
import com.jujin.freeway.ioc.event.EventBus;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Design-doc E2 contract tests: two real nodes (each a full FreewayApp with
 * HttpModule + EventMeshModule) exchanging CloudEvents 1.0 frames over a
 * real WebSocket mesh — round-trip both directions, sender-side prefix
 * filtering, plane separation (a local bus publish never crosses the
 * boundary), the Defer commit gate on the cloud plane, and the wire subject
 * as an explicit publish argument.
 */
class MeshEventBusTest extends MeshTestSupport {

    record GreetEvent(String name) {}


    @BeforeEach
    void randomPorts() {
        System.setProperty(HttpModule.ConfigKeys.SERVER_PORT, "0");
    }
    /** Declares mesh interest for one prefix; payloads land in {@code sink}. */
    private static ModuleEx listening(String prefix, Consumer<String> sink) {
        return binder -> binder.contribute(MeshSubscription.class)
            .add("listen-" + prefix, MeshSubscription.of(prefix, String.class, sink::accept));
    }

    /** Starts a node dialing nobody (pure listener side unless given peers). */
    private AppRuntime start(String peers, ModuleEx... extra) {
        System.setProperty(EventMeshModule.ConfigKeys.EVENT_ENABLED, "true");
        if (peers != null) {
            System.setProperty(EventMeshModule.ConfigKeys.EVENT_PEERS, peers);
        }
        List<ModuleEx> mods = new ArrayList<>();
        mods.add(new HttpModule());
        mods.add(new EventMeshModule());
        for (ModuleEx m : extra) mods.add(m);
        return FreewayApp.run(mods.toArray(new ModuleEx[0]));
    }

    private static int port(AppRuntime app) {
        return app.get(com.jujin.freeway.http.HttpServer.class).port();
    }

    /** Waits until the condition holds, up to five seconds. */
    private static void awaitUntil(java.util.function.BooleanSupplier condition)
        throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(50);
        }
        throw new AssertionError("condition not met within 5s");
    }

    @Test
    void topicEventRoundTripBothDirectionsOverOneConnection() throws Exception {
        var atB = new CopyOnWriteArrayList<String>();
        var atA = new CopyOnWriteArrayList<String>();
        nodeB = start(null, listening("greet.", atB::add));
        nodeA = start("127.0.0.1:" + port(nodeB), listening("ack.", atA::add));
        awaitMesh(nodeA, nodeB);

        nodeA.get(MeshEventBus.class).publish("greet.hello", "bob");
        awaitUntil(() -> !atB.isEmpty());
        assertEquals(List.of("bob"), atB);

        // Reverse direction over the SAME connection (A dialed B).
        nodeB.get(MeshEventBus.class).publish("ack.done", "ok");
        awaitUntil(() -> !atA.isEmpty());
        assertEquals(List.of("ok"), atA);
    }

    @Test
    void subscriptionPrefixFiltersAtTheSender() throws Exception {
        var atB = new CopyOnWriteArrayList<String>();
        nodeB = start(null, listening("greet.", atB::add));
        nodeA = start("127.0.0.1:" + port(nodeB));
        awaitMesh(nodeA, nodeB);

        // B subscribed only to "greet." — this must not even be translated.
        nodeA.get(MeshEventBus.class).publish("user.created", "spam");
        Thread.sleep(700);
        assertTrue(atB.isEmpty(), "unsubscribed topic must be filtered at the sender");
        assertEquals(0, nodeA.get(MeshEventBus.class).stats().framesQueued(),
            "filter-then-translate: no interested peer means no serialization, no send");
    }

    @Test
    void localBusPublishNeverCrossesTheBoundary() throws Exception {
        var atB = new CopyOnWriteArrayList<String>();
        nodeB = start(null, listening("greet.", atB::add));
        nodeA = start("127.0.0.1:" + port(nodeB));
        awaitMesh(nodeA, nodeB);

        // The plane separation, pinned: loading the mesh module does NOT
        // turn a local bus publish into a broadcast.
        nodeA.get(EventBus.class).publishTopic("greet.hello", "local-only");
        Thread.sleep(700);
        assertTrue(atB.isEmpty(), "a local fact must stay a local fact");
        assertEquals(0, nodeA.get(MeshEventBus.class).stats().published(),
            "the cloud plane was never handed this publish");
    }

    @Test
    void discoveredPeersReachTheConnector() {
        // The docs promise "no static peers: a discovery backend feeds them".
        // That only exists if the bus can hand addresses to the connector.
        PeerHub hub = new PeerHub();
        MeshEventBus mesh = new MeshEventBus(hub, new JsonCodecDefault(), List.of());
        List<List<String>> fed = new java.util.ArrayList<>();
        mesh.installDiscoveredPeersSink(fed::add);

        mesh.replaceDiscoveredPeers(List.of("10.0.0.1:8080", "10.0.0.2:8080"));
        mesh.replaceDiscoveredPeers(List.of("10.0.0.1:8080"));

        assertEquals(List.of("10.0.0.1:8080", "10.0.0.2:8080"), fed.get(0),
            "the first snapshot is handed over whole");
        assertEquals(List.of("10.0.0.1:8080"), fed.get(1),
            "every snapshot is handed over whole — the connector diffs it, the bus does not");
        assertEquals(2, fed.size(), "one call per snapshot; the bus adds no state of its own");
    }

    @Test
    void blankTopicIsRejectedBeforeItCanBreakAPeerSession() {
        MeshEventBus mesh = new MeshEventBus(new PeerHub(), new JsonCodecDefault(), List.of());

        assertThrows(IllegalArgumentException.class, () -> mesh.publish("   ", "payload"));
        assertEquals(0, mesh.stats().published(),
            "a rejected publish must not reach the wire or count as published");
    }

    @Test
    void anEmptySnapshotIsHandedOverNotEmptyIgnored() {
        // "no discovered peers" is a fact the connector must act on (stop
        // dialing what is gone), so the bus may not treat an empty list as
        // "nothing to do" and skip the call.
        MeshEventBus mesh = new MeshEventBus(new PeerHub(), new JsonCodecDefault(), List.of());
        List<List<String>> fed = new java.util.ArrayList<>();
        mesh.installDiscoveredPeersSink(fed::add);

        mesh.replaceDiscoveredPeers(List.of("10.0.0.1:8080"));
        mesh.replaceDiscoveredPeers(List.of());

        assertEquals(2, fed.size(), "both snapshots must reach the connector");
        assertEquals(List.of(), fed.get(1), "an empty snapshot must reach the connector");
    }

    @Test
    void replaceDiscoveredPeersOnAnUnwiredMeshIsInert() {
        MeshEventBus mesh = new MeshEventBus(new PeerHub(), new JsonCodecDefault(), List.of());
        assertDoesNotThrow(() -> mesh.replaceDiscoveredPeers(List.of("10.0.0.1:8080")),
            "an unwired mesh has no connector to feed — the call must be a no-op");
        assertEquals(0, mesh.stats().framesQueued());
    }

    @Test
    void meshPublishIsBufferedByDeferAndDiscardedOnRollback() {
        // Unit level: an unwired hub measures only the commit gate — the
        // flush itself (never the transport) is what Defer controls.
        PeerHub hub = new PeerHub();
        MeshEventBus mesh = new MeshEventBus(hub, new JsonCodecDefault(), List.of());

        Defer.within(() -> {
            mesh.publish("greet.hello", "pending");
            assertEquals(0, mesh.stats().published(),
                "inside a Defer scope the publish is buffered, not sent");
        });
        assertEquals(1, mesh.stats().published(), "commit drains the buffered publish");

        Defer.within(() -> {
            mesh.publish("greet.hello", "doomed");
            Defer.rollback();
        });
        assertEquals(1, mesh.stats().published(),
            "a rolled-back scope must discard: an uncommitted fact never leaves the JVM");

        assertThrows(IllegalStateException.class, () -> Defer.within(() -> {
            mesh.publish("greet.hello", "doomed-too");
            throw new IllegalStateException("boom");
        }));
        assertEquals(1, mesh.stats().published(),
            "an aborted scope discards the same way");
    }

    @Test
    void publishedFramesCarryTheirExplicitSubjectAndTopicType() {
        var codec = new JsonCodecDefault();
        var json = MeshEnvelope.translate(
            "order.created", new GreetEvent("x"), "order-42",
            "node-a@127.0.0.1:8080", "orders", codec, "wire-id-1");
        var frame = com.jujin.freeway.commons.json.JsonUtils.parseObject(json);

        assertEquals("order-42", frame.getString("subject"),
            "the subject is the publish-site argument, carried verbatim");
        assertEquals("order.created", frame.getString("type"),
            "the topic is the type — class names never reach the wire");
        assertEquals("topic", frame.getString(MeshEnvelope.EXT_CHANNEL));
        assertEquals("wire-id-1", frame.getString("id"));

        var bare = com.jujin.freeway.commons.json.JsonUtils.parseObject(
            MeshEnvelope.translate("order.created", "plain", null,
                "node-a@127.0.0.1:8080", "orders", codec, "wire-id-2"));
        assertFalse(bare.containsKey("subject"),
            "no subject argument means no subject attribute: " + bare);
    }

    @Test
    void disabledModuleIsInert() {
        System.setProperty(EventMeshModule.ConfigKeys.EVENT_ENABLED, "false");
        nodeA = FreewayApp.run(new HttpModule(), new EventMeshModule());
        var mesh = nodeA.get(MeshEventBus.class);
        // Publish against an unwired mesh: a counted, debug-logged no-op.
        mesh.publish("greet.hello", "bob");
        assertEquals(0, nodeA.get(MeshEventBus.class).stats().framesQueued());
        assertFalse(nodeA.get(PeerHub.class).wired(),
            "disabled EventMeshModule must not wire the mesh hub");
    }
}
