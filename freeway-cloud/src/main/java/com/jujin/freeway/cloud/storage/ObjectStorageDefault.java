package com.jujin.freeway.cloud.storage;

import com.jujin.freeway.commons.util.Digests;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * File-system-backed {@link ObjectStorage}: {@code root/bucket/key}.
 *
 * <p>Path safety (mirrors the freeway-http staticfile regression bar):
 * bucket/key are validated against traversal ({@code ..}, absolute paths,
 * separators in buckets, empty normalized keys); a bucket must be a real
 * directory directly under the root; reads verify the resolved real path
 * stays inside the bucket; writes validate every existing ancestor before
 * creating new directories and go through a temp file and an atomic replace,
 * so a symlink planted at the target (or between check and write) is replaced
 * as a link, never followed. Intermediate directories may not be symlinks.
 *
 * <p>{@code presignedUrl} has no meaning on a local file system — empty.
 * Domain event ({@link com.jujin.freeway.cloud.storage.ObjectStoredEvent} /
 * {@link com.jujin.freeway.cloud.storage.ObjectDeletedEvent}) are emitted via
 * the optional {@code event} consumer — the deleted event only when an
 * object was actually removed.
 *
 * <p>Upload scratch files are named {@code .freeway-upload-*.tmp} in the
 * target's own directory. That leaf namespace is reserved: {@link #put}
 * refuses it and {@link #find}, {@link #list} and {@link #delete} ignore it.
 * Crash-leftover scratch files are not reclaimed automatically; an operator
 * can remove files matching that pattern from the bucket directory.
 */
public final class ObjectStorageDefault implements ObjectStorage {

    private static final Logger LOG = LoggerFactory.getLogger(ObjectStorageDefault.class);
    /** Prefix for in-bucket upload temp files; reserved and never listed. */
    static final String UPLOAD_TEMP_PREFIX = ".freeway-upload-";
    private static final String UPLOAD_TEMP_SUFFIX = ".tmp";
    /** Windows device names that cannot be directory names on every platform. */
    private static final Set<String> WINDOWS_DEVICE_NAMES = Set.of(
        "CON", "PRN", "AUX", "NUL", "CONIN$", "CONOUT$",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
        "COM¹", "COM²", "COM³", "LPT¹", "LPT²", "LPT³");

    private final Path root;
    private final Consumer<Object> events;

    public ObjectStorageDefault(Path root) {
        this(root, null);
    }

    public ObjectStorageDefault(Path root, Consumer<Object> events) {
        this.root = root.toAbsolutePath().normalize();
        this.events = events;
    }

    @Override
    public Optional<byte[]> find(String bucket, String key) throws StorageException {
        String safeBucket = requireBucket(bucket);
        Path relative = requireKey(key);
        if (isUploadTemp(relative)) {
            return Optional.empty();
        }
        try {
            Path bucketReal = existingBucket(safeBucket);
            if (bucketReal == null) {
                return Optional.empty();
            }
            Path target = bucketReal.resolve(relative).normalize();
            if (!Files.isRegularFile(target)) {
                return Optional.empty();
            }
            // Symlink defense: the resolved real path must stay inside the bucket.
            Path real = target.toRealPath();
            if (!real.startsWith(bucketReal)) {
                throw new StorageException("object path escapes storage bucket: " + bucket + "/" + key);
            }
            return Optional.of(Files.readAllBytes(real));
        } catch (IOException e) {
            throw new StorageException("Failed to read " + bucket + "/" + key, e);
        }
    }

    /**
     * Writes the object and returns its content digest.
     *
     * <p>The local backend stores bytes: {@code metadata} is part of the
     * {@link ObjectStorage} contract for backends that have somewhere to put it
     * (content type and user metadata on an object store), and is deliberately
     * ignored here rather than half-honored.
     */
    @Override
    public PutResult put(String bucket, String key, byte[] data, ObjectMetadata metadata) throws StorageException {
        java.util.Objects.requireNonNull(data, "data");
        String safeBucket = requireBucket(bucket);
        Path relative = requireKey(key);
        if (isUploadTemp(relative)) {
            throw new StorageException(
                "key uses the reserved upload temp namespace: " + bucket + "/" + key);
        }
        try {
            Path bucketReal = ensureBucket(safeBucket);
            // Validate every existing ancestor before creating a missing one:
            // a symlinked bucket/subdirectory must never let
            // createDirectory/createDirectories touch a path outside the bucket.
            Path parent = bucketReal;
            int nameCount = relative.getNameCount();
            for (int i = 0; i < nameCount - 1; i++) {
                Path dir = parent.resolve(relative.getName(i));
                ensureDirectory(dir, bucket, key);
                parent = dir;
            }
            Path fileName = relative.getFileName();
            Path parentReal = parent.toRealPath();
            if (fileName == null
                    || !parentReal.startsWith(bucketReal)) {
                throw new StorageException(
                    "Path escapes storage bucket: " + bucket + "/" + key);
            }
            Path target = parentReal.resolve(fileName).normalize();
            // Write-then-rename in the target's own directory: the temp file is
            // on the same filesystem as the target even when a bucket or a
            // nested directory is a mount point, so the final ATOMIC_MOVE is a
            // rename rather than a cross-filesystem copy. list()/find() ignore
            // the reserved temp names so an in-progress or crash-leftover
            // upload is never exposed as an object.
            Path temp = Files.createTempFile(parentReal, UPLOAD_TEMP_PREFIX, UPLOAD_TEMP_SUFFIX);
            try {
                Files.write(temp, data);
                try {
                    Files.move(temp, target,
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException unsupported) {
                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (IOException writeFailed) {
                throw new StorageException("Failed to write " + bucket + "/" + key, writeFailed);
            } finally {
                try {
                    Files.deleteIfExists(temp); // no-op after a successful move
                } catch (IOException cleanupFailed) {
                    // best-effort cleanup — never mask the primary failure
                }
            }
        } catch (IOException e) {
            throw new StorageException("Failed to write " + bucket + "/" + key, e);
        }
        String etag = Digests.sha256Hex(data);
        long size = data.length;
        emit(new com.jujin.freeway.cloud.storage.ObjectStoredEvent(bucket, key, size, etag));
        return new PutResult(etag);
    }

    @Override
    public void delete(String bucket, String key) throws StorageException {
        String safeBucket = requireBucket(bucket);
        Path relative = requireKey(key);
        if (isUploadTemp(relative)) {
            return;
        }
        boolean deleted = false;
        try {
            Path bucketReal = existingBucket(safeBucket);
            if (bucketReal != null) {
                Path target = bucketReal.resolve(relative).normalize();
                Path parent = target.getParent();
                if (Files.isDirectory(parent)
                        && !parent.toRealPath().startsWith(bucketReal)) {
                    throw new StorageException(
                        "Path escapes storage bucket: " + bucket + "/" + key);
                }
                // A symlink is removed as a link (never followed); a regular
                // file is removed directly. Anything else — absent key,
                // directory — stays untouched, so no event is emitted for it.
                if (Files.isSymbolicLink(target) || Files.isRegularFile(target)) {
                    Files.delete(target);
                    deleted = true;
                }
            }
        } catch (IOException e) {
            throw new StorageException("Failed to delete " + bucket + "/" + key, e);
        }
        if (deleted) {
            emit(new com.jujin.freeway.cloud.storage.ObjectDeletedEvent(bucket, key));
        }
    }

    @Override
    public List<ObjectEntry> list(String bucket, String prefix) throws StorageException {
        String safeBucket = requireBucket(bucket);
        String safePrefix = prefix == null ? "" : prefix;
        try {
            Path bucketReal = existingBucket(safeBucket);
            if (bucketReal == null) {
                return List.of();
            }
            try (Stream<Path> stream = Files.walk(bucketReal)) {
                return stream
                    .filter(Files::isRegularFile)
                    .filter(path -> !isUploadTemp(path))
                    // A symlinked file pointing outside the bucket is skipped:
                    // find() would refuse it, so listing it would leak names.
                    .filter(path -> insideBucket(path, bucketReal))
                    .map(path -> bucketReal.relativize(path).toString().replace(bucketReal.getFileSystem().getSeparator(), "/"))
                    .filter(relative -> relative.startsWith(safePrefix))
                    .map(relative -> entry(bucketReal, relative))
                    .sorted(Comparator.comparing(ObjectEntry::key))
                    .toList();
            }
        } catch (IOException | UncheckedIOException e) {
            Throwable cause = e instanceof UncheckedIOException unchecked ? unchecked.getCause() : e;
            throw new StorageException("Failed to list " + bucket + "/" + safePrefix, cause);
        }
    }

    /** True when the entry's real path stays inside the bucket. */
    private boolean insideBucket(Path path, Path bucketReal) {
        try {
            return path.toRealPath().startsWith(bucketReal);
        } catch (IOException inaccessible) {
            return false; // vanished or unreadable mid-walk — not listable
        }
    }

    private ObjectEntry entry(Path dir, String relative) {
        Path path = dir.resolve(relative);
        try {
            long size = Files.size(path);
            Instant modified = Files.getLastModifiedTime(path).toInstant();
            return new ObjectEntry(relative, size, modified,
                size + "-" + modified.toEpochMilli()); // derived tag, not a content hash
        } catch (IOException e) {
            throw new StorageException("Failed to stat " + relative, e);
        }
    }

    /** True when the leaf name belongs to the internal upload namespace. */
    private static boolean isUploadTemp(Path path) {
        Path name = path.getFileName();
        if (name == null) {
            return false;
        }
        String leaf = name.toString();
        return leaf.startsWith(UPLOAD_TEMP_PREFIX) && leaf.endsWith(UPLOAD_TEMP_SUFFIX);
    }

    /** Validates and normalizes a bucket directory directly under the root (no symlink). */
    private Path existingBucket(String safeBucket) throws IOException {
        Path bucketDir = root.resolve(safeBucket).normalize();
        if (!Files.exists(bucketDir, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        if (Files.isSymbolicLink(bucketDir)) {
            throw new StorageException("bucket is a symlink: " + safeBucket);
        }
        if (!Files.isDirectory(bucketDir, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        Path rootReal = root.toRealPath();
        Path bucketReal = bucketDir.toRealPath();
        if (!bucketReal.startsWith(rootReal) || !rootReal.equals(bucketReal.getParent())) {
            throw new StorageException("bucket escapes storage root: " + safeBucket);
        }
        return bucketReal;
    }

    /** Creates and verifies the bucket directory under the real root. */
    private Path ensureBucket(String safeBucket) throws IOException {
        Files.createDirectories(root);
        Path rootReal = root.toRealPath();
        Path bucketDir = rootReal.resolve(safeBucket).normalize();
        if (Files.exists(bucketDir, LinkOption.NOFOLLOW_LINKS)) {
            requireRealDirectory(bucketDir, "bucket is not a directory inside the storage root: " + safeBucket);
        } else {
            try {
                Files.createDirectory(bucketDir);
            } catch (FileAlreadyExistsException raced) {
                requireRealDirectory(bucketDir, "bucket is not a directory inside the storage root: " + safeBucket);
            }
        }
        Path bucketReal = bucketDir.toRealPath();
        if (!bucketReal.startsWith(rootReal) || !rootReal.equals(bucketReal.getParent())) {
            throw new StorageException("bucket escapes storage root: " + safeBucket);
        }
        return bucketReal;
    }

    private static void requireRealDirectory(Path dir, String message) {
        if (Files.isSymbolicLink(dir) || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            throw new StorageException(message);
        }
    }

    /** Creates a missing key intermediate directory without following a symlink. */
    private static void ensureDirectory(Path dir, String bucket, String key) throws IOException {
        if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
            requireRealDirectory(dir, "Path escapes storage bucket: " + bucket + "/" + key);
            return;
        }
        try {
            Files.createDirectory(dir);
        } catch (FileAlreadyExistsException raced) {
            requireRealDirectory(dir, "Path escapes storage bucket: " + bucket + "/" + key);
        }
    }

    private static Path requireKey(String key) {
        if (key == null || key.isBlank()) {
            throw new StorageException("key must not be blank");
        }
        // A key with bytes the filesystem forbids (NUL, invalid UTF-16 for
        // the platform) must fail as a StorageException like every other
        // invalid key — not leak an InvalidPathException past the contract.
        try {
            Path relative = Path.of(key).normalize();
            // Root component, not isAbsolute(): on Windows "/abs" parses as the
            // root-relative "\abs" — isAbsolute() is false, yet resolving it
            // discards the base path entirely ("D:/abs", "D:/evil" for
            // "/../evil"), which escapes the mount root.
            if (relative.getRoot() != null || relative.startsWith("..")) {
                throw new StorageException("key escapes storage root: " + key);
            }
            // "." / "a/.." normalize to the empty path and would target the
            // bucket directory itself instead of an object.
            if (relative.toString().isEmpty()
                    || relative.getNameCount() == 0
                    || relative.getFileName() == null
                    || relative.equals(Path.of("."))) {
                throw new StorageException("key must name an object: " + key);
            }
            return relative;
        } catch (InvalidPathException e) {
            throw new StorageException("key is not a valid path: " + key, e);
        }
    }

    private static String requireBucket(String bucket) {
        if (bucket == null || bucket.isBlank()
                || bucket.contains("..") || bucket.contains("/") || bucket.contains("\\")
                // "." would resolve the bucket to the storage root itself,
                // letting keys bypass bucket isolation.
                || bucket.equals(".")
                // Reserved scratch directory for in-progress uploads; reject
                // case-insensitive and trailing-dot/space aliases that collapse
                // onto it on Windows filesystems.
                || bucket.equalsIgnoreCase(".freeway-uploads")
                || bucket.endsWith(".")
                || bucket.endsWith(" ")
                || bucket.chars().anyMatch(c ->
                    c < 0x20 || c == 0x7f || "<>:\"|?*".indexOf(c) >= 0)
                || WINDOWS_DEVICE_NAMES.contains(windowsStem(bucket))) {
            throw new StorageException("invalid bucket name: " + bucket);
        }
        try {
            Path bucketPath = Path.of(bucket);
            if (bucketPath.getRoot() != null || bucketPath.getNameCount() != 1) {
                throw new StorageException("invalid bucket name: " + bucket);
            }
        } catch (InvalidPathException e) {
            throw new StorageException("invalid bucket name: " + bucket, e);
        }
        return bucket;
    }

    /** The part of a bucket name Windows compares against its device names. */
    private static String windowsStem(String bucket) {
        int dot = bucket.indexOf('.');
        String stem = dot >= 0 ? bucket.substring(0, dot) : bucket;
        return stem.strip().toUpperCase(java.util.Locale.ROOT);
    }

    private void emit(Object event) {
        Consumer<Object> sink = events;
        if (sink != null) {
            try {
                sink.accept(event);
            } catch (Exception e) {
                LOG.warn("Object storage event publish failed: {}", e.getMessage());
            }
        }
    }
}
