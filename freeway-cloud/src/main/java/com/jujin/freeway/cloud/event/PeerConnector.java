package com.jujin.freeway.cloud.event;

import com.jujin.freeway.cloud.event.internal.MeshFrame;
import com.jujin.freeway.cloud.event.internal.MeshKeepalive;
import com.jujin.freeway.cloud.event.internal.PeerAddress;
import com.jujin.freeway.cloud.event.internal.TextMessageAssembler;
import com.jujin.freeway.cloud.http.HttpClients;
import com.jujin.freeway.cloud.resilience.Backoff;
import com.jujin.freeway.commons.json.JsonObject;

import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Outbound dialer for the event mesh: connects to configured peers
 * ({@code ws://host:port/cloud/event}), performs the hello handshake, and
 * keeps connections alive with exponential-backoff reconnects.
 *
 * <p>Peers come from two sources and the dialed set is their union: the
 * <em>configured</em> list ({@code freeway.cloud.event.peers}, fixed for the
 * connector's life) and the <em>discovered</em> list a registry adapter
 * replaces wholesale via {@link #replaceDiscoveredPeers(List)}. They are two
 * facts rather than one because a discovery backend that reports nothing must
 * not cancel a static list, and because only the discovered half can shrink.</p>
 */
final class PeerConnector implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(PeerConnector.class);
    /** Default reconnect backoff floor / ceiling (exponential, capped) — one
     *  source with the config layer
     *  ({@link EventMeshModule.ConfigKeys#EVENT_BACKOFF_BASE_MS_DEFAULT} /
     *  {@link EventMeshModule.ConfigKeys#EVENT_BACKOFF_MAX_MS_DEFAULT}), so this library
     *  fallback cannot drift from the lifecycle hook's specs. */
    private static final long BACKOFF_BASE_MS =
        EventMeshModule.ConfigKeys.EVENT_BACKOFF_BASE_MS_DEFAULT;
    /** WebSocket 1001: the peer is going away (RFC 6455 §7.4.1). */
    private static final int GOING_AWAY = 1001;
    /** How long a close frame may take to leave before the socket is aborted. */
    private static final long CLOSE_FRAME_TIMEOUT_MS = 200;
    private static final long BACKOFF_MAX_MS =
        EventMeshModule.ConfigKeys.EVENT_BACKOFF_MAX_MS_DEFAULT;
    /** A peer that accepts the socket but never answers the hello must not
     *  pin a half-open connection forever — abort and let the dial loop
     *  retry with backoff. One source with the config layer
     *  ({@link EventMeshModule.ConfigKeys#EVENT_HANDSHAKE_TIMEOUT_MS_DEFAULT}); the
     *  ms→Duration conversion happens at this boundary. */
    private static final Duration HANDSHAKE_TIMEOUT =
        Duration.ofMillis(EventMeshModule.ConfigKeys.EVENT_HANDSHAKE_TIMEOUT_MS_DEFAULT);
    /** Dial timeout; the config key's own default, so a bare
     *  {@link Options#defaults()} behaves exactly like an unconfigured app. */
    private static final Duration CONNECT_TIMEOUT =
        Duration.ofMillis(EventMeshModule.ConfigKeys.EVENT_CONNECT_TIMEOUT_MS_DEFAULT);
    /** Fragment reassembly must not turn a peer that never sets FIN into
     *  unbounded memory. Counted in <em>characters</em>, because the JDK's
     *  client listener hands over already-decoded {@code CharSequence}
     *  fragments — the same 16 MB the server read loop allows, but measured in
     *  a different unit from its {@code messageBytes}, so the two limits are
     *  peers by intent rather than one shared constant. */
    private static final int MAX_INBOUND_MESSAGE = 16 * 1024 * 1024;

    private final HttpClient http;
    private final PeerHub hub;
    /** Peers the application configured: wanted for the connector's whole life. */
    private final Set<PeerAddress> configured = new LinkedHashSet<>();
    /** Peers a discovery backend currently reports: replaced wholesale, so an
     *  address missing from the next snapshot is a peer that left. */
    private final Set<PeerAddress> discovered = new LinkedHashSet<>();
    /**
     * The dial roster, derived from the two sources above: one entry per peer,
     * and the entry <em>is</em> the membership — a peer is dialed for exactly as
     * long as it has one, so removal is a single {@code remove}. The three
     * questions that used to live in two collections (is this peer wanted, how
     * many times has it failed, which thread may I interrupt?) sit in the entry
     * and cannot disagree.
     */
    private final Map<PeerAddress, PeerDialer> peerDialers = new ConcurrentHashMap<>();
    /** Open client sessions, so {@link #close()} can abort their sockets. */
    private final java.util.Set<ClientSessionHandler> sessions =
        ConcurrentHashMap.newKeySet();
    /** Arms the per-connection handshake watchdogs. */
    private final ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(
        Thread.ofVirtual().name("cloud-event-handshake-", 0).factory());
    private final Duration connectTimeout;
    private final String scheme;
    /** Handshake watchdog budget; a peer that accepts but never answers the
     *  hello is aborted so the dial loop can retry with backoff. Overridable
     *  via {@code freeway.cloud.event.handshake-timeout-ms}. */
    private final Duration handshakeTimeout;
    private final long backoffBaseMs;
    private final long backoffMaxMs;
    /** Keepalive probe interval for dialed sessions; 0 = off. */
    private final long keepaliveMs;
    private volatile boolean started;
    private volatile boolean closed;

    /**
     * One peer's dial state. The backoff counter outlives a connection — a peer
     * that keeps failing must keep waiting longer — so it lives with the roster
     * entry rather than in the session, and the live loop's thread lives beside
     * it so removal can interrupt exactly the loop it means to.
     */
    private static final class PeerDialer {
        private final AtomicInteger backoff = new AtomicInteger();
        /** One dial/retry loop per peer. */
        private final AtomicBoolean running = new AtomicBoolean();
        /**
         * A dial asked for while a loop was live. The window is real: a session
         * can be aborted from its own callbacks (a pre-ack frame, a write
         * failure) before the loop's {@code connect().get()} returns, and
         * dropping that request would leave the peer with no loop and no
         * scheduled reconnect — it would never be dialed again.
         */
        private final AtomicBoolean pending = new AtomicBoolean();
        private volatile Thread thread;
    }

    /**
     * Peers arrive through {@link #start(List)} (the configured set, from the
     * lifecycle hook) or {@link #replaceDiscoveredPeers(List)} (the discovered
     * set, from an adapter). There is no separate constructor-supplied set: it
     * would be a second way to feed the same thing, and production never used
     * it. Networking values come from the {@code freeway.cloud.event.*} config
     * via {@link EventMeshModule.ConfigKeys}.
     */
    public PeerConnector(PeerHub hub, Options options) {
        this.hub = Objects.requireNonNull(hub, "hub");
        Objects.requireNonNull(options, "options");
        this.connectTimeout = options.connectTimeout();
        this.scheme = options.scheme();
        this.handshakeTimeout = options.handshakeTimeout();
        this.backoffBaseMs = options.backoffBaseMs();
        this.backoffMaxMs = options.backoffMaxMs();
        this.keepaliveMs = options.keepaliveMs();
        this.http = newClient(options.connectTimeout(), options.sslContext());
    }

    /**
     * The connector's optional inputs, as one value with named knobs.
     *
     * <p>It replaced a seven-position constructor in which
     * {@code connectTimeout}/{@code handshakeTimeout} (two adjacent
     * {@link Duration}s) and {@code backoffBaseMs}/{@code backoffMaxMs} (two
     * adjacent {@code long}s) were silently interchangeable: swapping either
     * pair compiled and produced a mesh that timed out or backed off on the
     * wrong schedule. Every default here is the value
     * {@code freeway.cloud.event.*} declares, applied in the compact
     * constructor so a {@code null}/non-positive input cannot reach a field.</p>
     */
    public record Options(
        Duration connectTimeout,
        String scheme,
        Duration handshakeTimeout,
        long backoffBaseMs,
        long backoffMaxMs,
        javax.net.ssl.SSLContext sslContext,
        long keepaliveMs
    ) {
        public Options {
            connectTimeout = connectTimeout == null ? CONNECT_TIMEOUT : connectTimeout;
            if (connectTimeout.isZero() || connectTimeout.isNegative()) {
                throw new IllegalArgumentException(
                    "connectTimeout must be positive: " + connectTimeout);
            }
            scheme = scheme == null || scheme.isBlank() ? "ws" : scheme;
            handshakeTimeout = handshakeTimeout == null ? HANDSHAKE_TIMEOUT : handshakeTimeout;
            if (handshakeTimeout.isZero() || handshakeTimeout.isNegative()) {
                throw new IllegalArgumentException(
                    "handshakeTimeout must be positive: " + handshakeTimeout);
            }
            backoffBaseMs = backoffBaseMs <= 0 ? BACKOFF_BASE_MS : backoffBaseMs;
            backoffMaxMs = backoffMaxMs <= 0 ? BACKOFF_MAX_MS : backoffMaxMs;
            if (keepaliveMs < 0) {
                throw new IllegalArgumentException(
                    "keepaliveMs must not be negative: " + keepaliveMs);
            }
            // A cap below the base is not a cap: the curve clamps every attempt
            // to it, so the dial loop waits a millisecond and re-dials — the
            // opposite of what the pair was meant to say, and quietly so.
            // RetryerDefault refuses the same combination at construction; two
            // callers of one curve must not answer this question differently.
            if (backoffMaxMs < backoffBaseMs) {
                throw new IllegalArgumentException(
                    "backoffMaxMs must be >= backoffBaseMs: " + backoffMaxMs
                        + " < " + backoffBaseMs + " — a cap below the base makes "
                        + "every attempt wait the cap, which is no backoff at all");
            }
        }

        /** Production defaults from the config keys, no outbound TLS material. */
        public static Options defaults() {
            return new Options(CONNECT_TIMEOUT, "ws", HANDSHAKE_TIMEOUT,
                BACKOFF_BASE_MS, BACKOFF_MAX_MS, null, 0);
        }

        public Options withConnectTimeout(Duration connectTimeout) {
            return new Options(connectTimeout, scheme, handshakeTimeout, backoffBaseMs,
                backoffMaxMs, sslContext, keepaliveMs);
        }

        /** {@code ws} or {@code wss}; blank falls back to {@code ws}. */
        public Options withScheme(String scheme) {
            return new Options(connectTimeout, scheme, handshakeTimeout, backoffBaseMs,
                backoffMaxMs, sslContext, keepaliveMs);
        }

        public Options withHandshakeTimeout(Duration handshakeTimeout) {
            return new Options(connectTimeout, scheme, handshakeTimeout, backoffBaseMs,
                backoffMaxMs, sslContext, keepaliveMs);
        }

        public Options withBackoff(long backoffBaseMs, long backoffMaxMs) {
            return new Options(connectTimeout, scheme, handshakeTimeout, backoffBaseMs,
                backoffMaxMs, sslContext, keepaliveMs);
        }

        /** Half-open detection interval for dialed sessions; 0 = off. */
        public Options withKeepalive(long keepaliveMs) {
            return new Options(connectTimeout, scheme, handshakeTimeout, backoffBaseMs,
                backoffMaxMs, sslContext, keepaliveMs);
        }

        /** Outbound TLS material shared with the RPC client; null = JDK default. */
        public Options withSslContext(javax.net.ssl.SSLContext sslContext) {
            return new Options(connectTimeout, scheme, handshakeTimeout, backoffBaseMs,
                backoffMaxMs, sslContext, keepaliveMs);
        }
    }

    /**
     * The peer dialer's HTTP client. {@code sslContext} is the outbound transport
     * security the application configured ({@link
     * com.jujin.freeway.cloud.rpc.TransportSecurity}) — the mesh is one of the
     * outbound paths that must honour it, so a {@code wss://} dial presents the
     * same client identity and trusts the same authorities as an RPC call.
     * {@code null} means the JDK default (system trust, no client identity).
     */
    static HttpClient newClient(Duration connectTimeout, javax.net.ssl.SSLContext sslContext) {
        return HttpClients.builder(connectTimeout, sslContext).build();
    }

    /** Records the configured peers and starts dialing everything wanted. */
    public synchronized void start(List<String> peers) {
        configured.addAll(parse(peers));
        started = true;
        sync();
    }

    /**
     * Replaces the discovery-fed peer set wholesale — the entry point a
     * registry adapter uses when {@code freeway.cloud.event.peers} cannot know
     * the addresses at boot.
     *
     * <p>A snapshot, not a delta: an address missing from {@code peers} is a peer
     * this node should stop dialing, so its dial loop is interrupted and its live
     * outbound session closed. (An inbound connection from the same node is left
     * alone — the roster says whom to dial, and an admitted peer already passed
     * the handshake.) Configured peers are untouched: the two sources are separate
     * facts and the dialed set is their union, so a discovery backend reporting
     * nothing cannot cancel a static list. Synchronized on the same monitor as
     * {@link #start(List)} so the boot list and a snapshot cannot interleave, which
     * is how a peer used to be lost by neither side dialing it.</p>
     */
    public synchronized void replaceDiscoveredPeers(List<String> peers) {
        // Parse first: a malformed snapshot must leave the previous roster
        // and its dialers untouched rather than clearing before it throws.
        List<PeerAddress> parsed = parse(peers);
        discovered.clear();
        discovered.addAll(parsed);
        sync();
    }

    /** Brings the dial roster in line with what is wanted: dial what is new,
     *  leave what is already dialed alone (re-spawning it would reset its
     *  backoff), and drop what is no longer wanted. Callers hold this
     *  connector's monitor. */
    private void sync() {
        if (!started || closed) {
            return; // start() runs the first sync; nothing dials after close()
        }
        Set<PeerAddress> wanted = new LinkedHashSet<>(configured);
        wanted.addAll(discovered);
        for (PeerAddress known : List.copyOf(peerDialers.keySet())) {
            if (!wanted.contains(known)) {
                drop(known);
            }
        }
        for (PeerAddress want : wanted) {
            if (!peerDialers.containsKey(want)) {
                spawnDial(want);
            }
        }
    }

    /** Removes one peer from the roster: its dial loop is interrupted and its
     *  live outbound session closed gracefully, so {@code handleDisconnect}
     *  unregisters it from the hub. The entry goes first — that is what stops the
     *  disconnect's {@link #reconnect} from dialing it straight back.
     *
     * <p>Bounded: at most one close frame per removed peer, each waiting at most
     * {@code CLOSE_FRAME_TIMEOUT_MS}, and this runs on the monitor — a snapshot
     * that removes many peers costs that many short waits, not an unbounded one.</p> */
    private void drop(PeerAddress peer) {
        PeerDialer peerDialer = peerDialers.remove(peer);
        if (peerDialer == null) {
            return;
        }
        Thread thread = peerDialer.thread;
        if (thread != null) {
            thread.interrupt();
        }
        for (ClientSessionHandler session : sessions) {
            if (session.peer.equals(peer)) {
                session.closeGracefully();
            }
        }
        LOG.info("Peer {} left the mesh — no longer dialed", peer);
    }

    /** Re-dials a lost peer, unless it left the roster in the meantime — a
     *  removal closes the session, which lands here through
     *  {@code handleDisconnect}, and re-dialing would undo the removal. */
    private synchronized void reconnect(PeerAddress peer) {
        if (closed || !peerDialers.containsKey(peer)) {
            return;
        }
        spawnDial(peer);
    }

    private static List<PeerAddress> parse(List<String> peers) {
        return Objects.requireNonNull(peers, "peers").stream().map(PeerAddress::parse).toList();
    }

    /** True while this peer is still wanted and its loop is the current one:
     *  removal drops the entry, which is how a running loop learns it is over. */
    private boolean stillDialed(PeerAddress peer, PeerDialer peerDialer) {
        return !closed && peerDialers.get(peer) == peerDialer;
    }

    /**
     * Connect-retry loop: sleeps per the peer's current backoff, dials once,
     * and hands the session to the listener. The backoff is advanced by the
     * listener when a session ends without a completed handshake (the peer
     * rejected the hello, the watchdog fired) and by this loop on open
     * failures; it is reset only by a successful handshake — an accepted TCP
     * upgrade says nothing about mesh health, and resetting here was what let
     * two token-mismatched peers re-dial each other at full speed forever.
     */
    private void dialLoop(PeerAddress peer, PeerDialer peerDialer) {
        AtomicInteger backoff = peerDialer.backoff;
        while (stillDialed(peer, peerDialer)) {
            long sleep = backoffSleepMs(backoff.get());
            if (sleep > 0) {
                LOG.debug("Peer {} re-dial in {}ms (backoff)", peer, sleep);
                try {
                    Thread.sleep(sleep);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            try {
                connect(peer, peerDialer).get();
                return; // connection lifecycle now owned by the session listener
            } catch (Exception e) {
                if (!stillDialed(peer, peerDialer)) {
                    return;
                }
                backoff.incrementAndGet();
                LOG.debug("Peer {} connect failed: {}",
                    peer, String.valueOf(e.getCause() == null ? e : e.getCause()));
            }
        }
    }

    /**
     * Exponential backoff with jitter for the given attempt count, capped at
     * {@code backoffMaxMs}. Attempt 0 dials immediately — a peer that has
     * never been tried needs no wait.
     *
     * <p>Shared with the RPC retry policy via {@link Backoff}. This leg used
     * to have no jitter at all, which is the one place it bites hardest: after
     * a rolling restart every node loses its peers at the same instant, and
     * un-jittered backoff has all of them re-dial in lockstep, forever.
     */
    private long backoffSleepMs(int attempts) {
        return Backoff.millis(attempts, backoffBaseMs, backoffMaxMs);
    }

    /**
     * Package-visible so the test can prove the dial leg actually jitters.
     *
     * <p>Without an accessor the only observable is the sleep itself, and a
     * test that waits on real time to check a distribution is both slow and
     * unreliable. The curve is the same object the RPC policy uses, so this
     * probes it rather than reimplementing it.
     */
    long backoffSleepMsForTest(int attempts) {
        return backoffSleepMs(attempts);
    }

    /** Package-visible for the reconnect-pacing test: the failed-attempt
     *  count driving the next dial's backoff. A completed mesh handshake
     *  resets it; a socket open no longer does. */
    int backoffAttempts(PeerAddress peer) {
        PeerDialer peerDialer = peerDialers.get(peer);
        return peerDialer == null ? 0 : peerDialer.backoff.get();
    }

    /** Starts a dial/retry loop for the peer unless one is already live. The
     *  roster entry outlives the loop (a peer keeps its backoff across
     *  reconnects), so the loop's own lifetime is tracked separately. Callers
     *  hold this connector's monitor. */
    private void spawnDial(PeerAddress peer) {
        PeerDialer peerDialer = peerDialers.computeIfAbsent(peer, k -> new PeerDialer());
        if (!peerDialer.running.compareAndSet(false, true)) {
            // A loop is live — but it may already be on its way out (its
            // session can be aborted from a callback before connect() returns),
            // so the request is remembered and picked up when it ends.
            peerDialer.pending.set(true);
            return;
        }
        Thread thread = Thread.ofVirtual().unstarted(() -> {
            try {
                dialLoop(peer, peerDialer);
            } finally {
                peerDialer.running.set(false);
                if (peerDialer.pending.getAndSet(false)) {
                    reconnect(peer);   // roster-checked: a removed peer stays gone
                }
            }
        });
        peerDialer.thread = thread;
        thread.start();
    }

    /** One dial: build the WebSocket; the listener takes over after onOpen. */
    private java.util.concurrent.CompletableFuture<WebSocket> connect(PeerAddress peer,
            PeerDialer peerDialer) {
        if (!stillDialed(peer, peerDialer)) {
            return java.util.concurrent.CompletableFuture.failedFuture(
                new IllegalStateException("peer was removed from the mesh"));
        }
        var handler = new ClientSessionHandler(peer, peerDialer);
        sessions.add(handler);
        java.util.concurrent.CompletableFuture<WebSocket> built;
        try {
            built = http.newWebSocketBuilder()
                .subprotocols("freeway.event.v1")
                .connectTimeout(connectTimeout)
                .buildAsync(peer.toUri(scheme), handler);
        } catch (RuntimeException failed) {
            // A synchronous builder/URI failure must not leave a handler in
            // sessions forever (the retry loop will try again).
            sessions.remove(handler);
            throw failed;
        }
        return built.whenComplete((ws, err) -> {
            if (err != null) {
                sessions.remove(handler); // never opened — nothing to abort
            }
        });
    }

    @Override
    public void close() {
        closed = true;
        // Close live sockets first: closeGracefully() → handleDisconnect() →
        // no reconnect, because closed is already set.
        for (ClientSessionHandler session : sessions) {
            session.closeGracefully();
        }
        sessions.clear();
        // A peer dialer parked in Thread.sleep(backoff) must not hold shutdown for
        // up to BACKOFF_MAX_MS.
        for (PeerDialer peerDialer : peerDialers.values()) {
            Thread thread = peerDialer.thread;
            if (thread != null) {
                thread.interrupt();
            }
        }
        peerDialers.clear();
        watchdog.shutdownNow();
        // Releases the client's selector thread and pooled connections.
        http.close();
    }

    /**
     * Client leg of the mesh: mirrors the server handler — sends hello on
     * open, consumes the ack (registers the connection with the peer's own
     * subscriptions), then feeds CE frames into the hub's inbound pipeline.
     * A lost session is re-dialed unless the hub still serves that origin
     * (duplicate resolution); the plane's failed-send drop re-dials too.
     */
    private final class ClientSessionHandler implements WebSocket.Listener {
        private final PeerAddress peer;
        /** The dialer that owns this session, so a dropped peer cannot resurrect it. */
        private final PeerDialer peerDialer;
        /** Shared with the dial loop: advanced on a failed attempt, cleared on handshake. */
        private final AtomicInteger backoff;
        private volatile WebSocket ws;
        private volatile ScheduledFuture<?> handshakeTimer;
        private volatile PeerConnection connection;
        /** The JDK WebSocket allows only one outstanding send; this lock
         *  serializes the listener's hello, text frames and keepalive pings. */
        private final java.util.concurrent.locks.ReentrantLock sendLock =
            new java.util.concurrent.locks.ReentrantLock();
        private volatile java.util.concurrent.CompletionStage<?> helloWrite;
        /** Half-open detection for this dialed session; off when unconfigured. */
        private volatile MeshKeepalive keepalive;
        /** Set once the peer's ack passed — gates CE frames (client-leg
         *  mirror of the server's hello-first state machine): hub.receive is
         *  only for admitted peers, and hello is one-shot per session. */
        private volatile boolean handshaken;
        /** One dial loop per session, no matter how many failure callbacks
         *  fire for it (JDK WebSocket may deliver both onError and onClose
         *  for one socket; abort() adds its own schedule on top). */
        private final AtomicBoolean reconnectScheduled = new AtomicBoolean();
        /** Set once this session was aborted/removed; a late onOpen must not
         *  resurrect a dropped peer. */
        private volatile boolean aborted;
        /** Serializes the handshake watchdog timeout against handshake completion. */
        private final Object handshakeLock = new Object();
        private boolean handshakeResolved;

        ClientSessionHandler(PeerAddress peer, PeerDialer peerDialer) {
            this.peer = peer;
            this.peerDialer = peerDialer;
            this.backoff = peerDialer.backoff;
        }

        @Override
        public void onOpen(WebSocket webSocket) {
            ws = webSocket;
            if (closed || aborted || !stillDialed(peer, peerDialer)) {
                // close() or drop() ran while the dial was in flight: the abort
                // loop saw ws == null, so this socket would otherwise go live
                // unowned (and for a dropped peer, re-establish a connection
                // the roster no longer wants). Abort it here instead.
                sessions.remove(this);
                webSocket.abort();
                return;
            }
            // The socket being open says nothing about the mesh handshake:
            // a peer that never answers the hello is aborted and retried.
            handshakeTimer = watchdog.schedule(() -> {
                boolean timedOut = false;
                synchronized (handshakeLock) {
                    if (!handshakeResolved && connection == null && !closed
                            && !aborted && stillDialed(peer, peerDialer)) {
                        handshakeResolved = true;
                        timedOut = true;
                    }
                }
                if (timedOut) {
                    LOG.warn("Peer {} never completed the mesh handshake — aborting", peer);
                    abort();
                }
            }, handshakeTimeout.toMillis(), TimeUnit.MILLISECONDS);
            var hello = new java.util.LinkedHashMap<String, Object>();
            hello.put("proto", 1);
            hello.put("origin", hub.origin());
            hello.put("serviceId", hub.serviceId());
            hello.put("subscribe", hub.subscriptions());
            if (!hub.token().isBlank()) {
                hello.put("token", hub.token());
            }
            helloWrite = webSocket.sendText(hub.codec().toJson(hello), true);
            webSocket.request(1);
        }

        /** Reassembles peer messages that arrive fragmented (see the type). */
        private final TextMessageAssembler inbound = new TextMessageAssembler(MAX_INBOUND_MESSAGE);

        @Override
        public java.util.concurrent.CompletionStage<?> onText(
            WebSocket webSocket, CharSequence data, boolean last) {
            if (aborted) {
                return null;
            }
            String text;
            try {
                text = inbound.accept(data, last);
            } catch (RuntimeException tooBig) {
                LOG.warn("Inbound message from peer {} rejected — aborting: {}",
                    peer, tooBig.getMessage());
                abort();
                return null;
            }
            if (text == null) {
                webSocket.request(1); // more fragments due
                return null;
            }
            try {
                // Which frame this is, and whether the session may see it, is
                // decided once in MeshFrame — see the note there on why the
                // two legs must not each keep a copy of that rule.
                switch (MeshFrame.classify(text, handshaken)) {
                    case MeshFrame.Hello hello -> acceptHandshake(hello.payload());
                    case MeshFrame.DuplicateHello ignored -> {
                        // Hello is one-shot per session; a second one
                        // re-negotiates nothing.
                        LOG.warn("Peer {} sent a second hello — aborting", peer);
                        abort();
                        return null;
                    }
                    case MeshFrame.Event event ->
                        hub.receive(MeshEnvelope.parse(event.text()));
                    case MeshFrame.EventBeforeHello ignored -> {
                        // The CE pipeline is only for admitted peers. Before
                        // the ack the peer never ran our admission — a
                        // protocol violation, not an event.
                        LOG.warn("CE frame from peer {} before the handshake "
                            + "completed — aborting", peer);
                        abort();
                        return null;
                    }
                    case MeshFrame.Unrecognized ignored -> {
                        // The peer is not speaking the mesh protocol. Ignoring
                        // it would let a malformed session live indefinitely.
                        LOG.warn("Unrecognized frame from peer {} — aborting", peer);
                        abort();
                        return null;
                    }
                    case MeshFrame.Malformed bad ->
                        throw new IllegalStateException(bad.reason());
                }
            } catch (RuntimeException e) {
                LOG.error("Frame handling failed for peer {}", peer, e);
                abort();
                return null;
            }
            webSocket.request(1);
            return null;
        }

        private boolean sendOutbound(String json) {
            WebSocket socket = ws;
            if (socket == null) {
                return false;
            }
            try {
                sendLock.lockInterruptibly();
                try {
                    awaitHello(socket);
                    socket.sendText(json, true).get();
                } finally {
                    sendLock.unlock();
                }
                return true;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            } catch (Exception e) {
                LOG.debug("Send to peer {} failed: {}", peer, String.valueOf(e));
                return false;
            }
        }

        private void acceptHandshake(com.jujin.freeway.commons.json.JsonObject frame) {
            if (aborted || closed || !stillDialed(peer, peerDialer)) {
                abort();
                return;
            }
            boolean accepted = frame.getBoolean("accept");
            String remoteOrigin = java.util.Objects.requireNonNullElse(
                frame.getString("origin"), "");
            if (!MeshFrame.supportedProtocol(frame.get("proto"))) {
                LOG.warn("Peer {} sent an unsupported protocol version — closing", peer);
                abort();
                return;
            }
            if (!accepted || !PeerHub.validHelloOrigin(remoteOrigin)) {
                LOG.warn("Peer {} rejected the connection or sent an invalid origin — closing", peer);
                abort();
                return;
            }
            if (!PeerHub.validRawSubscriptionCount(frame.get("subscribe"))) {
                LOG.warn("Peer {} sent too many subscription prefixes — closing", peer);
                abort();
                return;
            }
            List<String> remoteSubs = PeerHub.prefixes(frame.get("subscribe"));
            if (!PeerHub.validHelloSubscriptions(remoteSubs)) {
                LOG.warn("Peer {} sent invalid subscription prefixes — closing", peer);
                abort();
                return;
            }
            // The JDK WebSocket permits only one outstanding send. The drain
            // thread therefore waits for each frame's completion before the
            // next one; returning true on queueing would let the default batch
            // loop call sendText again while the previous frame is still
            // pending, which the JDK fails with IllegalStateException and
            // would tear down a healthy peer under a burst.
            PeerConnection.Sender sender = new PeerConnection.Sender() {
                @Override
                public boolean send(String json) {
                    return sendOutbound(json);
                }

                @Override
                public int sendBatchCount(List<String> frames) {
                    int sent = 0;
                    for (String frame : frames) {
                        if (!sendOutbound(frame)) break;
                        sent++;
                    }
                    return sent;
                }
            };
            boolean proceed;
            synchronized (handshakeLock) {
                if (handshakeResolved || aborted || closed
                        || !stillDialed(peer, peerDialer)) {
                    proceed = false;
                } else {
                    handshakeResolved = true;
                    ScheduledFuture<?> timer = handshakeTimer;
                    if (timer != null) {
                        timer.cancel(false);
                    }
                    connection = new PeerConnection(remoteOrigin, remoteSubs, sender,
                        true,
                        // Close the transport only. Whether this close must be
                        // followed by a re-dial is decided by handleDisconnect from
                        // the hub registry (the origin may still be served by the
                        // duplicate-resolution twin) — not by who invoked close():
                        // the plane's send-failure drop unregisters first and expects
                        // the connector to dial again.
                        this::abort,
                        hub.droppedFrameSink());
                    // Ack accepted — from here on frames are CE, and a second hello
                    // is rejected by the state machine in onText. The mesh handshake
                    // completing is the health signal the backoff keys on: clear it
                    // only here, not at socket open.
                    handshaken = true;
                    armKeepalive();
                    backoff.set(0);
                    hub.register(connection);
                    proceed = true;
                }
            }
            if (!proceed) {
                if (!aborted && !closed) {
                    abort();
                }
                return;
            }
            if (connection.isClosed()) {
                return; // duplicate resolution closed this outbound connection
            }
            LOG.info("Connected to peer: {} (subscriptions={})", remoteOrigin, remoteSubs);
        }

        @Override
        public java.util.concurrent.CompletionStage<?> onPong(
                WebSocket webSocket, java.nio.ByteBuffer message) {
            MeshKeepalive probe = keepalive;
            if (probe != null) {
                probe.pongReceived();
            }
            webSocket.request(1);
            return null;
        }

        /**
         * Arms the keepalive probe for this dialed session (see
         * {@link MeshKeepalive}): the mesh owns the policy, the JDK client is
         * only asked to send the ping.
         */
        private void awaitHello(WebSocket socket) throws Exception {
            java.util.concurrent.CompletionStage<?> hello = helloWrite;
            if (hello != null) {
                hello.toCompletableFuture().get();
                helloWrite = null;
            }
        }

        private void armKeepalive() {
            long interval = keepaliveMs;
            if (interval <= 0) {
                return;
            }
            MeshKeepalive probe = new MeshKeepalive(watchdog,
                payload -> {
                    WebSocket socket = ws;
                    if (socket == null) {
                        return MeshKeepalive.PingResult.FAILED;
                    }
                    try {
                        if (!sendLock.tryLock()) {
                            // A data frame send is in flight; do not block the
                            // shared watchdog. BUSY does not arm a pong wait;
                            // the next tick retries once the data send releases
                            // the lock.
                            return MeshKeepalive.PingResult.BUSY;
                        }
                        boolean handedOff = false;
                        try {
                            awaitHello(socket);
                            socket.sendPing(java.nio.ByteBuffer.wrap(
                                payload.getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                                .toCompletableFuture()
                                .whenComplete((ignored, error) -> sendLock.unlock());
                            handedOff = true;
                            return MeshKeepalive.PingResult.SENT;
                        } finally {
                            if (!handedOff) {
                                sendLock.unlock();
                            }
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return MeshKeepalive.PingResult.FAILED;
                    } catch (Exception e) {
                        return MeshKeepalive.PingResult.FAILED;
                    }
                },
                () -> {
                    LOG.warn("Peer {} stopped answering keepalive — reconnecting", peer);
                    abort();
                },
                interval, MeshKeepalive.timeoutFor(interval), "fw-keepalive");
            keepalive = probe;
            probe.start();
        }

        @Override
        public java.util.concurrent.CompletionStage<?> onClose(
            WebSocket webSocket, int statusCode, String reason) {
            handleDisconnect(statusCode + " " + reason);
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            handleDisconnect(String.valueOf(error));
        }

        private void handleDisconnect(String cause) {
            aborted = true;
            cancelHandshakeTimer();
            MeshKeepalive probe = keepalive;
            if (probe != null) {
                probe.close();
                keepalive = null;
            }
            sessions.remove(this);
            if (connection != null) {
                hub.unregister(connection);
                connection.close();
                LOG.info("Peer connection lost: {} ({})", connection.remoteOrigin(), cause);
            } else {
                // Opened but never handshaked (rejected hello, watchdog abort,
                // protocol violation before the ack): count it as a failed
                // attempt so the next dial parks — resetting only on socket
                // open was what let a permanently-rejected peer dial at full
                // speed forever.
                backoff.incrementAndGet();
                LOG.debug("Peer {} not established: {}", peer, cause);
            }
            if (closed) {
                return; // connector shutdown — no re-dial may outlive it
            }
            if (connection != null && hub.hasRegistered(connection.remoteOrigin())) {
                // The origin is still served by another registered connection
                // (duplicate resolution kept the twin): nothing to dial.
                LOG.debug("Peer {} still served by another connection — no reconnect", peer);
                return;
            }
            scheduleReconnect();
        }

        /**
         * Sends a WebSocket close frame before the socket goes, so the peer
         * reads a shutdown (1001) instead of a connection reset — the
         * difference between "this node is leaving" and "something broke",
         * which decides whether the peer re-dials or waits. Bounded: a
         * shutdown must not wait on a peer that is already gone, and
         * {@link #abort()} stays the fallback.
         */
        private void closeGracefully() {
            aborted = true;
            WebSocket socket = ws;
            if (socket != null) {
                try {
                    socket.sendClose(GOING_AWAY, "shutdown")
                        .get(CLOSE_FRAME_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                } catch (Exception ignored) {
                    // Already gone, or the frame never made it out — abort()
                    // below closes the socket either way.
                }
            }
            abort();
        }

        private void abort() {
            aborted = true;
            cancelHandshakeTimer();
            try {
                WebSocket socket = ws;
                if (socket != null) {
                    socket.abort();
                }
            } catch (Exception ignored) {
                // already dead
            }
            // Teardown is complete here (not deferred to whatever close
            // callback the JDK delivers): clean up and decide on the re-dial
            // synchronously, so a failed session can never be left neither
            // registered nor scheduled. Later onClose/onError callbacks for
            // the same socket hit the same idempotent path.
            handleDisconnect("aborted");
        }

        /** Disarms the handshake watchdog: every terminal path (ack, reject,
         *  disconnect) must cancel it, or the timer later aborts a healthy
         *  session and dials an extra connection. */
        private void cancelHandshakeTimer() {
            ScheduledFuture<?> timer = handshakeTimer;
            if (timer != null) {
                timer.cancel(false);
            }
        }

        private void scheduleReconnect() {
            if (!closed && reconnectScheduled.compareAndSet(false, true)) {
                PeerConnector.this.reconnect(peer);
            }
        }
    }
}
