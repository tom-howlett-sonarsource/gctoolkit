// Copyright (c) Microsoft Corporation.
// Licensed under the MIT License.
package com.microsoft.gctoolkit.io;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/**
 * Factory methods for ZIP-backed {@link Stream}s whose {@link Stream#close()} releases
 * every underlying archive and I/O resource.
 */
public final class ZipStreams {

    private ZipStreams() {
    }

    /**
     * Stream lines from the first non-directory entry in a ZIP archive, closing the reader,
     * {@link ZipInputStream}, and underlying file stream when the returned stream is closed.
     *
     * @param path path to the ZIP archive
     * @return a {@link Stream} of lines that releases all underlying resources on close
     * @throws IOException if the archive cannot be opened or read
     */
    public static Stream<String> streamFirstEntry(Path path) throws IOException {
        return streamFirstEntry(Files.newInputStream(path));
    }

    static Stream<String> streamFirstEntry(InputStream rawInputStream) throws IOException {
        ZipInputStream zipStream = null;
        BufferedReader reader = null;
        try {
            zipStream = new ZipInputStream(rawInputStream);
            ZipEntry entry;
            do {
                entry = zipStream.getNextEntry();
            } while (entry != null && entry.isDirectory());
            reader = new BufferedReader(new InputStreamReader(new BufferedInputStream(zipStream)));
            return linesWithClose(reader, zipStream, rawInputStream);
        } catch (Exception e) {
            closeQuietly(e, reader, zipStream, rawInputStream);
            throw e;
        }
    }

    /**
     * Stream lines from a GZIP-compressed file, closing the reader, {@link GZIPInputStream},
     * and underlying file stream when the returned stream is closed.
     *
     * @param path path to the GZIP file
     * @return a {@link Stream} of lines that releases all underlying resources on close
     * @throws IOException if the file cannot be opened or read
     */
    public static Stream<String> streamGZip(Path path) throws IOException {
        InputStream rawInputStream = Files.newInputStream(path);
        GZIPInputStream gzipStream = null;
        BufferedReader reader = null;
        try {
            gzipStream = new GZIPInputStream(rawInputStream);
            reader = new BufferedReader(new InputStreamReader(new BufferedInputStream(gzipStream)));
            return linesWithClose(reader, gzipStream, rawInputStream);
        } catch (Exception e) {
            closeQuietly(e, reader, gzipStream, rawInputStream);
            throw e;
        }
    }

    /**
     * Stream lines from a named entry in a ZIP archive, closing the reader, entry
     * {@link InputStream}, and {@link ZipFile} when the returned stream is closed.
     *
     * @param path path to the ZIP archive
     * @param entryName name of the entry within the ZIP archive
     * @return a {@link Stream} of lines that releases all underlying resources on close,
     *         or an empty stream if the entry does not exist
     * @throws IOException if the archive cannot be opened or read
     */
    public static Stream<String> streamEntry(Path path, String entryName) throws IOException {
        return streamEntry(new ZipFile(path.toFile()), entryName);
    }

    static Stream<String> streamEntry(ZipFile zipFile, String entryName) throws IOException {
        InputStream entryStream = null;
        BufferedReader reader = null;
        try {
            ZipEntry entry = zipFile.getEntry(entryName);
            if (entry == null) {
                zipFile.close();
                return Stream.empty();
            }
            entryStream = zipFile.getInputStream(entry);
            if (entryStream == null) {
                zipFile.close();
                return Stream.empty();
            }
            reader = new BufferedReader(new InputStreamReader(entryStream));
            return linesWithClose(reader, entryStream, zipFile);
        } catch (Exception e) {
            closeQuietly(e, reader, entryStream, zipFile);
            throw e;
        }
    }

    static Stream<String> linesWithClose(BufferedReader reader, Closeable... additionalResources) {
        Runnable closeHandler = () -> closeAllUnchecked(reader, additionalResources);
        try {
            return reader.lines().onClose(closeHandler);
        } catch (Exception e) {
            closeQuietly(e, reader);
            closeQuietly(e, additionalResources);
            throw e;
        }
    }

    private static void closeAllUnchecked(Closeable primary, Closeable... additionalResources) {
        Exception failure = closeOne(primary, null);
        for (Closeable resource : additionalResources) {
            failure = closeOne(resource, failure);
        }
        if (failure instanceof IOException) {
            throw new UncheckedIOException((IOException) failure);
        }
        if (failure instanceof RuntimeException) {
            throw (RuntimeException) failure;
        }
    }

    private static void closeQuietly(Exception primaryFailure, Closeable... resources) {
        for (Closeable resource : resources) {
            if (resource != null) {
                try {
                    resource.close();
                } catch (Exception closeFailure) {
                    if (closeFailure != primaryFailure) {
                        primaryFailure.addSuppressed(closeFailure);
                    }
                }
            }
        }
    }

    private static Exception closeOne(Closeable resource, Exception existingFailure) {
        if (resource == null) {
            return existingFailure;
        }
        try {
            resource.close();
            return existingFailure;
        } catch (Exception closeFailure) {
            if (existingFailure == null) {
                return closeFailure;
            }
            if (closeFailure != existingFailure) {
                existingFailure.addSuppressed(closeFailure);
            }
            return existingFailure;
        }
    }
}
