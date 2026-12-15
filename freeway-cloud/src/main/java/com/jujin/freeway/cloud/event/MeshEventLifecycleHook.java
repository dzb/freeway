package com.jujin.freeway.cloud.event;

import com.jujin.freeway.cloud.discovery.ServiceDiscovery;
import com.jujin.freeway.cloud.discovery.ServiceInstance;
import com.jujin.freeway.cloud.event.internal.DiscoveryPeerSource;
import com.jujin.freeway.cloud.identity.HttpServiceDeclaration;
import com.jujin.freeway.cloud.rpc.TransportSecurity;
import com.jujin.freeway.commons.json.JsonCodec;
import com.jujin.freeway.commons.metrics.Metrics;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.MissingBindingException;
import com.jujin.freeway.ioc.OptionalBinding;
import com.jujin.freeway.ioc.RuntimeHook;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import com.jujin.freeway.ioc.symbol.SymbolSpec;

import java.time.Duration;
import java.util.List;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * MeshEventBus lifecycle hook: wires the hub and starts the peer connector.
 * Runs <em>after</em> the HTTP server, because the mesh origin needs the port
 * the node actually serves on; peers that dial during the short window before
 * wiring are closed with 1013 and reconnect on their backoff. The facade and
 * its subscription table exist from composition (see
 * {@link EventMeshModule}) — this hook only sequences what truly needs the
 * running server. Stop releases the connector's threads; the hub keeps no
 * detachable state.
 */
final class MeshEventLifecycleHook implements RuntimeHook {

    private static final Logger LOG = LoggerFactory.getLogger(MeshEventLifecycleHook.class);

    /** The explicit form of the master switch, kept raw so "unset" (blank)
     *  is distinguishable from an explicit {@code false} — the presence rule
     *  applies only to the unset case. */
    /**
     * Presence-driven Boolean, not a hand-rolled string: the key's documented
     * vocabulary is the container Coercer's (true/false, yes/no, on/off, 1/0),
     * and a second parser here made {@code event.enabled=off} — the most
     * natural kill-switch spelling — fail startup.
     */
    private static final SymbolSpec<Boolean> EVENT_ENABLED_EXPLICIT = SymbolSpec.of(
        EventMeshModule.ConfigKeys.EVENT_ENABLED, Boolean.class, null);

    private static final SymbolSpec<String> TOKEN = SymbolSpec.of(
        EventMeshModule.ConfigKeys.EVENT_TOKEN, String.class, "", Function.identity());
    private static final SymbolSpec<List<String>> PEERS =
        SymbolSpec.list(EventMeshModule.ConfigKeys.EVENT_PEERS, List.of());
    private static final SymbolSpec<Long> CONNECT_TIMEOUT_MS =
        SymbolSpec.of(EventMeshModule.ConfigKeys.EVENT_CONNECT_TIMEOUT_MS, Long.class,
            EventMeshModule.ConfigKeys.EVENT_CONNECT_TIMEOUT_MS_DEFAULT, Long::parseLong);
    private static final SymbolSpec<Long> HANDSHAKE_TIMEOUT_MS =
        SymbolSpec.of(EventMeshModule.ConfigKeys.EVENT_HANDSHAKE_TIMEOUT_MS, Long.class,
            EventMeshModule.ConfigKeys.EVENT_HANDSHAKE_TIMEOUT_MS_DEFAULT, Long::parseLong);
    private static final SymbolSpec<Long> BACKOFF_BASE_MS =
        SymbolSpec.of(EventMeshModule.ConfigKeys.EVENT_BACKOFF_BASE_MS, Long.class,
            EventMeshModule.ConfigKeys.EVENT_BACKOFF_BASE_MS_DEFAULT, Long::parseLong);
    private static final SymbolSpec<Long> BACKOFF_MAX_MS =
        SymbolSpec.of(EventMeshModule.ConfigKeys.EVENT_BACKOFF_MAX_MS, Long.class,
            EventMeshModule.ConfigKeys.EVENT_BACKOFF_MAX_MS_DEFAULT, Long::parseLong);
    /** Presence-driven: unset means the mesh is never fed from discovery; a
     *  value is the poll interval in milliseconds. */
    private static final SymbolSpec<Long> EVENT_DISCOVERY_FEED_MS =
        SymbolSpec.of(EventMeshModule.ConfigKeys.EVENT_DISCOVERY_FEED_MS, Long.class, null, Long::parseLong);
    /** Presence-driven: unset leaves keepalive off. */
    private static final SymbolSpec<Long> EVENT_KEEPALIVE_MS =
        SymbolSpec.of(EventMeshModule.ConfigKeys.EVENT_KEEPALIVE_MS, Long.class, null, Long::parseLong);

    private final PeerHub hub;
    private volatile PeerConnector connector;
    private volatile DiscoveryPeerSource peerSource;

    MeshEventLifecycleHook(PeerHub hub) {
        this.hub = hub;
    }

    @Override
    public void start(Container container) {
        var symbols = container.get(SymbolSource.class);
        registerMeshMetrics(container);

        List<String> peers = symbols.resolve(PEERS);
        long keepaliveMs = keepaliveMs(symbols);   // one fact, read once
        boolean discoveryFeed = symbols.resolve(EVENT_DISCOVERY_FEED_MS) != null;
        if (!meshOn(symbols.resolve(EVENT_ENABLED_EXPLICIT), peers, discoveryFeed)) {
            LOG.info("MeshEventBus not wired — dial peers with {}=<host:port,...>, "
                    + "set {}=true, or set {}=<millis> (discovery-fed mesh)",
                EventMeshModule.ConfigKeys.EVENT_PEERS, EventMeshModule.ConfigKeys.EVENT_ENABLED,
                EventMeshModule.ConfigKeys.EVENT_DISCOVERY_FEED_MS);
            return;
        }

        // The mesh presents the identity the registry registers — literally
        // the same resolution, not a second derivation of it. This hook runs
        // after the HTTP server (see EventMeshModule), so host:port are the
        // ones this node actually serves on.
        ServiceInstance self = HttpServiceDeclaration.of(container);
        if (self == null) {
            throw new IllegalStateException(
                "MeshEventBus needs the HTTP module: its mesh endpoint lives on "
                    + "the HTTP server, so the node's identity cannot be derived");
        }
        // Validate the discovery-feed configuration before wiring the hub or
        // starting the connector: a failed startup must not leave a wired hub
        // or a running dialer behind.
        validateDiscoveryFeed(container, symbols);
        try {
            hub.wire(
                new PeerHub.Deps(
                    container.get(MeshEventBus.class),
                    container.get(JsonCodec.class)),
                new PeerHub.Options(
                    self.serviceId(),
                    self.instanceId(),
                    symbols.resolve(TOKEN),
                    keepaliveMs,
                    symbols.resolve(HANDSHAKE_TIMEOUT_MS)));

            // Contributions are resolved lazily at lookup — safe even when the
            // contribution view was built at bind time.
            container.extension(MeshInterceptor.class).all()
                .forEach(hub::addInterceptor);

            // The connector owns an HttpClient; create it only when the mesh is
            // actually enabled so a disabled module stays cheap. The dial scheme
            // is read off the identity resolved above — the same `auto` derivation
            // the registry stores — so a node cannot register https:// and dial
            // ws:// (or the reverse).
            String wsScheme = switch (self.endpoint().scheme()) {
                case "https" -> "wss";
                case "http" -> "ws";
                default -> throw new IllegalStateException(
                    "Unsupported registered scheme: " + self.endpoint().scheme());
            };
            warnIfTokenOverCleartext(wsScheme, hub.token());
            // Outbound TLS material is shared with the RPC client: the mesh is an
            // outbound path too, and a wss:// dial must present the same identity.
            // Resolved optionally — the event module installs without the RPC one.
            TransportSecurity security = OptionalBinding.get(container, TransportSecurity.class);
            connector = new PeerConnector(hub,
                PeerConnector.Options.defaults()
                    .withConnectTimeout(Duration.ofMillis(symbols.resolve(CONNECT_TIMEOUT_MS)))
                    .withScheme(wsScheme)
                    .withHandshakeTimeout(Duration.ofMillis(symbols.resolve(HANDSHAKE_TIMEOUT_MS)))
                    .withBackoff(symbols.resolve(BACKOFF_BASE_MS), symbols.resolve(BACKOFF_MAX_MS))
                    .withSslContext(security == null ? null : security.sslContext())
                    .withKeepalive(keepaliveMs));
            container.get(MeshEventBus.class).installDiscoveredPeersSink(
                connector::replaceDiscoveredPeers);
            connector.start(peers);
            startDiscoveryFeed(container, symbols, self);
        } catch (RuntimeException | Error failure) {
            // This boot is failing, so no runtime will call stop(): release the
            // partially started mesh explicitly instead of leaving a scheduler,
            // dialer or HttpClient behind.
            try {
                if (peerSource != null) {
                    peerSource.close();
                    peerSource = null;
                }
            } catch (RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
            try {
                if (connector != null) {
                    connector.close();
                    connector = null;
                }
            } catch (RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
            try {
                hub.shutdown();
            } catch (RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    /** Validated keepalive interval; 0 when unset (off). Negative fails startup. */
    private static long keepaliveMs(SymbolSource symbols) {
        Long configured = symbols.resolve(EVENT_KEEPALIVE_MS);
        if (configured == null) {
            return 0;
        }
        if (configured <= 0) {
            throw new IllegalArgumentException(EventMeshModule.ConfigKeys.EVENT_KEEPALIVE_MS
                + " must be positive: " + configured);
        }
        return configured;
    }

    /**
     * Publishes the plane's counters as gauges when an observability module is
     * installed. Registered whether or not the mesh is wired: the counters
     * exist from composition, and a series that appears only after the mesh
     * turns on would make a dashboard read "no data" for a node that simply has
     * no peers — the one case where a zero is the answer.
     *
     * <p>Names follow the plane's existing vocabulary ({@code cloud.rpc.*} at
     * {@code ResiliencePolicy}) — the raw name is what an operator searches for
     * and what a replacement backend keys on.</p>
     */
    private void registerMeshMetrics(Container container) {
        Metrics metrics = OptionalBinding.get(container, Metrics.class);
        if (metrics == null) {
            return;
        }
        MeshEventBus bus = container.get(MeshEventBus.class);
        metrics.gauge("cloud.event.published", () -> bus.stats().published());
        metrics.gauge("cloud.event.frames.queued", () -> bus.stats().framesQueued());
        metrics.gauge("cloud.event.frames.dropped", () -> bus.stats().framesDropped());
        metrics.gauge("cloud.event.send.failures", () -> bus.stats().sendFailures());
        metrics.gauge("cloud.event.inbound.delivered", () -> bus.stats().inboundDelivered());
        metrics.gauge("cloud.event.dropped.legacy", () -> bus.stats().droppedLegacy());
        metrics.gauge("cloud.event.dropped.no.subscriber",
            () -> bus.stats().droppedNoSubscriber());
        metrics.gauge("cloud.event.peers", () -> hub.connections().size());
    }

    /**
     * Discovery-fed peers: while the feed interval is set, the bound discovery
     * is polled for instances of this node's own service and the mesh's
     * discovered set is replaced with what it finds — this is how a mesh
     * self-configures once a registry backs it, with no static peer list.
     *
     * <p>Failing loudly, not skipping: a set interval that no discovery can
     * answer is a configuration that can never do what it says, and a silent
     * no-op would leave a mesh that looks self-configuring but never dials.</p>
     */
    private static void validateDiscoveryFeed(Container container, SymbolSource symbols) {
        Long feedMillis = symbols.resolve(EVENT_DISCOVERY_FEED_MS);
        if (feedMillis == null) {
            return;
        }
        if (feedMillis <= 0) {
            throw new IllegalArgumentException(EventMeshModule.ConfigKeys.EVENT_DISCOVERY_FEED_MS
                + " must be positive: " + feedMillis);
        }
        try {
            container.get(ServiceDiscovery.class);
        } catch (MissingBindingException e) {
            throw new IllegalStateException(EventMeshModule.ConfigKeys.EVENT_DISCOVERY_FEED_MS
                + " is set but no ServiceDiscovery is bound — install a discovery module"
                + " (StaticModule, DnsModule, or MemberModule with an adapter) so the"
                + " mesh has a registry to ask", e);
        }
    }

    private void startDiscoveryFeed(Container container, SymbolSource symbols,
                                    ServiceInstance self) {
        Long feedMillis = symbols.resolve(EVENT_DISCOVERY_FEED_MS);
        if (feedMillis == null) {
            return;
        }
        if (feedMillis <= 0) {
            throw new IllegalArgumentException(EventMeshModule.ConfigKeys.EVENT_DISCOVERY_FEED_MS
                + " must be positive: " + feedMillis);
        }
        ServiceDiscovery discovery;
        try {
            discovery = container.get(ServiceDiscovery.class);
        } catch (MissingBindingException e) {
            throw new IllegalStateException(EventMeshModule.ConfigKeys.EVENT_DISCOVERY_FEED_MS
                + " is set but no ServiceDiscovery is bound — install a discovery module"
                + " (StaticModule, DnsModule, or MemberModule with an adapter) so the"
                + " mesh has a registry to ask", e);
        }
        peerSource = new DiscoveryPeerSource(discovery, self.serviceId(), self.instanceId(),
            container.get(MeshEventBus.class)::replaceDiscoveredPeers, feedMillis);
        peerSource.start();
        LOG.info("Mesh peers fed from discovery: service '{}' every {}ms",
            self.serviceId(), feedMillis);
    }

    /**
     * A mesh token authenticates peers, so it must be encrypted in transit to
     * mean anything. Dialing {@code ws://} with one configured is worth a loud
     * startup warning — not a refusal: terminating TLS in a sidecar (a service
     * mesh) is a normal deployment, and the token is then protected by the
     * mesh's own mTLS even though this process speaks cleartext.
     */
    static boolean tokenOverCleartext(String scheme, String token) {
        return token != null && !token.isBlank() && "ws".equalsIgnoreCase(scheme);
    }

    private void warnIfTokenOverCleartext(String scheme, String token) {
        if (tokenOverCleartext(scheme, token)) {
            LOG.warn("Event mesh token configured over cleartext {}:// — the token is only"
                + " protected inside a service mesh or a trusted network; terminate TLS"
                + " (freeway.cloud.member.service-scheme=https for wss://) or remove the token",
                scheme);
        }
    }

    /**
     * Presence-driven activation via {@link SymbolSpec}: an explicit
     * {@code event.enabled} wins — {@code true} turns the mesh on and
     * {@code false} is the kill switch (suppressing even a configured peer
     * list). Unset falls to the presence rule: configured peers imply a
     * mesh. Nothing set leaves the module inert — installing
     * EventMeshModule alone is never a side effect.
     */
    private static boolean meshOn(Boolean enabled, List<String> peers, boolean discoveryFeed) {
        // Presence activates: an explicit switch wins; otherwise static peers
        // or a discovery-feed interval are both a reason to run a mesh.
        return enabled != null ? enabled : (!peers.isEmpty() || discoveryFeed);
    }

    @Override
    public void stop(Container container) {
        // Stop discovery polling first: no new discovered set while the dialer goes down.
        if (peerSource != null) {
            peerSource.close();
            peerSource = null;
        }
        // Release the dialer: the connector's HttpClient and retry threads
        // must not outlive the app.
        if (connector != null) {
            connector.close();
            connector = null;
        }
        hub.shutdown();
    }

}
