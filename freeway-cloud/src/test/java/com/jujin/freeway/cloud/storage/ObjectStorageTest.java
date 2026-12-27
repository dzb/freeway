package com.jujin.freeway.cloud.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * File-system object storage: round-trip, listing, deletion, traversal and
 * symlink defenses, domain event.
 */
class ObjectStorageTest {

    @TempDir
    Path dir;

    @Test
    void backslashInObjectKeyIsLiteralOnUnixAndSeparatorOnWindows() {
        var storage = new ObjectStorageDefault(dir);
        String key = "reports/Q1\\final.txt";
        byte[] data = {1, 2, 3};
        storage.put("assets", key, data, null);
        var listed = storage.list("assets", "reports/").getFirst();
        String expectedKey = "/".equals(dir.getFileSystem().getSeparator())
            ? key
            : "reports/Q1/final.txt";
        assertEquals(expectedKey, listed.key(),
            "Unix keeps backslash as a literal name character; Windows maps it as a path separator");
        assertArrayEquals(data, storage.find("assets", listed.key()).orElseThrow());
        assertArrayEquals(data, storage.find("assets", key).orElseThrow());
    }

    @Test
    void putGetDeleteRoundTrip() {
        ObjectStorageDefault storage = new ObjectStorageDefault(dir);
        byte[] data = "hello object".getBytes(StandardCharsets.UTF_8);

        var put = storage.put("assets", "a/b.txt", data, ObjectMetadata.of("text/plain"));
        assertNotNull(put.etag());


        byte[] read = storage.find("assets", "a/b.txt").orElseThrow();
        assertArrayEquals(data, read, "read bytes match written bytes");

        storage.delete("assets", "a/b.txt");
        assertTrue(storage.find("assets", "a/b.txt").isEmpty(), "deleted object is gone");
    }

    @Test
    void invalidKeysFailAsStorageException() {
        // A key containing a byte the filesystem forbids must surface as the
        // declared StorageException — not leak an InvalidPathException past
        // the storage contract.
        ObjectStorageDefault storage = new ObjectStorageDefault(dir);
        assertThrows(StorageException.class, () -> storage.find("assets", "bad\u0000key"));
        assertThrows(StorageException.class,
            () -> storage.put("assets", "bad\u0000key", new byte[]{1}, null));
        assertThrows(StorageException.class, () -> storage.delete("assets", "bad\u0000key"));
    }

    @Test
    void reservedUploadBucketAliasesAreRejected() {
        ObjectStorageDefault storage = new ObjectStorageDefault(dir);
        for (String bucket : List.of(".Freeway-Uploads", ".FREEWAY-UPLOADS", "assets.", "assets ")) {
            assertThrows(StorageException.class,
                () -> storage.put(bucket, "x", new byte[]{1}, null), bucket);
        }
    }

    @Test
    void dotBucketIsRejected() {
        // "." would resolve the bucket to the storage root itself, letting
        // keys bypass bucket isolation.
        ObjectStorageDefault storage = new ObjectStorageDefault(dir);
        assertThrows(StorageException.class, () -> storage.put(".", "x", new byte[]{1}, null));
        assertThrows(StorageException.class, () -> storage.find(".", "x"));
        assertThrows(StorageException.class, () -> storage.list(".", ""));
    }

    @Test
    void uploadTempFilesStayInTheTargetDirectoryAndAreNotListed() throws Exception {
        ObjectStorageDefault storage = new ObjectStorageDefault(dir);
        storage.put("assets", "a.txt", new byte[]{1}, null);

        assertFalse(Files.exists(dir.resolve(".freeway-uploads")),
            "uploads must not use a root-level scratch directory that can be on another filesystem");
        Path bucket = dir.resolve("assets");
        assertTrue(Files.isRegularFile(bucket.resolve("a.txt")));
        try (var files = Files.list(bucket)) {
            assertTrue(files.allMatch(path -> path.getFileName().toString().equals("a.txt")),
                "a completed upload leaves no temp file beside the target");
        }

        // A crash-leftover temp file is internal state: listing, lookup and
        // deletion must not expose it, and the reserved leaf cannot be written.
        Path stale = bucket.resolve(".freeway-upload-leftover.tmp");
        Files.writeString(stale, "partial");
        assertFalse(storage.list("assets", "").stream()
                .anyMatch(e -> e.key().contains(".freeway-upload-")),
            "list() must not expose upload temp files");
        assertTrue(storage.find("assets", ".freeway-upload-leftover.tmp").isEmpty(),
            "find() must not expose an upload temp file");
        assertThrows(StorageException.class,
            () -> storage.put("assets", ".freeway-upload-new.tmp", new byte[]{1}, null),
            "the upload temp namespace is reserved");
        storage.delete("assets", ".freeway-upload-leftover.tmp");
        assertTrue(Files.exists(stale), "delete() ignores the internal temp namespace");
        assertThrows(StorageException.class,
            () -> storage.put(".freeway-uploads", "x", new byte[]{1}, null));
    }

    @Test
    void nullDataFailsFast() {
        ObjectStorageDefault storage = new ObjectStorageDefault(dir);
        assertThrows(NullPointerException.class,
            () -> storage.put("assets", "x", null, null),
            "a null body is a caller bug — fail at the call site, not mid-write");
    }

    @Test
    void listFiltersByPrefix() {
        ObjectStorageDefault storage = new ObjectStorageDefault(dir);
        storage.put("assets", "img/a.png", new byte[]{1}, ObjectMetadata.of("image/png"));
        storage.put("assets", "img/b.png", new byte[]{2}, ObjectMetadata.of("image/png"));
        storage.put("assets", "doc/c.pdf", new byte[]{3}, ObjectMetadata.of("application/pdf"));

        List<ObjectEntry> images = storage.list("assets", "img/");
        assertEquals(List.of("img/a.png", "img/b.png"), images.stream().map(ObjectEntry::key).toList());
        assertEquals(1, storage.list("assets", "doc/").size());
        assertEquals(3, storage.list("assets", "").size());
    }

    @Test
    void traversalKeysAreRejected() {
        ObjectStorageDefault storage = new ObjectStorageDefault(dir);
        assertThrows(StorageException.class, () -> storage.put("assets", "../evil", new byte[1], ObjectMetadata.of("")));
        assertThrows(StorageException.class, () -> storage.put("assets", "a/../../evil", new byte[1], ObjectMetadata.of("")));
        // "/../evil" is the sharp case: on Windows it parses as root-relative
        // "\evil", so an isAbsolute() check alone lets it escape the root.
        assertThrows(StorageException.class, () -> storage.put("assets", "/../evil", new byte[1], ObjectMetadata.of("")));
        assertThrows(StorageException.class, () -> storage.find("assets", "/abs"));
        assertThrows(StorageException.class, () -> storage.put("bad..bucket", "k", new byte[1], ObjectMetadata.of("")));
        assertThrows(StorageException.class, () -> storage.put("a/b", "k", new byte[1], ObjectMetadata.of("")));
    }

    @Test
    void symlinkAtTargetIsRemovedNotFollowed() throws Exception {
        ObjectStorageDefault storage = new ObjectStorageDefault(dir);
        Path outside = dir.resolveSibling("outside.txt");
        Files.writeString(outside, "secret");

        // Symlink inside the bucket pointing outside the root.
        Path bucket = dir.resolve("assets");
        Files.createDirectories(bucket);
        Files.createSymbolicLink(bucket.resolve("linked.txt"), outside);

        storage.put("assets", "linked.txt", "owned".getBytes(StandardCharsets.UTF_8), ObjectMetadata.of(""));
        assertEquals("owned", new String(storage.find("assets", "linked.txt").orElseThrow(), StandardCharsets.UTF_8));
        assertEquals("secret", Files.readString(outside), "the outside file is untouched");
        assertFalse(Files.isSymbolicLink(bucket.resolve("linked.txt")), "the symlink was removed before write");
    }

    @Test
    void presignedUrlUnsupportedLocally() {
        ObjectStorageDefault storage = new ObjectStorageDefault(dir);
        assertTrue(storage.presignedUrl("b", "k", java.time.Duration.ofMinutes(5)).isEmpty());
    }

    @Test
    void putAndDeleteEmitDomainEvents() {
        List<Object> events = new CopyOnWriteArrayList<>();
        ObjectStorageDefault storage = new ObjectStorageDefault(dir, events::add);

        storage.put("assets", "k.txt", new byte[]{1}, ObjectMetadata.of(""));
        storage.delete("assets", "k.txt");

        assertEquals(2, events.size());
        assertTrue(events.get(0) instanceof com.jujin.freeway.cloud.storage.ObjectStoredEvent stored
            && "k.txt".equals(stored.key()));
        assertTrue(events.get(1) instanceof com.jujin.freeway.cloud.storage.ObjectDeletedEvent deleted
            && "k.txt".equals(deleted.key()));
    }

    @Test
    void deleteAbsentKeyIsANoopWithoutAnEvent() {
        List<Object> events = new CopyOnWriteArrayList<>();
        ObjectStorageDefault storage = new ObjectStorageDefault(dir, events::add);

        storage.delete("assets", "never-existed.txt");

        assertTrue(events.isEmpty(),
            "an absent key is a no-op — no phantom deletion event");
    }

    @Test
    void listSkipsSymlinksPointingOutsideTheRoot() throws Exception {
        ObjectStorageDefault storage = new ObjectStorageDefault(dir);
        Path outside = dir.resolveSibling("outside-list.txt");
        Files.writeString(outside, "secret");
        Path bucket = dir.resolve("assets");
        Files.createDirectories(bucket);
        Files.createSymbolicLink(bucket.resolve("leak.txt"), outside);
        storage.put("assets", "owned.txt", new byte[]{1}, ObjectMetadata.of(""));

        List<ObjectEntry> entries = storage.list("assets", "");

        assertEquals(List.of("owned.txt"), entries.stream().map(ObjectEntry::key).toList(),
            "an out-of-root symlink must not appear in listings");
    }

    @Test
    void symlinkedBucketCannotCreateDirectoriesOutsideRoot() throws Exception {
        ObjectStorageDefault storage = new ObjectStorageDefault(dir);
        Path outside = Files.createTempDirectory(dir.getParent(), "freeway-storage-outside-");
        Files.createSymbolicLink(dir.resolve("assets"), outside);

        assertThrows(StorageException.class,
            () -> storage.put("assets", "nested/file.txt", new byte[]{1}, null));
        assertFalse(Files.exists(outside.resolve("nested")),
            "validating before creating directories must not create directories outside the root");
        assertThrows(StorageException.class, () -> storage.find("assets", "file.txt"));
        assertThrows(StorageException.class, () -> storage.list("assets", ""));
    }

    @Test
    void symlinkInsideBucketCannotReachAnotherBucket() throws Exception {
        ObjectStorageDefault storage = new ObjectStorageDefault(dir);
        Path other = dir.resolve("other");
        Files.createDirectories(other);
        Files.writeString(other.resolve("secret.txt"), "secret");
        Path bucket = dir.resolve("assets");
        Files.createDirectories(bucket);
        Files.createSymbolicLink(bucket.resolve("link.txt"), other.resolve("secret.txt"));
        Files.createSymbolicLink(bucket.resolve("nested"), other);

        assertThrows(StorageException.class, () -> storage.find("assets", "link.txt"),
            "a symlink into another bucket must not be readable through this bucket");
        assertThrows(StorageException.class,
            () -> storage.put("assets", "nested/owned.txt", new byte[]{1}, null),
            "a symlinked intermediate directory must not redirect a write");
        assertFalse(Files.exists(other.resolve("owned.txt")),
            "the write must not land in another bucket");
        assertTrue(storage.list("assets", "").isEmpty(),
            "a symlink into another bucket must not be listed");
    }

    @Test
    void keysNormalizingToEmptyAreRejected() {
        ObjectStorageDefault storage = new ObjectStorageDefault(dir);
        for (String key : List.of(".", "./", "a/..")) {
            assertThrows(StorageException.class,
                () -> storage.put("assets", key, new byte[]{1}, null));
            assertThrows(StorageException.class, () -> storage.find("assets", key));
            assertThrows(StorageException.class, () -> storage.delete("assets", key));
        }
        assertFalse(Files.exists(dir.resolve("assets")),
            "an empty-normalized key must not create a file at the bucket path");
    }

    @Test
    void invalidBucketFailsAsStorageException() {
        ObjectStorageDefault storage = new ObjectStorageDefault(dir);
        String invalid = "bad\u0000bucket";
        assertThrows(StorageException.class, () -> storage.find(invalid, "k"));
        assertThrows(StorageException.class, () -> storage.put(invalid, "k", new byte[]{1}, null));
        assertThrows(StorageException.class, () -> storage.delete(invalid, "k"));
        assertThrows(StorageException.class, () -> storage.list(invalid, ""));
    }

    @Test
    void bucketNamesAreRejectedConsistentlyAcrossPlatforms() {
        ObjectStorageDefault storage = new ObjectStorageDefault(dir);
        for (String bucket : List.of(
                "CON", "nul", "COM1", "lpt9", "CON.txt",
                "COM¹", "LPT³", "CONIN$", "CONOUT$",
                "bad:name", "bad?name", "bad*name", "bad|name", "bad<name", "bad>name",
                "bad\"name", "bad\u0001name")) {
            assertThrows(StorageException.class,
                () -> storage.put(bucket, "k", new byte[]{1}, null),
                "must be rejected on every platform: " + bucket);
            assertThrows(StorageException.class, () -> storage.find(bucket, "k"),
                "find must reject: " + bucket);
            assertThrows(StorageException.class, () -> storage.list(bucket, ""),
                "list must reject: " + bucket);
        }
    }
}
