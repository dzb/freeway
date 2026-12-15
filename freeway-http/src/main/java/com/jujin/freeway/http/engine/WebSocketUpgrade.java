package com.jujin.freeway.http.engine;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.jujin.freeway.http.engine.ws.WebSocketConnection;
import com.jujin.freeway.http.engine.ws.WebSocketReadLoop;
import com.jujin.freeway.http.internal.HttpUtils;
import com.jujin.freeway.http.websocket.WebSocketListener;
import com.jujin.freeway.http.websocket.WebSocketMatch;
import com.jujin.freeway.http.websocket.WebSocketSessionSupport;

/**
 * WebSocket upgrade handshake and read loop, reached from the HTTP/1.1 loop.
 */
final class WebSocketUpgrade {

    private static final Logger LOG = LoggerFactory.getLogger(WebSocketUpgrade.class);

    /** RFC 6455's handshake GUID, concatenated before hashing the client key. */
    private static final String ACCEPT_MAGIC = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    private final SessionContext ctx;

    WebSocketUpgrade(SessionContext ctx) {
        this.ctx = ctx;
    }

    void handle(HttpConnection connection, Http1xParser parser,
                Http1xParser.ParsedRequest req) {
        try {
            String origin = HttpSession.headerValue(req.headers(), "Origin");
            WebSocketMatch match = ctx.handler().matchWebSocket(req.method(), req.path(), origin);
            // An upgrade is an HTTP request too: count it exactly once, with
            // the declared WebSocket template (or unmatched when the handshake
            // is refused before a route is selected).
            ctx.metrics().requestsTotal(Map.of(
                "method", HttpMetrics.methodLabel(req.method()),
                "route", match == null ? "unmatched" : match.routePattern())).increment();
            if (match == null) {
                HttpSession.sendUpgradeError(connection.outputStream(), 403, "Forbidden");
                return;
            }
            String wsKey = HttpSession.headerValue(req.headers(), "Sec-WebSocket-Key");
            String wsVersion = HttpSession.headerValue(req.headers(), "Sec-WebSocket-Version");
            if (wsKey == null || !"13".equals(wsVersion)) {
                HttpSession.sendUpgradeError(connection.outputStream(), 400, "Bad Request");
                return;
            }
            try {
                if (Base64.getDecoder().decode(wsKey).length != 16) {
                    HttpSession.sendUpgradeError(connection.outputStream(), 400,
                        "Invalid Sec-WebSocket-Key");
                    return;
                }
            } catch (IllegalArgumentException e) {
                HttpSession.sendUpgradeError(connection.outputStream(), 400,
                    "Invalid Sec-WebSocket-Key");
                return;
            }
            String acceptKey;
            try {
                acceptKey = acceptKey(wsKey);
            } catch (Exception e) {
                HttpSession.sendUpgradeError(connection.outputStream(), 500,
                    "Key generation failed");
                return;
            }

            OutputStream out = connection.outputStream();
            String protocolHeader =
                HttpSession.headerValue(req.headers(), "Sec-WebSocket-Protocol");
            String selectedProtocol = null;
            if (protocolHeader != null) {
                Set<String> supported;
                try {
                    supported = match.endpoint().subprotocols();
                } catch (Exception e) {
                    // Resolve the subprotocol before committing the 101: once
                    // any status line is on the wire the exchange is switched
                    // and a rejection can no longer be sent as an HTTP error.
                    LOG.warn("WebSocket upgrade failed: endpoint {} rejected {} {}: {}",
                        match.endpoint().getClass().getName(), req.method(),
                        req.path(), e.toString(), e);
                    HttpSession.sendUpgradeError(out, 500,
                        "Subprotocol negotiation failed");
                    return;
                }
                if (!supported.isEmpty()) {
                    for (String candidate : protocolHeader.split(",")) {
                        String candidateProtocol = candidate.trim();
                        if (supported.contains(candidateProtocol)) {
                            selectedProtocol = candidateProtocol;
                            break;
                        }
                    }
                }
            }
            HttpSession.writeLine(out, "HTTP/1.1 101 Switching Protocols");
            HttpSession.writeLine(out, "Upgrade: websocket");
            HttpSession.writeLine(out, "Connection: Upgrade");
            HttpSession.writeLine(out, "Sec-WebSocket-Accept: " + acceptKey);
            if (selectedProtocol != null) {
                HttpSession.writeLine(out,
                    "Sec-WebSocket-Protocol: " + selectedProtocol);
            }
            HttpSession.writeLine(out, "");
            out.flush();
            ctx.metrics().webSocketConnections().increment();

            // A WebSocket is long-lived and must survive idle periods:
            // clear the socket read timeout before entering the blocking
            // frame read loop, otherwise SO_TIMEOUT (readTimeout, 30s by
            // default) kills a healthy connection that simply has nothing
            // to say — a 1006 abnormal closure with no frames exchanged.
            // Dead peers are still reclaimed by the TCP keepalive probes
            // configured at connection setup (setKeepAlive + KEEPALIVE_*),
            // exactly like HTTP/2 updateReadTimeout() zeroes SO_TIMEOUT for
            // connections with open streams. No server-side ping is sent.
            try {
                connection.socket().setSoTimeout(0);
            } catch (IOException ignored) {
                // Best-effort — if the timeout cannot be cleared the read
                // loop keeps the pre-existing (timeout-kill) behavior.
            }

            InputStream webSocketInput = parser.upgradeStream();
            var wsConnection = new WebSocketConnection(webSocketInput,
                connection.outputStream());
            var wsSession = new WebSocketSessionSupport(wsConnection,
                HttpSession.headerValue(req.headers(), "x-request-id"),
                req.method(), req.path(), match.pathVariables(),
                HttpUtils.parseQueryParams(req.queryString()), req.headers());
            WebSocketListener listener;
            try {
                listener = match.endpoint().open(wsSession);
                listener.onOpen(wsSession);
            } catch (Exception e) {
                // Endpoint failure during the upgrade phase — WARN with the
                // class so a broken endpoint surfaces here, not as a silent
                // dropped connection.
                LOG.warn("WebSocket upgrade failed: endpoint {} could not open {} {}: {}",
                    match.endpoint().getClass().getName(), req.method(),
                    req.path(), e.toString(), e);
                return;
            }
            WebSocketReadLoop.readLoop(webSocketInput, wsConnection, listener);
        } catch (Exception e) {
            // Read-loop and connection failures stay low-level: a peer
            // disconnecting mid-frame is routine, not a fault to alert on.
            LOG.trace("WebSocket exchange error: {}", e.toString());
        } finally {
            connection.close();
        }
    }

    /**
     * The {@code Sec-WebSocket-Accept} value for a client key: base64 of the
     * SHA-1 over the key plus the handshake GUID (RFC 6455 §4.2.2).
     */
    private static String acceptKey(String key) throws Exception {
        var md = MessageDigest.getInstance("SHA-1");
        // Explicit UTF-8: getBytes() follows the platform default, and its
        // byte count can differ from length() for non-ASCII input — update
        // must cover exactly the encoded bytes, not the char count.
        byte[] text = (key + ACCEPT_MAGIC).getBytes(StandardCharsets.UTF_8);
        md.update(text, 0, text.length);
        return Base64.getEncoder().encodeToString(md.digest());
    }
}
