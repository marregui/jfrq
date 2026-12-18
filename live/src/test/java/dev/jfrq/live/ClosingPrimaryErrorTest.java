// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.live;

import java.io.IOException;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

/// Cleanup preserves the original JVM or file failure and carries any secondary failures.
class ClosingPrimaryErrorTest {

    /// An existing fatal error stays the caller's primary outcome while cleanup can continue.
    @Test
    void aCleanupFailureDoesNotRethrowThePrimaryError() {
        final AssertionError primary = new AssertionError("primary");
        final IOException cleanup = new IOException("cleanup");
        assertDoesNotThrow(() -> Closing.after(primary, () -> {
            throw cleanup;
        }));
        assertArrayEquals(new Throwable[] {cleanup}, primary.getSuppressed());
    }
}
