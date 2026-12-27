package com.jujin.freeway.http.engine.http2;

import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.Test;

/** A stream removed before connection shutdown must still skip the linger. */
class Http2StreamShutdownTest {

    @Test
    void closingAStreamAfterConnectionShutdownDoesNotLinger() throws Exception {
        try (Socket socket = new Socket();
             ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Http2Connection connection = new Http2Connection(
                socket, InputStream.nullInputStream(), OutputStream.nullOutputStream(),
                executor, (stream, in, out, headers) -> { }, 0);
            Http2Connection.StreamHandler handler =
                (stream, in, out, headers) -> { };
            Http2Stream stream = new Http2Stream(1, connection, Map.of(), handler);
            connection.close();

            assertTimeoutPreemptively(Duration.ofMillis(300), stream::close,
                "an unread upload must not hold a closing stream for the 500ms linger");
        }
    }
}
