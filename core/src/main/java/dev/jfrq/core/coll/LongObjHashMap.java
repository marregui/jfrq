// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.coll;

import java.util.Arrays;

/// A primitive-keyed map whose no-entry key is also a valid key (R2).
public final class LongObjHashMap<V> implements Mutable {

    private static final long DEFAULT_NO_ENTRY_KEY = -1L;

    private final long noEntryKey;
    private long[] keys;
    private Object[] values;
    private int mask;
    private int free;
    private int size;
    private boolean hasNoEntryKey;

    public LongObjHashMap() {
        this(Hashes.MIN_CAPACITY);
    }

    public LongObjHashMap(final int initialCapacity) {
        this(initialCapacity, DEFAULT_NO_ENTRY_KEY);
    }

    public LongObjHashMap(final int initialCapacity, final long noEntryKey) {
        this.noEntryKey = noEntryKey;
        final int capacity = Hashes.capacityFor(initialCapacity);
        this.keys = new long[capacity + 1];
        this.values = new Object[capacity + 1];
        this.mask = capacity - 1;
        this.free = Hashes.freeFor(capacity);
        Arrays.fill(keys, noEntryKey);
    }

    @Override
    public void clear() {
        Arrays.fill(keys, noEntryKey);
        Arrays.fill(values, null);
        free = Hashes.freeFor(mask + 1);
        size = 0;
        hasNoEntryKey = false;
    }

    public boolean contains(final long key) {
        return keyIndex(key) < 0;
    }

    public boolean excludes(final long key) {
        return keyIndex(key) > -1;
    }

    public V get(final long key) {
        final int index = keyIndex(key);
        return index < 0 ? valueAtQuick(index) : null;
    }

    public boolean hasKeyAtSlot(final int slot) {
        return slot > mask ? hasNoEntryKey : keys[slot] != noEntryKey;
    }

    public boolean isEmpty() {
        return size == 0;
    }

    /// A scan checks occupancy first because the no-entry key is also a valid key (R2, R8).
    public long keyAtSlot(final int slot) {
        return keys[slot];
    }

    /// The special key uses the last slot, outside the probing range (R2, R5).
    public int keyIndex(final long key) {
        if (key == noEntryKey) {
            return hasNoEntryKey ? -(mask + 1) - 1 : mask + 1;
        }
        final int index = Hashes.spread(key) & mask;
        final long k = keys[index];
        if (k == noEntryKey) {
            return index;
        }
        if (k == key) {
            return -index - 1;
        }
        return probe(key, index);
    }

    public boolean notEmpty() {
        return size > 0;
    }

    public V put(final long key, final V value) {
        final int index = keyIndex(key);
        if (index < 0) {
            final V previous = valueAtQuick(index);
            values[-index - 1] = value;
            return previous;
        }
        putAt(index, key, value);
        return null;
    }

    /// Returns the supplied value even if the addition grows the map (R5).
    public V putAt(final int index, final long key, final V value) {
        assert index >= 0 && keys[index] == noEntryKey;
        if (index > mask) {
            assert key == noEntryKey && !hasNoEntryKey;
            values[index] = value;
            size++;
            hasNoEntryKey = true;
        } else if (free == 1) {
            rehash(index, key, value);
        } else {
            keys[index] = key;
            values[index] = value;
            size++;
            free--;
        }
        return value;
    }

    public int size() {
        return size;
    }

    /// The count includes the special key's slot even when empty (R2, R8).
    public int slots() {
        return keys.length;
    }

    /// A free index is an error (R5).
    public V valueAt(final int index) {
        if (index >= 0) {
            throw new IllegalArgumentException("key is absent [keyIndex=" + index + ']');
        }
        return valueAtQuick(index);
    }

    /// The caller proves the index came from a live key (R5).
    @SuppressWarnings("unchecked")
    public V valueAtQuick(final int index) {
        assert index < 0;
        return (V) values[-index - 1];
    }

    @SuppressWarnings("unchecked")
    public V valueAtSlot(final int slot) {
        return (V) values[slot];
    }

    private int probe(final long key, int index) {
        do {
            index = (index + 1) & mask;
            final long k = keys[index];
            if (k == noEntryKey) {
                return index;
            }
            if (k == key) {
                return -index - 1;
            }
        } while (true);
    }

    /// Places the pending entry in old slot order before publishing the expanded table (R7, R17).
    private void rehash(final int addedAt, final long addedKey, final V addedValue) {
        final int oldCapacity = mask + 1;
        final int capacity = Hashes.grow(oldCapacity);
        final int grownMask = capacity - 1;
        final long[] grownKeys = new long[capacity + 1];
        final Object[] grownValues = new Object[capacity + 1];
        Arrays.fill(grownKeys, noEntryKey);
        grownValues[capacity] = values[oldCapacity];
        for (int i = 0; i < oldCapacity; i++) {
            final long k = i == addedAt ? addedKey : keys[i];
            if (k != noEntryKey) {
                int index = Hashes.spread(k) & grownMask;
                while (grownKeys[index] != noEntryKey) {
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
        free = Hashes.freeFor(capacity) - (size - (hasNoEntryKey ? 1 : 0));
    }
}
