package com.jujin.freeway.cloud.event.internal;

import com.jujin.freeway.cloud.discovery.ServiceDiscovery;
import com.jujin.freeway.cloud.discovery.ServiceInstance;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Supplies the mesh's discovered peer set from the bound {@link ServiceDiscovery}:
 * on every tick it asks for the instances of this node's own service and hands
 * the whole answer — this node excluded — to
 * {@code MeshEventBus#replaceDiscoveredPeers}.
 *
 * <p>The bus's snapshot semantics are what make a poll loop safe: an instance
 * that left discovery stops being dialed on the next tick, and a tick that
 * fails (a discovery outage) changes nothing — the mesh keeps its previous set
 * rather than reading one failed lookup as "every peer left". Static
 * {@code event.peers} are untouched: the two sources are unioned on the
 * connector side, so an empty answer here never cancels a static list.</p>
 *
 * <p>A peer is the {@code host:port} of the registered endpoint; the dial
 * scheme stays the connector's, which derives it from this node's own
 * identity — a node cannot be fed an address it would dial on the wrong
 * scheme.</p>
 */
public final class DiscoveryPeerSource implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(DiscoveryPeerSource.class);

    private final ServiceDiscovery discovery;
    private final String serviceId;
    private final String selfInstanceId;
    private final Consumer<List<String>> sink;
    private final long intervalMillis;
    private volatile ScheduledExecutorService scheduler;

    public DiscoveryPeerSource(ServiceDiscovery discovery, String serviceId, String selfInstanceId,
                        Consumer<List<String>> sink, long intervalMillis) {
        this.discovery = Objects.requireNonNull(discovery, "discovery");
        this.serviceId = Objects.requireNonNull(serviceId, "serviceId");
        this.selfInstanceId = Objects.requireNonNull(selfInstanceId, "selfInstanceId");
        this.sink = Objects.requireNonNull(sink, "sink");
        if (intervalMillis <= 0) {
            throw new IllegalArgumentException("intervalMillis must be positive: " + intervalMillis);
        }
        this.intervalMillis = intervalMillis;
    }

    /** Polls once, immediately, then on every tick until {@link #close()}. */
    public void start() {
        scheduler = Executors.newSingleThreadScheduledExecutor(
            Thread.ofVirtual().name("cloud-event-peer-source-", 0).factory());
        scheduler.scheduleWithFixedDelay(this::pollOnce, 0, intervalMillis, TimeUnit.MILLISECONDS);
    }

    /** One poll: discovery's answer, this node excluded, as one whole snapshot. */
    public void pollOnce() {
        List<ServiceInstance> found;
        try {
            found = discovery.instances(serviceId);
        } catch (RuntimeException e) {
            LOG.warn("Mesh peer poll skipped — discovery lookup for '{}' failed: {}",
                serviceId, String.valueOf(e.getMessage()));
            return;
        }
        Set<String> peers = new LinkedHashSet<>();
        for (ServiceInstance instance : found) {
            if (selfInstanceId.equals(instance.instanceId())) {
                continue; // dialing ourselves would only be closed at the hello
            }
            String host = instance.endpoint().host();
            if (host.startsWith("[") && host.endsWith("]")) {
                host = host.substring(1, host.length() - 1);
            }
            // PeerAddress.parse reads a bare multi-colon value as an IPv6
            // host with no port; without brackets an IPv6 endpoint is
            // dialled on port 80 forever.
            String peerHost = host.indexOf(':') >= 0 ? "[" + host + "]" : host;
            String address = peerHost + ":" + instance.endpoint().port();
            try {
                PeerAddress parsed = PeerAddress.parse(address);
                parsed.toUri("ws"); // validate the host as a URI authority too
                peers.add(parsed.toString());
            } catch (RuntimeException invalid) {
                // One malformed entry must not kill the whole poll (or the
                // scheduled task): skip it and keep the rest of the answer.
                LOG.warn("Skipping invalid discovered peer '{}' for service '{}': {}",
                    address, serviceId, invalid.getMessage());
            }
        }
        try {
            sink.accept(List.copyOf(peers));
        } catch (RuntimeException failed) {
            // The sink (the connector) parses the snapshot too; a rejection
            // must be logged, not allowed to terminate the periodic task.
            LOG.warn("Mesh peer poll skipped — connector rejected the discovered set for '{}': {}",
                serviceId, String.valueOf(failed.getMessage()));
            return;
        }
        LOG.debug("Mesh peer poll: service '{}' → {} discovered peer(s)", serviceId, peers.size());
    }

    @Override
    public void close() {
        ScheduledExecutorService s = scheduler;
        if (s != null) {
            s.shutdownNow();
            scheduler = null;
        }
    }
}
