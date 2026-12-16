package com.microsoft.gctoolkit.io;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ArchiveStreamCloseTest {

    private static final int ITERATIONS = 20;
    private static final String LOG_LINE = "[0.010s][info][gc] Using G1";

    @TempDir
    Path tempDir;

    @FunctionalInterface
    private interface StreamSupplier {
        Stream<String> get() throws IOException;
    }

    @Test
    void closingSingleZipStreamReleasesArchive() throws IOException {
        Path zip = writeZip("single.zip", "gc.log");
        assertNoLeakedDescriptors(() -> new SingleGCLogFile(zip).stream());
    }

    @Test
    void closingSingleGZipStreamReleasesArchive() throws IOException {
        Path gz = tempDir.resolve("gc.log.gz");
        try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(gz))) {
            out.write((LOG_LINE + "\n").getBytes(StandardCharsets.UTF_8));
        }
        assertNoLeakedDescriptors(() -> new SingleGCLogFile(gz).stream());
    }

    @Test
    void closingRotatingZipStreamReleasesArchive() throws IOException {
        Path zip = writeZip("rotating.zip", "gc.log");
        assertNoLeakedDescriptors(() -> new RotatingGCLogFile(zip).stream());
    }

    @Test
    void closingZipSegmentStreamReleasesArchive() throws IOException {
        Path zip = writeZip("segment.zip", "gc.log");
        assertNoLeakedDescriptors(() -> new GCLogFileZipSegment(zip, "gc.log").stream());
    }

    @Test
    void zipSegmentTimeQueriesReleaseArchive() throws IOException {
        Path zip = writeZip("segment-times.zip", "gc.log");
        assertNoLeakedDescriptors(() -> {
            GCLogFileZipSegment segment = new GCLogFileZipSegment(zip, "gc.log");
            segment.getStartTime();
            segment.getEndTime();
            return Stream.empty();
        });
    }

    private Path writeZip(String name, String entryName) throws IOException {
        Path zip = tempDir.resolve(name);
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(zip))) {
            out.putNextEntry(new ZipEntry(entryName));
            out.write((LOG_LINE + "\n").getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        return zip;
    }

    // Each stream is only partially consumed, so only an explicit close() can release the archive.
    private void assertNoLeakedDescriptors(StreamSupplier supplier) throws IOException {
        long before = openFileDescriptors();
        for (int i = 0; i < ITERATIONS; i++) {
            try (Stream<String> lines = supplier.get()) {
                lines.findFirst();
            }
        }
        assertEquals(before, openFileDescriptors(), "archive file descriptors leaked after closing streams");
    }

    private static long openFileDescriptors() throws IOException {
        Path fdDir = Stream.of(Path.of("/proc/self/fd"), Path.of("/dev/fd"))
                .filter(Files::isDirectory)
                .findFirst()
                .orElse(null);
        assumeTrue(fdDir != null, "open file descriptor listing not available on this platform");
        try (Stream<Path> fds = Files.list(fdDir)) {
            return fds.count();
        }
    }
}
