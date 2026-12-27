package com.jujin.freeway.http.engine.http2;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.jujin.freeway.http.engine.FreewayHttpEngine;

/**
 * HTTP/2 connection controller. Manages the full connection lifecycle:
 * frame processing (SETTINGS, PING, GOAWAY), stream-map management,
 * connection-level flow control, and the HPACK codec instance.
 */
public final class Http2Connection {

    private static final Logger LOG = LoggerFactory.getLogger(Http2Connection.class);

    public static final String PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n";
    public static final String PARTIAL_PREFACE = "\r\nSM\r\n\r\n";

    private static final int DEFAULT_WINDOW_SIZE = 65535;
    /**
     * Server-side cap on open streams (RFC 7540 §5.1.2). Excess streams are
     * rejected with RST_STREAM(REFUSED_STREAM) instead of opening unbounded
     * per-stream state. */
    private static final int MAX_CONCURRENT_STREAMS = 100;
    /**
     * The inbound header budget, from {@link com.jujin.freeway.http.HttpServerConfig#maxHeaderBytes()}:
     * one number for the raw header block (HEADERS + CONTINUATION fragments,
     * bounded before HPACK decode), the decoded field list passed to
     * {@link com.jujin.freeway.http.engine.http2.hpack.HPackContext#decode},
     * and the value advertised in SETTINGS_MAX_HEADER_LIST_SIZE. The same
     * number HTTP/1.1 applies to its header block, so a request cannot fit on
     * one protocol and be refused on the other.
     */
    private final int maxHeaderBytes;
    /**
     * Inbound RST_STREAM burst guard (CVE-2023-44487 rapid-reset family).
     * {@link #MAX_CONCURRENT_STREAMS} alone does not stop a peer that opens,
     * resets, and re-opens streams in a tight loop: each cycle allocates a
     * stream plus a handler task and then tears it down. Past the configured
     * burst limit within the window the connection is GOAWAYed with
     * ENHANCE_YOUR_CALM and torn down; the peer may retry on a fresh
     * connection per RFC 7540 §6.8. Tuned via
     * {@code freeway.http.h2.reset-burst-limit} /
     * {@code freeway.http.h2.reset-window} (0 burst disables the guard).
     */
    private final int resetBurstLimit;
    private final long resetWindowNanos;
    final AtomicLong sendWindow = new AtomicLong(DEFAULT_WINDOW_SIZE);
    final AtomicInteger receiveWindow = new AtomicInteger(DEFAULT_WINDOW_SIZE);

    private final InputStream inputStream;
    private final Http2FrameWriter writer;
    private final Socket socket;
    private final ExecutorService executor;
    private final StreamHandler handler;
    /**
     * Odd client stream identifiers skipped by the monotonic opening order,
     * stored as inclusive ranges. Only these lower ids are "never opened": a
     * HEADERS frame on one would establish a new stream with an unexpected
     * identifier (RFC 9113 §5.1.1). Keeping the gaps instead of every opened id
     * keeps an ordinary long-lived connection with sequential streams at zero
     * history cost. Reader-thread only.
     */
    private final List<int[]> skippedStreamRanges = new ArrayList<>();
    /** Socket read idle timeout in millis (0 = disabled). Only applied while
     *  the connection has no open streams — an active stream must never be
     *  killed by connection-level idle timeout (RFC 7540 multiplexing). */
    private final int readTimeoutMillis;
    /** Last SO_TIMEOUT value applied, to avoid a syscall per frame. */
    private int currentSoTimeout = -1;
    private final HPackContext hpack = new HPackContext();
    final ConcurrentHashMap<Integer, Http2Stream> streams = new ConcurrentHashMap<>();
    /** Peer's advertised SETTINGS_MAX_FRAME_SIZE — caps our OUTBOUND DATA chunking. */
    volatile int peerMaxFrameSize = FrameHeader.DEFAULT_MAX_FRAME_SIZE;
    private final Settings remoteSettings = new Settings();
    private final Settings localSettings = new Settings();
    /** Reused by the single reader thread to avoid per-frame header allocation. */
    private final byte[] frameHeaderBuffer = new byte[9];
    /** Set once GOAWAY has been sent or received — no new streams may be
     *  created afterwards (RFC 7540 §6.8). */
    private volatile boolean goawaySentOrReceived;

    /** Threads blocked on connection/stream flow control, unparked on WINDOW_UPDATE. */
    final Set<Thread> windowWaiters = ConcurrentHashMap.newKeySet();

    void unparkWindowWaiters() {
        for (Thread t : windowWaiters) LockSupport.unpark(t);
    }
    private final AtomicBoolean closed = new AtomicBoolean();
    /**
     * Idle connection monitor. {@code updateReadTimeout()} arms the socket
     * timeout at frame boundaries, but the last stream closes on a handler
     * thread while the reader may already be blocked in a socket read with
     * timeout 0. When the stream map drains, a scheduled check closes the
     * connection after the read timeout unless new activity or a new stream
     * keeps it alive.
     */
    private static final ScheduledExecutorService IDLE_MONITOR =
        Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "freeway-h2-idle");
            t.setDaemon(true);
            return t;
        });
    private final Object idleLock = new Object();
    private long idleGeneration;
    private long idleSinceNanos;
    private volatile long lastActivityNanos = System.nanoTime();

    private int lastSeenStreamId;
    /**
     * Highest stream id handed to the handler. Unlike {@link #lastSeenStreamId}
     * — which also advances past refused streams so lower-id replays stay
     * connection errors — this one feeds GOAWAY's last-stream-id
     * (RFC 7540 §6.8): a refused stream was never handled and carries an
     * explicit retry signal, so claiming it as "might have been handled"
     * would wrongly tell the peer not to retry it.
     */
    private int lastHandledStreamId;

    /** Sliding-window state for the reset burst guard. Reader-thread only. */
    private long resetWindowStartNanos = System.nanoTime();
    private int resetCountInWindow;

    public Http2Connection(Socket socket, InputStream inputStream, OutputStream outputStream,
                           ExecutorService executor, StreamHandler handler,
                           int readTimeoutMillis) {
        this(socket, inputStream, outputStream, executor, handler, readTimeoutMillis,
            FreewayHttpEngine.DEFAULT_H2_RESET_BURST_LIMIT,
            FreewayHttpEngine.DEFAULT_H2_RESET_WINDOW,
            com.jujin.freeway.http.HttpServerConfig.DEFAULT_MAX_HEADER_BYTES);
    }

    /**
     * Full constructor with a tuned reset burst guard: more than
     * {@code resetBurstLimit} not-yet-committed inbound resets within
     * {@code resetWindow} trips the connection (0 disables the guard).
     */
    public Http2Connection(Socket socket, InputStream inputStream, OutputStream outputStream,
                           ExecutorService executor, StreamHandler handler,
                           int readTimeoutMillis, int resetBurstLimit,
                           Duration resetWindow) {
        this(socket, inputStream, outputStream, executor, handler, readTimeoutMillis,
            resetBurstLimit, resetWindow,
            com.jujin.freeway.http.HttpServerConfig.DEFAULT_MAX_HEADER_BYTES);
    }

    /**
     * Full constructor: the reset burst guard plus the inbound header budget
     * ({@code maxHeaderBytes} — see {@link
     * com.jujin.freeway.http.HttpServerConfig#maxHeaderBytes()}).
     */
    public Http2Connection(Socket socket, InputStream inputStream, OutputStream outputStream,
                           ExecutorService executor, StreamHandler handler,
                           int readTimeoutMillis, int resetBurstLimit,
                           Duration resetWindow, int maxHeaderBytes) {
        if (maxHeaderBytes <= 0) {
            throw new IllegalArgumentException(
                "maxHeaderBytes must be positive: " + maxHeaderBytes);
        }
        this.maxHeaderBytes = maxHeaderBytes;
        if (resetBurstLimit < 0) {
            throw new IllegalArgumentException(
                "resetBurstLimit must be >= 0: " + resetBurstLimit);
        }
        if (resetWindow == null || resetWindow.isNegative()) {
            throw new IllegalArgumentException(
                "resetWindow must be non-negative: " + resetWindow);
        }
        this.socket = socket;
        this.inputStream = new ActivityInputStream(inputStream);
        this.writer = new Http2FrameWriter(outputStream);
        this.executor = executor;
        this.handler = handler;
        this.readTimeoutMillis = readTimeoutMillis;
        this.resetBurstLimit = resetBurstLimit;
        this.resetWindowNanos = resetWindow.toNanos();
        localSettings.set(new SettingParameter(SettingIdentifier.SETTINGS_MAX_FRAME_SIZE,
            FrameHeader.DEFAULT_MAX_FRAME_SIZE));
        localSettings.set(new SettingParameter(SettingIdentifier.SETTINGS_INITIAL_WINDOW_SIZE, DEFAULT_WINDOW_SIZE));
        localSettings.set(new SettingParameter(
            SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, MAX_CONCURRENT_STREAMS));
        localSettings.set(new SettingParameter(
            SettingIdentifier.SETTINGS_MAX_HEADER_LIST_SIZE, maxHeaderBytes));
    }

    void lock() {
        writer.lock();
    }

    void unlock() {
        writer.unlock();
    }

    public boolean isClosed() {
        return closed.get();
    }

    public boolean hasOpenStreams() {
        return !streams.isEmpty();
    }

    Settings remoteSettings() {
        return remoteSettings;
    }

    Settings localSettings() {
        return localSettings;
    }

    HPackContext hpack() {
        return hpack;
    }

    public void close() {
        if (closed.compareAndSet(false, true)) {
            synchronized (idleLock) {
                idleGeneration++;
            }
            // Wake writers blocked on flow control — they re-check closed and exit.
            unparkWindowWaiters();
            for (var stream : streams.values()) stream.closeForConnectionShutdown();
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    /** Invalidates a pending idle check when a new stream opens. */
    void onStreamOpened() {
        synchronized (idleLock) {
            idleGeneration++;
        }
    }

    /**
     * Called after the last stream leaves the map. Arms the connection idle
     * timeout even when the reader is already blocked in a socket read with
     * the active-stream timeout (0).
     */
    void onStreamsDrained() {
        long generation;
        synchronized (idleLock) {
            idleSinceNanos = System.nanoTime();
            generation = ++idleGeneration;
        }
        if (readTimeoutMillis > 0 && !closed.get()) {
            IDLE_MONITOR.schedule(
                () -> checkIdle(generation),
                readTimeoutMillis,
                TimeUnit.MILLISECONDS);
        }
    }

    private void checkIdle(long generation) {
        synchronized (idleLock) {
            if (closed.get() || generation != idleGeneration || !streams.isEmpty()) {
                return;
            }
            long budget = TimeUnit.MILLISECONDS.toNanos(readTimeoutMillis);
            long since = Math.max(idleSinceNanos, lastActivityNanos);
            long remaining = budget - (System.nanoTime() - since);
            if (remaining > 0) {
                long remainingMs = Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining));
                IDLE_MONITOR.schedule(
                    () -> checkIdle(generation),
                    remainingMs,
                    TimeUnit.MILLISECONDS);
                return;
            }
            // Hold idleLock across the close decision so a new stream or an
            // arriving byte cannot slip in between the check and close().
            close();
        }
    }

    /** Reads and verifies the client connection preface. */
    public boolean hasProperPreface() throws IOException {
        byte[] buffer = new byte[PREFACE.length()];
        FrameSerializer.readFully(inputStream, buffer);
        return PREFACE.equals(new String(buffer, StandardCharsets.US_ASCII));
    }

    void writeFrame(byte[]... frames) throws IOException {
        writer.writeFrame(frames);
    }

    void writeDataFrame(byte[] header, byte[] payload, int offset, int length)
            throws IOException {
        writer.writeDataFrame(header, payload, offset, length);
    }

    public void handle() throws IOException {
        try {
            processFrames();
        } catch (Http2Exception e) {
            LOG.debug("H2 error", e);
            sendGoAway(e.errorCode());
            throw e;
        }
    }

    private void processFrames() throws IOException {
        var headerBlock = new HeaderBlockState(maxHeaderBytes);

        while (!closed.get()) {
            updateReadTimeout();
            var frame = FrameSerializer.deserialize(
                inputStream, FrameHeader.DEFAULT_MAX_FRAME_SIZE, frameHeaderBuffer);
            int streamId = frame.header().streamId();
            Http2FrameValidator.requireClientStreamId(streamId);

            switch (frame) {
                case SettingsFrame settings -> {
                    // RFC 7540 §4.3: a header block may be interrupted only
                    // by CONTINUATION; any other frame is a connection error.
                    Http2FrameValidator.requireNotInHeaderBlock(
                        headerBlock.inHeaders);
                    if (settings.header().flags().contains(FrameFlag.ACK)) {
                        continue;
                    }
                    updateRemoteSettings(settings);
                    sendSettingsAck();
                    continue;
                }
                case GoawayFrame goaway -> {
                    Http2FrameValidator.requireNotInHeaderBlock(
                        headerBlock.inHeaders);
                    if (goaway.errorCode != Http2ErrorCode.NO_ERROR)
                        throw new IOException("GOAWAY");
                    // RFC 7540 §6.8: after receiving GOAWAY the endpoint must
                    // not create new streams — new HEADERS are RST'd below.
                    goawaySentOrReceived = true;
                    continue;
                }
                case PingFrame ping -> {
                    Http2FrameValidator.requireNotInHeaderBlock(
                        headerBlock.inHeaders);
                    if (!ping.header().flags().contains(FrameFlag.ACK))
                        sendPingAck(ping);
                    continue;
                }
                case WindowUpdateFrame windowUpdate -> {
                    Http2FrameValidator.requireNotInHeaderBlock(
                        headerBlock.inHeaders);
                    if (streamId == 0) {
                        int increment = windowUpdate.increment();
                        Http2FrameValidator.requirePositiveWindowIncrement(
                            increment);
                        if (Http2FrameValidator.sendWindowOverflow(
                                sendWindow.addAndGet(increment))) {
                            throw new Http2Exception(
                                Http2ErrorCode.FLOW_CONTROL_ERROR);
                        }
                        unparkWindowWaiters();
                        continue;
                    }
                    // Stream-level WINDOW_UPDATE dispatches below.
                }
                case NotImplementedFrame ignored -> {
                    Http2FrameValidator.requireNotInHeaderBlock(
                        headerBlock.inHeaders);
                    // RFC 7540 §5.5: ignore unknown/unimplemented frames.
                    continue;
                }
                case DataFrame dataFrame -> {
                    Http2FrameValidator.requireNotInHeaderBlock(
                        headerBlock.inHeaders);
                    if (streamId == 0) {
                        throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR);
                    }
                    int flowLength = dataFrame.flowLength();
                    if (flowLength > receiveWindow.get()) {
                        throw new Http2Exception(
                            Http2ErrorCode.FLOW_CONTROL_ERROR);
                    }
                    receiveWindow.addAndGet(-flowLength);
                    if (receiveWindow.get() < DEFAULT_WINDOW_SIZE / 10) {
                        sendConnectionWindowUpdate();
                    }
                }
                case HeadersFrame headers -> {
                    if (streamId == 0) {
                        throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR);
                    }
                    Http2FrameValidator.requireNotInHeaderBlock(
                        headerBlock.inHeaders);
                    headerBlock.add(headers.headerBlock());
                    var flags = headers.header().flags();
                    // END_STREAM may ride on the first HEADERS frame of a
                    // fragmented block and must survive its CONTINUATIONs.
                    headerBlock.endStream = flags.contains(FrameFlag.END_STREAM);
                    if (!flags.contains(FrameFlag.END_HEADERS)) {
                        headerBlock.start(streamId);
                        continue;
                    }
                    // END_HEADERS set — fall through to shared handling below.
                }
                case ContinuationFrame continuation -> {
                    if (!headerBlock.inHeaders
                            || streamId != headerBlock.openStreamId) {
                        throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR);
                    }
                    headerBlock.add(continuation.headerBlock());
                    if (!continuation.header().flags()
                            .contains(FrameFlag.END_HEADERS)) {
                        continue;
                    }
                    // Fall through to shared handling once the block completes.
                }
                case PriorityFrame ignored -> {
                    Http2FrameValidator.requireNotInHeaderBlock(
                        headerBlock.inHeaders);
                    if (streamId == 0) {
                        throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR);
                    }
                    continue;
                }
                case PushPromiseFrame ignored -> {
                    throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR);
                }
                case ResetStreamFrame ignored -> {
                    Http2FrameValidator.requireNotInHeaderBlock(
                        headerBlock.inHeaders);
                    // Any RST_STREAM (even error code 0) terminates the target
                    // stream — close it so the handler and stream state are
                    // released instead of leaking.
                    if (streamId == 0) {
                        throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR);
                    }
                    var resetTarget = streams.get(streamId);
                    if (resetTarget != null) {
                        notePeerReset(resetTarget);
                        resetTarget.resetByPeer();
                    } else if (streamId > lastSeenStreamId) {
                        throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR);
                    }
                    continue;
                }
            }

            var target = streams.get(streamId);
            if (target == null && lastSeenStreamId < streamId) {
                // Only a HEADERS/CONTINUATION block can open a new stream.
                // DATA, WINDOW_UPDATE (and other frames) on an idle stream are
                // connection errors, not malformed new requests.
                if (frame.header().type() != FrameType.HEADERS
                        && frame.header().type() != FrameType.CONTINUATION) {
                    throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR);
                }
                // New stream: reject when GOAWAY was exchanged (RFC 7540
                // §6.8, peer may retry on a fresh connection) or the
                // concurrent-stream cap is reached (RFC 7540 §5.1.2,
                // streams.size() is the open-stream count because close()
                // removes from the map).
                if (goawaySentOrReceived || streams.size() >= MAX_CONCURRENT_STREAMS) {
                    rejectNewStream(
                        Http2ErrorCode.REFUSED_STREAM, streamId, headerBlock);
                    continue;
                }
                boolean requestEndStream = headerBlock.endStream;
                HeaderFields fields;
                try {
                    fields = decodeFields(headerBlock);
                    fields.validate();
                } catch (Http2Exception e) {
                    // Header semantics are per-stream (RFC 9113 §8.2.1): reset
                    // this stream instead of tearing down every concurrent one.
                    // HPACK/compression failures stay connection-level.
                    if (e.errorCode() == Http2ErrorCode.COMPRESSION_ERROR) throw e;
                    // The block was already decoded (that is where validation
                    // ran): resetting the stream must not decode it again, or
                    // its incremental-index entries would enter the dynamic
                    // table twice and desync every later block.
                    resetRefusedStream(Http2ErrorCode.PROTOCOL_ERROR, streamId, headerBlock);
                    continue;
                }

                Map<String, List<String>> requestHeaders =
                    new LinkedHashMap<>(fields.size() * 2);
                for (var headerField : fields.fields()) {
                    if (headerField.value != null) {
                        // Pseudo-header names stay as-is (":path"); regular
                        // names are lower-cased here so every consumer (the
                        // transport, Host/:authority checks, Content-Length)
                        // reads the same key format.
                        String key = headerField.isPseudoHeader()
                            ? headerField.normalizedName
                            : headerField.name.toLowerCase(java.util.Locale.ROOT);
                        requestHeaders.computeIfAbsent(
                            key, k -> new ArrayList<>(4)).add(headerField.value);
                    }
                }

                headerBlock.reset();
                target = new Http2Stream(streamId, this, requestHeaders, handler);
                streams.put(streamId, target);
                onStreamOpened();
                recordSeenStreamId(streamId);
                lastHandledStreamId = streamId;
                if (requestEndStream) {
                    target.markHalfClosed();
                }
                target.startRequest(executor);
                // Header block assembled — this frame consumed, skip dispatch.
                continue;
            } else if (target != null
                    && (frame.header().type() == FrameType.HEADERS
                        || frame.header().type() == FrameType.CONTINUATION)) {
                // Trailer header block (RFC 9113 §8.1.2.2) on a stream that
                // already received its request headers. Decode it so the
                // HPACK dynamic table stays in sync with the peer, even when
                // the stream state itself makes the frame invalid.
                // Field-semantics errors are stream-level (RFC 9113 §8.2.1);
                // HPACK compression failures stay connection-level.
                boolean requestEnded = target.isHalfClosed();
                try {
                    var fields = decodeFields(headerBlock);
                    if (!requestEnded) {
                        fields.validateTrailers();
                    }
                } catch (Http2Exception e) {
                    headerBlock.reset();
                    if (e.errorCode() == Http2ErrorCode.COMPRESSION_ERROR) throw e;
                    target.markAborted();
                    sendResetStream(Http2ErrorCode.PROTOCOL_ERROR, streamId);
                    target.close();
                    continue;
                }
                boolean trailerEndStream = headerBlock.endStream;
                headerBlock.reset();
                if (requestEnded) {
                    // END_STREAM already ended the request: headers after the
                    // end of the stream are a stream error, never a trailer.
                    target.markAborted();
                    sendResetStream(Http2ErrorCode.STREAM_CLOSED, streamId);
                    target.close();
                    continue;
                }
                if (!trailerEndStream) {
                    // Trailers must carry END_STREAM; otherwise the request
                    // would continue after its trailing header section.
                    target.markAborted();
                    sendResetStream(Http2ErrorCode.PROTOCOL_ERROR, streamId);
                    target.close();
                    continue;
                }
                // END_STREAM on the trailer ends the request body: wake the
                // body reader so handler body() returns EOF naturally. The
                // stream itself stays open until the response side finishes
                // and closes it (Http2OutputStream.close).
                target.markHalfClosed();
                target.wakeupBodyReader();
                continue;
            } else if (target == null) {
                if (streamId <= lastSeenStreamId) {
                    if ((frame.header().type() == FrameType.HEADERS
                            || frame.header().type() == FrameType.CONTINUATION)
                            && isSkippedStreamId(streamId)) {
                        // The lower identifier was skipped, never opened:
                        // opening it now reuses an unexpected stream id.
                        throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR);
                    }
                    if (frame.header().type() == FrameType.WINDOW_UPDATE) {
                        continue;
                    }
                    if (frame.header().type() == FrameType.HEADERS
                            || frame.header().type() == FrameType.CONTINUATION) {
                        // The stream is gone, but the header block still
                        // mutates the connection-level HPACK dynamic table.
                        try {
                            decodeFields(headerBlock);
                        } catch (Http2Exception e) {
                            if (e.errorCode() == Http2ErrorCode.COMPRESSION_ERROR) throw e;
                        } finally {
                            headerBlock.reset();
                        }
                    }
                    // The frame targets a closed stream; this is a stream
                    // error and must not terminate other active streams.
                    sendResetStream(Http2ErrorCode.STREAM_CLOSED, streamId);
                    continue;
                }
                throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR);
            }

            dispatchToStream(target, frame, streamId);
        }
    }

    /** Decodes a combined HPACK block into {@link HeaderFields}, applying
     *  per-field validity rules (pseudo-header placement, prohibited
     *  connection-specific fields). */
    private HeaderFields decodeFields(HeaderBlockState headerBlock)
            throws IOException {
        var fields = new HeaderFields();
        for (var field : hpack.decode(headerBlock.combined(), maxHeaderBytes)) {
            fields.add(field);
        }
        return fields;
    }

    /** Rejects a new-stream header block with the given error and clears the
     *  in-progress block state. */
    private void rejectNewStream(Http2ErrorCode code, int streamId,
                                 HeaderBlockState headerBlock) throws IOException {
        // (decodeFields below is required: this overload is used when the block
        // has not been decoded yet, e.g. the concurrent-stream limit.)
        recordSeenStreamId(streamId);
        // Deliberately not lastHandledStreamId: nothing was dispatched, so
        // a later GOAWAY must not claim this stream as possibly handled.
        // The block must still be decoded: HPACK is connection-level state, and
        // skipping a refused block desyncs every later dynamic-table index.
        try {
            decodeFields(headerBlock);
        } catch (Http2Exception e) {
            if (e.errorCode() == Http2ErrorCode.COMPRESSION_ERROR) throw e;
        } finally {
            headerBlock.reset();
        }
        sendResetStream(code, streamId);
    }

    /** Resets a stream whose header block has already been decoded. */
    private void resetRefusedStream(Http2ErrorCode code, int streamId,
                                    HeaderBlockState headerBlock) throws IOException {
        recordSeenStreamId(streamId);
        headerBlock.reset();
        sendResetStream(code, streamId);
    }

    /**
     * Accounts one inbound RST_STREAM against the burst guard, but only for
     * the asymmetric shape: the target stream is still alive and the server
     * has not committed a response yet. Resets for already-reaped streams
     * cost nothing (the lookup above missed), and post-response cancels are
     * ordinary client behavior — neither may trip the breaker.
     */
    void notePeerReset(Http2Stream target) throws IOException {
        if (!target.isCommitted()) {
            noteInboundReset();
        }
    }

    /**
     * Sliding-window inbound-RST accounting. Called once per qualifying
     * RST_STREAM (see {@link #notePeerReset}) on the single reader thread,
     * so no synchronization is needed. Past the burst limit it throws a
     * connection error with ENHANCE_YOUR_CALM; {@link #handle()} turns that
     * into the GOAWAY write plus connection teardown.
     */
    private void noteInboundReset() throws IOException {
        if (resetBurstLimit <= 0) {
            return;
        }
        long now = System.nanoTime();
        if (now - resetWindowStartNanos >= resetWindowNanos) {
            resetWindowStartNanos = now;
            resetCountInWindow = 0;
        }
        if (++resetCountInWindow > resetBurstLimit) {
            LOG.warn(
                "H2 rapid-reset suspected ({} resets in window) — closing connection with GOAWAY(ENHANCE_YOUR_CALM)",
                resetCountInWindow
            );
            throw new Http2Exception(
                Http2ErrorCode.ENHANCE_YOUR_CALM, "rapid reset burst");
        }
    }

    /** Dispatches a frame to a stream, converting stream errors into a reset
     *  without tearing down the multiplexed connection. */
    private void dispatchToStream(Http2Stream target, Http2Frame frame,
                                  int streamId) throws IOException {
        try {
            target.dispatch(frame, executor);
        } catch (Http2Exception e) {
            // A stream error must not tear down the multiplexed connection.
            target.markAborted();
            sendResetStream(e.errorCode(), streamId);
            target.close();
        }
    }

    /** In-progress HEADERS/CONTINUATION header block. Tracks the raw fragment
     *  bytes (bounded by {@link #maxHeaderBytes}) and whether the
     *  block carries END_STREAM, so the stream can be marked half-closed once
     *  the block completes. */
    private static final class HeaderBlockState {
        /** Zero-length fragments cost no bytes; without a count cap a peer
         *  could append them forever without ever tripping the byte limit. */
        static final int MAX_FRAGMENTS = 1024;
        final List<byte[]> fragments = new ArrayList<>();
        final int limit;
        int size;
        boolean inHeaders;
        int openStreamId;
        boolean endStream;

        HeaderBlockState(int limit) {
            this.limit = limit;
        }

        void add(byte[] block) throws Http2Exception {
            if (size + block.length > limit) {
                throw new Http2Exception(Http2ErrorCode.COMPRESSION_ERROR,
                    "Header block exceeds " + limit + " bytes");
            }
            if (fragments.size() >= MAX_FRAGMENTS) {
                throw new Http2Exception(Http2ErrorCode.COMPRESSION_ERROR,
                    "Header block exceeds " + MAX_FRAGMENTS + " fragments");
            }
            fragments.add(block);
            size += block.length;
        }

        void start(int streamId) {
            inHeaders = true;
            openStreamId = streamId;
        }

        byte[] combined() {
            return Bytes.combine(fragments);
        }

        void reset() {
            fragments.clear();
            size = 0;
            inHeaders = false;
            openStreamId = 0;
            endStream = false;
        }
    }

    /**
     * Applies the read idle timeout only when the connection is truly idle
     * (no open streams). While any stream is active the socket read blocks
     * indefinitely — a slow client pausing mid-request must not tear down
     * the whole multiplexed connection. Called at a frame boundary, so the
     * SO_TIMEOUT change never splits a partially-read frame.
     */
    /**
     * Advances the highest seen client stream id and records any odd ids the
     * peer skipped between the previous id and this one.
     */
    private void recordSeenStreamId(int streamId) {
        int low = lastSeenStreamId == 0 ? 1 : lastSeenStreamId + 2;
        int high = streamId - 2;
        if (low <= high) {
            skippedStreamRanges.add(new int[]{low, high});
        }
        lastSeenStreamId = streamId;
    }

    /** Whether {@code streamId} is in a recorded skipped (never-opened) range. */
    private boolean isSkippedStreamId(int streamId) {
        int low = 0;
        int high = skippedStreamRanges.size() - 1;
        while (low <= high) {
            int mid = (low + high) >>> 1;
            int[] range = skippedStreamRanges.get(mid);
            if (streamId < range[0]) {
                high = mid - 1;
            } else if (streamId > range[1]) {
                low = mid + 1;
            } else {
                return true;
            }
        }
        return false;
    }

    private void updateReadTimeout() throws IOException {
        int timeout = streams.isEmpty() ? readTimeoutMillis : 0;
        if (timeout != currentSoTimeout) {
            socket.setSoTimeout(timeout);
            currentSoTimeout = timeout;
        }
    }

    /**
     * Records inbound activity as bytes arrive rather than only when a whole
     * frame has been deserialized. The idle monitor can then tell a connection
     * blocked waiting for its next frame from one whose frame is already in
     * progress: a slow HEADERS or DATA frame that crosses the idle deadline
     * must not be killed halfway through the wire read.
     */
    private final class ActivityInputStream extends java.io.FilterInputStream {
        ActivityInputStream(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            int value = super.read();
            if (value >= 0) {
                synchronized (idleLock) {
                    lastActivityNanos = System.nanoTime();
                }
            }
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int read = super.read(buffer, offset, length);
            if (read > 0) {
                synchronized (idleLock) {
                    lastActivityNanos = System.nanoTime();
                }
            }
            return read;
        }
    }

    private void updateRemoteSettings(SettingsFrame settingsFrame) throws IOException {
        for (var parameter : settingsFrame.params) {
            long oldWindow = remoteSettings.getOrDefault(
                    SettingIdentifier.SETTINGS_INITIAL_WINDOW_SIZE,
                    SettingParameter.DEFAULT_INITIAL_WINDOW_SIZE).value;
            if (parameter.identifier == SettingIdentifier.SETTINGS_INITIAL_WINDOW_SIZE) {
                if (parameter.value > Integer.MAX_VALUE)
                    throw new Http2Exception(Http2ErrorCode.FLOW_CONTROL_ERROR);
                long delta = parameter.value - oldWindow;
                for (var stream : streams.values()) {
                    if (stream.sendWindow.get() + delta > Integer.MAX_VALUE) {
                        throw new Http2Exception(Http2ErrorCode.FLOW_CONTROL_ERROR);
                    }
                }
                for (var stream : streams.values())
                    stream.sendWindow.addAndGet(delta);
                // SETTINGS can unblock writers without a WINDOW_UPDATE.
                unparkWindowWaiters();
            } else if (parameter.identifier == SettingIdentifier.SETTINGS_MAX_FRAME_SIZE) {
                peerMaxFrameSize = (int) Math.min(parameter.value, FrameHeader.MAX_FRAME_SIZE);
            } else if (parameter.identifier == SettingIdentifier.SETTINGS_HEADER_TABLE_SIZE) {
                // RFC 7540 §6.5.2: SETTINGS_HEADER_TABLE_SIZE is a 32-bit
                // unsigned value. The wire parse is unsigned (a wire
                // "negative" is a large positive), so an out-of-range value
                // can only reach this point through a programmatically built
                // SettingsFrame — reject it as a connection error like the
                // ENABLE_PUSH check below instead of letting a negative cap
                // poison the HPACK decoder state.
                if (parameter.value < 0 || parameter.value > 0xFFFFFFFFL)
                    throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR);
                // RFC 7541 §6.3: this is the peer's *decoder* capacity, i.e. a
                // bound on our encoder's dynamic table. Our decoder is bounded
                // by the value we advertised (never sent: the default 4096);
                // applying the peer's value here rejected legal HPACK state
                // when a client announced 0 while still indexing against 4096.
            } else if (parameter.identifier == SettingIdentifier.SETTINGS_ENABLE_PUSH) {
                // RFC 7540 §6.5.2: ENABLE_PUSH is sent by clients (it disables
                // server push); any value other than 0 or 1 is a connection error.
                if (parameter.value != 0 && parameter.value != 1)
                    throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR);
            }
            remoteSettings.set(parameter);
        }
    }

    /** Applies the client SETTINGS payload carried by an h2c Upgrade header. */
    public void applyUpgradeSettings(SettingsFrame settingsFrame) throws IOException {
        updateRemoteSettings(settingsFrame);
    }

    /**
     * Registers stream 1 for an h2c upgrade (RFC 7540 §3.2). The HTTP/1.1
     * request that negotiated the upgrade becomes stream 1, implicitly
     * half-closed from the client side — the client never sends HEADERS for
     * it. Must be invoked after the server connection preface (SETTINGS) has
     * been written so a fast handler cannot put response frames ahead of our
     * preface.
     */
    public void registerUpgradeStream(Map<String, List<String>> requestHeaders)
            throws IOException {
        if (lastSeenStreamId != 0)
            throw new IllegalStateException("upgrade stream 1 already in use");
        var target = new Http2Stream(1, this, requestHeaders, handler);
        streams.put(1, target);
        recordSeenStreamId(1);
        lastHandledStreamId = 1;
        target.markHalfClosed();
        target.startRequest(executor);
    }

    public void sendMySettings() throws IOException {
        var sf = new SettingsFrame(new FrameHeader(0, FrameType.SETTINGS, FrameFlag.NONE, 0));
        localSettings.forEach(sf.params::add);
        writeFrame(sf.encode());
    }

    private void sendSettingsAck() throws IOException {
        writeFrame(FrameHeader.encode(0, FrameType.SETTINGS,
            FrameFlag.FlagSet.of(FrameFlag.ACK), 0));
    }

    private void sendConnectionWindowUpdate() throws IOException {
        int current = receiveWindow.get();
        int increment = DEFAULT_WINDOW_SIZE - current;
        receiveWindow.addAndGet(increment);
        writeFrame(new WindowUpdateFrame(0, increment).encode());
    }

    public void sendGoAway(Http2ErrorCode errorCode) throws IOException {
        // Sending GOAWAY has the same effect as receiving one (RFC 7540
        // §6.8): no new streams may be created afterwards.
        goawaySentOrReceived = true;
        writeFrame(new GoawayFrame(errorCode, lastHandledStreamId).encode());
    }

    public void sendResetStream(Http2ErrorCode errorCode, int streamId) throws IOException {
        writeFrame(new ResetStreamFrame(errorCode, streamId).encode());
    }

    private void sendPingAck(PingFrame pingFrame) throws IOException {
        writeFrame(new PingFrame(pingFrame).encode());
    }

    @FunctionalInterface
    public interface StreamHandler {
        void handle(Http2Stream stream, InputStream inputStream, OutputStream outputStream,
                    Map<String, List<String>> headers) throws IOException;
    }
}
