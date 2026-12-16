// Copyright (c) Microsoft Corporation.
// Licensed under the MIT License.
package com.microsoft.gctoolkit.io;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.util.stream.Stream;

/**
 * Helpers for building line streams whose {@link Stream#close()} releases the underlying resources.
 */
final class StreamResources {

    private StreamResources() {}

    /**
     * Stream the lines of {@code input}. Closing the returned stream closes the reader wrapping
     * {@code input} and then each of the {@code owners} (for example, the {@link java.util.zip.ZipFile}
     * the input was obtained from).
     */
    static Stream<String> lines(InputStream input, Closeable... owners) {
        BufferedReader reader = new BufferedReader(new InputStreamReader(input));
        Closeable[] resources = new Closeable[owners.length + 1];
        resources[0] = reader;
        System.arraycopy(owners, 0, resources, 1, owners.length);
        return reader.lines().onClose(() -> closeAll(resources));
    }

    /**
     * Close every resource, even if an earlier one fails.
     * @throws UncheckedIOException wrapping the first failure, with later failures suppressed.
     */
    static void closeAll(Closeable... resources) {
        IOException failure = null;
        for (Closeable resource : resources) {
            if (resource == null)
                continue;
            try {
                resource.close();
            } catch (IOException e) {
                if (failure == null)
                    failure = e;
                else
                    failure.addSuppressed(e);
            }
        }
        if (failure != null)
            throw new UncheckedIOException(failure);
    }

    /**
     * Close {@code resource} after a failure, attaching any close failure to {@code cause}.
     */
    static void closeOnFailure(Closeable resource, Exception cause) {
        try {
            resource.close();
        } catch (IOException e) {
            cause.addSuppressed(e);
        }
    }
}
