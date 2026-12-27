package com.jujin.freeway.http.engine;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.net.ssl.SSLSession;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.jujin.freeway.http.HttpExchangeSupport;
import com.jujin.freeway.http.engine.http2.Http2Connection;
import com.jujin.freeway.http.engine.http2.Http2ResponseWriter;
import com.jujin.freeway.http.engine.http2.Http2Stream;
import com.jujin.freeway.http.engine.http2.SettingsFrame;
import com.jujin.freeway.http.engine.http2.Http2ErrorCode;

/**
 * HTTP/2 connection handling: preface verification, connection/stream
 * wiring, and per-stream dispatch.
 */
final class Http2Session {

    private static final Logger LOG = LoggerFactory.getLogger(Http2Session.class);
    private static final Set<String> H2_FORBIDDEN_UPGRADE_HEADERS = Set.of(
        "connection", "keep-alive", "proxy-connection",
        "transfer-encoding", "upgrade", "http2-settings", "host");

    private final SessionContext ctx;
    private ExecutorService h2Executor;

    Http2Session(SessionContext ctx) {
        this.ctx = ctx;
    }

    void handle(HttpConnection connection, Http1xParser parser,
                SettingsFrame upgradeSettings,
                Map<String, List<String>> upgradeStreamHeaders) {
        Http2Connection h2conn = null;
        try {
            // The HTTP/1.1 parser already consumed the request line of a PRI
            // preface; a direct ALPN h2 connection has read nothing. TLS is a
            // separate fact (the connection's SSLSession), not this choice.
            InputStream in = parser != null
                ? parser.bodyStream(-1)
                : connection.inputStream();
            if (upgradeSettings != null) {
                byte[] preface = new byte[Http2Connection.PREFACE.length()];
                int off = 0;
                while (off < preface.length) {
                    int n = in.read(preface, off, preface.length - off);
                    if (n < 0) throw new IOException("EOF reading HTTP/2 preface");
                    off += n;
                }
                if (!Http2Connection.PREFACE.equals(
                        new String(preface, StandardCharsets.ISO_8859_1)))
                    throw new IOException("Invalid HTTP/2 preface");
            } else if (parser != null) {
                byte[] preface = new byte[Http2Connection.PARTIAL_PREFACE.length()];
                int off = 0;
                while (off < preface.length) {
                    int n = in.read(preface, off, preface.length - off);
                    if (n < 0) throw new IOException("EOF reading HTTP/2 preface");
                    off += n;
                }
                if (!Http2Connection.PARTIAL_PREFACE.equals(
                        new String(preface, StandardCharsets.ISO_8859_1)))
                    throw new IOException("Invalid HTTP/2 preface");
            }

            SSLSession sslSession = connection.getSSLSession();
            this.h2Executor = Executors.newVirtualThreadPerTaskExecutor();
            ctx.metrics().h2Connections().increment();
            h2conn = new Http2Connection(connection.socket(), in,
                    connection.outputStream(), h2Executor,
                (stream, streamIn, streamOut, reqHeaders) ->
                    handleHttp2Stream(stream, streamIn, streamOut, reqHeaders,
                        sslSession,
                        connection.socket()),
                HttpSession.timeoutMillis(ctx.config().readTimeout()),
                ctx.engine().h2ResetBurstLimit(), ctx.engine().h2ResetWindow(),
                ctx.config().maxHeaderBytes());
            connection.setActiveProbe(h2conn::hasOpenStreams);
            final Http2Connection goAwayTarget = h2conn;
            connection.setPreCloseHook(() -> {
                try {
                    goAwayTarget.sendGoAway(Http2ErrorCode.NO_ERROR);
                } catch (IOException ignored) {
                }
            });

            if (upgradeSettings != null) {
                h2conn.applyUpgradeSettings(upgradeSettings);
            }

            if (parser == null) {
                if (!h2conn.hasProperPreface())
                    throw new IOException("Invalid HTTP/2 TLS preface");
            }
            h2conn.sendMySettings();
            if (upgradeStreamHeaders != null) {
                h2conn.registerUpgradeStream(upgradeStreamHeaders);
            }
            h2conn.handle();
        } catch (IOException e) {
            LOG.trace("HTTP/2 error: {}", e.getMessage());
        } finally {
            if (h2conn != null) h2conn.close();
            if (h2Executor != null) {
                h2Executor.close();
                h2Executor = null;
            }
            connection.close();
        }
    }

    void handleH2cUpgrade(HttpConnection connection, Http1xParser.ParsedRequest req,
                          Http1xParser parser, SettingsFrame settings) {
        try {
            OutputStream out = connection.outputStream();
            HttpSession.writeLine(out, "HTTP/1.1 101 Switching Protocols");
            HttpSession.writeLine(out, "Connection: Upgrade");
            HttpSession.writeLine(out, "Upgrade: h2c");
            HttpSession.writeLine(out, "");
            out.flush();

            handle(connection, parser, settings,
                upgradeStreamRequestHeaders(req,
                    connection.getSSLSession() != null));
        } catch (IOException e) {
            LOG.trace("h2c upgrade error: {}", e.getMessage());
            connection.close();
        }
    }

    private static Map<String, List<String>> upgradeStreamRequestHeaders(
            Http1xParser.ParsedRequest req, boolean tls) {
        var headers = new LinkedHashMap<String, List<String>>();
        headers.put(":method", List.of(req.method()));
        String path = req.path();
        if (req.queryString() != null && !req.queryString().isEmpty()) {
            path += "?" + req.queryString();
        }
        headers.put(":path", List.of(path));
        headers.put(":scheme", List.of(tls ? "https" : "http"));
        headers.put(":authority", List.of(HttpSession.headerValue(req.headers(), "host")));
        for (var entry : req.headers().entrySet()) {
            if (H2_FORBIDDEN_UPGRADE_HEADERS.contains(
                    entry.getKey().toLowerCase(Locale.ROOT))) {
                continue;
            }
            headers.put(entry.getKey().toLowerCase(Locale.ROOT),
                List.copyOf(entry.getValue()));
        }
        return headers;
    }

    private static final class InvalidRequestException extends IOException {
        InvalidRequestException(String message) {
            super(message);
        }
    }

    private void handleHttp2Stream(Http2Stream stream, InputStream in,
                                    OutputStream out,
                                    Map<String, List<String>> reqHeaders,
                                    SSLSession sslSession, Socket socket) {
        try {
            String method = HttpSession.headerValue(reqHeaders, ":method");
            String fullPath = HttpSession.headerValue(reqHeaders, ":path");
            String authority = HttpSession.headerValue(reqHeaders, ":authority");
            List<String> hostHeaders = reqHeaders.get("host");
            String hostValue = null;
            if (hostHeaders != null) {
                if (hostHeaders.size() != 1) {
                    throw new InvalidRequestException("Duplicate Host header");
                }
                String rawHost = hostHeaders.getFirst();
                hostValue = rawHost == null ? null : rawHost.trim();
                if (hostValue == null
                        || com.jujin.freeway.http.internal.HttpHeaders.invalidHostValue(hostValue)) {
                    throw new InvalidRequestException("Invalid Host header");
                }
            }
            // RFC 9113 §8.3.1: Host and :authority, when both present, must be
            // identical. Keeping one silently would let tenant/ACL checks
            // disagree with the authority the request was routed by.
            if (authority != null && hostValue != null
                    && !hostValue.equalsIgnoreCase(authority.trim())) {
                throw new InvalidRequestException("Host header conflicts with :authority");
            }
            if (method == null || fullPath == null) {
                throw new InvalidRequestException("Missing pseudo-headers");
            }

            String path = fullPath;
            String rawQuery = null;
            int q = fullPath.indexOf('?');
            if (q >= 0) {
                path = fullPath.substring(0, q);
                rawQuery = fullPath.substring(q + 1);
            }

            var headers = new LinkedHashMap<>(reqHeaders);
            headers.remove(":method"); headers.remove(":path");
            headers.remove(":scheme"); headers.remove(":authority");
            headers.remove(":protocol");
            headers.remove("host");
            if (authority != null) {
                headers.put("Host", List.of(authority));
            } else if (hostValue != null) {
                headers.put("Host", List.of(hostValue));
            }

            // RFC 9113 §8.1.1: duplicated Content-Length is malformed (matching
            // HTTP/1.1), must be 1*DIGIT, and the body must match the declared
            // length. Without this the view reported an unknown length while
            // the bytes still arrived.
            List<String> declaredValues = reqHeaders.get("content-length");
            long declaredLength = -1;
            if (declaredValues != null && !declaredValues.isEmpty()) {
                if (declaredValues.size() > 1) {
                    throw new InvalidRequestException("Duplicate Content-Length header");
                }
                String first = declaredValues.getFirst();
                if (first == null || first.isEmpty()) {
                    throw new InvalidRequestException("Invalid Content-Length");
                }
                for (int i = 0; i < first.length(); i++) {
                    char c = first.charAt(i);
                    if (c < '0' || c > '9') {
                        throw new InvalidRequestException("Invalid Content-Length: " + first);
                    }
                }
                try {
                    declaredLength = Long.parseLong(first);
                } catch (NumberFormatException e) {
                    throw new InvalidRequestException("Invalid Content-Length: " + first);
                }
            }
            InputStream body = declaredLength >= 0
                ? new ContentLengthGuard(stream, in, declaredLength) : in;

            String correlationId = HttpSession.headerValue(reqHeaders, "x-request-id");
            // The guard already owns the declared-length framing. Passing
            // declaredLength to RequestBody would wrap it in FixedLengthInputStream,
            // which stops at the declared size and hides extra bytes from the
            // guard (and verifies nothing when the body is short).
            var transport = new HttpTransportImpl(method, path, rawQuery,
                headers, body, -1, false, out, false,
                sslSession != null, sslSession,
                HttpSession.remoteAddress(socket));
            transport.setWriter(new Http2ResponseWriter(stream));
            transport.setCommitProbe(stream::isCommitted);
            var context = new HttpExchangeSupport(transport, ctx.jsonCodec(),
                ctx.coercer(), ctx.config().maxBodySize(),
                ctx.config().compression(), correlationId);
            // Echo for tracing only — a hostile value (e.g. CR/LF inside an
            // HPACK-encoded header) must never poison the response head; the
            // stream-level catch below would otherwise reset it.
            HttpSession.echoRequestId(context);
            ctx.executeRequest(context);
            if (context.isCommitted()) {
                stream.close();
            } else {
                // No response reached the wire. HttpServer owns the explicit
                // empty-200 fallback for a handler that never answered; if the
                // stream is still uncommitted here, a response attempt failed.
                // Resetting is honest; synthesizing :status 200 would not be.
                stream.abortResponse(Http2ErrorCode.INTERNAL_ERROR);
            }
        } catch (InvalidRequestException e) {
            LOG.debug("HTTP/2 malformed request: {}", e.getMessage());
            try {
                stream.sendReset(Http2ErrorCode.PROTOCOL_ERROR);
            } catch (Exception ignored) {
            }
            stream.close();
        } catch (Exception e) {
            LOG.debug("HTTP/2 stream error", e);
            try {
                stream.sendReset();
            } catch (Exception ignored) {
            }
            stream.close();
        }
    }

    /** Enforces the declared request length on the body the handler reads. */
    private static final class ContentLengthGuard extends java.io.FilterInputStream {
        private final Http2Stream stream;
        private final long expected;
        private long seen;

        ContentLengthGuard(Http2Stream stream, InputStream in, long expected) {
            super(in);
            this.stream = stream;
            this.expected = expected;
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b < 0) {
                verify();
            } else if (++seen > expected) {
                throw tooLong();
            }
            return b;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int n = super.read(buffer, offset, length);
            if (n > 0) {
                seen += n;
                if (seen > expected) throw tooLong();
            } else if (n < 0) {
                verify();
            }
            return n;
        }

        private IOException tooLong() {
            abort();
            return new IOException("Request body exceeds Content-Length " + expected);
        }

        private void verify() throws IOException {
            if (seen != expected) {
                abort();
                throw new IOException("Request body length " + seen
                    + " does not match Content-Length " + expected);
            }
        }

        private void abort() {
            try {
                stream.sendReset(Http2ErrorCode.PROTOCOL_ERROR);
            } catch (IOException ignored) {
                // connection already gone
            }
        }
    }
}
