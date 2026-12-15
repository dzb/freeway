package com.jujin.freeway.cloud.rpc.internal;

import com.jujin.freeway.commons.security.TlsStores;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The outbound TLS key material as a <em>rotating</em> fact: the files behind
 * it change, the {@link javax.net.ssl.SSLContext} does not.
 *
 * <p>This is what makes hot rotation possible at all: the JDK's
 * {@code HttpClient} captures its {@code SSLContext} when it is built, so a new
 * context would mean a new client — and a new client means re-opening the pool
 * and the in-flight settlement of the RPC client and the mesh dialer. Keeping
 * the context and swapping what it delegates to is the one shape that rotates
 * without that. The inbound side (the engine's {@code SslReloader}) can afford
 * the other shape because it owns the accept loop and reads the context per
 * handshake; outbound cannot.</p>
 *
 * <p>Refresh is <b>lazy and throttled</b> (default one second, like the secret
 * store's file checks): the material is re-read when a handshake asks for it and
 * the interval has elapsed, so there is no background thread and a process with
 * no traffic pays nothing. A file that cannot be read — dropped, half-written,
 * mid-replace — keeps the previous material and logs, the same rule the secret
 * store follows: a rotation in progress must not take the process down.</p>
 */
public final class RotatingTlsMaterial {

    private static final Logger LOG = LoggerFactory.getLogger(RotatingTlsMaterial.class);

    /** One consistent read of both files: the managers a handshake may use. */
    public record Material(KeyManager[] keyManagers, TrustManager[] trustManagers, String stamp) {}

    /**
     * A published material generation. Generations keep a short bounded
     * history so callbacks belonging to one handshake resolve against the same
     * key/trust manager pair even if a rotation lands between callbacks.
     */
    record Publication(long generation, Material material) {}

    private static final int RETAINED_GENERATIONS = 16;

    private final Path keyStorePath;
    private final String keyStorePassword;
    private final Path trustStorePath;      // nullable: JDK default anchors
    private final String trustStorePassword;
    private final long intervalNanos;
    private final Object refreshLock = new Object();
    private final ConcurrentHashMap<Long, Material> recentGenerations =
        new ConcurrentHashMap<>();
    /** Per-handshake generation, weakly keyed by the SSLSocket/SSLEngine. */
    private final Map<Object, Long> handshakeGenerations =
        Collections.synchronizedMap(new WeakHashMap<>());

    private volatile Publication publication;
    private volatile long lastCheckNanos;

    public RotatingTlsMaterial(Path keyStorePath, String keyStorePassword,
                        Path trustStorePath, String trustStorePassword,
                        Duration reloadInterval) {
        this.keyStorePath = keyStorePath;
        this.keyStorePassword = keyStorePassword;
        this.trustStorePath = trustStorePath;
        this.trustStorePassword = trustStorePassword;
        if (reloadInterval != null && reloadInterval.isNegative()) {
            throw new IllegalArgumentException(
                "TLS reload interval must not be negative: " + reloadInterval);
        }
        this.intervalNanos = reloadInterval == null ? 0 : reloadInterval.toNanos();
        // Load once eagerly so a misconfigured path fails at startup, not at the
        // first call — the same fail-fast the static path has.
        try {
            Material initial = load();
            this.publication = new Publication(1L, initial);
            this.recentGenerations.put(1L, initial);
        } catch (GeneralSecurityException | IOException e) {
            throw new IllegalArgumentException(
                "Failed to build TLS context from " + keyStorePath, e);
        }
    }

    /** True when rotation is configured (a zero interval keeps the static path). */
    public boolean rotating() {
        return intervalNanos > 0;
    }

    /** The current material, refreshed at most once per interval. */
    public Material current() {
        return currentPublication().material();
    }

    /** The current material together with the generation it was published as. */
    Publication currentPublication() {
        Publication snapshot = publication;
        if (intervalNanos <= 0) {
            return snapshot;
        }
        long now = System.nanoTime();
        if (now - lastCheckNanos < intervalNanos) {
            return snapshot;
        }
        synchronized (refreshLock) {
            // Another handshake may have refreshed while this one waited.
            if (System.nanoTime() - lastCheckNanos < intervalNanos) {
                return publication;
            }
            lastCheckNanos = System.nanoTime();
            try {
                String stamp = stamp();
                if (!stamp.equals(publication.material().stamp())) {
                    publish(load());
                    LOG.info("Outbound TLS material reloaded from {}", keyStorePath);
                }
            } catch (GeneralSecurityException | IOException e) {
                // Mid-replace, unreadable, or malformed: keep serving with the
                // material that worked, and try again next interval.
                LOG.warn("Outbound TLS reload skipped, keeping the previous material: {}",
                    e.getMessage());
            }
            return publication;
        }
    }

    /**
     * The material for one handshake, pinned on first use keyed by the
     * SSLSocket/SSLEngine so the key manager and trust manager callbacks of
     * that handshake agree on one generation. A null connection (no handshake
     * context) falls back to the current generation.
     */
    Publication publicationForHandshake(Object connection) {
        if (connection == null) {
            return currentPublication();
        }
        Long pinned;
        synchronized (handshakeGenerations) {
            pinned = handshakeGenerations.get(connection);
        }
        if (pinned != null) {
            Material retained = recentGenerations.get(pinned);
            if (retained != null) {
                return new Publication(pinned, retained);
            }
        }
        Publication fresh = currentPublication();
        synchronized (handshakeGenerations) {
            Long raced = handshakeGenerations.get(connection);
            if (raced != null) {
                Material retained = recentGenerations.get(raced);
                if (retained != null) {
                    return new Publication(raced, retained);
                }
            }
            handshakeGenerations.put(connection, fresh.generation());
        }
        return fresh;
    }

    /** The material of a retained generation, or the current one if evicted. */
    Material materialForGeneration(long generation) {
        if (generation <= 0) {
            return current();
        }
        Material retained = recentGenerations.get(generation);
        return retained != null ? retained : current();
    }

    private void publish(Material fresh) {
        long generation = publication.generation() + 1;
        recentGenerations.put(generation, fresh);
        publication = new Publication(generation, fresh);
        while (recentGenerations.size() > RETAINED_GENERATIONS) {
            long oldest = Long.MAX_VALUE;
            for (Long candidate : recentGenerations.keySet()) {
                if (candidate != generation && candidate < oldest) {
                    oldest = candidate;
                }
            }
            if (oldest == Long.MAX_VALUE) {
                break;
            }
            recentGenerations.remove(oldest);
        }
    }

    /**
     * File identity, not content: size plus modification time is what a rotation
     * changes (an atomic replace always does, which is also how these files are
     * written in practice). Reading both files' bytes every second would make a
     * cheap check expensive.
     */
    private String stamp() throws IOException {
        StringBuilder stamp = new StringBuilder();
        stamp.append(stampOf(keyStorePath)).append('|');
        stamp.append(trustStorePath == null ? "jdk-default" : stampOf(trustStorePath));
        return stamp.toString();
    }

    private static String stampOf(Path path) throws IOException {
        FileTime modified = Files.getLastModifiedTime(path);
        // Nanosecond precision where the filesystem has it: a millisecond stamp
        // cannot see two writes inside the same millisecond, and a coarse
        // timestamp would miss a rotation that happened between two checks.
        return Files.size(path) + "@" + modified.to(TimeUnit.NANOSECONDS);
    }

    private Material load() throws GeneralSecurityException, IOException {
        for (int attempt = 0; attempt < 2; attempt++) {
            // Stamp before reading and verify it still matches after: a rotation
            // that lands mid-read must not publish old managers under the new
            // file's stamp (which would suppress all later reloads).
            String before = stamp();
            KeyStore keyStore = TlsStores.load(keyStorePath, keyStorePassword);
            KeyManagerFactory kmf =
                KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(keyStore, TlsStores.passwordChars(keyStorePassword));

            TrustManagerFactory tmf =
                TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            if (trustStorePath != null) {
                tmf.init(TlsStores.load(trustStorePath, trustStorePassword));
            } else {
                tmf.init((KeyStore) null); // JDK default trust anchors
            }
            String after = stamp();
            if (before.equals(after)) {
                return new Material(
                    kmf.getKeyManagers(), tmf.getTrustManagers(), before);
            }
        }
        throw new IOException("TLS material changed while loading: " + keyStorePath);
    }

    /** Convenience for the managers: the first delegate of the wanted family. */
    static <T> T firstOf(Object[] candidates, Class<T> type) {
        for (Object candidate : List.of(candidates)) {
            if (type.isInstance(candidate)) {
                return type.cast(candidate);
            }
        }
        return null;
    }
}
