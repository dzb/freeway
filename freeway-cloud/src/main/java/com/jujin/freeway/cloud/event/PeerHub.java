package com.jujin.freeway.cloud.event;

import com.jujin.freeway.cloud.event.internal.MeshFrame;
import com.jujin.freeway.cloud.event.internal.MeshKeepalive;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonCodec;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.util.ConstantTime;
import com.jujin.freeway.http.websocket.WebSocketEndpoint;
import com.jujin.freeway.http.websocket.WebSocketListener;
import com.jujin.freeway.http.websocket.WebSocketSession;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.LongConsumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The hub: registry of live peer connections + the server-side WS endpoint
 * ({@code /cloud/event}) + the inbound dispatch pipeline.
 *
 * <p>Lifecycle: constructed by {@link EventMeshModule} at bind time,
 * {@link #wire(Deps, Options)} runs from a RuntimeHook ordered <em>after</em>
 * {@code freeway.http.server}: the mesh origin is the node identity, which
 * needs the port the node actually serves on. A peer that dials during that
 * short window is closed with 1013 and reconnects on its backoff.</p>
 *
 * <p>Connection state is the fact; the registry view (peers map) is its
 * projection — this class only tracks connections and never dials.</p>
 *
 * <p><b>The public surface here is the mesh's inspection face</b> —
 * {@link #connections()} (who this node is connected to),
 * {@link #origin()} and {@link #serviceId()} (the identity peers see).
 * Registration, wiring, interception and frame dispatch are the connector's and
 * the session handler's business and stay inside this package; an application
 * that wants a different view of the mesh contributes a
 * {@link MeshInterceptor} or reads the peers, it does not drive them.</p>
 */
public final class PeerHub implements WebSocketEndpoint {

    private static final Logger LOG = LoggerFactory.getLogger(PeerHub.class);

    private final Map<String, PeerConnection> peers = new ConcurrentHashMap<>();
    /** Inbound sessions owned by the server leg, so shutdown can close them. */
    private final java.util.Set<ServerSessionHandler> serverSessions =
        ConcurrentHashMap.newKeySet();
    /** Keepalive probe interval for inbound sessions; 0 = off (see Options). */
    private volatile long keepaliveMs;
    /** Pre-hello admission window; 0 disables the timer (tests, embedded). */
    private volatile long handshakeTimeoutMs;
    /** Drives the inbound keepalive probes; created at wiring, released on stop. */
    private volatile java.util.concurrent.ScheduledExecutorService scheduler;
    /** Contributed at hook time, read per inbound frame on WS threads —
     *  copy-on-write keeps add-after-wire safe without external locking. */
    private final List<MeshInterceptor> interceptors = new CopyOnWriteArrayList<>();
    /** The broadcast plane this hub feeds: inbound frames arrive here, and
     *  the declared subscriptions (its table) are the hello prefixes peers pull. */
    private volatile MeshEventBus facade;
    private volatile JsonCodec codec;
    private volatile String origin;
    private volatile String serviceId;
    private volatile String token = "";
    private volatile boolean wired;

    /**
     * Required collaborators for the hub: the mesh facade it drives and the
     * codec it uses for frames. These are object dependencies, not options.
     */
    record Deps(MeshEventBus facade, JsonCodec codec) {
        Deps {
            facade = Objects.requireNonNull(facade, "facade");
            codec = Objects.requireNonNull(codec, "codec");
        }
    }

    /**
     * Identity and runtime policy for the hub: service/instance identity,
     * handshake token and keepalive/handshake timeouts.
     */
    record Options(
        String serviceId,
        String instanceId,
        String token,
        long keepaliveMs,
        long handshakeTimeoutMs
    ) {
        Options {
            instanceId = Objects.requireNonNull(instanceId, "instanceId");
            token = token == null ? "" : token;
            keepaliveMs = Math.max(0, keepaliveMs);
            handshakeTimeoutMs = Math.max(0, handshakeTimeoutMs);
        }
    }

    /** RuntimeHook-time wiring: supplies builtins together with resolved config state. */
    void wire(Deps deps, Options options) {
        this.facade = deps.facade();
        this.codec = deps.codec();
        this.serviceId = options.serviceId();
        this.origin = options.instanceId();
        this.token = options.token();
        this.keepaliveMs = options.keepaliveMs();
        this.handshakeTimeoutMs = options.handshakeTimeoutMs();
        this.scheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(
            Thread.ofVirtual().name("cloud-mesh-keepalive-", 0).factory());
        this.wired = true;
        LOG.info("MeshEventBus wired: origin={} subscriptions={}", origin, facade.prefixes());
        warnWhenUnauthenticated();
    }

    /**
     * A node reachable on the mesh accepts sockets from any peer that passes
     * the token check — so an absent token must be visible at startup rather
     * than discovered after an incident. Inbound data gating is structural
     * now (the subscription table drops undeclared topics before any
     * deserialization), so the token posture is the one loose default left
     * to warn about.
     */
    private void warnWhenUnauthenticated() {
        if (token.isBlank()) {
            LOG.warn("MeshEventBus has no mesh token — any peer that can reach the "
                + "endpoint may connect; set {} to require one",
                EventMeshModule.ConfigKeys.EVENT_TOKEN);
        }
    }

    /** Registers an inbound interceptor (called by the module from contributions). */
    void addInterceptor(MeshInterceptor interceptor) {
        interceptors.add(Objects.requireNonNull(interceptor, "interceptor"));
    }

    /**
     * Registers a peer connection. If another connection to the same origin
     * already exists, the mesh keeps exactly one: the connection initiated by
     * the lexicographically smaller origin (both sides apply the same rule,
     * so simultaneous dials converge on one surviving socket).
     */
    void register(PeerConnection connection) {
        String remote = connection.remoteOrigin();
        while (true) {
            PeerConnection previous = peers.get(remote);
            if (previous == null) {
                if (peers.putIfAbsent(remote, connection) == null) {
                    return;
                }
                continue;
            }
            if (previous == connection) {
                return;
            }
            PeerConnection toClose = duplicateToClose(previous, connection);
            if (toClose == connection) {
                connection.close();
                return;
            }
            if (peers.replace(remote, previous, connection)) {
                previous.close();
                return;
            }
            // Lost a race with another registration; retry against the new head.
        }
    }

    private PeerConnection duplicateToClose(PeerConnection existing, PeerConnection incoming) {
        String local = origin;
        String remote = incoming.remoteOrigin();
        if (local == null || local.equals(remote)) {
            return incoming; // keep the existing connection by default
        }
        boolean localIsSmaller = local.compareTo(remote) < 0;
        if (localIsSmaller) {
            // Keep the connection we initiated (outbound); close the inbound one.
            if (existing.isOutbound()) {
                return incoming;
            }
            if (incoming.isOutbound()) {
                return existing;
            }
        } else {
            // Keep the connection the peer initiated (inbound); close the outbound one.
            if (existing.isOutbound()) {
                return existing;
            }
            if (incoming.isOutbound()) {
                return incoming;
            }
        }
        // Same direction or undecidable: keep the existing connection.
        return incoming;
    }

    /** Removes a peer connection if it is still the registered one (disconnect). */
    /** Releases the keepalive scheduler; the sessions themselves are closed by their own handlers. */
    void shutdown() {
        wired = false;
        java.util.concurrent.ScheduledExecutorService current = scheduler;
        if (current != null) {
            current.shutdownNow();
            scheduler = null;
        }
        for (ServerSessionHandler handler : List.copyOf(serverSessions)) {
            handler.shutdown();
        }
        serverSessions.clear();
    }

    void unregister(PeerConnection connection) {
        peers.remove(connection.remoteOrigin(), connection);
    }

    /** The peers currently connected, in either direction — the mesh's
     *  inspection point for health checks, admin routes and tests, and the
     *  fan-out target list for the broadcast plane. The returned connections
     *  are live views, not snapshots. */
    public List<PeerConnection> connections() {
        return List.copyOf(peers.values());
    }

    /**
     * True when a connection to {@code remoteOrigin} is still registered.
     * The mesh keeps exactly one connection per origin, so an outbound
     * session that died while a surviving twin is registered (duplicate
     * resolution) must not be re-dialed — the connector consults this
     * instead of remembering which side closed it.
     */
    boolean hasRegistered(String remoteOrigin) {
        return peers.containsKey(remoteOrigin);
    }

    public String origin() {
        return origin;
    }

    public String serviceId() {
        return serviceId;
    }

    /** The mesh token the connector presents on its outbound handshake. */
    String token() {
        return token;
    }

    List<String> subscriptions() {
        MeshEventBus f = facade;
        return f == null ? List.of() : f.prefixes();
    }

    boolean wired() {
        return wired;
    }

    // ── WebSocketEndpoint: the server side of the mesh ────────────────────

    @Override
    public WebSocketListener open(WebSocketSession session) {
        if (!wired) {
            LOG.warn("Peer connection arrived before wire() — rejecting");
            try {
                session.close(1013, "not wired");
            } catch (Exception ignored) {
                // session may already be gone; nothing to recover
            }
            return WebSocketListener.NOOP;
        }
        ServerSessionHandler handler = new ServerSessionHandler(session);
        serverSessions.add(handler);
        return handler;
    }

    @Override
    public java.util.Set<String> subprotocols() {
        return java.util.Set.of("freeway.event.v1");
    }

    /**
     * Server session: per-session handshake state machine. The first text
     * must be hello (origin + subscriptions) → ack with own hello; the token
     * check runs only on that path, so CE frames before hello are closed
     * (1002) rather than dispatched — otherwise any client that can open a
     * socket could skip admission and inject frames into the plane. Hello
     * is one-shot per session: a second hello is a protocol error too.
     */
    private final class ServerSessionHandler implements WebSocketListener {
        private static final String PING_PAYLOAD = "fw-keepalive";

        private final WebSocketSession session;
        private volatile PeerConnection connection;
        /** Armed once the hello passed; off when keepalive is unconfigured. */
        private volatile MeshKeepalive keepalive;
        /** Set once the hello passed admission; gates every later frame. */
        private volatile boolean handshaken;
        /** Set by hub shutdown so a late hello cannot register a new connection. */
        private volatile boolean shuttingDown;

        ServerSessionHandler(WebSocketSession session) {
            this.session = session;
        }

        @Override
        public void onOpen(WebSocketSession opened) {
            if (!wired) {
                closeQuietly(1013, "shutting down");
                return;
            }
            // Before hello the session has no identity and consumes a slot:
            // close it when the handshake window passes without admission.
            if (handshakeTimeoutMs <= 0) {
                return;
            }
            java.util.concurrent.ScheduledExecutorService current = scheduler;
            if (current == null) {
                closeQuietly(1013, "shutting down");
                return;
            }
            try {
                current.schedule(() -> {
                    if (!handshaken) {
                        closeQuietly(1008, "handshake timeout");
                    }
                }, handshakeTimeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.RejectedExecutionException rejected) {
                closeQuietly(1013, "shutting down");
            }
        }

        private void closeQuietly(int code, String reason) {
            try {
                session.close(code, reason);
            } catch (Exception ignored) {
                // session already gone
            }
        }

        @Override
        public void onText(String text) {
            // Which frame this is, and whether the session may see it, is
            // decided once in MeshFrame — see the note there on why the two
            // legs must not each keep a copy of that rule.
            try {
                switch (MeshFrame.classify(text, handshaken)) {
                    case MeshFrame.Hello hello -> handshake(hello.payload());
                    case MeshFrame.DuplicateHello ignored -> {
                        LOG.warn("Duplicate hello from peer — closing");
                        session.close(1002, "duplicate hello");
                    }
                    case MeshFrame.Event event -> receive(MeshEnvelope.parse(event.text()));
                    case MeshFrame.EventBeforeHello ignored -> {
                        // Admission gate: receive() hands frames to the
                        // broadcast plane, but the token check lives in the
                        // hello path — a CE frame before hello must never
                        // reach it.
                        LOG.warn("CE frame from peer before hello — closing");
                        session.close(1002, "hello expected");
                    }
                    case MeshFrame.Unrecognized ignored -> {
                        LOG.warn("Unrecognized frame from peer — closing");
                        session.close(1002, "protocol error");
                    }
                    case MeshFrame.Malformed bad -> throw new IllegalStateException(bad.reason());
                }
            } catch (Exception e) {
                LOG.error("Frame handling failed", e);
                try {
                    session.close(1011, "frame handling failed");
                } catch (Exception ignored) {
                    // best effort — the session is already unusable
                }
            }
        }

        /**
         * Half-open detection for this inbound session: the mesh owns the
         * policy, the transport only carries the probe (see
         * {@link MeshKeepalive}).
         */
        private void armKeepalive() {
            if (shuttingDown || !wired) {
                return;
            }
            PeerConnection currentConnection = connection;
            if (currentConnection == null || currentConnection.isClosed()) {
                return;
            }
            long interval = keepaliveMs;
            java.util.concurrent.ScheduledExecutorService current = scheduler;
            if (interval <= 0 || current == null) {
                return;
            }
            MeshKeepalive probe = new MeshKeepalive(current,
                payload -> {
                    try {
                        session.ping(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        return MeshKeepalive.PingResult.SENT;
                    } catch (Exception e) {
                        return MeshKeepalive.PingResult.FAILED;
                    }
                },
                () -> {
                    LOG.warn("Peer stopped answering keepalive — closing (inbound)");
                    try {
                        session.close(1013, "keepalive timeout");
                    } catch (Exception ignored) {
                        // the socket is already unusable
                    }
                    if (connection != null) {
                        unregister(connection);
                        connection.close();
                    }
                },
                interval, MeshKeepalive.timeoutFor(interval), PING_PAYLOAD);
            synchronized (this) {
                if (shuttingDown || !wired || scheduler == null
                        || connection == null || connection.isClosed()) {
                    return;
                }
                keepalive = probe;
                try {
                    probe.start();
                } catch (RuntimeException rejected) {
                    // Hub shutdown can stop the scheduler between the checks
                    // above; never leave a fresh probe armed after that.
                    keepalive = null;
                    probe.close();
                }
            }
        }

        @Override
        public void onPong(byte[] payload) {
            MeshKeepalive probe = keepalive;
            if (probe != null) {
                probe.pongReceived();
            }
        }

        private void handshake(com.jujin.freeway.commons.json.JsonObject frame) throws java.io.IOException {
            if (shuttingDown || !wired) {
                closeQuietly(1001, "shutdown");
                return;
            }
            HelloDecision decision = validateHello(frame, token);
            if (!decision.accepted()) {
                if (decision.closeCode() == 1008) {
                    LOG.warn("Peer {} failed the mesh token check — closing", decision.origin());
                }
                session.close(decision.closeCode(), decision.reason());
                return;
            }
            String remoteOrigin = decision.origin();
            List<String> remoteSubs = decision.subscriptions();
            connection = new PeerConnection(remoteOrigin, remoteSubs,
                new SessionSender(session),
                false,
                () -> {
                    try {
                        session.close(1000, "duplicate closed");
                    } catch (Exception ignored) {
                        // already closed
                    }
                },
                droppedFrameSink());
            // Admission passed — from here on frames are CE, and a second
            // hello is rejected by the state machine in onText.
            handshaken = true;
            if (shuttingDown || !wired) {
                connection.close();
                return;
            }
            // Ack carries OUR hello: accept + origin + own subscriptions. Send
            // it before registering so a publisher cannot enqueue a CE frame
            // that races ahead of the ack on the wire.
            var ack = new java.util.LinkedHashMap<String, Object>();
            ack.put("proto", MeshFrame.PROTOCOL_VERSION);
            ack.put("accept", true);
            ack.put("origin", origin);
            ack.put("subscribe", subscriptions());
            session.sendText(codec.toJson(ack));
            if (connection.isClosed()) {
                return;
            }
            register(connection);
            if (connection.isClosed()) {
                return; // duplicate resolution closed this inbound connection
            }
            if (shuttingDown || !wired) {
                unregister(connection);
                connection.close();
                return;
            }
            armKeepalive();
            LOG.info("Peer connected: {} (subscriptions={})", remoteOrigin, remoteSubs);
        }

        @Override
        public void onClose(int code, String reason, boolean remote) throws java.io.IOException {
            serverSessions.remove(this);
            if (connection != null) {
                unregister(connection);
                // Closing is what stops the connection's sender thread and
                // reports whatever it still had queued; unregistering alone
                // leaks one thread per disconnect for the process lifetime.
                connection.close();
                LOG.info("Peer disconnected: {} (code={}, remote={})",
                    connection.remoteOrigin(), code, remote);
            }
            MeshKeepalive probe;
            synchronized (this) {
                probe = keepalive;
                keepalive = null;
            }
            if (probe != null) {
                probe.close();
            }
        }

        @Override
        public void onError(Throwable error) {
            LOG.debug("Peer session error", error);
        }

        /** Hub shutdown: close the socket and release the registered connection. */
        void shutdown() {
            MeshKeepalive probe;
            synchronized (this) {
                shuttingDown = true;
                probe = keepalive;
                keepalive = null;
            }
            if (probe != null) {
                probe.close();
            }
            closeQuietly(1001, "shutdown");
            PeerConnection current = connection;
            if (current != null) {
                unregister(current);
                current.close();
            }
        }
    }

    /**
     * Where this hub's connections report frames they accepted but never wrote —
     * a refused batch, or whatever was still queued at close. The broadcast plane
     * owns the counter; before wiring there is nowhere to report, which loses a
     * count and never invents one.
     */
    LongConsumer droppedFrameSink() {
        MeshEventBus f = facade;
        return f == null ? frames -> { } : f::framesDroppedInTransit;
    }

    /**
     * The inbound leg's transport: one frame, or a batch under one write lock
     * and one flush (the engine's batched send). Every failure is reported as a
     * failed send, never thrown — the connection's drain closes on it.
     */
    private record SessionSender(WebSocketSession session) implements PeerConnection.Sender {
        @Override
        public boolean send(String json) {
            try {
                session.sendText(json);
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        @Override
        public boolean sendBatch(List<String> frames) {
            try {
                session.sendTextBatch(frames);
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        @Override
        public int sendBatchCount(List<String> frames) {
            try {
                session.sendTextBatch(frames);
                return frames.size();
            } catch (Exception e) {
                return 0;
            }
        }
    }

    // ── inbound pipeline (shared by server + client legs) ─────────────────

    /** Dispatches one decoded wire frame through interceptors → the broadcast plane. */
    void receive(MeshEnvelope.Parsed frame) {
        if (EventOrigin.isOwn(origin, frame.origin())) {
            return; // our own event looped back through the mesh — drop
        }
        for (MeshInterceptor interceptor : interceptors) {
            if (!interceptor.onInbound(frame)) {
                return; // dropped by interceptor
            }
        }
        MeshEventBus f = facade;
        if (f != null) {
            // The plane owns channel routing, the subscription gate and trace
            // restoration — this hub stays the connection/protocol machine.
            f.deliver(frame);
        }
    }

    /** Hello origin bound, matching the address format rather than a message cap. */
    private static final int MAX_HELLO_ORIGIN_LENGTH = 1024;
    /** Bound peer-declared subscription prefixes and each prefix length. */
    private static final int MAX_HELLO_PREFIXES = 256;
    private static final int MAX_HELLO_PREFIX_LENGTH = 1024;

    static boolean validHelloOrigin(String origin) {
        return origin != null && !origin.isBlank()
            && origin.length() <= MAX_HELLO_ORIGIN_LENGTH;
    }

    static boolean validHelloSubscriptions(List<String> prefixes) {
        if (prefixes == null || prefixes.size() > MAX_HELLO_PREFIXES) {
            return false;
        }
        for (String prefix : prefixes) {
            if (prefix == null || prefix.length() > MAX_HELLO_PREFIX_LENGTH) {
                return false;
            }
        }
        return true;
    }

    static boolean validRawSubscriptionCount(Object raw) {
        int count = switch (raw) {
            case List<?> list -> list.size();
            case JsonArray arr -> arr.size();
            case null, default -> 0;
        };
        return count <= MAX_HELLO_PREFIXES;
    }

    /** hello `subscribe` elements → prefix list (accepts strings or {prefix,group}). */
    static List<String> prefixes(Object raw) {
        List<String> prefixes = new ArrayList<>();
        List<?> items = switch (raw) {
            case List<?> list -> list;
            case JsonArray arr -> arr.toList();
            case null, default -> List.of();
        };
        for (Object item : items) {
            if (prefixes.size() >= MAX_HELLO_PREFIXES) {
                break;
            }
            if (item instanceof String s) {
                prefixes.add(s);
            } else if (item instanceof Map<?, ?> m && m.get("prefix") != null) {
                prefixes.add(String.valueOf(m.get("prefix")));
            }
        }
        return prefixes;
    }

    /**
     * Whether a peer's presented token satisfies {@code expected}. An absent
     * expected token disables peer auth entirely (documented default); an
     * absent presented token never satisfies a configured one.
     */
    static boolean acceptsToken(String presented, String expected) {
        if (expected == null || expected.isBlank()) {
            return true;
        }
        return ConstantTime.isEqual(presented == null ? "" : presented, expected);
    }

    /**
     * Outcome of the mesh hello admission check. Accepted carries the parsed
     * remote origin + subscriptions; rejected carries a WS close code + reason
     * (and the origin when it was known, for the log).
     */
    record HelloDecision(boolean accepted, String origin, List<String> subscriptions,
                          int closeCode, String reason) {
        static HelloDecision accept(String origin, List<String> subscriptions) {
            return new HelloDecision(true, origin, subscriptions, 0, null);
        }

        static HelloDecision reject(String origin, int closeCode, String reason) {
            return new HelloDecision(false, origin, null, closeCode, reason);
        }
    }

    /**
     * Mesh hello admission: the origin must be present, and the token must
     * match (constant-time) when one is configured. Pure — no session, so the
     * handshake gate is testable in isolation from the running inbound gate
     * ({@link #receive}).
     */
    static HelloDecision validateHello(com.jujin.freeway.commons.json.JsonObject frame, String expectedToken) {
        String remoteOrigin = Objects.requireNonNullElse(frame.getString("origin"), "");
        if (!MeshFrame.supportedProtocol(frame.get("proto"))) {
            return HelloDecision.reject(remoteOrigin, 1002, "unsupported protocol version");
        }
        if (remoteOrigin.isBlank()) {
            return HelloDecision.reject(null, 1002, "hello missing origin");
        }
        if (!validHelloOrigin(remoteOrigin)) {
            return HelloDecision.reject(null, 1002, "hello origin too long");
        }
        if (!acceptsToken(frame.getString("token"), expectedToken)) {
            return HelloDecision.reject(remoteOrigin, 1008, "unauthorized");
        }
        if (!validRawSubscriptionCount(frame.get("subscribe"))) {
            return HelloDecision.reject(remoteOrigin, 1002, "hello subscriptions too large");
        }
        List<String> subscriptions = prefixes(frame.get("subscribe"));
        if (!validHelloSubscriptions(subscriptions)) {
            return HelloDecision.reject(remoteOrigin, 1002, "hello subscriptions too large");
        }
        return HelloDecision.accept(remoteOrigin, subscriptions);
    }

    /** Codec accessor for the connector (client leg parses acks too). */
    JsonCodec codec() {
        return codec;
    }
}
