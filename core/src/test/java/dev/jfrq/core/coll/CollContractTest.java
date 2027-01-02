// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.coll;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.extension.TestExecutionExceptionHandler;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Boundary cases and reference models for the collection contract.
class CollContractTest {

    @RegisterExtension
    static final TestExecutionExceptionHandler SEED_ON_FAILURE = HashTablesTest.SEED_ON_FAILURE;

    /// A rejected null key leaves the tables available for the next insert (R1).
    @Test
    void nullKeysAreRejectedWithoutChangingTables() {
        final ObjObjHashMap<String, String> refs = new ObjObjHashMap<>(0);
        final ObjLongHashMap<String> longs = new ObjLongHashMap<>(0);
        final IdentityObjObjHashMap<String, String> identity = new IdentityObjObjHashMap<>(0);
        final ObjHashSet<String> set = new ObjHashSet<>(0);
        assertAll(
                () -> assertThrows(NullPointerException.class, () -> refs.get(null)),
                () -> assertThrows(NullPointerException.class, () -> refs.putAt(0, null, "value")),
                () -> assertThrows(NullPointerException.class, () -> longs.increment(null, 1)),
                () -> assertThrows(NullPointerException.class, () -> longs.putAt(0, null, 1)),
                () -> assertThrows(NullPointerException.class, () -> identity.get(null)),
                () -> assertThrows(NullPointerException.class, () -> identity.put(null, "value")),
                () -> assertThrows(NullPointerException.class, () -> identity.putAt(0, null, "value")),
                () -> assertThrows(NullPointerException.class, () -> set.add(null)),
                () -> assertThrows(NullPointerException.class, () -> set.addAt(0, null))
        );
        assertEquals(0, refs.size());
        assertEquals(0, longs.size());
        assertEquals(0, identity.size());
        assertEquals(0, set.size());
        refs.put("a", "value");
        longs.put("a", 1);
        identity.put("a", "value");
        assertTrue(set.add("a"));
        assertEquals("value", refs.get("a"));
        assertEquals(1, longs.get("a"));
        assertEquals("value", identity.get("a"));
    }

    /// Replacing an equal key's value leaves the original key reference in its entry (R1).
    @Test
    void equalKeysKeepTheFirstReference() {
        final String first = new String("a");
        final String equal = new String("a");
        final ObjObjHashMap<String, Integer> refs = new ObjObjHashMap<>(0);
        final ObjLongHashMap<String> longs = new ObjLongHashMap<>(0);
        final ObjHashSet<String> set = new ObjHashSet<>(0);
        refs.put(first, 1);
        longs.put(first, 1);
        set.add(first);
        assertEquals(1, refs.put(equal, 2));
        longs.put(equal, 2);
        assertFalse(set.add(equal));
        assertSame(first, refs.keyAtSlot(-refs.keyIndex(equal) - 1));
        assertSame(first, longs.keyAtSlot(-longs.keyIndex(equal) - 1));
        assertSame(first, set.keyAtSlot(-set.keyIndex(equal) - 1));
    }

    /// Presence survives a payload equal to the absence answer, including wraparound (R3, R4, R6).
    @Test
    void storedAbsenceAnswersAreStillPresent() {
        final ObjObjHashMap<String, String> objs = new ObjObjHashMap<>();
        assertNull(objs.put("a", null));
        assertNull(objs.get("a"));
        assertTrue(objs.contains("a"));
        assertTrue(objs.excludes("b"));
        assertTrue(objs.remove("a"));
        assertFalse(objs.remove("a"));

        final ObjLongHashMap<String> longs = new ObjLongHashMap<>();
        assertEquals(-1, longs.increment("a", -1));
        assertEquals(-1, longs.get("a"));
        assertTrue(longs.contains("a"));
        assertEquals(1, longs.increment("a", 2));
        longs.put("b", Long.MAX_VALUE);
        assertEquals(Long.MIN_VALUE, longs.increment("b", 1));
        assertEquals(-1, longs.increment("c", -1));
        assertTrue(longs.remove("c"));
        assertFalse(longs.remove("c"));

        final LongObjHashMap<String> longKeys = new LongObjHashMap<>();
        longKeys.put(Long.MIN_VALUE, null);
        assertNull(longKeys.get(Long.MIN_VALUE));
        assertTrue(longKeys.contains(Long.MIN_VALUE));
    }

    /// A special key neither consumes a probed slot nor disappears when the table grows (R2, R7, R8).
    @Test
    void specialLongKeyDoesNotUseAnOrdinarySlot() {
        final LongObjHashMap<String> map = new LongObjHashMap<>(0, 0);
        assertEquals(17, map.slots());
        assertEquals(16, map.keyIndex(0));
        assertNull(map.put(0, null));
        for (long key = 1; key <= 8; key++) {
            map.put(key, "value");
        }
        assertEquals(9, map.size());
        assertEquals(17, map.slots());
        map.put(9, "value");
        assertEquals(33, map.slots());
        assertEquals(-33, map.keyIndex(0));
        assertTrue(map.hasKeyAtSlot(32));
        assertEquals(0, map.keyAtSlot(32));
        assertNull(map.valueAtSlot(32));
    }

    /// The wrapped tail of a colliding run remains reachable through two consecutive deletes (R5–R8).
    @Test
    void deletingFromAWrappedClusterPreservesItsSurvivors() {
        final ObjObjHashMap<WrapKey, String> refs = new ObjObjHashMap<>(0);
        final ObjLongHashMap<WrapKey> longs = new ObjLongHashMap<>(0);
        final ObjHashSet<WrapKey> set = new ObjHashSet<>(0);
        final List<WrapKey> keys = List.of(new WrapKey(1), new WrapKey(2), new WrapKey(3), new WrapKey(4));
        for (final WrapKey key : keys) {
            refs.put(key, "v" + key.id());
            longs.put(key, key.id());
            assertTrue(set.add(key));
        }
        assertTrue(refs.hasKeyAtSlot(0));
        assertTrue(longs.hasKeyAtSlot(0));
        assertTrue(set.hasKeyAtSlot(0));
        for (final WrapKey removed : keys.subList(1, 3)) {
            refs.removeAt(refs.keyIndex(removed));
            longs.removeAt(longs.keyIndex(removed));
            assertTrue(set.remove(removed));
            assertFalse(refs.contains(removed));
            assertFalse(longs.contains(removed));
            assertFalse(set.contains(removed));
        }
        assertEquals(2, refs.size());
        assertEquals(2, longs.size());
        assertEquals(2, set.size());
        for (final WrapKey key : List.of(keys.getFirst(), keys.getLast())) {
            assertEquals("v" + key.id(), refs.get(key));
            assertEquals(key.id(), longs.get(key));
            assertTrue(set.contains(key));
        }
        int occupied = 0;
        for (int slot = 0; slot < refs.slots(); slot++) {
            if (refs.hasKeyAtSlot(slot)) {
                occupied++;
                assertEquals(refs.get(refs.keyAtSlot(slot)), refs.valueAtSlot(slot));
            } else {
                assertNull(refs.keyAtSlot(slot));
                assertNull(refs.valueAtSlot(slot));
            }
        }
        assertEquals(2, occupied);
    }

    /// Rehash scans the old ring with the pending insert in its old free slot (R17).
    @Test
    void growthKeepsTheOldSlotOrderIncludingThePendingKey() {
        final ObjObjHashMap<WrapKey, Integer> refs = new ObjObjHashMap<>(0);
        final ObjLongHashMap<WrapKey> longs = new ObjLongHashMap<>(0);
        final LongObjHashMap<Integer> longKeys = new LongObjHashMap<>(0);
        final ObjHashSet<WrapKey> set = new ObjHashSet<>(0);
        for (int id = 1; id <= 9; id++) {
            final WrapKey key = new WrapKey(id);
            refs.put(key, id);
            longs.put(key, id);
            longKeys.put(longKeyAtHomeFifteen(id), id);
            set.add(key);
        }
        for (int slot = 15; slot <= 23; slot++) {
            final int expectedId = slot == 23 ? 1 : slot - 13;
            assertEquals(expectedId, refs.keyAtSlot(slot).id());
            assertEquals(expectedId, longs.keyAtSlot(slot).id());
            assertEquals(longKeyAtHomeFifteen(expectedId), longKeys.keyAtSlot(slot));
            assertEquals(expectedId, set.keyAtSlot(slot).id());
        }
    }

    /// Clearing drops references and preserves reusable logical state (R9).
    @Test
    void clearReleasesReferencesAndKeepsCollectionsReusable() throws ReflectiveOperationException {
        final Object key = new Object();
        final Object value = new Object();
        final ObjObjHashMap<Object, Object> refs = new ObjObjHashMap<>();
        final ObjLongHashMap<Object> longs = new ObjLongHashMap<>();
        final LongObjHashMap<Object> longKeys = new LongObjHashMap<>();
        final IdentityObjObjHashMap<Object, Object> identity = new IdentityObjObjHashMap<>(0);
        final ObjHashSet<Object> set = new ObjHashSet<>();
        final ObjList<Object> list = new ObjList<>();
        refs.put(key, value);
        longs.put(key, 1);
        longKeys.put(-1, value);
        longKeys.put(1, value);
        identity.put(key, value);
        set.add(key);
        list.add(value);
        final int slots = refs.slots();
        for (final Mutable collection : List.of(refs, longs, longKeys, identity, set, list)) {
            collection.clear();
            collection.clear();
            assertReferenceArraysEmpty(collection);
        }
        assertEquals(slots, refs.slots());
        assertTrue(refs.isEmpty());
        assertTrue(longs.isEmpty());
        assertTrue(longKeys.isEmpty());
        assertTrue(identity.isEmpty());
        assertTrue(set.isEmpty());
        assertTrue(list.isEmpty());
        assertFalse(longKeys.contains(-1));
        longKeys.put(-1, value);
        assertSame(value, longKeys.get(-1));
        refs.put(key, value);
        assertSame(value, refs.get(key));
        list.add(value);
        assertSame(value, list.getLast());
    }

    /// Near the integer limit, rejected requests preserve both the prefix and the logical length (R11, R12).
    @Test
    void impossibleListSizesFailWithoutChangingState() {
        final int limit = Integer.MAX_VALUE - 8;
        final LongList longs = new LongList(1);
        final ObjList<String> refs = new ObjList<>(1);
        longs.add(7);
        refs.add("a");
        assertAll(
                () -> assertThrows(IllegalArgumentException.class, () -> longs.checkCapacity(-1)),
                () -> assertThrows(IllegalArgumentException.class, () -> refs.checkCapacity(-1)),
                () -> assertThrows(IllegalArgumentException.class, () -> longs.setPos(-1)),
                () -> assertThrows(IllegalArgumentException.class, () -> longs.checkCapacity(limit + 1)),
                () -> assertThrows(IllegalArgumentException.class, () -> refs.checkCapacity(limit + 1)),
                () -> assertThrows(IllegalArgumentException.class, () -> new LongList(Integer.MAX_VALUE)),
                () -> assertThrows(IllegalArgumentException.class, () -> new ObjList<>(Integer.MAX_VALUE)),
                () -> assertThrows(IndexOutOfBoundsException.class, () -> longs.extendAndSet(-1, 2)),
                () -> assertThrows(IllegalArgumentException.class, () -> longs.extendAndSet(limit, 2)),
                () -> assertThrows(IllegalArgumentException.class, () -> longs.extendAndSet(Integer.MAX_VALUE, 2))
        );
        assertEquals("[7]", longs.toString());
        assertEquals("[a]", refs.toString());
        longs.add(8);
        refs.add("b");
        assertEquals("[7, 8]", longs.toString());
        assertEquals("[a, b]", refs.toString());
    }

    /// Sparse writes expose retained cells and zero-initialised cells (R9, R10, R12).
    @Test
    void longListSparseWritesKeepEarlierContents() {
        final LongList list = new LongList(2, 99);
        list.add(7);
        list.add(8);
        list.clear();
        assertEquals(99, list.getLast());
        list.extendAndSet(3, 12);
        assertEquals("[7, 8, 0, 12]", list.toString());
        list.setPos(1);
        list.setPos(4);
        assertEquals("[7, 8, 0, 12]", list.toString());
        list.extendAndSet(1, 20);
        assertEquals("[7, 20, 0, 12]", list.toString());
    }

    /// Self-appending keeps the original order, and a snapshot detaches from later edits (R10, R14).
    @Test
    void objectListAppendsItselfAndSnapshotsDetach() {
        final ObjList<String> list = new ObjList<>(1);
        list.add("a");
        list.add("b");
        list.addAll(list);
        final List<String> snapshot = list.toList();
        assertEquals(List.of("a", "b", "a", "b"), snapshot);
        assertThrows(UnsupportedOperationException.class, () -> snapshot.add("c"));
        list.setQuick(0, null);
        assertEquals("[null, b, a, b]", list.toString());
        assertThrows(NullPointerException.class, list::toList);
        list.clear();
        assertEquals("[]", list.toString());
        assertEquals(List.of("a", "b", "a", "b"), snapshot);
    }

    /// Numeric lower bounds pick the first tie and object sorting keeps input order within ties (R13).
    @Test
    void sortKeepsTiesAndLowerBoundFindsTheFirstDuplicate() {
        final LongList list = new LongList();
        for (final long value : new long[]{Long.MAX_VALUE, 2, Long.MIN_VALUE, 2, 0}) {
            list.add(value);
        }
        list.sort();
        assertEquals(0, list.lowerBound(Long.MIN_VALUE));
        assertEquals(2, list.lowerBound(2));
        assertEquals(4, list.lowerBound(3));
        final ObjList<String> refs = new ObjList<>();
        for (final String value : List.of("bb", "a", "aa", "c")) {
            refs.add(value);
        }
        refs.sort(Comparator.comparingInt(String::length));
        assertEquals(List.of("a", "c", "bb", "aa"), refs.toList());
        refs.sort(null);
        assertEquals(List.of("a", "aa", "bb", "c"), refs.toList());
    }

    /// Domain-null widening is independent of each collection's absence marker (R15).
    @Test
    void domainNullsAreIndependentOfCollectionAbsence() {
        assertEquals(Integer.MIN_VALUE, Nulls.INT_NULL);
        assertEquals(Long.MIN_VALUE, Nulls.LONG_NULL);
        assertTrue(Double.isNaN(Nulls.DOUBLE_NULL));
        assertEquals(Long.MIN_VALUE, Nulls.intToLong(Integer.MIN_VALUE));
        assertEquals(-1L, Nulls.intToLong(-1));
        assertEquals((long) Integer.MIN_VALUE + 1, Nulls.intToLong(Integer.MIN_VALUE + 1));
        assertEquals(-1, new LongList().getLast());
        assertEquals(-1, new ObjLongHashMap<>().noEntryValue());
    }

    /// Replay operations on a reference-keyed map with deliberate equal-but-distinct keys (R1, R3–R5, R9).
    @Test
    void identityMapMatchesIdentityHashMap() {
        final SplittableRandom random = new SplittableRandom(HashTablesTest.SEED);
        final List<WrapKey> keys = new ArrayList<>();
        for (int i = 0; i < 128; i++) {
            keys.add(new WrapKey(i / 2));
        }
        final IdentityObjObjHashMap<WrapKey, String> map = new IdentityObjObjHashMap<>(0);
        final Map<WrapKey, String> reference = new IdentityHashMap<>();
        for (int op = 0; op < 8_000; op++) {
            final WrapKey key = keys.get(random.nextInt(keys.size()));
            final String value = random.nextBoolean() ? Integer.toString(op) : null;
            switch (random.nextInt(20)) {
                case 0 -> {
                    reference.clear();
                    map.clear();
                }
                case 1, 2, 3, 4, 5 -> {
                    final int index = map.keyIndex(key);
                    if (reference.containsKey(key)) {
                        assertTrue(index < 0);
                        assertEquals(reference.get(key), map.valueAtQuick(index));
                    } else {
                        assertTrue(index >= 0);
                        assertSame(value, map.putAt(index, key, value));
                        reference.put(key, value);
                    }
                }
                case 6, 7, 8, 9, 10 -> assertEquals(reference.put(key, value), map.put(key, value));
                default -> {
                    assertEquals(reference.get(key), map.get(key));
                    assertEquals(reference.containsKey(key), map.keyIndex(key) < 0);
                }
            }
            assertEquals(reference.size(), map.size());
            assertEquals(reference.isEmpty(), map.isEmpty());
        }
    }

    /// Replay writes and resizes against a literal list of retained cells (R9–R13).
    @Test
    void longListMatchesRetainedCellModel() {
        final SplittableRandom random = new SplittableRandom(HashTablesTest.SEED);
        final LongList list = new LongList(1, 999);
        final List<Long> cells = new ArrayList<>();
        int length = 0;
        for (int op = 0; op < 4_000; op++) {
            final int index = random.nextInt(64);
            final long value = switch (random.nextInt(5)) {
                case 0 -> Long.MIN_VALUE;
                case 1 -> Long.MAX_VALUE;
                case 2 -> -1;
                default -> random.nextLong(-8, 9);
            };
            switch (random.nextInt(6)) {
                case 0 -> {
                    list.clear();
                    length = 0;
                }
                case 1 -> {
                    list.setPos(index);
                    length = index;
                    fillTo(cells, length);
                }
                case 2 -> {
                    list.extendAndSet(index, value);
                    length = Math.max(length, index + 1);
                    fillTo(cells, length);
                    cells.set(index, value);
                }
                case 3 -> {
                    list.add(value);
                    fillTo(cells, length + 1);
                    cells.set(length++, value);
                }
                case 4 -> {
                    list.sort();
                    final List<Long> visible = cells.subList(0, length);
                    visible.sort(Long::compare);
                    int lower = 0;
                    while (lower < length && visible.get(lower) < value) {
                        lower++;
                    }
                    assertEquals(lower, list.lowerBound(value));
                }
                default -> {
                    if (length > 0) {
                        final int existing = index % length;
                        list.setQuick(existing, value);
                        cells.set(existing, value);
                    }
                }
            }
            assertEquals(length, list.size());
            assertEquals(length == 0 ? 999L : cells.get(length - 1), list.getLast());
            for (int i = 0; i < length; i++) {
                assertEquals(cells.get(i).longValue(), list.getQuick(i));
            }
        }
    }

    private static void assertReferenceArraysEmpty(final Mutable collection) throws ReflectiveOperationException {
        for (final Field field : collection.getClass().getDeclaredFields()) {
            if (field.getType() == Object[].class) {
                field.setAccessible(true);
                final Object[] contents = (Object[]) field.get(collection);
                assertTrue(Arrays.stream(contents).allMatch(value -> value == null), field.getName());
            }
        }
    }

    private static void fillTo(final List<Long> cells, final int length) {
        while (cells.size() < length) {
            cells.add(0L);
        }
    }

    private static long longKeyAtHomeFifteen(final int id) {
        return ((long) id << 32) | (id ^ 15);
    }

    private record WrapKey(int id) {
        @Override
        public int hashCode() {
            return 15;
        }
    }
}
