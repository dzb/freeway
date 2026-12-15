package com.jujin.freeway.boot.internal;

import java.io.IOException;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.Watchable;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which event batches require a reload. OVERFLOW is the case hot reload used
 * to miss: its context is null, so a "did a watched file change?" test answers
 * no while the change it describes may be the watched file's own.
 */
class ConfigFileWatcherTest {

    private static final Path DIR = Path.of("/config").toAbsolutePath();
    private static final Path WATCHED = DIR.resolve("application.properties");
    private static final Set<Path> WATCHED_FILES = Set.of(WATCHED);

    @Test
    void aWatchedFileChangeRequiresAReload() {
        assertTrue(ConfigFileWatcher.touched(
            key(event(StandardWatchEventKinds.ENTRY_MODIFY, "application.properties")),
            WATCHED_FILES));
    }

    @Test
    void aSiblingFileChangeDoesNot() {
        assertFalse(ConfigFileWatcher.touched(
            key(event(StandardWatchEventKinds.ENTRY_MODIFY, "other.properties")),
            WATCHED_FILES));
    }

    @Test
    void anOverflowForcesAReloadBecauseTheDroppedEventMayBeOurs() {
        assertTrue(ConfigFileWatcher.touched(
            key(event(StandardWatchEventKinds.OVERFLOW, null)),
            WATCHED_FILES),
            "dropped events leave the config stale for as long as the next save");
    }

    @Test
    void anEventWithNoContextThatIsNotAnOverflowIsIgnored() {
        assertFalse(ConfigFileWatcher.touched(
            key(event(StandardWatchEventKinds.ENTRY_MODIFY, null)),
            WATCHED_FILES));
    }

    @Test
    void deletingOneWatchedDirectoryDoesNotStopWatchingOthers() throws Exception {
        Path dir = Path.of("watched").toAbsolutePath().normalize();
        Path file = dir.resolve("application.properties");
        FakeWatchService service = new FakeWatchService();
        AtomicInteger reloads = new AtomicInteger();
        ConfigFileWatcher watcher = new ConfigFileWatcher(
            Set.of(file), reloads::incrementAndGet, service);
        Thread loop = Thread.ofVirtual().start(watcher::watchLoop);
        try {
            // First batch is the deleted directory (reset returns false);
            // second batch belongs to another still-live watched directory.
            service.keys.offer(key(dir, false));
            service.keys.offer(key(dir, true,
                event(StandardWatchEventKinds.ENTRY_MODIFY, "application.properties")));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (reloads.get() == 0 && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertEquals(1, reloads.get(),
                "a deleted watched directory must not stop the watcher for other directories");
        } finally {
            watcher.close();
            loop.join(5000);
        }
    }

    private static final class FakeWatchService implements WatchService {
        final BlockingQueue<WatchKey> keys = new LinkedBlockingQueue<>();
        volatile boolean closed;

        @Override
        public WatchKey poll() {
            return keys.poll();
        }

        @Override
        public WatchKey poll(long timeout, TimeUnit unit) throws InterruptedException {
            WatchKey key = keys.poll(timeout, unit);
            if (key != null) {
                return key;
            }
            if (closed) {
                throw new ClosedWatchServiceException();
            }
            return null;
        }

        @Override
        public WatchKey take() throws InterruptedException {
            while (true) {
                if (closed) {
                    throw new ClosedWatchServiceException();
                }
                WatchKey key = keys.poll(20, TimeUnit.MILLISECONDS);
                if (key != null) {
                    return key;
                }
            }
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    // ── fakes: the decision is pure over the event batch ────────────────────

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static WatchEvent<?> event(WatchEvent.Kind<?> kind, String name) {
        // ENTRY_MODIFY is a Kind<Path>, OVERFLOW a Kind<Object> — the raw
        // factory covers both without inventing a second fake.
        return new WatchEvent() {
            @Override
            public WatchEvent.Kind kind() {
                return kind;
            }

            @Override
            public int count() {
                return 1;
            }

            @Override
            public Object context() {
                return name == null ? null : Path.of(name);
            }
        };
    }

    private static WatchKey key(WatchEvent<?>... events) {
        return key(DIR, true, events);
    }

    private static WatchKey key(Path watchable, boolean resetResult, WatchEvent<?>... events) {
        return new WatchKey() {
            @Override
            public boolean isValid() {
                return true;
            }

            @Override
            public List<WatchEvent<?>> pollEvents() {
                return List.of(events);
            }

            @Override
            public boolean reset() {
                return resetResult;
            }

            @Override
            public void cancel() {
            }

            @Override
            public Watchable watchable() {
                return watchable;
            }
        };
    }
}
