package com.jujin.freeway.commons.logging;
import java.time.ZoneId;
import java.time.ZonedDateTime;

import java.io.BufferedOutputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Properties;
import java.util.Set;
import java.util.logging.ErrorManager;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.StreamHandler;
import java.util.zip.GZIPOutputStream;

/**
 * A JUL {@link Handler} that writes to rotating log files with industry-standard
 * time + size dual rotation and optional GZIP compression.
 *
 * <h3>Rotation</h3>
 * The <b>current</b> log file lives at the configured path (e.g.
 * {@code logs/app.log}). When rotation triggers, it is renamed to a
 * date-stamped archive name and a fresh file takes its place:
 * <pre>{@code
 * logs/app.log                          ← current
 * logs/app.2026-06-30.log              ← previous day (rotated)
 * logs/app.2026-06-30.log.gz           ← compressed after rotation
 * logs/app.2026-06-29.1.log.gz         ← size-rotated within the same day
 * }</pre>
 *
 * <h3>Triggers</h3>
 * <ul>
 *   <li><b>Period boundary</b> — the first write of a new day (the default),
 *       ISO week ({@code rotate=weekly}) or calendar month
 *       ({@code rotate=monthly}) rotates the previous file. A weekly archive
 *       is named by its week's Monday and a monthly archive by the first of
 *       the month, so every filename still carries one plain date and the
 *       retention purge needs no second format.</li>
 *   <li><b>Size threshold</b> — when the current file exceeds
 *       {@code maxSize}, it is rotated with an incrementing index.</li>
 * </ul>
 *
 * <h3>Configuration</h3>
 * <pre>{@code
 * # System properties (also settable via -D flags):
 * freeway.log.file=logs/app.log
 * freeway.log.file.rotate=daily         # daily (default) | weekly | monthly
 * freeway.log.file.max-size=268435456   # 256 MB
 * freeway.log.file.max-history=30       # days
 * freeway.log.file.compress=true
 * freeway.log.file.flush-interval=250   # ms between background flushes; 0 = flush per record
 * }</pre>
 *
 * <p>All settings have sensible defaults. File logging is auto-activated
 * at startup; use {@code -Dfreeway.log.file=off} to disable.
 *
 * <p>Built entirely on JDK APIs — no external dependencies.
 */
public final class JULFileHandler extends StreamHandler {

    static final long DEFAULT_MAX_SIZE = 256L * 1024 * 1024; // 256 MB
    static final int DEFAULT_MAX_HISTORY = 30; // days
    static final boolean DEFAULT_COMPRESS = true;
    static final RotatePeriod DEFAULT_ROTATE = RotatePeriod.DAILY;

    /** The time boundary that archives the current file. */
    public enum RotatePeriod {
        /** Rotate at local midnight; archives are named by that date. */
        DAILY,
        /** Rotate at the ISO-week boundary (Monday 00:00); archives are named by the week's Monday. */
        WEEKLY,
        /** Rotate at the calendar-month boundary; archives are named by the first of the month. */
        MONTHLY;

        /** Parses {@code daily} / {@code weekly} / {@code monthly} (case-insensitive); anything else is rejected. */
        public static RotatePeriod parse(String value) {
            if (value == null || value.isBlank()) {
                return DEFAULT_ROTATE;
            }
            return switch (value.trim().toLowerCase(java.util.Locale.ROOT)) {
                case "daily" -> DAILY;
                case "weekly" -> WEEKLY;
                case "monthly" -> MONTHLY;
                default -> throw new IllegalArgumentException(
                    "Invalid rotate period '" + value
                        + "' (expected daily, weekly or monthly)");
            };
        }
    }

    /**
     * Default interval between background flushes (milliseconds). Log records
     * are buffered and flushed together at this cadence instead of flushing
     * after every record, which avoids one write syscall per log line.
     * Set {@code freeway.log.file.flush-interval=0} to flush after every
     * record (maximum durability, lower throughput).
     */
    static final long DEFAULT_FLUSH_INTERVAL_MS = 250;

    private static final DateTimeFormatter DATE_FMT =
        DateTimeFormatter.ofPattern("yyyy-MM-dd");

    /** Daemon thread for async GZIP compression so rotation never blocks logging. */
    private static final ExecutorService COMPRESSOR =
        Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("freeway-log-compressor").factory());
    private static final java.util.concurrent.atomic.AtomicInteger ACTIVE_HANDLERS =
        new java.util.concurrent.atomic.AtomicInteger();

    /** The registered hook, kept so an explicit close can unregister it. */
    private static volatile Thread compressorShutdownHook;

    static {
        // Daemon threads do not block JVM exit, but an explicit shutdown
        // keeps test JVMs and container redeploys from accumulating an idle
        // compressor thread per classloader lifetime.
        try {
            Thread hook = Thread.ofPlatform()
                    .daemon()
                    .name("freeway-log-compressor-shutdown")
                    .unstarted(COMPRESSOR::shutdown);
            compressorShutdownHook = hook;
            Runtime.getRuntime().addShutdownHook(hook);
        } catch (SecurityException | IllegalStateException ignored) {
            // Restricted environment or late class init during shutdown —
            // the daemon flag alone still guarantees no JVM hang.
        }
    }

    /**
     * Archive files currently being GZIP-compressed. {@link #purgeOldFiles()}
     * must not delete a source archive mid-compression: the compressor holds
     * the file open and its final rename/delete would fail, losing the
     * archive. The staging {@code .gz.tmp} file is excluded from purge by
     * filename anyway — this guard protects the source {@code .log} during
     * the (brief) compression window.
     */
    private static final Set<Path> COMPRESSING = ConcurrentHashMap.newKeySet();

    private final Path basePath;
    private final long maxSize;
    private final int maxHistory;
    private final boolean compress;
    private final long flushIntervalMs;
    private final RotatePeriod rotatePeriod;

    /** Start of the current archive period: today, its Monday or the first of its month. */
    private LocalDate currentPeriodStart;
    private long nextRotationMillis;
    private int currentIndex;
    private long bytesWritten;

    /**
     * True while the underlying stream is closed because a rotation failed
     * to reopen it. publish() keeps retrying while set, so the failure stays
     * visible (the default ErrorManager prints the first error per handler)
     * and the pool recovers automatically; records published during the
     * outage are not written.
     */
    private boolean openFailed;

    /** The raw stream currently handed to StreamHandler; closed directly on rotation. */
    private OutputStream currentStream;

    /** Daemon thread performing periodic flushes; null when {@code flushIntervalMs <= 0}. */
    private final Thread flusher;
    private volatile boolean closed;

    /**
     * No-arg constructor for {@code logging.properties} / {@code LogManager}
     * instantiation. Reads configuration through the same cascade as the
     * bootstrap log configuration ({@link JULEnhancer#loadLogConfig()} —
     * system properties, environment, the dedicated file, the application
     * files) so a handler registered natively by the user resolves the same
     * values the framework-managed path would.
     */
    public JULFileHandler() throws IOException {
        // propertyValue resolves through the full cascade (-D > env > file),
        // not the raw merged map: the map alone omits system properties and
        // environment variables, and a natively registered handler must
        // resolve the same values the framework-managed path does — same
        // keys, same precedence, same "report and use the default" policy.
        Properties config = JULEnhancer.loadLogConfig();
        this(
            requiredProperty(config),
            JULEnhancer.propertyValue(config, LogKeys.FILE_MAX_SIZE,
                DEFAULT_MAX_SIZE, Long::parseLong),
            JULEnhancer.propertyValue(config, LogKeys.FILE_MAX_HISTORY,
                DEFAULT_MAX_HISTORY, Integer::parseInt),
            JULEnhancer.propertyValue(config, LogKeys.FILE_COMPRESS,
                DEFAULT_COMPRESS, JULEnhancer::strictBoolean),
            JULEnhancer.propertyValue(config, LogKeys.FILE_FLUSH_INTERVAL,
                DEFAULT_FLUSH_INTERVAL_MS, Long::parseLong),
            JULEnhancer.propertyValue(config, LogKeys.FILE_ROTATE,
                DEFAULT_ROTATE, RotatePeriod::parse)
        );
    }

    /**
     * Programmatic constructor with the default daily rotation.
     *
     * @param filePath        path to the log file (e.g. {@code logs/app.log})
     * @param maxSize         max bytes before size-based rotation
     * @param maxHistory      days to retain
     * @param compress        whether to gzip rotated files
     * @param flushIntervalMs background flush cadence in milliseconds;
     *                        {@code <= 0} flushes after every record
     */
    public JULFileHandler(
        String filePath,
        long maxSize,
        int maxHistory,
        boolean compress,
        long flushIntervalMs
    ) throws IOException {
        this(filePath, maxSize, maxHistory, compress, flushIntervalMs,
            DEFAULT_ROTATE);
    }

    /**
     * Programmatic constructor.
     *
     * @param filePath        path to the log file (e.g. {@code logs/app.log})
     * @param maxSize         max bytes before size-based rotation
     * @param maxHistory      days to retain (counted from the end of an
     *                        archive's period, so a record is never dropped
     *                        before this many days)
     * @param compress        whether to gzip rotated files
     * @param flushIntervalMs background flush cadence in milliseconds;
     *                        {@code <= 0} flushes after every record
     * @param rotatePeriod    day, ISO-week or calendar-month rotation boundary
     */
    public JULFileHandler(
        String filePath,
        long maxSize,
        int maxHistory,
        boolean compress,
        long flushIntervalMs,
        RotatePeriod rotatePeriod
    ) throws IOException {
        this.basePath = Paths.get(filePath).toAbsolutePath();
        this.maxSize = Math.max(1024, maxSize);
        this.maxHistory = Math.max(1, maxHistory);
        this.compress = compress;
        this.flushIntervalMs = flushIntervalMs;
        this.rotatePeriod = rotatePeriod == null ? DEFAULT_ROTATE : rotatePeriod;
        this.currentPeriodStart = periodStart(LocalDate.now(), this.rotatePeriod);
        this.nextRotationMillis = computeNextRotation(this.rotatePeriod);
        this.currentIndex = 0;
        this.bytesWritten = 0;

        setFormatter(new JULFileFormatter());
        setLevel(Level.ALL);
        // openCurrentFile() creates the parent directory — the one call that
        // runs on every open path (initial open, daily and size rotations).
        rotateStaleFileOnStartup();
        openCurrentFile();
        this.flusher = startFlusher();
        ACTIVE_HANDLERS.incrementAndGet();
    }

    /** If the log file exists and was last modified in an earlier period, archive it. */
    private void rotateStaleFileOnStartup() {
        try {
            LocalDate fileDate = LocalDate.ofInstant(
                Files.getLastModifiedTime(basePath).toInstant(),
                ZoneId.systemDefault()
            );
            LocalDate filePeriod = periodStart(fileDate, rotatePeriod);
            if (filePeriod.isBefore(currentPeriodStart)) {
                String date = DATE_FMT.format(filePeriod);
                archiveIfPopulated(date, firstFreeArchiveIndex(date));
            }
        } catch (IOException e) {
            // best-effort — open the existing file if rotation fails
        }
        // Enforce the retention window even when nothing was rotated:
        // daily-restart workloads would otherwise accumulate archives forever.
        // purgeOldFiles() is idempotent and safe to call here (parent dir is
        // guaranteed to exist by the constructor).
        purgeOldFiles();
    }

    private static long fileSize(Path path) {
        try {
            return Files.size(path);
        } catch (IOException e) {
            return 0;
        }
    }

    // ── property helpers ─────────────────────────────────────────────

    private static String requiredProperty(Properties config) {
        String val = JULEnhancer.cascadeReader(config).apply(LogKeys.FILE);
        if (val == null || val.isBlank()) {
            throw new IllegalArgumentException(
                "freeway.log.file is required to activate JULFileHandler"
            );
        }
        return val;
    }

    // ── publish ─────────────────────────────────────────────────────

    @Override
    public synchronized void publish(LogRecord record) {
        if (closed || !isLoggable(record)) return;

        try {
            if (openFailed) {
                // A previous rotation closed the stream and failed to reopen
                // it; keep retrying until the failure clears so records
                // resume automatically instead of being silently dropped.
                if (!reopenAfterFailure()) {
                    return; // error already reported loudly
                }
            } else if (needsRotation()) {
                rotate();
            }
        } catch (IOException e) {
            // rotate() closed the current stream before throwing, so every
            // subsequent record would be silently discarded by the closed
            // StreamHandler. Attempt one reopen right away.
            reportError("Rotation failed", e, ErrorManager.WRITE_FAILURE);
            if (!reopenAfterFailure()) {
                return; // error already reported loudly
            }
        }

        super.publish(record);
        bytesWritten += estimateSize(record);
        if (flushIntervalMs <= 0) {
            flush(); // eager mode — maximum durability
        }
    }

    /**
     * Reopens the current log file after a rotation failure. Sets
     * {@link #openFailed} on failure so subsequent publishes keep retrying
     * and reporting rather than silently dropping records.
     *
     * @return true if the stream is usable again, false otherwise
     */
    private boolean reopenAfterFailure() {
        try {
            openCurrentFile();
            openFailed = false;
            return true;
        } catch (IOException e) {
            openFailed = true;
            reportError(
                "Failed to reopen log file",
                e,
                ErrorManager.WRITE_FAILURE
            );
            return false;
        }
    }

    /**
     * Stops the periodic flusher and closes the underlying stream.
     * Pending buffered records are flushed by {@link StreamHandler#close()}.
     */
    @Override
    public synchronized void close() {
        boolean firstClose = !closed;
        closed = true;
        if (flusher != null) {
            flusher.interrupt();
        }
        // The hook pins this classloader until JVM exit; remove it only when
        // the last active handler closes so other handlers keep drain-on-exit.
        if (firstClose && ACTIVE_HANDLERS.decrementAndGet() <= 0) {
            Thread hook = compressorShutdownHook;
            if (hook != null && compressorShutdownHook == hook) {
                compressorShutdownHook = null;
                try {
                    Runtime.getRuntime().removeShutdownHook(hook);
                } catch (IllegalStateException | SecurityException ignored) {
                    // already shutting down, or a restricted environment
                }
            }
        }
        super.close();
    }

    /**
     * Waits until every compression task queued so far has finished.
     *
     * <p>The compressor is a single thread, so a no-op submitted now runs
     * after all earlier rotations' archives. Package-visible for tests:
     * {@code @TempDir} cleanup otherwise races a compressor that is still
     * writing, which fails the test after it already passed. Deliberately not
     * called from {@link #close()} — close runs during shutdown, and waiting
     * there would trade a fast shutdown for best-effort archives; the shutdown
     * hook only stops accepting new work.</p>
     */
    static void awaitCompression() {
        try {
            COMPRESSOR.submit(() -> { }).get(10, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (java.util.concurrent.ExecutionException
                | java.util.concurrent.TimeoutException e) {
            // Compression is best-effort; a failed task is reported by
            // compressFile itself, and a timeout must not fail the caller.
        }
    }

    private Thread startFlusher() {
        if (flushIntervalMs <= 0) {
            return null;
        }
        Thread t = Thread.ofPlatform()
            .daemon()
            .name("freeway-log-flusher-" + basePath.getFileName())
            .unstarted(() -> {
            while (!closed) {
                try {
                    Thread.sleep(flushIntervalMs);
                } catch (InterruptedException e) {
                    return;
                }
                try {
                    flush();
                } catch (Exception ignored) {
                    // best-effort periodic flush; errors surface on next publish
                }
            }
        });
        t.start();
        return t;
    }

    // ── rotation ────────────────────────────────────────────────────

    private boolean needsRotation() {
        if (bytesWritten >= maxSize) return true;
        return System.currentTimeMillis() >= nextRotationMillis;
    }

    private void rotate() throws IOException {
        LocalDate currentPeriod = periodStart(LocalDate.now(), rotatePeriod);
        boolean periodChanged = !currentPeriod.equals(currentPeriodStart);

        // Close current stream (best-effort — must not prevent reopening)
        try {
            closeOutputStream();
        } catch (Exception e) {
            reportError(
                "Failed to close current log stream",
                e,
                ErrorManager.WRITE_FAILURE
            );
        }

        // Archive the current file (best-effort) under the period it belongs to.
        // A restart resets the in-memory index, so skip slots this period
        // already used (raw or compressed) instead of overwriting them.
        String archiveDate = DATE_FMT.format(currentPeriodStart);
        int archiveIndex = archiveExists(archiveDate, currentIndex)
            ? firstFreeArchiveIndex(archiveDate)
            : currentIndex;
        try {
            archiveIfPopulated(archiveDate, archiveIndex);
        } catch (IOException e) {
            reportError(
                "Failed to archive log file",
                e,
                ErrorManager.WRITE_FAILURE
            );
        }

        // Advance counters
        if (periodChanged) {
            currentPeriodStart = currentPeriod;
            nextRotationMillis = computeNextRotation(rotatePeriod);
            currentIndex = 0;
        } else {
            currentIndex = archiveIndex + 1;
        }

        bytesWritten = 0;
        openCurrentFile();
        purgeOldFiles();
    }

    // ── file operations ─────────────────────────────────────────────

    /**
     * Moves the current base file to its date-stamped archive name and,
     * when compression is enabled, hands the archive to the compressor.
     */
    private void archiveCurrentFile(String date, int index) throws IOException {
        Path archived = archivedPath(date, index);
        Files.move(
            basePath,
            archived,
            StandardCopyOption.REPLACE_EXISTING
        );
        if (compress) {
            COMPRESSING.add(archived);
            try {
                COMPRESSOR.execute(() -> compressFile(archived));
            } catch (RuntimeException ex) {
                COMPRESSING.remove(archived);
                throw ex;
            }
        }
    }

    /** Archives the base file when it exists and carries records — the
     *  guard both rotation paths (stale-file startup, rollover) share. */
    private void archiveIfPopulated(String date, int index) throws IOException {
        if (Files.exists(basePath) && fileSize(basePath) > 0) {
            archiveCurrentFile(date, index);
        }
    }

    /** Builds the archived file name: {@code app.2026-06-30.log} or {@code app.2026-06-30.1.log}. */
    private Path archivedPath(String date, int index) {
        String stem = stripExtension(basePath.getFileName().toString());
        String suffix = index > 0 ? "." + index : "";
        String fileName = stem + "." + date + suffix + ".log";
        return basePath.getParent().resolve(fileName);
    }

    /**
     * True when an archive slot is taken in either form — the raw
     * {@code .log} or the compressed {@code .log.gz}. Compressed-only slots
     * matter after a restart, when the raw file is already gone. A
     * directory that happens to carry the name is not an archive; it is
     * left for the move to fail on and be reported.
     */
    private boolean archiveExists(String date, int index) {
        Path archived = archivedPath(date, index);
        return Files.isRegularFile(archived)
            || Files.isRegularFile(archived.resolveSibling(archived.getFileName() + ".gz"));
    }

    /** First archive slot for {@code date} that holds no archive yet. */
    private int firstFreeArchiveIndex(String date) {
        int index = 0;
        while (archiveExists(date, index)) {
            index++;
        }
        return index;
    }

    private void openCurrentFile() throws IOException {
        Files.createDirectories(basePath.getParent());
        OutputStream out = new BufferedOutputStream(
            new FileOutputStream(basePath.toFile(), true)
        );
        currentStream = out;
        setOutputStream(out);
        bytesWritten = fileSize(basePath);
    }

    private void closeOutputStream() {
        // Flush the StreamHandler writer FIRST — it holds records published
        // since the last background flush. Flushing after the stream is
        // closed (as setOutputStream's flushAndClose would do) hits the
        // closed FileOutputStream and drops them. Then close ONLY the raw
        // stream: StreamHandler.close() would null the internal writer and
        // make isLoggable() return false forever, defeating rotation
        // recovery.
        try {
            flush();
        } catch (Exception ignored) {
            // best-effort; a failing flush surfaces on the next publish
        }
        OutputStream out = currentStream;
        currentStream = null;
        if (out != null) {
            try {
                out.flush();
            } catch (IOException ignored) {
                // best-effort; errors surface on the next publish
            }
            try {
                out.close();
            } catch (IOException ignored) {
            }
        }
    }

    /**
     * GZIPs {@code file} into {@code <file>.gz} atomically: the archive is
     * written to a {@code .gz.tmp} staging path first and moved into place
     * only once fully written, so a crash mid-write can never leave a
     * truncated {@code .gz} that looks valid. The staging file is removed
     * on any failure.
     *
     * <p>The source archive is tracked in {@link #COMPRESSING} for the
     * duration so {@link #purgeOldFiles()} never deletes a file that is
     * still being compressed.
     */
    private void compressFile(Path file) {
        try {
            Path gzFile = file.getParent().resolve(file.getFileName() + ".gz");
            Path tmpFile = file.getParent().resolve(file.getFileName() + ".gz.tmp");
            try (
                FileInputStream fin = new FileInputStream(file.toFile());
                FileOutputStream fos = new FileOutputStream(tmpFile.toFile());
                OutputStream gout = new GZIPOutputStream(fos)
            ) {
                fin.transferTo(gout);
                // closing GZIPOutputStream writes the gzip trailer, so the staging
                // file is complete by the time we exit this block
            } catch (IOException e) {
                deleteQuietly(tmpFile);
                reportError(
                    "Failed to compress " + file.getFileName(),
                    e,
                    ErrorManager.GENERIC_FAILURE
                );
                return;
            }
            try {
                Files.move(tmpFile, gzFile, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                deleteQuietly(tmpFile);
                reportError(
                    "Failed to move compressed " + file.getFileName() + " into place",
                    e,
                    ErrorManager.GENERIC_FAILURE
                );
                return;
            }
            try {
                Files.delete(file);
            } catch (IOException e) {
                reportError(
                    "Failed to delete uncompressed " + file.getFileName(),
                    e,
                    ErrorManager.GENERIC_FAILURE
                );
            }
        } finally {
            COMPRESSING.remove(file);
        }
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // best-effort cleanup of the staging file
        }
    }

    /**
     * Deletes archives older than the retention window. Files still being
     * GZIP-compressed are excluded in both forms: the staging
     * {@code .gz.tmp} (matched by the {@code .tmp} suffix — deleting it
     * mid-write would orphan the compressor and lose the archive) and the
     * source archive itself while {@link #compressFile} holds it open
     * (tracked in {@link #COMPRESSING}).
     */
    private void purgeOldFiles() {
        String stem = stripExtension(basePath.getFileName().toString());
        int dateStart = stem.length() + 1; // after "stem."
        LocalDate cutoff = LocalDate.now().minusDays(maxHistory);
        try (var paths = Files.list(basePath.getParent())) {
            paths
                .filter(p -> {
                    String name = p.getFileName().toString();
                    return (
                        name.startsWith(stem + ".") &&
                        !name.equals(basePath.getFileName().toString()) &&
                        !name.endsWith(".tmp") &&
                        isArchiveTail(name, dateStart) &&
                        !COMPRESSING.contains(p)
                    );
                })
                .forEach(p -> {
                    String name = p.getFileName().toString();
                    if (name.length() >= dateStart + 10) {
                        try {
                            LocalDate fileDate = LocalDate.parse(
                                name.substring(dateStart, dateStart + 10),
                                DATE_FMT
                            );
                            // Retention counts from the archive's last day,
                            // so no record is dropped before maxHistory days.
                            if (retentionEnd(fileDate, rotatePeriod).isBefore(cutoff)) {
                                Files.delete(p);
                            }
                        } catch (Exception ignored) {
                            // unparseable filename — skip
                        }
                    }
                });
        } catch (IOException ignored) {
            // directory may not exist yet
        }
    }

    /** True when the name after the date is an archive suffix: .log, .N.log, .log.gz or .N.log.gz. */
    private static boolean isArchiveTail(String name, int dateStart) {
        if (name.length() < dateStart + 10) {
            return false;
        }
        String rest = name.substring(dateStart + 10);
        return rest.equals(".log")
            || rest.equals(".log.gz")
            || rest.matches("\\.\\d+\\.log(?:\\.gz)?");
    }

    // ── helpers ─────────────────────────────────────────────────────

    /** The next rotation boundary: next midnight, Monday 00:00 or the first of next month. */
    private static long computeNextRotation(RotatePeriod period) {
        ZonedDateTime now = ZonedDateTime.now();
        LocalDate today = now.toLocalDate();
        LocalDate next = switch (period) {
            case WEEKLY -> today.with(TemporalAdjusters.next(DayOfWeek.MONDAY));
            case MONTHLY -> today.with(TemporalAdjusters.firstDayOfNextMonth());
            case DAILY -> today.plusDays(1);
        };
        return next.atStartOfDay(now.getZone()).toInstant().toEpochMilli();
    }

    /** The archive period a date belongs to: the date, its Monday or the first of its month. */
    private static LocalDate periodStart(LocalDate date, RotatePeriod period) {
        return switch (period) {
            case WEEKLY -> date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
            case MONTHLY -> date.with(TemporalAdjusters.firstDayOfMonth());
            case DAILY -> date;
        };
    }

    /**
     * The last day an archive covers: its date (daily), its Sunday (weekly) or
     * its month's last day (monthly). Retention counts from here, so an
     * archive is not deleted while any record inside it is younger than
     * {@code maxHistory} days.
     */
    static LocalDate retentionEnd(LocalDate archiveStart, RotatePeriod period) {
        return switch (period) {
            case WEEKLY -> archiveStart.plusDays(6);
            case MONTHLY -> archiveStart.plusMonths(1).minusDays(1);
            case DAILY -> archiveStart;
        };
    }

    private static String stripExtension(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(0, dot) : fileName;
    }

    private long estimateSize(LogRecord record) {
        int msgLen =
            record.getMessage() != null ? record.getMessage().length() : 0;
        String loggerName = record.getLoggerName();
        int loggerLen = loggerName != null ? loggerName.length() : 0;
        long size = 60 + msgLen + loggerLen;
        Throwable thrown = record.getThrown();
        if (thrown != null) {
            size += estimateThrowableSize(thrown);
        }
        return size;
    }

    private static long estimateThrowableSize(Throwable t) {
        // Identity-based visited set, like JULLogFormatterSupport and the JSON
        // writers: A.initCause(B); B.initCause(A) is legal and would otherwise
        // spin this loop while publish() holds the handler monitor, deadlocking
        // every thread logging through this handler.
        return estimateThrowableSize(t,
            Collections.newSetFromMap(new IdentityHashMap<>()));
    }

    private static long estimateThrowableSize(Throwable t, Set<Throwable> visited) {
        long size = 0;
        for (
            Throwable current = t;
            current != null && visited.add(current);
            current = current.getCause()
        ) {
            size += 80 + current.toString().length();
            for (StackTraceElement frame : current.getStackTrace()) {
                size += 60 + frame.toString().length();
            }
            for (Throwable suppressed : current.getSuppressed()) {
                size += estimateThrowableSize(suppressed, visited);
            }
        }
        return size;
    }

    /**
     * Absolute base path of the current log file. Package-visible so
     * {@link JULEnhancer} can deduplicate named-file handlers by path.
     */
    Path basePath() {
        return basePath;
    }

    /**
     * Whether {@link #close()} has been called — including a
     * {@link java.util.logging.LogManager#reset()} that closed this handler.
     * {@link JULEnhancer}'s path registry uses this to detect handlers that
     * must be recreated on re-attach instead of reused (a closed handler
     * silently drops every record).
     */
    boolean isClosed() {
        return closed;
    }

    // Visible for testing
    String currentDate() {
        return DATE_FMT.format(currentPeriodStart);
    }

    /** Visible for testing: the configured rotation boundary. */
    RotatePeriod rotatePeriod() {
        return rotatePeriod;
    }

    int currentIndex() {
        return currentIndex;
    }

    long bytesWritten() {
        return bytesWritten;
    }
}
