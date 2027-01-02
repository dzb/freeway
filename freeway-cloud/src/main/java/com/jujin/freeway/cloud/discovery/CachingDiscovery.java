package com.jujin.freeway.cloud.discovery;

import com.jujin.freeway.commons.metrics.Metrics;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A discovery implementation that caches its answers — the normal shape, not a
 * special variant: every production discovery client caches (Eureka 30s,
 * Ribbon 30s, Spring Cloud LoadBalancer 35s; push-based ones like Kubernetes
 * informers need no TTL at all).
 *
 * <p><b>Where it sits.</b> Freshness is a property of the backend, so the cache
 * lives inside the discovery implementation: every consumer — remote calls, the
 * mesh peer source, an application's own {@code @Inject ServiceDiscovery} —
 * gets it without knowing about it, and the seam stays one method. A cached
 * answer is at most the TTL old, which is far inside the registry's own
 * staleness window; the load balancer's rotation is what keeps a stale entry
 * from absorbing more than one attempt.</p>
 *
 * <p><b>Failure policy.</b> A backend that cannot answer is exactly when the
 * last answer is worth most: within a grace window the cached view is served
 * and the failure logged. Beyond it the failure propagates — "the registry is
 * gone" must not be disguised as a stale success forever.</p>
 *
 * <p><b>Policy — who wraps what.</b> Caching is the default capability of a
 * discovery implementation, expressed by the implementation wrapping itself at
 * its own binding; a framework-side wrapper would have to know every
 * implementation's freshness policy:</p>
 *
 * <ul>
 *   <li>an implementation that talks to the network wraps itself —
 *       {@code FleetModule} does it for the fleet, and an adapter such
 *       as Consul does the same in its own module;</li>
 *   <li>static discovery does not wrap: a fixed list has no freshness policy;</li>
 *   <li>a backend whose freshness is pushed (a Kubernetes informer) does not
 *       wrap, or answers {@link Duration#ZERO} from its {@link TtlPolicy}.</li>
 * </ul>
 *
 * <pre>{@code
 * // an adapter binding its own discovery, at the adapter's composition root
 * b.bind(ServiceDiscovery.class)
 *     .to(c -> CachingDiscovery.around(
 *             new ConsulDiscovery(c.get(ConsulClient.class)),
 *             serviceId -> ttlFrom(c, serviceId)))   // TtlPolicy
 *     .primary();
 * }</pre>
 */
public final class CachingDiscovery implements ServiceDiscovery {

    private static final Logger LOG = LoggerFactory.getLogger(CachingDiscovery.class);

    /** Per-service freshness; {@link Duration#ZERO} means "cache nothing". */
    @FunctionalInterface
    public interface TtlPolicy {
        Duration ttlFor(String serviceId);
    }

    /** One cached answer and when it was taken (nanoTime: monotonic). */
    private record Snapshot(List<ServiceInstance> instances, long takenAtNanos) {}

    /** Same bounded-shard policy as the RPC client's per-service state. */
    static final int MAX_CACHED_SERVICES = 1 << 10;
    /** Fixed refresh-lock stripes: no per-service lock map to grow or clean. */
    private static final int REFRESH_LOCK_STRIPES = 256;

    private final ServiceDiscovery delegate;
    private final TtlPolicy ttl;
    private final Metrics metrics;                      // nullable
    private final ConcurrentHashMap<String, Snapshot> byService = new ConcurrentHashMap<>();
    /** Per-service retry gate after a failed refresh; bounded with the cache. */
    private final ConcurrentHashMap<String, Failure> failures = new ConcurrentHashMap<>();

    private record Failure(long retryAtNanos, RuntimeException error) {}
    /** Monitors a TTL expiry so one refresh serves every waiting caller (the
     *  thundering herd a shared cache is supposed to prevent). Striped so the
     *  lock set is fixed rather than growing with the service-id space. */
    private final Object[] refreshLocks = new Object[REFRESH_LOCK_STRIPES];

    /**
     * A discovery whose answers are reused for {@code ttl} — the framework's
     * standard way to make a network-backed discovery cheap. A backend wraps
     * itself once, at its own binding, so every consumer sees the caching view
     * without knowing about it.
     */
    public static CachingDiscovery around(
            ServiceDiscovery delegate, TtlPolicy ttl, Metrics metrics) {
        return new CachingDiscovery(delegate, ttl, metrics);
    }

    /** Same, without metrics. */
    public static CachingDiscovery around(ServiceDiscovery delegate, TtlPolicy ttl) {
        return new CachingDiscovery(delegate, ttl, null);
    }

    CachingDiscovery(ServiceDiscovery delegate, TtlPolicy ttl, Metrics metrics) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.ttl = Objects.requireNonNull(ttl, "ttl");
        this.metrics = metrics;
        for (int i = 0; i < refreshLocks.length; i++) {
            refreshLocks[i] = new Object();
        }
    }

    @Override
    public List<ServiceInstance> instances(String serviceId) {
        Duration freshness = ttl.ttlFor(serviceId);
        if (freshness.isZero()) {
            count("cloud.registry.cache.bypass");
            return delegate.instances(serviceId);
        }

        Snapshot cached = byService.get(serviceId);
        if (cached != null && ageMillis(cached) < freshness.toMillis()) {
            count("cloud.registry.cache.hits");
            return cached.instances;
        }
        Failure recent = failures.get(serviceId);
        if (recent != null && System.nanoTime() < recent.retryAtNanos()) {
            if (cached != null && ageMillis(cached) < graceMillis(freshness)) {
                count("cloud.registry.cache.stale");
                return cached.instances;
            }
            if (cached == null) {
                throw recent.error();
            }
        }

        Object lock = refreshLocks[Math.floorMod(serviceId.hashCode(), refreshLocks.length)];
        synchronized (lock) {
            // Another caller may have refreshed while this one waited.
            Snapshot current = byService.get(serviceId);
            if (current != null && ageMillis(current) < freshness.toMillis()) {
                count("cloud.registry.cache.hits");
                return current.instances;
            }
            Failure throttled = failures.get(serviceId);
            if (throttled != null && System.nanoTime() < throttled.retryAtNanos()) {
                if (current != null && ageMillis(current) < graceMillis(freshness)) {
                    count("cloud.registry.cache.stale");
                    return current.instances;
                }
                if (current == null) {
                    throw throttled.error();
                }
            }
            count("cloud.registry.cache.refreshes");
            try {
                List<ServiceInstance> fresh = List.copyOf(delegate.instances(serviceId));
                failures.remove(serviceId);
                store(serviceId, new Snapshot(fresh, System.nanoTime()));
                return fresh;
            } catch (RuntimeException failed) {
                // Record the failure for every service, not only one with a
                // stale answer: a cold-start outage otherwise makes every
                // caller queue for its own synchronous backend timeout.
                long backoffMillis = Math.max(50L, Math.min(freshness.toMillis(), 1_000L));
                if (failures.size() >= MAX_CACHED_SERVICES
                        && !failures.containsKey(serviceId)) {
                    var iterator = failures.keySet().iterator();
                    if (iterator.hasNext()) {
                        failures.remove(iterator.next());
                    }
                }
                failures.put(serviceId, new Failure(
                    System.nanoTime() + backoffMillis * 1_000_000L, failed));
                Snapshot previous = byService.get(serviceId);
                if (previous != null && ageMillis(previous) < graceMillis(freshness)) {
                    // The last answer is worth most exactly when the backend
                    // cannot answer. One warn per retry window, not per call: the
                    // retry gate keeps a sustained outage from turning every
                    // request into another synchronous backend wait.
                    count("cloud.registry.cache.stale");
                    LOG.warn("Discovery for '{}' failed — serving the {}ms-old answer: {}",
                        serviceId, ageMillis(previous), failed.getMessage());
                    return previous.instances;
                }
                throw failed;
            }
        }
    }

    /** Stores one answer, evicting an arbitrary cached service at the cap. */
    private void store(String serviceId, Snapshot snapshot) {
        if (!byService.containsKey(serviceId) && byService.size() >= MAX_CACHED_SERVICES) {
            var iterator = byService.keySet().iterator();
            if (iterator.hasNext()) {
                byService.remove(iterator.next());
            }
        }
        byService.put(serviceId, snapshot);
    }

    /**
     * How long a stale answer may stand in for a failing backend: ten times the
     * freshness window, floor 30s — the registry's own eviction horizon, so a
     * backend that is coming back is not reported as gone sooner than the
     * registry itself would drop its instances.
     */
    private static long graceMillis(Duration freshness) {
        return Math.max(freshness.toMillis() * 10, 30_000L);
    }

    private static long ageMillis(Snapshot snapshot) {
        return (System.nanoTime() - snapshot.takenAtNanos()) / 1_000_000L;
    }

    private void count(String name) {
        if (metrics != null) {
            metrics.counter(name).increment();
        }
    }
}
