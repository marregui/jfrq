// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.coll;

/// Shared arithmetic for a list's initial capacity and growth (R10, R11).
final class ListCapacity {

    /// The JDK's soft array length limit allows room for VM-dependent overhead (R11).
    private static final int MAX_ARRAY_SIZE = Integer.MAX_VALUE - 8;

    private ListCapacity() {
    }

    static int grown(final int current, final long requested) {
        final int minimum = checked(requested);
        return (int) Math.min(Math.max(2L * current, minimum), MAX_ARRAY_SIZE);
    }

    static int initial(final int requested) {
        return checked(Math.max(requested, 1));
    }

    private static int checked(final long requested) {
        if (requested < 0 || requested > MAX_ARRAY_SIZE) {
            throw new IllegalArgumentException("capacity out of range [capacity=" + requested
                    + ", max=" + MAX_ARRAY_SIZE + ']');
        }
        return (int) requested;
    }
}
