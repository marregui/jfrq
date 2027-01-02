// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.coll;

import java.util.Arrays;
import java.util.Objects;

/// An equality-keyed set with the same signed slot convention as the maps (R1, R5).
public final class ObjHashSet<T> implements Mutable {

    private Object[] keys;
    private int mask;
    private int free;
    private int size;

    public ObjHashSet() {
        this(Hashes.MIN_CAPACITY);
    }

    public ObjHashSet(final int initialCapacity) {
        final int capacity = Hashes.capacityFor(initialCapacity);
        keys = new Object[capacity];
        mask = capacity - 1;
        free = Hashes.freeFor(capacity);
    }

    public boolean add(final T value) {
        final int index = keyIndex(value);
        if (index < 0) {
            return false;
        }
        addAt(index, value);
        return true;
    }

    /// Consumes the free result for this value before another mutation (R5).
    public void addAt(final int index, final T value) {
        Objects.requireNonNull(value);
        assert index >= 0 && keys[index] == null;
        if (free == 1) {
            rehash(index, value);
        } else {
            keys[index] = value;
            size++;
            free--;
        }
    }

    @Override
    public void clear() {
        Arrays.fill(keys, null);
        free = Hashes.freeFor(keys.length);
        size = 0;
    }

    public boolean contains(final T value) {
        return keyIndex(value) < 0;
    }

    public boolean excludes(final T value) {
        return keyIndex(value) > -1;
    }

    public boolean hasKeyAtSlot(final int slot) {
        return keys[slot] != null;
    }

    public boolean isEmpty() {
        return size == 0;
    }

    @SuppressWarnings("unchecked")
    public T keyAtSlot(final int slot) {
        return (T) keys[slot];
    }

    /// A negative result encodes a present slot and expires on mutation (R5).
    public int keyIndex(final T value) {
        final int index = Hashes.spread(value.hashCode()) & mask;
        final Object k = keys[index];
        if (k == null) {
            return index;
        }
        if (k == value || k.equals(value)) {
            return -index - 1;
        }
        return probe(value, index);
    }

    public boolean notEmpty() {
        return size > 0;
    }

    /// Shifts displaced keys so lookups still reach them through the former hole (R6).
    public boolean remove(final T value) {
        final int index = keyIndex(value);
        if (index >= 0) {
            return false;
        }
        int slot = -index - 1;
        keys[slot] = null;
        size--;
        free++;
        int next = (slot + 1) & mask;
        while (keys[next] != null) {
            final int home = Hashes.spread(keys[next].hashCode()) & mask;
            if (Hashes.mayMove(slot, next, home)) {
                keys[slot] = keys[next];
                keys[next] = null;
                slot = next;
            }
            next = (next + 1) & mask;
        }
        return true;
    }

    public int size() {
        return size;
    }

    public int slots() {
        return keys.length;
    }

    private int probe(final T value, int index) {
        do {
            index = (index + 1) & mask;
            final Object k = keys[index];
            if (k == null) {
                return index;
            }
            if (k == value || k.equals(value)) {
                return -index - 1;
            }
        } while (true);
    }

    /// Places the pending entry in old slot order before publishing the expanded table (R7, R17).
    private void rehash(final int addedAt, final T addedKey) {
        final int capacity = Hashes.grow(keys.length);
        final int grownMask = capacity - 1;
        final Object[] grownKeys = new Object[capacity];
        for (int i = 0; i < keys.length; i++) {
            final Object k = i == addedAt ? addedKey : keys[i];
            if (k != null) {
                int index = Hashes.spread(k.hashCode()) & grownMask;
                while (grownKeys[index] != null) {
                    index = (index + 1) & grownMask;
                }
                grownKeys[index] = k;
            }
        }
        keys = grownKeys;
        mask = grownMask;
        size++;
        free = Hashes.freeFor(capacity) - size;
    }
}
