// Copyright (c) Microsoft Corporation.
// Licensed under the MIT License.
package com.microsoft.gctoolkit.parser.io;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class SafepointLogFileTest {

    private static final int LEAK_ITERATIONS = 40;
    private static final int MAX_ALLOWED_FD_GROWTH = 10;
    private static final Path DEV_FD = Path.of("/dev/fd");
    private static final String SAFEPOINT_LINE = "0.123: RevokeBias [ 4 0 0 ] [ 0 0 0 0 0 ] 0";

    @TempDir
    Path tempDir;

    @Test
    void streamZipFileClosesUnderlyingFileDescriptor() throws IOException {
        assumeTrue(Files.isDirectory(DEV_FD), "/dev/fd not available on this OS");
        Path zipPath = tempDir.resolve("safepoint.zip");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zipPath))) {
            zos.putNextEntry(new ZipEntry("logs/"));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("logs/safepoint.log"));
            zos.write((SAFEPOINT_LINE + "\n").getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        SafepointLogFile logFile = new SafepointLogFile(zipPath);

        long before = countOpenFileDescriptors();
        for (int i = 0; i < LEAK_ITERATIONS; i++) {
            try (Stream<String> stream = logFile.streamZipFile()) {
                List<String> lines = stream.collect(Collectors.toList());
                assertEquals(List.of(SAFEPOINT_LINE), lines);
            }
        }
        long after = countOpenFileDescriptors();

        assertTrue(after - before < MAX_ALLOWED_FD_GROWTH,
                "Expected no FD leak closing SafepointLogFile ZIP stream, but open FDs grew from " + before + " to " + after);
    }

    @Test
    void streamZipFileHandlesDirectoryOnlyZipWithoutNpeOrLeak() throws IOException {
        Path zipPath = tempDir.resolve("empty-dir.zip");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zipPath))) {
            zos.putNextEntry(new ZipEntry("empty/"));
            zos.closeEntry();
        }
        SafepointLogFile logFile = new SafepointLogFile(zipPath);

        try (Stream<String> stream = logFile.streamZipFile()) {
            assertEquals(0, stream.count());
        }
    }

    private static long countOpenFileDescriptors() throws IOException {
        try (Stream<Path> fds = Files.list(DEV_FD)) {
            return fds.count();
        }
    }
}
