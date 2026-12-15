package com.jujin.freeway.http.engine;

import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.jujin.freeway.http.HttpServerHandle;

/**
 * Lifecycle handle for the built-in HTTP engine.
 */
final class HttpServerHandleImpl implements HttpServerHandle {

    private static final Logger LOG = LoggerFactory.getLogger(HttpServerHandleImpl.class);

    private final ServerSocket serverSocket;
    private final Thread acceptor;
    private final SslReloader sslReloader;
    private final Duration shutdownGrace;
    private final AtomicBoolean finished;
    private final ConnectionTracker tracker;
    private final String host;
    private final int port;

    public HttpServerHandleImpl(ServerSocket serverSocket, Thread acceptor,
                 SslReloader sslReloader,
                 Duration shutdownGrace, AtomicBoolean finished,
                 ConnectionTracker tracker,
                 String host, int port) {
        this.serverSocket = serverSocket;
        this.acceptor = acceptor;
        this.sslReloader = sslReloader;
        this.shutdownGrace = shutdownGrace;
        this.finished = finished;
        this.tracker = tracker;
        this.host = host;
        this.port = port;
    }

    @Override
    public String host() { return host; }

    @Override
    public int port() { return port; }

    @Override
    public void close() {
        finished.set(true);
        tracker.beginShutdown();
        // Stop watching certificate material before draining: no reload may
        // land mid-shutdown. Nullable — plain-HTTP wiring has none.
        if (sslReloader != null) sslReloader.close();
        try { serverSocket.close(); } catch (IOException ignored) {}
        // Announce shutdown to HTTP/2 peers (GOAWAY) before the grace window
        // so they stop opening new streams and can retry elsewhere.
        tracker.preCloseAll();
        try { acceptor.join(1000); } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        // Grace window: let in-flight requests finish; sessions close their
        // connection as soon as they observe isStopping(). Idle keep-alive,
        // WebSocket and drained HTTP/2 connections are closed immediately so
        // they cannot hold shutdown open for a full read timeout.
        tracker.closeIdle();
        long graceMillis = shutdownGrace.toMillis();
        if (graceMillis > 0 && tracker.activeCount() > 0) {
            long deadline = System.currentTimeMillis() + graceMillis;
            while (tracker.activeCount() > 0 && System.currentTimeMillis() < deadline) {
                tracker.closeIdle();
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        tracker.closeAll();
        LOG.info("Freeway HTTP engine stopped");
    }
}
