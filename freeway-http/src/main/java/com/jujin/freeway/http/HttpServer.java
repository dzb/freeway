package com.jujin.freeway.http;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.jujin.freeway.http.event.HttpErrorEvent;
import com.jujin.freeway.http.event.HttpExchangeEvent;
import com.jujin.freeway.http.event.HttpServerStartedEvent;
import com.jujin.freeway.http.filter.CorsFilter;
import com.jujin.freeway.http.filter.ErrorMapper;
import com.jujin.freeway.http.filter.HttpFilter;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.http.route.RouteIndex;
import com.jujin.freeway.http.staticfile.StaticResourceMount;
import com.jujin.freeway.http.websocket.WebSocketIndex;
import com.jujin.freeway.http.websocket.WebSocketMatch;

/**
 * Orchestrates HTTP request handling: filter chain, route dispatch, static
 * files, WebSocket upgrades, error mapping, and event publishing.
 */
public final class HttpServer implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(HttpServer.class);
    static final Consumer<Object> NOOP_SINK = event -> {};

    private final RouteIndex routes;
    private final WebSocketIndex webSocketIndex;
    private final CorsFilter corsFilter;
    private final List<StaticResourceMount> staticMounts;
    private final List<HttpFilter> filters;
    private final List<ErrorMapper> errorMappers;
    private final HttpEngine engine;
    private final HttpServerConfig config;
    private final Consumer<Object> eventSink;
    private final ReadinessProbe readinessProbe;
    private final ExchangeHandler exchangeHandler;
    private final RouteHandler filterChain;
    private final boolean publishEvents;

    private volatile HttpServerHandle handle;

    /**
     * The server for this pipeline, publishing nothing: the standalone shape,
     * where no one is listening so no per-request event objects are built.
     */
    public static HttpServer create(HttpEngine engine, HttpServerConfig config,
            HttpPipeline pipeline) {
        return new HttpServer(engine, config, NOOP_SINK, builtInMapperLast(pipeline),
            (host, port) -> port > 0, false);
    }

    /**
     * The one derivation of a server from its parts — what {@link HttpModule}
     * calls with the container's {@code EventBus} as the sink, and what a caller
     * without a container calls directly. Both paths get the same two policies
     * because they are stated only here: the built-in exception mapper is
     * consulted last, and a server is ready when its engine reports a bound port.
     *
     * @param eventSink  receives {@link HttpExchangeEvent} / {@link HttpErrorEvent}
     *                   and the start event; {@link #create(HttpEngine,
     *                   HttpServerConfig, HttpPipeline)} passes the no-op sink
     */
    public static HttpServer create(HttpEngine engine, HttpServerConfig config,
            HttpPipeline pipeline, Consumer<Object> eventSink) {
        return new HttpServer(engine, config, eventSink, builtInMapperLast(pipeline),
            (host, port) -> port > 0, true);
    }

    /**
     * The framework's own mapper, appended after the application's: the list's
     * rule is "first mapper that claims the exception wins", so appending is what
     * lets an application re-map a case the built-in mappings cover (an oversized
     * body, a failed validation) without losing the ones it does not handle.
     */
    private static HttpPipeline builtInMapperLast(HttpPipeline pipeline) {
        return pipeline.withErrorMappers(ErrorMapper.defaults());
    }

    /**
     * Assembled by {@link HttpModule} or {@link #create}: every part is in hand
     * here, and {@link #isSecure()} is correct for any server that exists because
     * it is the engine's own verdict, not something an assembler could get wrong.
     *
     * <p>The 4-argument form that used to sit here hard-coded {@code secure =
     * false}, and the standalone builder that replaced it re-derived the verdict
     * a second time; both are gone, and the verdict has one owner.</p>
     */
    HttpServer(
        HttpEngine engine,
        HttpServerConfig config,
        Consumer<Object> eventSink,
        HttpPipeline pipeline,
        ReadinessProbe readinessProbe,
        boolean publishEvents
    ) {
        this.routes = pipeline.routes();
        this.webSocketIndex = pipeline.webSocketIndex();
        this.corsFilter = pipeline.corsFilter();
        this.staticMounts = pipeline.staticMounts();
        // A SPA mount whose index is missing can only ever 404 its own
        // fallback; fail at the one derivation point instead of serving a
        // silently broken shell. Probed once, before the engine starts.
        for (StaticResourceMount mount : staticMounts) {
            if (!mount.spaFallback()) {
                continue;
            }
            try {
                if (!mount.hasSpaIndex()) {
                    throw new IllegalStateException(
                        "SPA fallback mount '" + mount.mountPath()
                            + "' has no index.html");
                }
            } catch (IOException ex) {
                throw new IllegalStateException(
                    "Unable to verify the SPA fallback index for mount '"
                        + mount.mountPath() + "'", ex);
            }
        }
        this.errorMappers = pipeline.errorMappers();
        // The pipeline owns the final built-in/application filter order;
        // the server just executes it.
        this.filters = pipeline.filtersInOrder();
        this.filterChain = buildChain(this::dispatchToRoute, this.filters);
        this.engine = Objects.requireNonNull(engine, "engine");
        this.config = Objects.requireNonNull(config, "config");
        this.eventSink = eventSink != null ? eventSink : NOOP_SINK;
        this.readinessProbe = Objects.requireNonNull(readinessProbe, "readinessProbe");
        // Explicit policy: the standalone 3-arg factory opts out; any caller
        // that supplies a sink opts in, even if its consumer happens to be empty.
        this.publishEvents = publishEvents;

        RouteHandler request = ctx -> {
            // Filters run before dispatch, and the tracing filter needs the
            // declared template in its span name. This preview is
            // observability-only: dispatchToRoute remains authoritative and may
            // replace the value with the category it actually served
            // (static/spa/unmatched).
            RouteIndex.RouteMatch preview = routes.match(ctx.method(), ctx.path());
            if (preview != null) {
                ctx.setAttribute(HttpExchange.ROUTE_ATTRIBUTE, preview.routePattern());
            } else if (!staticMounts.isEmpty()
                    && staticMounts.stream().anyMatch(m -> m.matches(ctx.method(), ctx.path()))) {
                ctx.setAttribute(HttpExchange.ROUTE_ATTRIBUTE, "static");
            }
            try {
                filterChain.handle(ctx);
            } catch (Exception ex) {
                boolean handled = HttpServer.this.handleException(ctx, ex);
                if (!handled && publishEvents) {
                    publish(new HttpErrorEvent(
                        ctx.method(), ctx.path(), ex));
                }
            }
            // A handler that returns without writing a response must not leave
            // HTTP/1.1 waiting for a head that never comes (HTTP/2 used to
            // synthesize an empty 200 on stream close). Commit the same empty
            // response explicitly on every protocol.
            // A response that was attempted and failed (including a failed
            // error mapping) must not be replaced by a successful empty 200.
            if (!ctx.isCommitted() && !responseWriteFailed(ctx)) {
                ctx.body(new byte[0]);
            }
            boolean debug = LOG.isDebugEnabled();
            if (debug || publishEvents) {
                long elapsed = Duration.between(
                    ctx.startTime(), Instant.now()).toMillis();
                if (debug) {
                    LOG.debug("{} {} -> {} ({} ms, id={})",
                        ctx.method(), ctx.path(),
                        ctx.status(), elapsed, ctx.correlationId());
                }
                if (publishEvents) {
                    publish(new HttpExchangeEvent(
                        ctx.method(), ctx.path(), ctx.status(), elapsed,
                        ctx.remoteAddress(),
                        ctx.headers("user-agent").stream().findFirst().orElse("")));
                }
            }
        };

        this.exchangeHandler = new ExchangeHandler() {
            @Override
            public void handle(HttpExchange ctx) throws Exception {
                request.handle(ctx);
            }

            @Override
            public WebSocketMatch matchWebSocket(
                String method,
                String path,
                String origin
            ) {
                if (corsFilter.isActive()) {
                    String allowed = corsFilter.resolveAllowedOrigin(origin);
                    if (allowed == null && origin != null && !origin.isBlank()) {
                        LOG.debug(
                            "WebSocket upgrade rejected: origin '{}' not allowed for {}",
                            origin,
                            path
                        );
                        return null;
                    }
                }
                return webSocketIndex.match(method, path);
            }
        };
    }

    /** Registered HTTP route identities in declaration order, without handlers. */
    public List<RouteIndex.RouteDescription> routeDescriptions() {
        return routes.descriptions();
    }

    /** Registered WebSocket paths in declaration order, without endpoints. */
    public List<String> webSocketPaths() {
        return webSocketIndex.paths();
    }

    public String host() {
        return requireStarted().host();
    }

    public int port() {
        return requireStarted().port();
    }

    public synchronized void start() {
        ensureStarted();
    }

    public synchronized void stop() {
        close();
    }

    public boolean isRunning() {
        return handle != null;
    }

    /**
     * Whether this server serves TLS — the engine's verdict, read through
     * {@link HttpEngine#isSecure()}. An engine that terminates TLS answers true
     * whatever the configuration says, and an adapter that ignores the built-in
     * {@code freeway.http.ssl.*} keys cannot make this server claim otherwise.
     * Answers the scheme question for collaborators that build the node's
     * externally visible identity (the cloud registry endpoint, the event mesh
     * origin), so they do not re-derive another module's presence rule.
     */
    public boolean isSecure() {
        return engine.isSecure();
    }

    @Override
    public synchronized void close() {
        HttpServerHandle h = this.handle;
        if (h == null) {
            return;
        }
        this.handle = null;
        h.close();
        LOG.info("Freeway web server stopped");
    }

    private HttpServerHandle requireStarted() {
        HttpServerHandle h = this.handle;
        if (h == null) {
            throw new IllegalStateException("HttpServer is not started");
        }
        return h;
    }

    private HttpServerHandle ensureStarted() {
        HttpServerHandle h = this.handle;
        if (h != null) {
            return h;
        }
        synchronized (this) {
            h = this.handle;
            if (h != null) {
                return h;
            }
            try {
                h = engine.start(config, exchangeHandler);
            } catch (IOException ex) {
                throw new RuntimeException(
                    "Failed to start HTTP engine", ex);
            }
            boolean closed = false;
            try {
                if (!readinessProbe.ready(h.host(), h.port())) {
                    closed = true;
                    closeQuietly(h);
                    throw new RuntimeException(
                        "Web server did not become ready on " + h.host() + ":" + h.port());
                }
                this.handle = h;
                LOG.info("Freeway web server started on {}:{}", h.host(), h.port());
                publish(new HttpServerStartedEvent(h.host(), h.port()));
                return h;
            } catch (RuntimeException ex) {
                if (!closed) {
                    closeQuietly(h);
                }
                throw ex;
            }
        }
    }

    private static void closeQuietly(HttpServerHandle handle) {
        if (handle == null) return;
        try { handle.close(); } catch (Exception ignored) {}
    }

    /** Internal seam: lets package-local tests verify the readiness gate
     *  without binding a real socket. Not part of the public API. */
    @FunctionalInterface
    interface ReadinessProbe {
        boolean ready(String host, int port);
    }

    private RouteHandler buildChain(
        RouteHandler handler,
        List<HttpFilter> filters
    ) {
        RouteHandler chain = withErrorMapping(handler);
        for (int i = filters.size() - 1; i >= 0; i--) {
            HttpFilter filter = filters.get(i);
            RouteHandler next = chain;
            chain = withErrorMapping(ctx -> filter.doFilter(ctx, next));
        }
        return chain;
    }

    /**
     * Applies the error-mapping list at the point of failure, inside the
     * chain: a filter's {@code finally} (the access log) runs while an
     * exception is still unwinding, so mapping outside the chain would let
     * every observer read the pre-mapping default of 200 instead of the
     * mapped 500. Wrapping dispatch and each filter level keeps the same
     * list and the same "first mapper wins" rule — only the timing moves,
     * so a filter outside the thrower always observes the final status.
     * The outermost catch in the request handler stays as the last net.
     */
    private RouteHandler withErrorMapping(RouteHandler handler) {
        return ctx -> {
            try {
                handler.handle(ctx);
            } catch (Exception ex) {
                boolean handled = handleException(ctx, ex);
                if (!handled && publishEvents) {
                    publish(new HttpErrorEvent(
                        ctx.method(), ctx.path(), ex));
                }
            }
        };
    }

    private void dispatchToRoute(HttpExchange ctx) throws Exception {
        if (!staticMounts.isEmpty()) {
            boolean anyMountMatched = false;
            boolean routeFallbackMiss = false;
            for (StaticResourceMount mount : staticMounts) {
                if (!mount.matches(ctx.method(), ctx.path())) {
                    continue;
                }
                anyMountMatched = true;
                if (mount.hasResource(ctx.path())) {
                    // Only a real asset commits a response here; a mount that
                    // matched but has no asset must not shadow later mounts or
                    // the route chain with a premature 404.
                    ctx.setAttribute(HttpExchange.ROUTE_ATTRIBUTE, "static");
                    if (mount.serve(ctx, ctx)) {
                        return;
                    }
                }
                if (mount.routeFallback()) {
                    routeFallbackMiss = true;
                }
            }
            if (anyMountMatched && !routeFallbackMiss) {
                // Every matching mount is a non-fallback miss — a terminal
                // 404, mirroring a single mount's direct serve() result.
                ctx.setAttribute(HttpExchange.ROUTE_ATTRIBUTE, "static");
                ErrorResponses.notFound().write(ctx);
                return;
            }
        }
        RouteIndex.RouteMatch match = routes.match(
            ctx.method(),
            ctx.path()
        );
        if (match == null) {
            // Path known under other methods is a 405 with Allow (RFC 9110);
            // only a path no method recognizes reaches the SPA terminal hop.
            // Rewriting a 405 into the SPA shell would hide the API surface.
            var allowed = routes.methods(ctx.path());
            if (allowed.isEmpty()) {
                StaticResourceMount spa = mostSpecificMount(ctx.method(), ctx.path());
                if (spa != null && spa.serveSpaFallback(ctx, ctx)) {
                    ctx.setAttribute(HttpExchange.ROUTE_ATTRIBUTE, "spa");
                    return;
                }
                ctx.setAttribute(HttpExchange.ROUTE_ATTRIBUTE, "unmatched");
                ErrorResponses.notFound().write(ctx);
            } else {
                ctx.setAttribute(HttpExchange.ROUTE_ATTRIBUTE, "unmatched");
                ErrorResponses.methodNotAllowed(String.join(", ", allowed)).write(ctx);
            }
            return;
        }
        ctx.setAttribute(HttpExchange.ROUTE_ATTRIBUTE, match.routePattern());
        ctx.setPathVars(match.pathVariables());
        match.handler().handle(ctx);
    }

    /**
     * The most specific mount that matches this request. The SPA terminal hop
     * uses specificity rather than contribution order so a dedicated
     * {@code /assets} mount keeps ownership of a missing asset even when a
     * root SPA mount also matches; a tie stays with the earlier contribution.
     */
    private StaticResourceMount mostSpecificMount(String method, String path) {
        StaticResourceMount selected = null;
        int selectedLength = -1;
        for (StaticResourceMount mount : staticMounts) {
            if (!mount.matches(method, path)) {
                continue;
            }
            int length = mount.mountPath().length();
            if (length > selectedLength) {
                selected = mount;
                selectedLength = length;
            }
        }
        return selected;
    }

    /**
     * Maps one exception through the error-handler list, falling back to the
     * plain-text 500 when no handler claims it.
     *
     * @return true when a handler claimed it, or the response was already
     *         committed and the transport failure is an expected quiet
     *         lifecycle event; false when the built-in 500 fallback was sent
     */
    private boolean handleException(HttpExchange ctx, Exception exception) {
        for (ErrorMapper mapper : errorMappers) {
            try {
                var mapped = mapper.map(exception);
                if (mapped.isPresent()) {
                    mapped.get().write(ctx);
                    return true;
                }
            } catch (Exception mapperEx) {
                LOG.warn(
                    "Error mapper {} failed while handling {}",
                    mapper.getClass().getSimpleName(),
                    String.valueOf(exception.getMessage()),
                    mapperEx
                );
            }
        }
        if (exception instanceof IOException && ctx.isCommitted()) {
            // The response was already committed when the transport failed —
            // the peer disconnected mid-write. A 500 cannot be delivered and
            // this is an expected lifecycle event under concurrency (client
            // aborts, keep-alive races), not an application error. Keep it
            // quiet; the session layer still traces it. An IOException raised
            // before the response commits is still an application error.
            LOG.debug("Connection error for {} {}: {}: {}",
                ctx.method(), ctx.path(),
                exception.getClass().getSimpleName(),
                String.valueOf(exception.getMessage()));
            return true;
        }
        LOG.error(
            "Unhandled exception for {} {}: {}: {}",
            ctx.method(),
            ctx.path(),
            exception.getClass().getSimpleName(),
            String.valueOf(exception.getMessage())
        );
        try {
            ErrorResponses.internalError().write(ctx);
        } catch (Exception sendEx) {
            LOG.error("Failed to send error response", sendEx);
        }
        return false;
    }

    private void publish(Object event) {
        try {
            eventSink.accept(event);
        } catch (Exception ex) {
            LOG.debug("Event publish failed for {}: {}",
                event.getClass().getSimpleName(), ex.getMessage());
        }
    }

    /** Whether the shared exchange implementation recorded a failed response attempt. */
    static boolean responseWriteFailed(HttpExchange ctx) {
        return Boolean.TRUE.equals(ctx.attribute(
                HttpExchangeSupport.RESPONSE_WRITE_FAILED_ATTRIBUTE))
            || (ctx instanceof HttpExchangeSupport support && support.responseWriteFailed());
    }

}
