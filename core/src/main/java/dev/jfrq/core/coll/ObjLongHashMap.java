// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.coll;

import java.util.Arrays;
import java.util.Objects;

/// An equality-keyed table for primitive totals, including values equal to the absence answer (R3, R4).
public final class ObjLongHashMap<K> implements Mutable {

    private static final long DEFAULT_NO_ENTRY_VALUE = -1L;

    private final long noEntryValue;
    private Object[] keys;
    private long[] values;
    private int mask;
    private int free;
    private int size;

    public ObjLongHashMap() {
        this(Hashes.MIN_CAPACITY);
    }

    public ObjLongHashMap(final int initialCapacity) {
        this(initialCapacity, DEFAULT_NO_ENTRY_VALUE);
    }

    public ObjLongHashMap(final int initialCapacity, final long noEntryValue) {
        this.noEntryValue = noEntryValue;
        final int capacity = Hashes.capacityFor(initialCapacity);
        keys = new Object[capacity];
        values = new long[capacity];
        mask = capacity - 1;
        free = Hashes.freeFor(capacity);
    }

    @Override
    public void clear() {
        Arrays.fill(keys, null);
        free = Hashes.freeFor(keys.length);
        size = 0;
    }

    public boolean contains(final K key) {
        return keyIndex(key) < 0;
    }

    public boolean excludes(final K key) {
        return keyIndex(key) > -1;
    }

    /// An absence answer can also be stored, so tests of membership use the key (R3).
    public long get(final K key) {
        final int index = keyIndex(key);
        return index < 0 ? valueAtQuick(index) : noEntryValue;
    }

    public boolean hasKeyAtSlot(final int slot) {
        return keys[slot] != null;
    }

    /// A fresh total starts at the delta, independent of the absence answer (R4).
    public long increment(final K key, final long delta) {
        final int index = keyIndex(key);
        if (index < 0) {
            return values[-index - 1] += delta;
        }
        putAt(index, key, delta);
        return delta;
    }

    public boolean isEmpty() {
        return size == 0;
    }

    @SuppressWarnings("unchecked")
    public K keyAtSlot(final int slot) {
        return (K) keys[slot];
    }

    /// A negative result encodes a present slot and expires on mutation (R5).
    public int keyIndex(final K key) {
        final int index = Hashes.spread(key.hashCode()) & mask;
        final Object k = keys[index];
        if (k == null) {
            return index;
        }
        if (k == key || k.equals(key)) {
            return -index - 1;
        }
        return probe(key, index);
    }

    public long noEntryValue() {
        return noEntryValue;
    }

    public boolean notEmpty() {
        return size > 0;
    }

    public void put(final K key, final long value) {
        final int index = keyIndex(key);
        if (index < 0) {
            values[-index - 1] = value;
        } else {
            putAt(index, key, value);
        }
    }

    public void putAt(final int index, final K key, final long value) {
        Objects.requireNonNull(key);
        assert index >= 0 && keys[index] == null;
        if (free == 1) {
            rehash(index, key, value);
        } else {
            keys[index] = key;
            values[index] = value;
            size++;
            free--;
        }
    }

    public boolean remove(final K key) {
        final int index = keyIndex(key);
        if (index < 0) {
            removeAt(index);
            return true;
        }
        return false;
    }

    /// Shifts displaced keys so lookups still reach them through the former hole (R6).
    public void removeAt(final int index) {
        assert index < 0;
        int slot = -index - 1;
        keys[slot] = null;
        size--;
        free++;
        int next = (slot + 1) & mask;
        while (keys[next] != null) {
            final int home = Hashes.spread(keys[next].hashCode()) & mask;
            if (Hashes.mayMove(slot, next, home)) {
                keys[slot] = keys[next];
                values[slot] = values[next];
                keys[next] = null;
                slot = next;
            }
            next = (next + 1) & mask;
        }
    }

    public int size() {
        return size;
    }

    public int slots() {
        return keys.length;
    }

    /// A free index is an error (R5).
    public long valueAt(final int index) {
        if (index >= 0) {
            throw new IllegalArgumentException("key is absent [keyIndex=" + index + ']');
        }
        return valueAtQuick(index);
    }

    /// The caller proves the index came from a live key (R5).
    public long valueAtQuick(final int index) {
        assert index < 0;
        return values[-index - 1];
    }

    public long valueAtSlot(final int slot) {
        return values[slot];
    }

    private int probe(final K key, int index) {
        do {
            index = (index + 1) & mask;
            final Object k = keys[index];
            if (k == null) {
                return index;
            }
            if (k == key || k.equals(key)) {
                return -index - 1;
            }
        } while (true);
    }

    /// Places the pending entry in old slot order before publishing the expanded table (R7, R17).
    private void rehash(final int addedAt, final K addedKey, final long addedValue) {
        final int capacity = Hashes.grow(keys.length);
        final int grownMask = capacity - 1;
        final Object[] grownKeys = new Object[capacity];
        final long[] grownValues = new long[capacity];
        for (int i = 0; i < keys.length; i++) {
            final Object k = i == addedAt ? addedKey : keys[i];
            if (k != null) {
                int index = Hashes.spread(k.hashCode()) & grownMask;
                while (grownKeys[index] != null) {
                    index = (index + 1) & grownMask;
                }
                grownKeys[index] = k;
                grownValues[index] = i == addedAt ? addedValue : values[i];
            }
        }
        keys = grownKeys;
        values = grownValues;
        mask = grownMask;
        size++;
        free = Hashes.freeFor(capacity) - size;
    }
}
