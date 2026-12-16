// Copyright (c) Microsoft Corporation.
// Licensed under the MIT License.
package com.microsoft.gctoolkit.io;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ZipStreamResourceReleaseTest {

    private static final int LEAK_ITERATIONS = 40;
    private static final int MAX_ALLOWED_FD_GROWTH = 10;
    private static final Path DEV_FD = Path.of("/dev/fd");
    private static final String ENTRY_GC_LOG_0 = "gc.log.0";
    private static final String ENTRY_GC_LOG = "gc.log";
    private static final String LOG_LINE_1 = "[0.011s][info][gc] Using G1";
    private static final String LOG_LINE_2 = "[0.025s][info][gc] GC(0) Pause Young";
    private static final String LOG_LINE_3 = "[1.050s][info][gc] GC(1) Pause Young";
    private static final String LOG_LINE_4 = "[2.050s][info][gc] GC(2) Pause Young";

    @TempDir
    Path tempDir;

    @Test
    void streamEntryClosesEntryStreamAndZipFileOnClose() throws IOException {
        Path zipPath = createSingleEntryZip(tempDir.resolve("entry-close.zip"), null, ENTRY_GC_LOG_0,
                LOG_LINE_1 + "\n" + LOG_LINE_2 + "\n");
        TrackingZipFile zipFile = new TrackingZipFile(zipPath);

        try (Stream<String> stream = ZipStreams.streamEntry(zipFile, ENTRY_GC_LOG_0)) {
            assertFalse(zipFile.isClosed());
            assertEquals(LOG_LINE_1, stream.findFirst().orElseThrow());
        }

        assertTrue(zipFile.isEntryStreamClosed(), "Entry InputStream should be closed");
        assertTrue(zipFile.isClosed(), "ZipFile should be closed");
    }

    @Test
    void streamEntryClosesResourcesEvenWhenUnconsumed() throws IOException {
        Path zipPath = createSingleEntryZip(tempDir.resolve("entry-unconsumed.zip"), null, ENTRY_GC_LOG_0,
                LOG_LINE_1 + "\n");
        TrackingZipFile zipFile = new TrackingZipFile(zipPath);

        Stream<String> stream = ZipStreams.streamEntry(zipFile, ENTRY_GC_LOG_0);
        stream.close();

        assertTrue(zipFile.isEntryStreamClosed());
        assertTrue(zipFile.isClosed());
    }

    @Test
    void streamEntryClosesZipFileWhenEntryIsMissing() throws IOException {
        Path zipPath = createSingleEntryZip(tempDir.resolve("entry-missing.zip"), null, ENTRY_GC_LOG_0,
                LOG_LINE_1 + "\n");
        TrackingZipFile zipFile = new TrackingZipFile(zipPath);

        try (Stream<String> stream = ZipStreams.streamEntry(zipFile, "missing.log")) {
            assertEquals(0, stream.count());
        }

        assertTrue(zipFile.isClosed(), "ZipFile should be closed immediately when entry is missing");
    }

    @Test
    void streamEntryClosesZipFileWhenGetInputStreamFails() throws IOException {
        Path zipPath = createSingleEntryZip(tempDir.resolve("entry-open-fail.zip"), null, ENTRY_GC_LOG_0,
                LOG_LINE_1 + "\n");
        TrackingZipFile zipFile = new TrackingZipFile(zipPath);
        zipFile.failOnGetInputStream = true;

        assertThrows(IOException.class, () -> ZipStreams.streamEntry(zipFile, ENTRY_GC_LOG_0));
        assertTrue(zipFile.isClosed(), "ZipFile should be closed when getInputStream throws");
    }

    @Test
    void streamEntryClosesZipFileEvenWhenEntryStreamCloseThrows() throws IOException {
        Path zipPath = createSingleEntryZip(tempDir.resolve("entry-close-fail.zip"), null, ENTRY_GC_LOG_0,
                LOG_LINE_1 + "\n");
        TrackingZipFile zipFile = new TrackingZipFile(zipPath);
        zipFile.failOnEntryClose = true;
        zipFile.failOnZipClose = true;

        Stream<String> stream = ZipStreams.streamEntry(zipFile, ENTRY_GC_LOG_0);
        UncheckedIOException thrown = assertThrows(UncheckedIOException.class, stream::close);

        assertTrue(zipFile.isEntryStreamClosed());
        assertTrue(zipFile.isClosed(), "ZipFile.close() must still run when entry stream close fails");
        assertEquals(1, thrown.getCause().getSuppressed().length);
    }

    @Test
    void streamFirstEntryClosesRawStreamOnCloseAndOnSetupFailure() throws IOException {
        byte[] zipBytes = createZipBytes("dir/", "dir/" + ENTRY_GC_LOG, LOG_LINE_1 + "\n" + LOG_LINE_2 + "\n");
        AtomicBoolean rawClosed = new AtomicBoolean(false);
        InputStream rawStream = new FilterInputStream(new ByteArrayInputStream(zipBytes)) {
            @Override
            public void close() throws IOException {
                rawClosed.set(true);
                super.close();
            }
        };

        try (Stream<String> stream = ZipStreams.streamFirstEntry(rawStream)) {
            assertFalse(rawClosed.get());
            assertEquals(List.of(LOG_LINE_1, LOG_LINE_2), stream.collect(Collectors.toList()));
        }
        assertTrue(rawClosed.get(), "Underlying InputStream should be closed when stream closes");

        AtomicBoolean failingRawClosed = new AtomicBoolean(false);
        InputStream failingRawStream = new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("corrupt archive read");
            }

            @Override
            public void close() {
                failingRawClosed.set(true);
            }
        };

        assertThrows(IOException.class, () -> ZipStreams.streamFirstEntry(failingRawStream));
        assertTrue(failingRawClosed.get(), "Underlying InputStream should be closed when setup fails");
    }

    @Test
    void streamGZipClosesResourcesOnCloseAndOnInvalidGZip() throws IOException {
        Path gzPath = tempDir.resolve("gc.log.gz");
        try (GZIPOutputStream gzos = new GZIPOutputStream(Files.newOutputStream(gzPath))) {
            gzos.write((LOG_LINE_1 + "\n").getBytes(StandardCharsets.UTF_8));
        }

        try (Stream<String> stream = ZipStreams.streamGZip(gzPath)) {
            assertEquals(List.of(LOG_LINE_1), stream.collect(Collectors.toList()));
        }

        Path badGzPath = tempDir.resolve("bad.gz");
        Files.writeString(badGzPath, "not a gzip stream");
        assertThrows(IOException.class, () -> ZipStreams.streamGZip(badGzPath));
    }

    @Test
    void singleGCLogFileZipStreamClosesUnderlyingFileDescriptor() throws IOException {
        assumeTrue(Files.isDirectory(DEV_FD), "/dev/fd not available on this OS");
        Path zipPath = createSingleEntryZip(tempDir.resolve("single.zip"), "dir/", "dir/" + ENTRY_GC_LOG,
                LOG_LINE_1 + "\n" + LOG_LINE_2 + "\n");
        SingleGCLogFile logFile = new SingleGCLogFile(zipPath);

        long before = countOpenFileDescriptors();
        for (int i = 0; i < LEAK_ITERATIONS; i++) {
            try (Stream<String> stream = logFile.stream()) {
                assertTrue(stream.findFirst().isPresent());
            }
        }
        long after = countOpenFileDescriptors();

        assertTrue(after - before < MAX_ALLOWED_FD_GROWTH,
                "Expected no FD leak closing SingleGCLogFile ZIP stream, but open FDs grew from " + before + " to " + after);
    }

    @Test
    void singleGCLogFileDirectoryOnlyZipClosesCleanly() throws IOException {
        Path zipPath = tempDir.resolve("dir-only.zip");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zipPath))) {
            zos.putNextEntry(new ZipEntry("only-dir/"));
            zos.closeEntry();
        }
        SingleGCLogFile logFile = new SingleGCLogFile(zipPath);

        try (Stream<String> stream = logFile.stream()) {
            assertEquals(List.of(GCLogFile.END_OF_DATA_SENTINEL), stream.collect(Collectors.toList()));
        }
    }

    @Test
    void zipSegmentStreamClosesDistinctZipFilesAndMetadataReads() throws IOException {
        assumeTrue(Files.isDirectory(DEV_FD), "/dev/fd not available on this OS");

        long before = countOpenFileDescriptors();
        for (int i = 0; i < LEAK_ITERATIONS; i++) {
            Path zipPath = createSingleEntryZip(tempDir.resolve("segment-" + i + ".zip"), null, ENTRY_GC_LOG_0,
                    LOG_LINE_1 + "\n" + LOG_LINE_2 + "\n");
            GCLogFileZipSegment segment = new GCLogFileZipSegment(zipPath, ENTRY_GC_LOG_0);
            assertEquals(0.011d, segment.getStartTime(), 0.0001d);
            assertEquals(0.025d, segment.getEndTime(), 0.0001d);
            try (Stream<String> stream = segment.stream()) {
                assertEquals(2, stream.count());
            }
        }
        long after = countOpenFileDescriptors();

        assertTrue(after - before < MAX_ALLOWED_FD_GROWTH,
                "Expected no FD leak closing GCLogFileZipSegment streams, but open FDs grew from " + before + " to " + after);
    }

    @Test
    void zipSegmentReturnsEmptyStreamWhenArchiveDoesNotExist() {
        GCLogFileZipSegment segment = new GCLogFileZipSegment(tempDir.resolve("nonexistent.zip"), ENTRY_GC_LOG_0);
        try (Stream<String> stream = segment.stream()) {
            assertEquals(0, stream.count());
        }
    }

    @Test
    void rotatingGCLogFileZipStreamClosesDistinctZipFiles() throws IOException {
        assumeTrue(Files.isDirectory(DEV_FD), "/dev/fd not available on this OS");

        long before = countOpenFileDescriptors();
        for (int i = 0; i < LEAK_ITERATIONS; i++) {
            Path zipPath = createRotatingZip(tempDir.resolve("rotating-" + i + ".zip"));
            RotatingGCLogFile logFile = new RotatingGCLogFile(zipPath);
            try (Stream<String> stream = logFile.stream()) {
                assertEquals(5, stream.count());
            }
        }
        long after = countOpenFileDescriptors();

        assertTrue(after - before < MAX_ALLOWED_FD_GROWTH,
                "Expected no FD leak closing RotatingGCLogFile ZIP streams, but open FDs grew from " + before + " to " + after);
    }

    private static long countOpenFileDescriptors() throws IOException {
        try (Stream<Path> fds = Files.list(DEV_FD)) {
            return fds.count();
        }
    }

    private static byte[] createZipBytes(String dirEntry, String fileEntry, String content) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            if (dirEntry != null) {
                zos.putNextEntry(new ZipEntry(dirEntry));
                zos.closeEntry();
            }
            zos.putNextEntry(new ZipEntry(fileEntry));
            zos.write(content.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return baos.toByteArray();
    }

    private static Path createSingleEntryZip(Path zipPath, String dirEntry, String fileEntry, String content) throws IOException {
        Files.write(zipPath, createZipBytes(dirEntry, fileEntry, content));
        return zipPath;
    }

    private static Path createRotatingZip(Path zipPath) throws IOException {
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zipPath))) {
            zos.putNextEntry(new ZipEntry(ENTRY_GC_LOG_0));
            zos.write((LOG_LINE_1 + "\n" + LOG_LINE_2 + "\n").getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry(ENTRY_GC_LOG));
            zos.write((LOG_LINE_3 + "\n" + LOG_LINE_4 + "\n").getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return zipPath;
    }

    private static final class TrackingZipFile extends ZipFile {
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final AtomicBoolean entryStreamClosed = new AtomicBoolean(false);
        boolean failOnGetInputStream;
        boolean failOnEntryClose;
        boolean failOnZipClose;

        TrackingZipFile(Path path) throws IOException {
            super(path.toFile());
        }

        @Override
        public InputStream getInputStream(ZipEntry entry) throws IOException {
            if (failOnGetInputStream) {
                throw new IOException("simulated getInputStream failure");
            }
            InputStream delegate = super.getInputStream(entry);
            return new FilterInputStream(delegate) {
                @Override
                public void close() throws IOException {
                    if (entryStreamClosed.compareAndSet(false, true)) {
                        super.close();
                        if (failOnEntryClose) {
                            throw new IOException("simulated entry close failure");
                        }
                    }
                }
            };
        }

        @Override
        public void close() throws IOException {
            if (closed.compareAndSet(false, true)) {
                super.close();
                if (failOnZipClose) {
                    throw new IOException("simulated zipFile close failure");
                }
            }
        }

        boolean isClosed() {
            return closed.get();
        }

        boolean isEntryStreamClosed() {
            return entryStreamClosed.get();
        }
    }
}
