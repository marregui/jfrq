// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.coll;

/// Shared arithmetic for half-full probing rings (R7, R16).
final class Hashes {

    static final int MIN_CAPACITY = 16;
    /// The largest positive power of two representable as an int (R7).
    static final int MAX_CAPACITY = 1 << 30;
    /// Ordinary entries use at most half the slots to leave space for probing (R7).
    static final double LOAD_FACTOR = 0.5;

    private Hashes() {
    }

    /// Reserves room for the requested entry count before the first rehash (R7).
    static int capacityFor(final int entries) {
        final double slots = Math.max(MIN_CAPACITY, Math.ceil(entries / LOAD_FACTOR));
        if (slots > MAX_CAPACITY) {
            throw new IllegalArgumentException("table cannot hold entries [entries=" + entries
                    + ", limit=" + (int) (MAX_CAPACITY * LOAD_FACTOR) + ']');
        }
        return ceilPow2((int) slots);
    }

    /// Refuses capacities beyond the largest positive power of two used by the table (R7).
    static int grow(final int capacity) {
        if (capacity >= MAX_CAPACITY) {
            throw new IllegalStateException("table is full [limit=" + (int) (MAX_CAPACITY * LOAD_FACTOR) + ']');
        }
        return capacity << 1;
    }

    static int ceilPow2(final int n) {
        return n <= 1 ? 1 : Integer.highestOneBit(n - 1) << 1;
    }

    static int freeFor(final int capacity) {
        return (int) (capacity * LOAD_FACTOR) + 1;
    }

    static int spread(final int h) {
        return h ^ (h >>> 16);
    }

    static int spread(final long key) {
        return spread((int) (key ^ (key >>> 32)));
    }

    /// Moves a key only if its probe would cross the hole (R6, R16).
    static boolean mayMove(final int slot, final int next, final int home) {
        final boolean homeAfterHole = slot <= next ? slot < home && home <= next : slot < home || home <= next;
        return !homeAfterHole;
    }
}
