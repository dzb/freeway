package com.jujin.freeway.http.engine;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.util.List;
import java.util.Map;

import javax.net.ssl.SSLSession;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.jujin.freeway.http.ErrorResponses;
import com.jujin.freeway.http.HttpExchangeSupport;
import com.jujin.freeway.http.engine.http2.FrameFlag;
import com.jujin.freeway.http.engine.http2.FrameHeader;
import com.jujin.freeway.http.engine.http2.FrameType;
import com.jujin.freeway.http.engine.http2.SettingsFrame;
import com.jujin.freeway.http.internal.HttpHeaders;

/**
 * HTTP/1.1 connection loop: keep-alive parsing, request dispatch, and the
 * h2c / WebSocket upgrade hand-off.
 */
final class Http1xSession {

    private static final Logger LOG = LoggerFactory.getLogger(Http1xSession.class);
    private final SessionContext ctx;

    Http1xSession(SessionContext ctx) {
        this.ctx = ctx;
    }

    void handle(HttpConnection connection) {
        try {
            var in = connection.inputStream();
            var out = connection.outputStream();
            var parser = new Http1xParser(in, ctx.config().maxHeaderBytes());
            HttpTransportImpl.FileSender fileSender = null;
            if (ctx.engine().sslContext() == null
                    && connection.socket().getChannel() != null) {
                fileSender = (channel, offset, length) -> {
                    ctx.metrics().sendfileTransfers().increment();
                    connection.transferFile(channel, offset, length);
                };
            }
            boolean secure = connection.getSSLSession() != null;
            SSLSession sslSession = connection.getSSLSession();
            String remoteAddress = HttpSession.remoteAddress(connection.socket());

            while (!connection.closed) {
                parser.reset(in);
                var req = parser.parse();
                if (req == null) break;

                if (req.isHttp2Preface()) {
                    new Http2Session(ctx).handle(connection, parser, null, null);
                    return;
                }

                if (!req.isHttp10() && invalidHostHeader(req.headers())) {
                    HttpSession.sendUpgradeError(connection.outputStream(), 400, "Bad Request");
                    break;
                }

                if (hasUnsupportedExpectation(req)) {
                    HttpSession.sendUpgradeError(connection.outputStream(), 417,
                        "Expectation Failed");
                    break;
                }

                if (!secure && isH2cUpgradeRequest(req)) {
                    SettingsFrame h2cSettings = tryPrepareH2cUpgrade(req);
                    if (h2cSettings != null) {
                        // No request counter here: the upgraded request is served
                        // as HTTP/2 stream 1, so SessionContext counts it exactly
                        // like any other stream request.
                        new Http2Session(ctx).handleH2cUpgrade(connection, req, parser, h2cSettings);
                        return;
                    }
                }

                if (req.isUpgradeRequest()) {
                    new WebSocketUpgrade(ctx).handle(connection, parser, req);
                    return;
                }

                var reqIdHeader = req.headers().get("x-request-id");
                String correlationId = reqIdHeader != null && !reqIdHeader.isEmpty()
                    ? reqIdHeader.getFirst() : null;
                long bodyLength = req.isChunked() ? -1L : Math.max(0L, req.contentLength());
                InputStream bodyStream = req.isChunked() || req.contentLength() > 0
                    ? parser.bodyStream(bodyLength)
                    : in;
                var transport = new HttpTransportImpl(req.method(), req.path(),
                    req.queryString(), req.headers(), bodyStream, bodyLength,
                    req.isChunked(), out, req.keepAlive(),
                    secure, sslSession, remoteAddress);
                transport.setFileSender(fileSender);
                var context = new HttpExchangeSupport(transport, ctx.jsonCodec(),
                    ctx.coercer(), ctx.config().maxBodySize(),
                    ctx.config().compression(), correlationId);
                // The correlation id is echoed for tracing only — a hostile
                // value must never break the session. (HTTP/1.1 parsing now
                // rejects CTL, so this guard is defense-in-depth.)
                HttpSession.echoRequestId(context);
                if ((req.isChunked() || bodyLength > 0) && expects100Continue(req)) {
                    HttpSession.writeLine(out, "HTTP/1.1 100 Continue");
                    HttpSession.writeLine(out, "");
                    out.flush();
                }

                connection.requestStarted();
                try { ctx.executeRequest(context); }
                catch (Exception e) {
                    LOG.debug("Handler exception for {} {}", req.method(), req.path(), e);
                    if (!context.isCommitted()) {
                        try {
                            ErrorResponses.internalError().write(context);
                        } catch (IOException ignored) {}
                    }
                } finally {
                    connection.requestFinished();
                }

                if (!context.isCommitted()) {
                    // Nothing reached the wire: the handler's response (and any
                    // error mapping) failed before commit. Reusing the connection
                    // would leave the client waiting for a head that never comes.
                    break;
                }

                boolean bodyDrained = transport.drainRequestBody(context.bodyLimit());
                if (req.isChunked() && bodyDrained) {
                    parser.reclaimChunkedPrefix();
                }
                if (!bodyDrained) break;
                transport.syncKeepAliveFromResponseHeaders(
                    context.responseHeaders("Connection"));
                if (ctx.tracker().isStopping()) break;
                if (!transport.isKeepAlive()) break;
                if (req.isHttp10() && !req.keepAlive()) break;
            }
        } catch (SocketTimeoutException e) {
            LOG.trace("Connection idle timeout: {}", e.getMessage());
        } catch (EOFException e) {
            LOG.trace("Connection closed by peer: {}", e.getMessage());
        } catch (IOException e) {
            LOG.debug("Malformed request, replying 400: {}", e.getMessage());
            if (!connection.closed) {
                try {
                    HttpSession.sendUpgradeError(connection.outputStream(), 400, "Bad Request");
                } catch (IOException ignored) {
                }
            }
        } catch (Exception e) {
            LOG.warn("Unexpected session error", e);
        }
    }

    private static boolean isH2cUpgradeRequest(Http1xParser.ParsedRequest req) {
        return headerContainsToken(req.headers(), "connection", "upgrade")
            && headerContainsToken(req.headers(), "upgrade", "h2c");
    }

    private static boolean expects100Continue(Http1xParser.ParsedRequest req) {
        return headerContainsToken(req.headers(), "expect", "100-continue");
    }

    private static boolean hasUnsupportedExpectation(Http1xParser.ParsedRequest req) {
        List<String> values = req.headers().get("expect");
        if (values == null) return false;
        for (String value : values) {
            if (value == null) continue;
            for (String token : value.split(",", -1)) {
                if (!"100-continue".equalsIgnoreCase(token.trim())) return true;
            }
        }
        return false;
    }

    /** True when any field-line value for {@code name} contains {@code token}. */
    private static boolean headerContainsToken(Map<String, List<String>> headers,
                                               String name, String token) {
        List<String> values = headers.get(name);
        if (values == null) return false;
        for (String value : values) {
            if (value != null && HttpSession.containsToken(value, token)) return true;
        }
        return false;
    }

    private static boolean invalidHostHeader(Map<String, List<String>> headers) {
        List<String> values = headers.get("host");
        if (values == null || values.size() != 1) {
            return true;
        }
        // RFC 7230 §5.4: exactly one Host; the value follows the shared
        // Host/:authority character rules in HttpUtils.
        return HttpHeaders.invalidHostValue(values.getFirst());
    }

    private static SettingsFrame tryPrepareH2cUpgrade(Http1xParser.ParsedRequest req) {
        if (req.isHttp10() || req.isChunked() || req.contentLength() > 0) {
            return null;
        }
        String host = HttpSession.headerValue(req.headers(), "host");
        if (host == null || host.isBlank()) return null;
        if (!headerContainsToken(req.headers(), "connection", "http2-settings")) {
            return null;
        }
        var settingsValues = req.headers().get("http2-settings");
        if (settingsValues == null || settingsValues.size() != 1) {
            return null;
        }
        byte[] settingsPayload;
        try {
            settingsPayload = HttpSession.decodeBase64Url(settingsValues.getFirst());
        } catch (IllegalArgumentException e) {
            return null;
        }
        try {
            return SettingsFrame.parse(settingsPayload,
                new FrameHeader(settingsPayload.length,
                    FrameType.SETTINGS, FrameFlag.NONE, 0));
        } catch (IOException e) {
            return null;
        }
    }
}
