package com.jujin.freeway.http.staticfile;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLConnection;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.jujin.freeway.commons.util.ByteStreams;
import com.jujin.freeway.commons.util.Strings;
import com.jujin.freeway.http.ErrorResponses;
import com.jujin.freeway.http.HttpRequest;
import com.jujin.freeway.http.HttpResponse;
import com.jujin.freeway.http.HttpStatus;
import com.jujin.freeway.http.MediaTypes;
import com.jujin.freeway.http.internal.HttpHeaders;
import com.jujin.freeway.http.route.PathPattern;

/**
 * A directory or classpath tree served under a URL prefix, with cache headers,
 * single-range requests and the sendfile fast path for large files. Mounts are
 * contributed as declarations; the HTTP module hands them to the pipeline in
 * contribution order. An optional terminal SPA fallback serves the mount root's
 * {@code index.html} when an extensionless navigation path misses both the
 * mount and the route chain; see {@link #withSpaFallback(boolean)}.
 */
public final class StaticResourceMount {
    private static final Logger LOG = LoggerFactory.getLogger(StaticResourceMount.class);
    private static final long DEFAULT_CACHE_MAX_AGE_SECONDS = 86_400L;
    /** Cap for fully memory-loading an asset; streaming/sendfile paths are
     *  not size-limited (meta() reports the size and the client consumes it). */
    private static final long MAX_FILE_SIZE_BYTES = 50 * 1024 * 1024L; // 50MB

    private final String mountPath;
    private final ResourceSource source;
    private final long cacheMaxAgeSeconds;
    private final boolean immutable;
    private final boolean routeFallback;
    private final boolean spaFallback;

    private StaticResourceMount(
        String mountPath, ResourceSource source,
        long cacheMaxAgeSeconds, boolean immutable,
        boolean routeFallback, boolean spaFallback
    ) {
        this.mountPath = normalizeMount(mountPath);
        this.source = Objects.requireNonNull(source, "source");
        this.cacheMaxAgeSeconds = Math.max(0L, cacheMaxAgeSeconds);
        this.immutable = immutable;
        // SPA fallback is a second hop after the route chain, so it can never
        // exist without routeFallback. Canonicalizing here keeps the impossible
        // pair out of every wither.
        this.spaFallback = spaFallback;
        this.routeFallback = routeFallback || spaFallback;
    }

    public static StaticResourceMount directory(String mountPath, Path root) {
        return new StaticResourceMount(mountPath, new DirectoryResourceSource(root), DEFAULT_CACHE_MAX_AGE_SECONDS, false, false, false);
    }

    public static StaticResourceMount classpath(String mountPath, String resourceRoot) {
        return new StaticResourceMount(mountPath, new ClasspathResourceSource(resourceRoot), DEFAULT_CACHE_MAX_AGE_SECONDS, false, false, false);
    }

    public StaticResourceMount withCacheMaxAge(Duration maxAge) {
        Objects.requireNonNull(maxAge, "maxAge");
        return new StaticResourceMount(
            mountPath, source, maxAge.toSeconds(), immutable, routeFallback, spaFallback);
    }

    public StaticResourceMount withImmutable(boolean immutable) {
        return new StaticResourceMount(mountPath, source, cacheMaxAgeSeconds, immutable, routeFallback, spaFallback);
    }

    /**
     * When true, a miss is handed to the route chain instead of returning a
     * terminal 404. This is the first half of nginx's {@code try_files}; it
     * does <b>not</b> serve {@code index.html} by itself. For history-mode SPA
     * routing add {@link #withSpaFallback(boolean)}, which is the terminal
     * {@code /index.html} hop after the route chain has also missed.
     */
    public StaticResourceMount withRouteFallback(boolean routeFallback) {
        return new StaticResourceMount(mountPath, source, cacheMaxAgeSeconds, immutable,
            routeFallback, routeFallback && spaFallback);
    }

    /**
     * When true, a {@code GET}/{@code HEAD} request for an extensionless path
     * that neither this mount nor the route chain serves falls back to the
     * mount root's {@code index.html}. This is the terminal hop of nginx's
     * {@code try_files $uri $uri/ /index.html}, and the one history-mode SPA
     * routing needs; {@link #withRouteFallback(boolean)} supplies the route-chain
     * hop before it.
     *
     * <p>Fallback is considered only after route dispatch misses and only for
     * a path no route recognizes under any method; a {@code 405} is not
     * rewritten into the SPA shell. Requests whose last path segment contains
     * a dot are treated as assets and never fall back. The selected mount is
     * the most specific matching one (longest mount path, ties by contribution
     * order), so a dedicated {@code /assets} mount still owns a missing
     * {@code .js} even when a root SPA mount exists.</p>
     *
     * <p>Enabling this implies {@link #routeFallback() routeFallback}. Disabling
     * routeFallback clears it as well.</p>
     *
     * <p>The fallback reuses the mount's cache policy, including
     * {@link #withImmutable(boolean) immutable}; a shell that references hashed
     * assets should normally be served from a non-immutable mount separate from
     * those assets.</p>
     */
    public StaticResourceMount withSpaFallback(boolean spaFallback) {
        return new StaticResourceMount(mountPath, source, cacheMaxAgeSeconds, immutable,
            routeFallback || spaFallback, spaFallback);
    }

    public boolean routeFallback() {
        return routeFallback;
    }

    public boolean spaFallback() {
        return spaFallback;
    }

    /** The normalized mount prefix, used by dispatch to pick the most specific
     *  mount for the terminal SPA fallback. */
    public String mountPath() {
        return mountPath;
    }

    public boolean matches(String method, String path) {
        if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) {
            return false;
        }
        if ("/".equals(mountPath)) {
            return path != null && path.startsWith("/");
        }
        return path != null && (path.equals(mountPath) || path.startsWith(mountPath + "/"));
    }

    /**
     * Handles a static resource request.
     *
     * <p><b>Validator contract under concurrent modification.</b> The cache
     * headers ({@code ETag}, {@code Last-Modified}, ranges) describe the file as
     * probed at the start of this call; the body is opened and read afterwards.
     * A file replaced in that window can therefore be served with the previous
     * generation's validator — the same TOCTOU every stat-then-sendfile server
     * has, and the one this class deliberately keeps, because the path is
     * re-resolved at use time to stay inside the mount root
     * (symlink-swap defense). It converges rather than corrupts: the next
     * {@code If-None-Match}/{@code If-Range} is compared against the file as it
     * is then, so a client holding the mismatch revalidates and receives the
     * current bytes. Serving from a single held descriptor instead would fix
     * this window at the cost of the containment re-check.</p>
     *
     * @return true if the request was handled (file sent or 404 returned);
     *         false if the file was not found and {@link #routeFallback} is on, so the request should continue
     */
    public boolean serve(HttpRequest request, HttpResponse response)
            throws IOException {
        String relative = resolveAssetPath(request.path());
        if (relative == null) {
            return notFound(response);
        }
        if (!serveResolved(request, response, relative)) {
            return notFound(response);
        }
        return true;
    }

    /**
     * Serves the mount root's {@code index.html} when an extensionless path
     * missed both this mount and the route chain. The response goes through the
     * same cache/ETag/Range/HEAD/bytes pipeline as every other asset.
     *
     * @return true when the fallback was served; false when this mount does not
     *         opt in, the path is not a navigation path, or {@code index.html}
     *         is missing
     */
    public boolean serveSpaFallback(HttpRequest request, HttpResponse response)
            throws IOException {
        if (!spaFallback || !spaFallbackEligible(request.path())) {
            return false;
        }
        return serveResolved(request, response, "index.html");
    }

    /**
     * True when {@code path} is eligible for this mount's terminal SPA hop:
     * the mount opts in and the last decoded segment has no extension. A
     * dotted last segment names an asset, so a missing {@code .js} is a 404,
     * never the HTML shell.
     */
    public boolean spaFallbackEligible(String path) {
        if (!spaFallback) {
            return false;
        }
        String relative = relativePath(path);
        if (relative == null) {
            return false;
        }
        if (relative.endsWith("/")) {
            relative = relative.substring(0, relative.length() - 1);
        }
        if (relative.isBlank()) {
            return false;
        }
        int slash = relative.lastIndexOf('/');
        String leaf = slash < 0 ? relative : relative.substring(slash + 1);
        return !leaf.contains(".");
    }

    /** Startup probe for the terminal hop: true when this mount opts in and
     *  its {@code index.html} exists. */
    public boolean hasSpaIndex() throws IOException {
        return spaFallback && source.meta("index.html") != null;
    }

    /**
     * Serves one already-resolved asset. Split from {@link #serve} so the SPA
     * terminal hop reuses the exact cache/ETag/Range/HEAD/bytes pipeline
     * instead of growing a second send path.
     *
     * @return true when the response was handled; false when the asset is
     *         missing or vanished before its bytes could be opened
     */
    private boolean serveResolved(HttpRequest request, HttpResponse response,
                                  String relative) throws IOException {
        AssetMeta meta = source.meta(relative);
        if (meta == null) {
            return false;
        }
        applyCacheHeaders(response, meta);
        response.setHeader("Content-Type", MediaTypes.contentType(meta.name()));
        response.setHeader("X-Content-Type-Options", "nosniff");
        if (isNotModified(request, meta)) {
            response.setStatus(HttpStatus.NOT_MODIFIED);
            // A 304 has no body, but its stream shape still lets the shared
            // response policy decide the same Content-Encoding/Vary as the 200.
            response.body(InputStream.nullInputStream(), meta.size());
            return true;
        }

        ByteRange range = ifRangeAllows(request, meta)
            ? parseRange(request.header("Range").orElse(null), meta.size())
            : null;

        if (range != null && !range.satisfiable()) {
            response.setStatus(HttpStatus.RANGE_NOT_SATISFIABLE);
            response.setHeader("Content-Range", "bytes */" + meta.size());
            response.body(new byte[0]);
            return true;
        }

        if (range != null) {
            long length = range.end() - range.start() + 1;
            response.setStatus(HttpStatus.PARTIAL_CONTENT);
            response.setHeader("Content-Range",
                "bytes " + range.start() + "-" + range.end() + "/" + meta.size());
            return serveBytes(request, response, meta, relative, range.start(), length);
        }

        return serveBytes(request, response, meta, relative, 0, meta.size());
    }

    /**
     * Serves the asset through the fastest available path: secure sendfile
     * channel, verified file path, body stream, or fully loaded bytes.
     *
     * <p>{@code start} is the byte offset and {@code length} the byte count;
     * a negative length means unknown (classpath sources), streamed chunked.
     * The file path is re-resolved at use time because the asset may have
     * been replaced by a symlink between {@code meta()} and here (TOCTOU);
     * {@code resolve()} re-checks containment on every access.</p>
     *
     * @return true when handled; false when the asset vanished and the
     *         caller should fall through to {@link #notFound}
     */
    private boolean serveBytes(HttpRequest request, HttpResponse response,
                               AssetMeta meta, String relative,
                               long start, long length) throws IOException {
        if ("HEAD".equalsIgnoreCase(request.method())) {
            // HEAD reports the headers and the real size without reading the
            // file: the declared length goes through the stream API so
            // Content-Length stays framework-authoritative (a handler-set
            // header would be overwritten by the bytes actually committed),
            // and transports must not read the source when the head sends no
            // body bytes. A negative length means unknown — no
            // Content-Length, exactly like the GET it mirrors.
            response.body(java.io.InputStream.nullInputStream(), length);
            return true;
        }
        // sendfile fast path: real files on plain HTTP get transferred
        // straight from the filesystem cache to the socket.
        if (length >= 0 && trySendfile(response, source, relative, start, length)) {
            return true;
        }
        Path file = source.file(relative);
        if (file != null) {
            response.file(file, start, Math.max(0, length));
            return true;
        }
        // Stream when the source can open a body stream directly (disk
        // files) — avoids materializing the whole file in memory; classpath
        // sources fall back to their loaded bytes.
        InputStream body = source.open(relative);
        if (body != null) {
            try {
                if (length >= 0) {
                    body.skipNBytes(start);
                    response.body(new BoundedInputStream(body, length), length);
                } else {
                    response.body(body, -1);
                }
                return true;
            } finally {
                body.close();
            }
        }
        StaticAsset asset = source.load(relative);
        if (asset == null) {
            return false;
        }
        byte[] bytes = asset.bytes();
        if (length >= 0) {
            bytes = Arrays.copyOfRange(bytes, (int) start,
                (int) (start + length));
        }
        // Keep classpath responses on the same streaming compression gate as
        // directory files; the length is still known and written as
        // Content-Length by the shared support object.
        response.body(new ByteArrayInputStream(bytes), bytes.length);
        return true;
    }

    /**
     * Opens the asset through the secure channel path and hands the channel
     * to the context. Ownership: the context closes the channel exactly
     * once, including failure paths (see
     * {@link HttpResponse#file(FileChannel, long, long)});
     * when the context cannot consume channels
     * ({@link UnsupportedOperationException}) the caller closes it before
     * falling back to the file/stream paths.
     */
    private static boolean trySendfile(HttpResponse response, ResourceSource source,
                                       String relative, long offset, long length)
            throws IOException {
        FileChannel channel = source.openChannel(relative);
        if (channel == null) {
            return false;
        }
        try {
            response.file(channel, offset, length);
            return true;
        } catch (UnsupportedOperationException e) {
            channel.close();
            return false;
        }
    }

    private boolean notFound(HttpResponse response) throws IOException {
        if (routeFallback) {
            return false;
        }
        ErrorResponses.notFound().write(response);
        return true;
    }

    /**
     * Cheap metadata-only probe: true when this mount holds an asset for the
     * request path (including the directory → {@code index.html} rule),
     * without committing any response. The server dispatch loop uses this so
     * a mount that matches but has no asset cannot shadow later mounts or the
     * route chain with a premature 404.
     */
    public boolean hasResource(String path) throws IOException {
        String relative = resolveAssetPath(path);
        if (relative == null) {
            return false;
        }
        return source.meta(relative) != null;
    }

    /**
     * Resolves the request path to the mount-relative asset path, applying
     * the directory → {@code index.html} rule: a request that names a
     * directory (trailing '/', or a real directory inside the mount root)
     * serves that directory's {@code index.html}. Returns null when the path
     * is outside the mount, malformed, or contains traversal segments.
     */
    private String resolveAssetPath(String requestPath) throws IOException {
        String relative = relativePath(requestPath);
        if (relative == null) {
            return null;
        }
        if (relative.endsWith("/")) {
            return relative + "index.html";
        }
        if (source.isDirectory(relative)) {
            return relative + "/index.html";
        }
        return relative;
    }

    private String relativePath(String path) {
        String normalized = Strings.blankToNull(path);
        if (normalized == null) {
            return null;
        }
        if ("/".equals(mountPath)) {
            normalized = normalized.startsWith("/") ? normalized.substring(1) : normalized;
        } else if (normalized.equals(mountPath)) {
            normalized = "index.html";
        } else if (normalized.startsWith(mountPath + "/")) {
            normalized = normalized.substring(mountPath.length() + 1);
        } else {
            return null;
        }
        if (normalized.isBlank()) {
            normalized = "index.html";
        }
        // URLDecoder treats + as space (form encoding); file paths use %2B.
        String decoded = PathPattern.decodeSegment(normalized);
        if (decoded == null) {
            return null;
        }
        normalized = decoded;
        if (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        if (normalized.isBlank()) {
            return "index.html";
        }
        // A single trailing '/' marks a directory request; resolveAssetPath
        // appends index.html. Interior empty segments stay invalid.
        boolean directoryRequest = normalized.endsWith("/");
        if (directoryRequest) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        if (normalized.isBlank()) {
            return "index.html";
        }
        for (String segment : normalized.split("/")) {
            if (segment.isBlank() || PathPattern.isFilePathTraversalSegment(segment)) {
                return null;
            }
        }
        return directoryRequest ? normalized + "/" : normalized;
    }

    private void applyCacheHeaders(HttpResponse response, AssetMeta meta) {
        StringBuilder cacheControl = new StringBuilder("public, max-age=").append(cacheMaxAgeSeconds);
        if (immutable) {
            cacheControl.append(", immutable");
        }
        response.setHeader("Cache-Control", cacheControl.toString());
        if (meta.lastModifiedMillis() > 0) {
            response.setHeader("Last-Modified", HttpHeaders.httpDate(meta.lastModifiedMillis()));
        }
        response.setHeader("ETag", meta.etag());
    }

    private boolean isNotModified(HttpRequest request, AssetMeta meta) {
        boolean hasIfNoneMatch = false;
        for (String field : request.headers("If-None-Match")) {
            if (!field.isBlank()) {
                hasIfNoneMatch = true;
                if (etagMatches(field, meta.etag())) return true;
            }
        }
        if (hasIfNoneMatch) return false;
        String ifModifiedSince = Strings.blankToNull(request.header("If-Modified-Since").orElse(null));
        if (ifModifiedSince == null || meta.lastModifiedMillis() <= 0) {
            return false;
        }
        try {
            Instant requested = HttpHeaders.parseHttpDate(ifModifiedSince);
            Instant lastModified = Instant.ofEpochMilli(meta.lastModifiedMillis() / 1000 * 1000);
            return !lastModified.isAfter(requested);
        } catch (DateTimeParseException ignored) {
            return false;
        }
    }

    private static boolean etagMatches(String header, String etag) {
        for (String token : header.split(",")) {
            String candidate = token.trim();
            if (candidate.isEmpty()) {
                continue;
            }
            if ("*".equals(candidate)) {
                return true;
            }
            if (candidate.startsWith("W/")) {
                candidate = candidate.substring(2).trim();
            }
            if (candidate.equals(etag)) {
                return true;
            }
        }
        return false;
    }

    /** A parsed single-range request; {@code satisfiable == false} means the
     *  range cannot be satisfied (416). */
    private record ByteRange(long start, long end, boolean satisfiable) {
        static ByteRange unsatisfiable() {
            return new ByteRange(-1, -1, false);
        }
    }

    /** RFC 7233 §2.3: only single byte ranges are supported; unsupported or
     *  malformed range headers are ignored (full 200), unsatisfiable ranges
     *  are flagged for a 416 response. */
    private static ByteRange parseRange(String header, long size) {
        if (header == null || size < 0) {
            return null;
        }
        String spec = header.trim();
        if (!spec.regionMatches(true, 0, "bytes=", 0, 6)) {
            return null;
        }
        String part = spec.substring(6).trim();
        if (part.contains(",")) {
            return null; // multi-range requests are served as the full body
        }
        int dash = part.indexOf('-');
        if (dash < 0) {
            return null;
        }
        String startStr = part.substring(0, dash).trim();
        String endStr = part.substring(dash + 1).trim();
        long start;
        long end;
        try {
            if (startStr.isEmpty()) {
                long suffix = Long.parseLong(endStr);
                if (suffix <= 0) return ByteRange.unsatisfiable();
                // RFC 7233 §2.1: a non-zero suffix on an empty representation
                // is unsatisfiable; the 416 response carries "bytes */0".
                if (size == 0) return ByteRange.unsatisfiable();
                start = Math.max(0, size - suffix);
                end = size - 1;
            } else {
                start = Long.parseLong(startStr);
                if (start < 0 || start >= size) {
                    return ByteRange.unsatisfiable();
                }
                end = endStr.isEmpty() ? size - 1 : Long.parseLong(endStr);
                if (end < start) return ByteRange.unsatisfiable();
                end = Math.min(end, size - 1);
            }
        } catch (NumberFormatException e) {
            return null;
        }
        return new ByteRange(start, end, true);
    }

    /** RFC 7233 §3.2: If-Range matching — a strong ETag or a Last-Modified
     *  timestamp that matches the current representation allows the range. */
    private static boolean ifRangeAllows(HttpRequest request, AssetMeta meta) {
        String ifRange = Strings.blankToNull(request.header("If-Range").orElse(null));
        if (ifRange == null) return true;
        if (ifRange.startsWith("\"")) {
            return ifRange.equals(meta.etag());
        }
        if (ifRange.startsWith("W/")) {
            return false;
        }
        try {
            Instant requested = HttpHeaders.parseHttpDate(ifRange);
            // HTTP dates have second precision, and the Last-Modified header we
            // emit is truncated to whole seconds — compare on the same
            // precision or a file whose mtime carries milliseconds would never
            // satisfy an If-Range echoing its own Last-Modified value.
            Instant lastModified =
                Instant.ofEpochMilli(meta.lastModifiedMillis() / 1000 * 1000);
            return meta.lastModifiedMillis() > 0 && lastModified.equals(requested);
        } catch (DateTimeParseException e) {
            return false;
        }
    }

    /** Reads at most {@code length} bytes from the delegate, then EOF. */
    private static final class BoundedInputStream extends InputStream {
        private final InputStream in;
        private long remaining;

        BoundedInputStream(InputStream in, long length) {
            this.in = in;
            this.remaining = length;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) return -1;
            int b = in.read();
            if (b >= 0) remaining--;
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (remaining <= 0) return -1;
            int n = in.read(b, off, (int) Math.min(len, remaining));
            if (n > 0) remaining -= n;
            return n;
        }
    }

    private static String normalizeMount(String mountPath) {
        return PathPattern.normalize(mountPath);
    }

    private interface ResourceSource {
        /** Lightweight metadata lookup — does not read file contents. */
        AssetMeta meta(String relative) throws IOException;

        /** True when the relative path resolves to a directory inside the
         *  mount root (used to resolve directory requests to index.html).
         *  Classpath sources default to false — only explicit directory
         *  requests (trailing '/') try index.html there. */
        default boolean isDirectory(String relative) throws IOException {
            return false;
        }

        /** Real file backing the resource for the sendfile path; null if the
         *  source is not a plain file (classpath, archives, etc.). */
        default Path file(String relative) throws IOException {
            return null;
        }

        /** Full load: metadata plus contents. */
        StaticAsset load(String relative) throws IOException;

        /** Opens a body stream for streaming responses; null to use load(). */
        default InputStream open(String relative) throws IOException {
            return null;
        }

        default FileChannel openChannel(String relative) throws IOException {
            return null;
        }
    }

    private record AssetMeta(String name, long size, long lastModifiedMillis, String etag) {}

    /** Loaded asset: the bytes only. Caching headers come from a separate
     *  {@link ResourceSource#meta} probe taken before the body is served, so a
     *  metadata component here would be written and never read. */
    private record StaticAsset(byte[] bytes) {
        StaticAsset {
            bytes = bytes.clone();
        }
    }

    private static final class DirectoryResourceSource implements ResourceSource {
        private final Path root;

        private DirectoryResourceSource(Path root) {
            this.root = Objects.requireNonNull(root, "root").toAbsolutePath().normalize();
        }

        @Override
        public boolean isDirectory(String relative) throws IOException {
            Path real = resolveReal(relative);
            return real != null
                && Files.isDirectory(real, LinkOption.NOFOLLOW_LINKS);
        }

        @Override
        public AssetMeta meta(String relative) throws IOException {
            Path real = resolveReal(relative);
            if (real == null || !Files.isRegularFile(real)) {
                return null;
            }
            long size = Files.size(real);
            long lastModified = Files.getLastModifiedTime(real).toMillis();
            return new AssetMeta(real.getFileName().toString(),
                size, lastModified, etag(lastModified, size));
        }

        @Override
        public StaticAsset load(String relative) throws IOException {
            AssetMeta meta = meta(relative);
            if (meta == null) {
                return null;
            }
            // Re-verify containment on the load path: the file may have been
            // replaced by a symlink between meta() and here (TOCTOU).
            Path real = resolveReal(relative);
            if (real == null || !Files.isRegularFile(real)) {
                return null;
            }
            // Memory path: the 50MB cap applies only to fully loading the
            // file into RAM — check before reading so an oversized file is
            // rejected without materializing it.
            if (Files.size(real) > MAX_FILE_SIZE_BYTES) {
                throw new IOException("File too large: " + real.getFileName()
                    + " (" + Files.size(real) + " bytes, max "
                    + MAX_FILE_SIZE_BYTES + ")");
            }
            return new StaticAsset(Files.readAllBytes(real));
        }

        @Override
        public InputStream open(String relative) throws IOException {
            Path real = resolve(relative);
            return real == null ? null : Files.newInputStream(real, LinkOption.NOFOLLOW_LINKS);
        }

        @Override
        public FileChannel openChannel(String relative) throws IOException {
            try {
                Path rootPath = root.toRealPath();
                try (DirectoryStream<Path> stream = Files.newDirectoryStream(rootPath)) {
                    if (!(stream instanceof SecureDirectoryStream<Path> secureRoot)) {
                        // Degraded platform: no symlink-race-free directory
                        // walks. Fall back to a containment-verified real-path
                        // open; the resolution-vs-open race remains, so this
                        // is weaker than SecureDirectoryStream.
                        LOG.debug(
                            "SecureDirectoryStream unavailable for mount {} — "
                                + "falling back to verified real-path open",
                            root);
                        return fallbackChannel(relative);
                    }
                    SecureDirectoryStream<Path> current = secureRoot;
                    try {
                        String[] parts = relative.split("/");
                        for (int i = 0; i < parts.length - 1; i++) {
                            var next = current.newDirectoryStream(
                                Path.of(parts[i]), LinkOption.NOFOLLOW_LINKS);
                            if (current != secureRoot) current.close();
                            current = next;
                        }
                        Set<OpenOption> options = new HashSet<>();
                        options.add(StandardOpenOption.READ);
                        options.add(LinkOption.NOFOLLOW_LINKS);
                        FileChannel channel;
                        try {
                            var opened = current.newByteChannel(
                                Path.of(parts[parts.length - 1]), options);
                            if (!(opened instanceof FileChannel ch)) {
                                opened.close();
                                return null;
                            }
                            channel = ch;
                        } catch (IOException ex) {
                            // A symlink leaf (or a filesystem without link-aware
                            // open): fall back to the containment-verified real
                            // path, so an in-root symlink still serves and an
                            // escaping one is rejected.
                            return fallbackChannel(relative);
                        }
                        return channel;
                    } finally {
                        if (current != secureRoot) current.close();
                    }
                }
            } catch (FileSystemException e) {
                // The secure walk hit a non-directory segment or a vanished
                // entry — fall back to the verified path/stream/load routes.
                LOG.debug(
                    "SecureDirectoryStream open failed for {} under {}: {}",
                    relative, root, e.getMessage());
                return fallbackChannel(relative);
            }
        }

        /**
         * Containment-verified fallback open. Resolves the real path inside
         * the mount root and opens it read-only; unlike
         * {@link SecureDirectoryStream} this cannot prevent a race between
         * resolution and open, so it is only used on degraded platforms or
         * when the secure walk fails.
         */
        private FileChannel fallbackChannel(String relative) throws IOException {
            Path real = resolve(relative);
            return real == null
                ? null
                : FileChannel.open(real, StandardOpenOption.READ);
        }

        @Override
        public Path file(String relative) throws IOException {
            return resolve(relative);
        }

        /** Re-verifies containment on every access path (TOCTOU): the file may
         *  have been replaced by a symlink between meta() and here. */
        private Path resolve(String relative) throws IOException {
            Path real = resolveReal(relative);
            return real != null && Files.isRegularFile(real) ? real : null;
        }

        /** Resolves {@code relative} inside the mount root to its real path,
         *  verifying after symlink resolution that it still stays within the
         *  root. Returns null when the path is outside the root, contains a
         *  non-resolvable component, or does not exist. Called on every
         *  access path so a file swapped for a symlink between meta() and
         *  load() is re-checked (TOCTOU). */
        private Path resolveReal(String relative) throws IOException {
            Path candidate = root.resolve(relative).normalize();
            if (!candidate.startsWith(root)) {
                return null;
            }
            Path realCandidate;
            try {
                realCandidate = candidate.toRealPath();
            } catch (IOException e) {
                return null;
            }
            if (!realCandidate.startsWith(root.toRealPath())) {
                return null;
            }
            return realCandidate;
        }
    }

    private static final class ClasspathResourceSource implements ResourceSource {
        private final String root;
        private final ClassLoader loader;

        private ClasspathResourceSource(String resourceRoot) {
            String normalized = Strings.blankToNull(resourceRoot);
            if (normalized == null) {
                normalized = "";
            }
            normalized = normalized.startsWith("/") ? normalized.substring(1) : normalized;
            normalized = normalized.endsWith("/") ? normalized.substring(0, normalized.length() - 1) : normalized;
            this.root = normalized;
            this.loader = Thread.currentThread().getContextClassLoader();
        }

        @Override
        public AssetMeta meta(String relative) throws IOException {
            String resourceName = root.isEmpty() ? relative : root + "/" + relative;
            URL url = loader.getResource(resourceName);
            if (url == null) {
                return null;
            }
            URLConnection connection = url.openConnection();
            long contentLength = connection.getContentLengthLong();
            if (contentLength > MAX_FILE_SIZE_BYTES) {
                throw new IOException("Classpath resource too large: " + resourceName + " (" + contentLength + " bytes, max " + MAX_FILE_SIZE_BYTES + ")");
            }
            // -1 means the length is unknown (e.g. some custom classloaders);
            // callers must not report a bogus Content-Length for it.
            long size = contentLength < 0 ? -1 : contentLength;
            long lastModified = connection.getLastModified();
            return new AssetMeta(relative, size, lastModified, etag(lastModified, size));
        }

        @Override
        public StaticAsset load(String relative) throws IOException {
            AssetMeta meta = meta(relative);
            if (meta == null) {
                return null;
            }
            String resourceName = root.isEmpty() ? relative : root + "/" + relative;
            URL url = loader.getResource(resourceName);
            if (url == null) {
                return null;
            }
            try (InputStream in = url.openConnection().getInputStream()) {
                return new StaticAsset(ByteStreams.readBytes(in, MAX_FILE_SIZE_BYTES, resourceName));
            }
        }
    }

    private static String etag(long lastModifiedMillis, long size) {
        return "\"" + lastModifiedMillis + "-" + size + "\"";
    }
}
