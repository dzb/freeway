package com.jujin.freeway.http;

import java.io.InputStream;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.SSLSession;

import org.junit.jupiter.api.Test;

import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.commons.json.JsonCodecDefault;
import com.jujin.freeway.http.engine.FreewayHttpEngine;
import com.jujin.freeway.http.filter.CorsFilter;
import com.jujin.freeway.http.filter.HealthFilter;
import com.jujin.freeway.http.filter.HttpFilter;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.http.sse.SseEmitter;
import com.jujin.freeway.http.staticfile.StaticResourceMount;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The standalone shape: a {@link HttpServer} built with no container, no module
 * and no config file — nothing from {@code freeway-ioc} or {@code freeway-boot}
 * appears in this file. What it must not be is a second set of assembly rules:
 * it goes through {@link HttpServer#create}, the one derivation {@link HttpModule}
 * also calls, so the framework's error mapping and the precedence of an
 * application's own mapper hold on both paths.
 */
class HttpServerStandaloneTest {

    private static final HttpClient CLIENT = HttpClient.newHttpClient();

    private static FreewayHttpEngine engine() {
        return new FreewayHttpEngine(
            FreewayHttpEngine.Deps.defaults(new JsonCodecDefault(), new CoercerDefault()),
            FreewayHttpEngine.Options.defaults());
    }

    private static HttpServerConfig loopback() {
        return HttpServerConfig.defaults().withHost("127.0.0.1").withPort(0)
            .withShutdownGrace(Duration.ofSeconds(1));
    }

    private static HttpResponse<String> get(int port, String path) throws Exception {
        return CLIENT.send(HttpRequest.newBuilder()
            .uri(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
            HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> post(int port, String path, String body)
            throws Exception {
        return CLIENT.send(HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path))
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
            HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void assemblesAndServesWithoutAContainer() throws Exception {
        var server = HttpServer.create(engine(), loopback(),
            HttpPipeline.of(
                Route.get("/ping", ctx -> ctx.sendText(200, "pong")),
                Route.post("/boom", ctx -> {
                    ctx.setMaxBodySize(4);
                    ctx.body();
                    ctx.sendText(200, "unexpected");
                })));
        assertFalse(server.isSecure(), "an engine with no SSLContext serves plain HTTP");
        server.start();
        try {
            assertTrue(server.isRunning());
            assertEquals("pong", get(server.port(), "/ping").body());
            assertEquals(404, get(server.port(), "/absent").statusCode());
            // Known path, wrong method: 405 carrying Allow (RFC 9110), not 404.
            HttpResponse<String> wrongMethod =
                post(server.port(), "/ping", "hi");
            assertEquals(405, wrongMethod.statusCode());
            assertEquals("GET, HEAD", wrongMethod.headers().firstValue("Allow").orElse(null));
            assertEquals(413, post(server.port(), "/boom", "far too large").statusCode(),
                "the framework's own mapping answers on the standalone path as well");
        } finally {
            server.stop();
        }
    }

    @Test
    void missingFileBecomes500InsteadOfAnEmptyResponse() throws Exception {
        var server = HttpServer.create(engine(), loopback(),
            HttpPipeline.of(Route.get("/missing-file",
                ctx -> ctx.file(Path.of(
                    "/definitely/missing/freeway-standalone"), 0, 10))));
        server.start();
        try {
            assertEquals(500, get(server.port(), "/missing-file").statusCode(),
                "a file-open failure before commit must still become a 500");
        } finally {
            server.stop();
        }
    }

    @Test
    void applicationMapperOutranksTheBuiltInOneOnBothPaths() throws Exception {
        var server = HttpServer.create(engine(), loopback(),
            HttpPipeline.of(Route.post("/boom", ctx -> {
                    ctx.setMaxBodySize(4);
                    ctx.body();
                    ctx.sendText(200, "unexpected");
                }))
                .withErrorMappers(ex -> java.util.Optional.of(
                    ErrorResponse.of(418, "teapot", "application mapper"))));
        server.start();
        try {
            assertTrue(post(server.port(), "/boom", "too large").body().contains("application mapper"),
                "an added mapper is consulted before the framework's wherever the server came"
                    + " from — the rule sits in the one derivation, not in how parts were read");
        } finally {
            server.stop();
        }
    }

    @Test
    void partsAddedThroughTheWithersAllReachTheServer() throws Exception {
        var seen = new AtomicInteger();
        HttpFilter counting = (ctx, next) -> {
            seen.incrementAndGet();
            next.handle(ctx);
        };
        var server = HttpServer.create(engine(), loopback(),
            HttpPipeline.of(Route.get("/ping", ctx -> ctx.sendText(200, "pong")))
                .withCors(CorsFilter.defaults().withEnabled(false))
                .withHealth(HealthFilter.defaults().withPath("/alive"))
                .withFilter(counting));
        server.start();
        try {
            assertEquals(200, get(server.port(), "/alive").statusCode(),
                "the health policy moved to /alive must answer there");
            assertEquals(404, get(server.port(), "/healthz").statusCode(),
                "and no longer at the default path");
            assertEquals("pong", get(server.port(), "/ping").body());
            assertEquals(2, seen.get(),
                "the added filter ran for /ping and for the /healthz 404, and not for /alive: "
                    + "the health filter sits outside it (order -50) and answers there without "
                    + "continuing the chain");
        } finally {
            server.stop();
        }
    }

    @Test
    void vanishingStaticAssetAfterProbeFallsThroughToRoute() throws Exception {
        var loader = new VanishingResourceClassLoader("assets/app.js");
        var original = Thread.currentThread().getContextClassLoader();
        StaticResourceMount mount;
        Thread.currentThread().setContextClassLoader(loader);
        try {
            mount = StaticResourceMount.classpath("/assets", "assets")
                .withRouteFallback(true);
        } finally {
            Thread.currentThread().setContextClassLoader(original);
        }

        var capturing = new CapturingEngine();
        var server = HttpServer.create(capturing, loopback(),
            HttpPipeline.of(Route.get("/assets/app.js",
                ctx -> ctx.sendText(200, "route")))
                .withStaticFiles(mount));
        server.start();
        try {
            var ctx = new TestExchange("GET", "/assets/app.js");
            capturing.handler.handle(ctx);

            assertEquals(200, ctx.status());
            assertEquals("route", ctx.responseBody(),
                "a serve() miss after hasResource() must continue to the route chain");
        } finally {
            server.stop();
        }
    }

    @Test
    void handlerReturningWithoutResponseStillCommitsEmpty200() throws Exception {
        var capturing = new CapturingEngine();
        var server = HttpServer.create(capturing, loopback(),
            HttpPipeline.of(Route.get("/empty", ctx -> { })));
        server.start();
        try {
            var ctx = new TestExchange("GET", "/empty");
            capturing.handler.handle(ctx);

            assertEquals(200, ctx.status());
            assertTrue(ctx.isCommitted(),
                "a handler that never attempted a response still gets the empty 200 fallback");
            assertEquals(0, ctx.responseBodyBytes().length);
        } finally {
            server.stop();
        }
    }

    @Test
    void failedResponseAttemptIsNotReplacedByEmpty200() throws Exception {
        var capturing = new CapturingEngine();
        var server = HttpServer.create(capturing, loopback(),
            HttpPipeline.of(Route.get("/fail", ctx -> ctx.sendText(200, "ok"))));
        server.start();
        try {
            var transport = new FailingTransport(2);
            var ctx = new HttpExchangeSupport(transport,
                new JsonCodecDefault(), new CoercerDefault(),
                HttpServerConfig.DEFAULT_MAX_BODY_SIZE,
                HttpServerConfig.CompressionConfig.DEFAULT, null);
            capturing.handler.handle(ctx);

            assertEquals(2, transport.writeAttempts,
                "the handler response and its 500 fallback both failed; no third empty 200 may be attempted");
            assertFalse(transport.isCommitted());
            assertEquals(500, ctx.status(),
                "an uncommitted failed exchange must be reported as a failure, not 200");
        } finally {
            server.stop();
        }
    }

    @Test
    void failedHandlerResponseStillAllowsTheMappedErrorToCommit() throws Exception {
        var capturing = new CapturingEngine();
        var server = HttpServer.create(capturing, loopback(),
            HttpPipeline.of(Route.get("/fail", ctx -> ctx.sendText(200, "ok"))));
        server.start();
        try {
            var transport = new FailingTransport(1);
            var ctx = new HttpExchangeSupport(transport,
                new JsonCodecDefault(), new CoercerDefault(),
                HttpServerConfig.DEFAULT_MAX_BODY_SIZE,
                HttpServerConfig.CompressionConfig.DEFAULT, null);
            capturing.handler.handle(ctx);

            assertEquals(2, transport.writeAttempts);
            assertTrue(transport.isCommitted(), "the error fallback must be allowed to commit");
            assertEquals(500, ctx.status());
        } finally {
            server.stop();
        }
    }

    /** Captures the compiled exchange handler so dispatch can be driven without a socket. */
    private static final class CapturingEngine implements HttpEngine {
        ExchangeHandler handler;

        @Override
        public HttpServerHandle start(HttpServerConfig config, ExchangeHandler handler) {
            this.handler = handler;
            return new HttpServerHandle() {
                @Override public String host() { return "127.0.0.1"; }
                @Override public int port() { return 1; }
                @Override public void close() {}
            };
        }

        @Override
        public boolean isSecure() {
            return false;
        }
    }

    /** A transport whose first writes fail before commit, then accepts a head. */
    private static final class FailingTransport implements HttpTransport {
        private int failuresRemaining;
        private boolean committed;
        int writeAttempts;

        FailingTransport(int failures) {
            this.failuresRemaining = failures;
        }

        @Override public String method() { return "GET"; }
        @Override public String path() { return "/fail"; }
        @Override public Map<String, List<String>> queryParams() { return Map.of(); }
        @Override public Map<String, List<String>> headers() { return Map.of(); }
        @Override public InputStream framedBodyStream() { return InputStream.nullInputStream(); }
        @Override public boolean isSecure() { return false; }
        @Override public SSLSession sslSession() { return null; }
        @Override public String remoteAddress() { return ""; }
        @Override public boolean isCommitted() { return committed; }

        @Override
        public void writeResponse(ResponsePlan plan) throws java.io.IOException {
            writeAttempts++;
            if (failuresRemaining > 0) {
                failuresRemaining--;
                throw new java.io.IOException("simulated write failure");
            }
            committed = true;
        }

        @Override
        public SseEmitter openSse(ResponseHead head) throws java.io.IOException {
            throw new java.io.IOException("not used");
        }
    }

    /** A classpath resource that disappears after its metadata probe. */
    private static final class VanishingResourceClassLoader extends ClassLoader {
        private final String resourceName;
        private final AtomicInteger calls = new AtomicInteger();

        VanishingResourceClassLoader(String resourceName) {
            this.resourceName = resourceName;
        }

        @Override
        @SuppressWarnings("deprecation")
        public URL getResource(String name) {
            if (!resourceName.equals(name) || calls.getAndIncrement() != 0) {
                return null;
            }
            try {
                return new URL(null, "memory:/" + name, new URLStreamHandler() {
                    @Override
                    protected URLConnection openConnection(URL url) {
                        return new URLConnection(url) {
                            @Override public void connect() {}
                            @Override public long getContentLengthLong() { return 5; }
                            @Override public long getLastModified() { return 0; }
                            @Override public InputStream getInputStream() {
                                return InputStream.nullInputStream();
                            }
                        };
                    }
                });
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
