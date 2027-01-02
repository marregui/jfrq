// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.coll;

/// Domain absence sentinels, independent of collection lookup answers (R15).
public final class Nulls {

    public static final int INT_NULL = Integer.MIN_VALUE;
    public static final long LONG_NULL = Long.MIN_VALUE;
    public static final double DOUBLE_NULL = Double.NaN;

    private Nulls() {
    }

    /// Preserves domain absence across the change in width (R15).
    public static long intToLong(final int v) {
        return v == INT_NULL ? LONG_NULL : v;
    }
}
