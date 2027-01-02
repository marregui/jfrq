// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.coll;

import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/// A reusable reference sequence with detached snapshots (R9, R14).
public final class ObjList<T> implements Mutable {

    private static final int DEFAULT_CAPACITY = 16;

    private Object[] buffer;
    private int pos;

    public ObjList() {
        this(DEFAULT_CAPACITY);
    }

    public ObjList(final int capacity) {
        buffer = new Object[ListCapacity.initial(capacity)];
    }

    public void add(final T value) {
        checkCapacity(pos + 1);
        buffer[pos++] = value;
    }

    public void addAll(final ObjList<? extends T> other) {
        final int n = other.pos;
        final long required = (long) pos + n;
        if (required > buffer.length) {
            buffer = Arrays.copyOf(buffer, ListCapacity.grown(buffer.length, required));
        }
        System.arraycopy(other.buffer, 0, buffer, pos, n);
        pos += n;
    }

    /// Reserves storage without changing the visible sequence (R11).
    public void checkCapacity(final int capacity) {
        if (capacity < 0 || capacity > buffer.length) {
            buffer = Arrays.copyOf(buffer, ListCapacity.grown(buffer.length, capacity));
        }
    }

    @Override
    public void clear() {
        Arrays.fill(buffer, 0, pos, null);
        pos = 0;
    }

    public T get(final int index) {
        if (index < 0 || index >= pos) {
            throw new IndexOutOfBoundsException("index out of range [index=" + index + ", size=" + pos + ']');
        }
        return getQuick(index);
    }

    /// An empty list follows the same bounds rule as indexed access (R10).
    public T getLast() {
        return get(pos - 1);
    }

    /// The caller proves the index is live (R10).
    @SuppressWarnings("unchecked")
    public T getQuick(final int index) {
        assert index >= 0 && index < pos;
        return (T) buffer[index];
    }

    public boolean isEmpty() {
        return pos == 0;
    }

    public boolean notEmpty() {
        return pos > 0;
    }

    /// The caller proves the index is live (R10).
    public void setQuick(final int index, final T value) {
        assert index >= 0 && index < pos;
        buffer[index] = value;
    }

    public int size() {
        return pos;
    }

    @SuppressWarnings("unchecked")
    public void sort(final Comparator<? super T> comparator) {
        Arrays.sort((T[]) buffer, 0, pos, comparator);
    }

    /// Detaches the logical prefix for reports and rejects null elements (R14).
    @SuppressWarnings("unchecked")
    public List<T> toList() {
        return List.of((T[]) Arrays.copyOf(buffer, pos));
    }

    @Override
    public String toString() {
        return Arrays.toString(Arrays.copyOf(buffer, pos));
    }
}
