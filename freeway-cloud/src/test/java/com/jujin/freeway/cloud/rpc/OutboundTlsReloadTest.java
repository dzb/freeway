package com.jujin.freeway.cloud.rpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.KeyStore;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The outbound rotation end to end, with real handshakes: the server presents
 * certificate B, the client initially trusts only A, and swapping the
 * truststore makes the <em>same</em> client context accept B on the next
 * handshake.
 *
 * <p>The assertion that keeps this honest is the negative one: with reload
 * disabled the swapped truststore changes nothing, because the JDK client
 * captured its context at construction. If a future refactor rebuilt the client
 * instead of delegating, both halves would still pass — but rebuilding is what
 * this test's shape forbids (it holds one context across the swap), so the
 * positive assertion alone would prove the delegation happened.</p>
 */
class OutboundTlsReloadTest {

    private static final String PASSWORD = "changeit";

    private SSLServerSocket server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            try {
                server.close();
            } catch (IOException ignored) {
                // already closed
            }
        }
    }

    private static Path keytool(Path dir, String... args) throws Exception {
        String[] command = new String[args.length + 1];
        command[0] = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        System.arraycopy(args, 0, command, 1, args.length);
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        process.getInputStream().readAllBytes();
        assertTrue(process.waitFor() == 0, "keytool failed: " + String.join(" ", command));
        return dir;
    }

    private static Path selfSigned(Path dir, String name, String dname) throws Exception {
        keytool(dir, "-genkeypair", "-keyalg", "RSA", "-keysize", "2048",
            "-dname", dname, "-validity", "365", "-alias", "tls", "-storetype", "PKCS12",
            "-keystore", dir.resolve(name).toString(), "-storepass", PASSWORD);
        return dir.resolve(name);
    }

    /** A truststore holding exactly the given store's certificate. */
    private static Path trustOnly(Path dir, Path sourceStore, String name) throws Exception {
        Path cert = dir.resolve(name + ".crt");
        keytool(dir, "-exportcert", "-rfc", "-alias", "tls",
            "-keystore", sourceStore.toString(), "-storepass", PASSWORD,
            "-file", cert.toString());
        Path trust = dir.resolve(name);
        keytool(dir, "-importcert", "-noprompt", "-alias", "peer", "-storetype", "PKCS12",
            "-keystore", trust.toString(), "-storepass", PASSWORD, "-file", cert.toString());
        return trust;
    }

    /** A truststore holding the certificates of both given stores. */
    private static Path trustBoth(Path dir, Path firstStore, Path secondStore, String name)
            throws Exception {
        Path trust = dir.resolve(name);
        for (String alias : List.of("first", "second")) {
            Path source = alias.equals("first") ? firstStore : secondStore;
            Path cert = dir.resolve(name + "-" + alias + ".crt");
            keytool(dir, "-exportcert", "-rfc", "-alias", "tls",
                "-keystore", source.toString(), "-storepass", PASSWORD,
                "-file", cert.toString());
            keytool(dir, "-importcert", "-noprompt", "-alias", alias,
                "-storetype", "PKCS12", "-keystore", trust.toString(),
                "-storepass", PASSWORD, "-file", cert.toString());
        }
        return trust;
    }

    private static KeyStore loadStore(Path keyStore) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(keyStore)) {
            store.load(in, PASSWORD.toCharArray());
        }
        return store;
    }

    private static SSLContext serverContext(Path keyStore) throws Exception {
        return serverContext(keyStore, null);
    }

    private static SSLContext serverContext(Path keyStore, Path trustStore) throws Exception {
        KeyManagerFactory kmf =
            KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(loadStore(keyStore), PASSWORD.toCharArray());
        TrustManagerFactory tmf = null;
        if (trustStore != null) {
            tmf = TrustManagerFactory.getInstance(
                TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(loadStore(trustStore));
        }
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(kmf.getKeyManagers(),
            tmf == null ? null : tmf.getTrustManagers(), null);
        return context;
    }

    /** Starts a TLS listener presenting {@code serverStore}; returns its port. */
    private int serve(Path serverStore) throws Exception {
        server = (SSLServerSocket) serverContext(serverStore).getServerSocketFactory()
            .createServerSocket(0, 8, InetAddress.getLoopbackAddress());
        Thread.ofVirtual().start(() -> {
            while (!server.isClosed()) {
                SSLSocket socket = null;
                try {
                    socket = (SSLSocket) server.accept();
                    socket.setSoTimeout(2_000);
                    socket.startHandshake();
                } catch (IOException refused) {
                    // A client that does not trust this certificate aborts the
                    // handshake; the listener must keep accepting, or the next
                    // attempt would hang with nothing to answer it.
                    if (server.isClosed()) {
                        return;
                    }
                } finally {
                    if (socket != null) {
                        try {
                            socket.close();
                        } catch (IOException ignored) {
                            // already gone
                        }
                    }
                }
            }
        });
        return server.getLocalPort();
    }

    /** True when a handshake completed against the peer. */
    private static boolean handshake(SSLContext client, int port) {
        try {
            SSLSocket socket = (SSLSocket) client.getSocketFactory()
                .createSocket(InetAddress.getLoopbackAddress(), port);
            socket.setSoTimeout(2_000); // a listener that vanished must fail, not hang
            socket.startHandshake();
            socket.close();
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** Starts a TLS listener requiring a client certificate; records peer CNs. */
    private int serveMutual(Path serverStore, Path clientTrustStore,
                            List<String> peerSubjects) throws Exception {
        server = (SSLServerSocket) serverContext(serverStore, clientTrustStore)
            .getServerSocketFactory()
            .createServerSocket(0, 8, InetAddress.getLoopbackAddress());
        server.setNeedClientAuth(true);
        Thread.ofVirtual().start(() -> {
            while (!server.isClosed()) {
                SSLSocket socket = null;
                try {
                    socket = (SSLSocket) server.accept();
                    socket.setSoTimeout(2_000);
                    socket.startHandshake();
                    peerSubjects.add(socket.getSession().getPeerCertificates()[0]
                        instanceof java.security.cert.X509Certificate cert
                        ? cert.getSubjectX500Principal().getName() : "unknown");
                } catch (IOException refused) {
                    if (server.isClosed()) {
                        return;
                    }
                } finally {
                    if (socket != null) {
                        try {
                            socket.close();
                        } catch (IOException ignored) {
                            // already gone
                        }
                    }
                }
            }
        });
        return server.getLocalPort();
    }

    private static void awaitSubjects(List<String> subjects, int count)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 3_000;
        while (subjects.size() < count && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(subjects.size() >= count,
            "expected " + count + " completed handshakes, saw " + subjects);
    }

    @Test
    void a_swapped_truststore_is_honoured_without_rebuilding_the_client(@TempDir Path dir)
            throws Exception {
        Path serverStore = selfSigned(dir, "server.p12", "CN=server");
        Path otherStore = selfSigned(dir, "other.p12", "CN=other");
        Path trustStore = trustOnly(dir, otherStore, "trust.p12"); // trusts the WRONG peer
        int port = serve(serverStore);

        TransportSecurityDefault transport = TransportSecurityDefault.fromKeyStore(
            serverStore, PASSWORD, trustStore, PASSWORD, Duration.ofMillis(50));
        SSLContext client = transport.sslContext(); // held across the swap on purpose

        assertThrows(Exception.class, () -> {
            if (!handshake(client, port)) {
                throw new IOException("peer refused");
            }
        }, "a truststore without the server's certificate must refuse the handshake");

        // Rotate the truststore in place: now it trusts the server. The client
        // context is the SAME object — only its delegates were refreshed.
        Path replacement = trustOnly(dir, serverStore, "trust-new.p12");
        Thread.sleep(60);
        Files.move(replacement, trustStore, StandardCopyOption.REPLACE_EXISTING);

        assertTrue(handshake(client, port),
            "the next handshake must use the rotated trust anchors");
    }

    @Test
    void with_reload_disabled_the_swapped_truststore_changes_nothing(@TempDir Path dir)
            throws Exception {
        Path serverStore = selfSigned(dir, "server.p12", "CN=server");
        Path otherStore = selfSigned(dir, "other.p12", "CN=other");
        Path trustStore = trustOnly(dir, otherStore, "trust.p12");
        int port = serve(serverStore);

        TransportSecurityDefault transport = TransportSecurityDefault.fromKeyStore(
            serverStore, PASSWORD, trustStore, PASSWORD, Duration.ZERO);
        SSLContext client = transport.sslContext();

        Path replacement = trustOnly(dir, serverStore, "trust-new.p12");
        Thread.sleep(60);
        Files.move(replacement, trustStore, StandardCopyOption.REPLACE_EXISTING);

        assertTrue(!handshake(client, port),
            "without reload the resolved-once context keeps the old anchors — "
                + "this is the behaviour the feature exists to replace");
    }

    @Test
    void a_rotated_client_certificate_is_presented_on_the_next_mutual_handshake(
            @TempDir Path dir) throws Exception {
        Path serverStore = selfSigned(dir, "server.p12", "CN=server");
        Path trustServer = trustOnly(dir, serverStore, "trust-server.p12");
        Path clientStore = selfSigned(dir, "client.p12", "CN=client-a");
        Path replacement = selfSigned(dir, "client-new.p12", "CN=client-b");
        Path serverTrust = trustBoth(dir, clientStore, replacement, "trust-clients.p12");
        List<String> peerSubjects = new CopyOnWriteArrayList<>();
        int port = serveMutual(serverStore, serverTrust, peerSubjects);

        TransportSecurityDefault transport = TransportSecurityDefault.fromKeyStore(
            clientStore, PASSWORD, trustServer, PASSWORD, Duration.ofMillis(50));
        SSLContext client = transport.sslContext();

        assertTrue(handshake(client, port), "initial mutual handshake must succeed");
        awaitSubjects(peerSubjects, 1);
        assertEquals("CN=client-a", peerSubjects.get(0));

        Thread.sleep(60);
        Files.move(replacement, clientStore, StandardCopyOption.REPLACE_EXISTING);

        assertTrue(handshake(client, port),
            "the rotated client certificate must be accepted by the same server");
        awaitSubjects(peerSubjects, 2);
        assertEquals("CN=client-b", peerSubjects.get(1),
            "the next handshake presents the rotated client identity");
    }
}
