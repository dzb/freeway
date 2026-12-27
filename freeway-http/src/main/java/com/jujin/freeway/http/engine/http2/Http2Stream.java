package com.jujin.freeway.http.engine.http2;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 * HTTP/2 stream processor. Represents a single HTTP/2 request/response stream,
 * managing stream state, flow control, I/O adapters, and async request processing.
 * Response framing is delegated to {@link Http2ResponseWriter}.
 */
public final class Http2Stream {
    private static final Logger LOG = LoggerFactory.getLogger(Http2Stream.class);
    private static final FrameFlag.FlagSet END_STREAM = FrameFlag.FlagSet.of(FrameFlag.END_STREAM);

    /** stream-level send window */
    final AtomicLong sendWindow = new AtomicLong(65535);
    private final int streamId;
    private final int initialWindowSize;
    private final Http2Connection connection;
    private final Map<String, List<String>> requestHeaders;
    private final DataIn dataIn;
    final OutputStream outputStream;
    private final Http2Connection.StreamHandler handler;
    final Map<String, List<String>> responseHeaders = new LinkedHashMap<>(16);

    private final AtomicLong receiveWindow = new AtomicLong(65535);
    private final AtomicBoolean handlingRequest = new AtomicBoolean();
    private final AtomicBoolean committed = new AtomicBoolean();
    private final AtomicBoolean responseAborted = new AtomicBoolean();
    private volatile Thread thread;
    private volatile boolean streamOpen = true;
    private volatile boolean halfClosed;
    private volatile boolean streamOutputClosed; // starts false
    /** Set when the peer cancelled the stream with RST_STREAM. Once true the
     *  stream is dead on both sides, so no response frames may be emitted and
     *  the handler's writes must fail cleanly instead of racing on the wire. */
    private volatile boolean peerReset;

    Http2Stream(int streamId, Http2Connection connection, Map<String, List<String>> requestHeaders,
                Http2Connection.StreamHandler handler) {
        this.streamId = streamId;
        this.connection = connection;
        this.requestHeaders = requestHeaders;
        this.handler = handler;
        this.dataIn = new DataIn();

        var remoteWindow = connection.remoteSettings().get(SettingIdentifier.SETTINGS_INITIAL_WINDOW_SIZE);
        if (remoteWindow != null) sendWindow.set((int) remoteWindow.value);

        var localWindow = connection.localSettings().get(SettingIdentifier.SETTINGS_INITIAL_WINDOW_SIZE);
        initialWindowSize = localWindow != null ? (int) localWindow.value : 65535;
        if (localWindow != null) receiveWindow.set((int) localWindow.value);

        // maxFrameSize is read dynamically from connection to follow settings changes

        this.outputStream = new Http2OutputStream(streamId);
    }

    public boolean isOpen() { return streamOpen; }

    boolean isHalfClosed() { return halfClosed; }

    /**
     * True once the server committed response bytes for this stream (response
     * HEADERS dispatched — every response path funnels through
     * {@link #writeResponseHeaders}, including the first DATA write). A peer
     * cancel arriving after this point is ordinary client behavior (got what
     * it needed, navigated away); a cancel before it is the asymmetric
     * rapid-reset shape, where the server paid handler work for no response.
     */
    public boolean isCommitted() { return committed.get(); }

    public void sendReset() throws IOException {
        sendReset(Http2ErrorCode.INTERNAL_ERROR);
    }

    public void sendReset(Http2ErrorCode code) throws IOException {
        if (!peerReset && streamOpen && !connection.isClosed()
                && responseAborted.compareAndSet(false, true)) {
            connection.sendResetStream(code, streamId);
            streamOutputClosed = true;
        }
    }

    /**
     * Marks the stream as reset by the server so {@link #close()} emits no
     * response frames. Once a RST_STREAM has been sent for a stream, no further
     * frames may be written for it (RFC 7540 §8.1) — writing a trailing
     * END_STREAM after a reset is a protocol violation and races with the
     * handler's own writes on the shared connection.
     */
    void markAborted() {
        responseAborted.set(true);
        // No further frames for this stream: the RST_STREAM has been sent, so
        // the output is closed as surely as in abortResponse(). Without this the
        // handler's next write would emit response frames after the reset.
        streamOutputClosed = true;
    }

    /**
     * Aborts the response after a framing violation (e.g. body length does
     * not match the advertised Content-Length). Sends exactly one
     * RST_STREAM(PROTOCOL_ERROR) and closes the stream so no END_STREAM or
     * further DATA is emitted for it.
     */
    public void abortResponse() throws IOException {
        abortResponse(Http2ErrorCode.PROTOCOL_ERROR);
    }

    public void abortResponse(Http2ErrorCode code) throws IOException {
        if (!peerReset && streamOpen && !connection.isClosed()
                && responseAborted.compareAndSet(false, true)) {
            connection.sendResetStream(code, streamId);
        }
        streamOutputClosed = true;
        close();
    }

    void markHalfClosed() {
        halfClosed = true;
    }

    /** Wakes a handler blocked in body() so it observes EOF once the request body ends. */
    void wakeupBodyReader() {
        dataIn.wakeupReader();
    }

    public void close() {
        streamOpen = false;
        boolean removed = connection.streams.remove(streamId, this);
        if (connection.isClosed()) {
            // A stream removed from the map before connection shutdown would
            // otherwise run its bounded upload linger unseen by close().
            dataIn.abort();
        }
        try { dataIn.close(); } catch (IOException ignored) {}
        // A RST received from the peer (or a server-initiated abort that already
        // sent RST) means the stream is dead on both sides — emit no response
        // frames; just release the handler and I/O. Writing a response here
        // would violate RFC 7540 §8.1 (no frames after RST) and race with the
        // handler's own writes on the shared connection.
        if (!peerReset && !responseAborted.get()) {
            try { outputStream.close(); } catch (IOException ignored) {}
        }
        var t = thread;
        if (t != null && t != Thread.currentThread()) t.interrupt();
        // Release a writer parked on flow control: this stream will never get
        // another WINDOW_UPDATE, and the park would otherwise resume as a spin.
        connection.unparkWindowWaiters();
        if (removed && connection.streams.isEmpty()) {
            connection.onStreamsDrained();
        }
    }

    /**
     * Connection shutdown must not wait out the per-stream upload linger:
     * that path exists to keep a still-open connection reusable, not to delay
     * closing a connection that is going away. End the input first so
     * {@link DataIn#close()} observes EOF immediately.
     */
    void closeForConnectionShutdown() {
        dataIn.abort();
        close();
    }

    /**
     * The peer cancelled this stream (RST_STREAM) — the single state transition
     * every live-reset path funnels through. Mark the stream dead on both
     * sides (writes fail cleanly, {@link #close()} emits no response frames)
     * AND end the input <em>before</em> closing: {@code DataIn.close()}'s drain
     * runs on this connection-reader thread, and with no reader parked yet an
     * unterminated input would park it waiting for bytes that can never arrive
     * — freezing the whole connection (the HEADERS-then-immediate-RST shape).
     * With the input ended, the drain reads EOF and any parked handler is
     * released by the unpark/interrupt in {@link #close()}.
     */
    void resetByPeer() {
        peerReset = true;
        halfClosed = true;
        close();
    }

    public void dispatch(Http2Frame frame, ExecutorService executor) throws IOException {
        switch (frame) {
            case HeadersFrame headers -> handleHeaderFrame(headers, executor);
            case ContinuationFrame continuation -> handleHeaderFrame(continuation, executor);
            case DataFrame dataFrame -> {
                if (halfClosed) throw new Http2Exception(Http2ErrorCode.STREAM_CLOSED);
                if (!streamOpen) throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR);
                // Enforce the stream-level receive window at frame receipt, not
                // only when the application reads, so a peer cannot overflow it.
                int flowLength = dataFrame.flowLength();
                if (flowLength > receiveWindow.get())
                    throw new Http2Exception(Http2ErrorCode.FLOW_CONTROL_ERROR);
                receiveWindow.addAndGet(-flowLength);
                if (dataFrame.body.length == 0) {
                    // An empty (or padding-only) DATA frame carries no body
                    // bytes, so it must not create a queue entry: the peer can
                    // send them without consuming flow-control credit, and an
                    // unbounded queue would exhaust memory.
                    if (flowLength > 0) {
                        // Padding consumes credit but has no read to return it.
                        receiveWindow.addAndGet(flowLength);
                        connection.writeFrame(new WindowUpdateFrame(streamId, flowLength).encode());
                    }
                } else {
                    dataIn.enqueue(dataFrame.body, flowLength);
                }
                if (dataFrame.header().flags().contains(FrameFlag.END_STREAM)) {
                    halfClosed = true;
                    dataIn.wakeupReader();
                }
            }
            case WindowUpdateFrame windowUpdate -> {
                int increment = windowUpdate.increment();
                Http2FrameValidator.requirePositiveWindowIncrement(increment);
                if (Http2FrameValidator.sendWindowOverflow(
                        sendWindow.addAndGet(increment))) {
                    responseAborted.set(true);
                    connection.sendResetStream(Http2ErrorCode.FLOW_CONTROL_ERROR, streamId);
                    close();
                }
                // Writers blocked on this stream's window re-check after wake.
                connection.unparkWindowWaiters();
            }
            case GoawayFrame ignored -> {}
            case PingFrame ignored -> {}
            case PriorityFrame ignored -> {}
            case PushPromiseFrame ignored -> {}
            case ResetStreamFrame ignored -> {}
            case SettingsFrame ignored -> {}
            case NotImplementedFrame ignored -> {}
        }
    }

    private void handleHeaderFrame(Http2Frame frame, ExecutorService executor)
            throws IOException {
        if (halfClosed) throw new Http2Exception(Http2ErrorCode.STREAM_CLOSED);
        // END_STREAM on HEADERS means no body, but only if END_HEADERS
        // is also set (header block complete). Otherwise CONTINUATION follows.
        if (frame.header().flags().contains(FrameFlag.END_STREAM)
                && frame.header().flags().contains(FrameFlag.END_HEADERS)) {
            halfClosed = true;
        }
        startRequest(executor);
    }

    public void writeResponseHeaders(boolean closeStream) throws IOException {
        if (committed.get()) return;
        if (peerReset || responseAborted.get() || !streamOpen) {
            throw new IOException("stream closed");
        }
        // The connection may have been closed (peer disconnect) while this
        // stream's handler was still running — writing into the dead
        // connection would throw from an already-closed stream. Surface a
        // clean IOException so the handler unwinds normally.
        if (connection.isClosed()) throw new IOException("connection closed");
        connection.lock();
        try {
            if (committed.get()) return;
            if (peerReset || responseAborted.get() || !streamOpen) {
                throw new IOException("stream closed");
            }
            // The peer's advertised SETTINGS_MAX_FRAME_SIZE bounds each frame:
            // a larger one is a connection error at its end, so an oversized
            // header block becomes HEADERS + CONTINUATION. One writeFrame call
            // keeps the sequence contiguous (RFC 9113 §6.10). Encoding can
            // fail (oversized response headers) before anything reaches the
            // wire, so the commit is only recorded after encoding succeeds.
            var frames = connection.hpack().encodeResponseHeaders(
                responseHeaders, streamId, closeStream, connection.peerMaxFrameSize);
            committed.set(true);
            connection.writeFrame(frames.toArray(byte[][]::new));
            if (closeStream) streamOutputClosed = true;
        } finally {
            connection.unlock();
        }
    }

    void startRequest(ExecutorService executor) throws IOException {
        if (!handlingRequest.compareAndSet(false, true))
            throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR);
        InputStream input = halfClosed ? InputStream.nullInputStream() : dataIn;
        executor.execute(() -> {
            thread = Thread.currentThread();
            try {
                handler.handle(this, input, outputStream, requestHeaders);
            } catch (IOException ex) {
                LOG.debug("H2 stream IO error", ex);
                close();
            }
        });
    }

    /** OutputStream adapter that writes HTTP/2 DATA frames with flow control and frame splitting. */
    private class Http2OutputStream extends OutputStream {
        private final int streamId;
        private boolean closed;

        Http2OutputStream(int streamId) { this.streamId = streamId; }

        @Override public void write(int b) throws IOException { write(new byte[]{(byte) b}); }
        @Override public void write(byte[] data) throws IOException { write(data, 0, data.length); }

        @Override
        public void write(byte[] data, int offset, int length) throws IOException {
            if (peerReset) throw new IOException("stream reset by peer");
            if (responseAborted.get() || !streamOpen) throw new IOException("stream closed");
            // HEADERS are not flow-controlled: commit them before waiting for a
            // DATA window (a peer can advertise INITIAL_WINDOW_SIZE=0 and wait
            // for the response head before opening the window).
            if (streamOutputClosed) throw new IOException("output closed");
            writeResponseHeaders(false);
            waitForSendWindow();

            while (length > 0) {
                if (peerReset) throw new IOException("stream reset by peer");
                if (responseAborted.get() || !streamOpen) throw new IOException("stream closed");
                int chunkSize = (int) Math.min(Math.min(length, connection.peerMaxFrameSize),
                    Math.min(connection.sendWindow.get(), sendWindow.get()));
                if (chunkSize <= 0) {
                    waitForSendWindow();
                    continue;
                }
                if (connection.sendWindow.addAndGet(-chunkSize) < 0) {
                    connection.sendWindow.addAndGet(chunkSize);
                    continue;
                }
                connection.writeDataFrame(
                    FrameHeader.encode(chunkSize, FrameType.DATA, FrameFlag.NONE, streamId),
                    data, offset, chunkSize);
                offset += chunkSize;
                length -= chunkSize;
                sendWindow.addAndGet(-chunkSize);
            }
        }

        /**
         * Blocks until BOTH the stream and connection send windows have
         * capacity (or the connection closes). Event-driven: parks instead of
         * polling, unparked by WINDOW_UPDATE (connection-level updates wake
         * windowWaiters too) or by connection close. Checking the connection
         * window here prevents a busy spin when other streams have consumed
         * the shared connection window while this stream's own window is open.
         */
        private void waitForSendWindow() throws IOException {
            while ((sendWindow.get() <= 0 || connection.sendWindow.get() <= 0)
                    && !connection.isClosed()) {
                // A stream the peer reset (or one whose output was closed) will
                // never receive another WINDOW_UPDATE: parking again would spin
                // forever as the interrupted park returns immediately.
                if (peerReset) throw new IOException("stream reset by peer");
                if (streamOutputClosed) throw new IOException("output closed");
                connection.windowWaiters.add(Thread.currentThread());
                try {
                    if ((sendWindow.get() > 0 && connection.sendWindow.get() > 0)
                            || connection.isClosed()) return;
                    LockSupport.park();
                } finally {
                    connection.windowWaiters.remove(Thread.currentThread());
                }
                if (Thread.interrupted()) {
                    throw new IOException("interrupted while waiting for the send window");
                }
            }
            if (peerReset) throw new IOException("stream reset by peer");
            if (streamOutputClosed) throw new IOException("output closed");
            if (connection.isClosed()) throw new IOException("connection closed");
        }

        @Override
        public void close() throws IOException {
            if (closed) return;
            try {
                if (connection.isClosed()) { committed.compareAndSet(false, true); return; }
                // A reset/aborted stream must never emit HEADERS or a trailing
                // END_STREAM DATA frame after its RST_STREAM.
                if (peerReset || responseAborted.get() || !streamOpen) return;
                writeResponseHeaders(false);
                if (!streamOutputClosed) {
                    connection.writeFrame(
                        FrameHeader.encode(0, FrameType.DATA, END_STREAM, streamId));
                }
                dataIn.close();
            } finally {
                closed = true;
                Http2Stream.this.close();
            }
        }

    }

    /** InputStream adapter that reads request body from DATA frames using park/unpark for blocking. */
    private class DataIn extends InputStream {

        /**
         * How much of an unread request body the server swallows after it has
         * already answered (linger close), and how long it waits for it.
         * Draining an upload to EOF keeps the connection reusable, which is
         * what a client wants after a 401/404/413 — but an unbounded drain
         * lets a slow uploader hold a stream and a virtual thread for as long
         * as it likes, and the body limit is not in this path at all. Past
         * either bound the stream is reset instead.
         */
        private static final int MAX_LINGER_BYTES = 64 * 1024;
        private static final long MAX_LINGER_NANOS = 500_000_000L; // 500 ms
        private final ConcurrentLinkedQueue<InboundData> queue = new ConcurrentLinkedQueue<>();
        private volatile Thread reader;
        private int offset;
        private long readSinceWindowUpdate;

        void enqueue(byte[] data, int flowLength) {
            queue.add(new InboundData(data, flowLength));
            wakeupReader();
        }

        /** Null-safe: the handler may not have entered read() yet, and an
         *  unpark of a null thread would NPE the connection's reader thread
         *  right out of the frame loop. */
        void wakeupReader() {
            Thread r = reader;
            if (r != null) {
                LockSupport.unpark(r);
            }
        }

        @Override
        public void close() throws IOException {
            if (Thread.currentThread() == reader || reader == null) {
                drainBounded();
            } else {
                LockSupport.unpark(reader);
            }
        }

        /** Ends input immediately for connection shutdown, bypassing linger. */
        void abort() {
            halfClosed = true;
            queue.clear();
            wakeupReader();
        }

        /**
         * Linger close: swallow at most {@link #MAX_LINGER_BYTES} bytes and
         * wait at most {@link #MAX_LINGER_NANOS} for them. Reaching either
         * bound resets the stream (RST_STREAM(NO_ERROR) — the response is
         * already complete, so this only says "stop sending"), which discards
         * the rest of the upload without touching the connection or its other
         * streams.
         */
        private void drainBounded() throws IOException {
            long deadline = System.nanoTime() + MAX_LINGER_NANOS;
            byte[] buffer = new byte[2048];
            int total = 0;
            while (total < MAX_LINGER_BYTES) {
                if (connection.isClosed()) {
                    return;
                }
                int wanted = Math.min(buffer.length, MAX_LINGER_BYTES - total);
                int read = read(buffer, 0, wanted, deadline);
                if (read == -1) {
                    return; // the body ended: the connection stays reusable
                }
                if (read < 0) {
                    break; // the peer went quiet: do not hold the thread
                }
                total += read;
            }
            if (halfClosed) {
                // The body ended exactly at the cap: END_STREAM already arrived,
                // so there is nothing to reset.
                return;
            }
            if (connection.isClosed()) {
                return;
            }
            halfClosed = true;
            connection.sendResetStream(Http2ErrorCode.NO_ERROR, streamId);
        }

        @Override
        public int read() throws IOException {
            byte[] single = new byte[1];
            return read(single, 0, 1) == -1 ? -1 : single[0] & 0xFF;
        }

        @Override
        public int read(byte[] buffer, int off, int len) throws IOException {
            return read(buffer, off, len, 0L);
        }

        /**
         * {@code deadlineNanos == 0} blocks indefinitely (the handler's own
         * read); a deadline makes the wait bounded and returns {@code -2} when
         * it expires with nothing read — the linger close's signal to reset
         * instead of waiting.
         */
        private int read(byte[] buffer, int off, int len, long deadlineNanos)
                throws IOException {
            int bytesRead = 0;
            try {
                reader = Thread.currentThread();
                while (len > 0) {
                    InboundData inbound;
                    while ((inbound = queue.peek()) == null) {
                        if (bytesRead > 0) return bytesRead;
                        if (connection.isClosed()) return -1;
                        if (halfClosed) return -1;
                        if (deadlineNanos != 0L) {
                            long remaining = deadlineNanos - System.nanoTime();
                            if (remaining <= 0L) {
                                return -2;
                            }
                            LockSupport.parkNanos(Math.min(remaining, 1_000_000L));
                        } else {
                            LockSupport.park();
                        }
                        if (Thread.interrupted()) throw new IOException("interrupted");
                    }
                    byte[] data = inbound.data();
                    if (data.length == 0) {
                        queue.poll();
                        readSinceWindowUpdate += inbound.flowLength();
                        continue;
                    }
                    int available = data.length - offset;
                    int toRead = Math.min(len, available);
                    System.arraycopy(data, offset, buffer, off, toRead);
                    offset += toRead;
                    off += toRead;
                    len -= toRead;
                    bytesRead += toRead;
                    if (offset == data.length) {
                        queue.poll();
                        offset = 0;
                        // Padding consumes flow-control credit too; body bytes
                        // are accounted for in the finally block below.
                        readSinceWindowUpdate += inbound.flowLength() - data.length;
                    }
                }
                return bytesRead;
            } finally {
                if (bytesRead > 0) {
                    readSinceWindowUpdate += bytesRead;
                    if (readSinceWindowUpdate >= initialWindowSize / 2) {
                        int increment = (int) readSinceWindowUpdate;
                        readSinceWindowUpdate = 0;
                        receiveWindow.addAndGet(increment);
                        connection.writeFrame(
                            new WindowUpdateFrame(streamId, increment).encode());
                    }
                }
            }
        }

        private record InboundData(byte[] data, int flowLength) {}
    }
}
