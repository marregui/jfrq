// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.coll;

import java.util.Arrays;

/// A primitive sequence whose old cells can be exposed by extending its length (R9, R12).
public final class LongList implements Mutable {

    private static final int DEFAULT_CAPACITY = 16;
    private static final long DEFAULT_NO_ENTRY_VALUE = -1L;

    private final long noEntryValue;
    private long[] data;
    private int pos;

    public LongList() {
        this(DEFAULT_CAPACITY, DEFAULT_NO_ENTRY_VALUE);
    }

    public LongList(final int capacity) {
        this(capacity, DEFAULT_NO_ENTRY_VALUE);
    }

    public LongList(final int capacity, final long noEntryValue) {
        this.data = new long[ListCapacity.initial(capacity)];
        this.noEntryValue = noEntryValue;
    }

    public void add(final long value) {
        checkCapacity(pos + 1);
        data[pos++] = value;
    }

    /// Reserves storage without changing the visible sequence (R11).
    public void checkCapacity(final int capacity) {
        if (capacity < 0 || capacity > data.length) {
            data = Arrays.copyOf(data, ListCapacity.grown(data.length, capacity));
        }
    }

    @Override
    public void clear() {
        pos = 0;
    }

    /// Skipped slots expose retained or zero values (R12).
    public void extendAndSet(final int index, final long value) {
        if (index < 0) {
            throw new IndexOutOfBoundsException("index out of range [index=" + index + ", size=" + pos + ']');
        }
        final long required = (long) index + 1;
        if (required > data.length) {
            data = Arrays.copyOf(data, ListCapacity.grown(data.length, required));
        }
        data[index] = value;
        pos = Math.max(pos, index + 1);
    }

    public long get(final int index) {
        if (index < 0 || index >= pos) {
            throw new IndexOutOfBoundsException("index out of range [index=" + index + ", size=" + pos + ']');
        }
        return data[index];
    }

    /// The configured no-entry value stands for an empty list (R10).
    public long getLast() {
        return pos > 0 ? data[pos - 1] : noEntryValue;
    }

    /// The caller proves the index is live (R10).
    public long getQuick(final int index) {
        assert index >= 0 && index < pos;
        return data[index];
    }

    public boolean isEmpty() {
        return pos == 0;
    }

    /// On a sorted list, starts at the first qualifying index, including a tie (R13).
    public int lowerBound(final long value) {
        int lo = 0;
        int hi = pos;
        while (lo < hi) {
            final int mid = (lo + hi) >>> 1;
            if (data[mid] < value) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    public boolean notEmpty() {
        return pos > 0;
    }

    /// Growing the logical prefix can reveal values written before a clear or shrink (R12).
    public void setPos(final int size) {
        checkCapacity(size);
        pos = size;
    }

    /// The caller proves the index is live (R10).
    public void setQuick(final int index, final long value) {
        assert index >= 0 && index < pos;
        data[index] = value;
    }

    public int size() {
        return pos;
    }

    public void sort() {
        Arrays.sort(data, 0, pos);
    }

    @Override
    public String toString() {
        return Arrays.toString(Arrays.copyOf(data, pos));
    }
}
