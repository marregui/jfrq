# Contract for `dev.jfrq.core.coll`

**Given keys and values or a sequence of elements, this package answers membership, lookup, ordered access and absence without boxing primitive data.**

![Table lookups give a signed slot, while lists give indexed access to a logical sequence.](../../../../../../../../docs/images/contract-coll-map.svg)

## 1. Inputs

| Shape | Input and ownership |
|---|---|
| Reference-keyed tables | Non-null keys. Equality-based keys obey the Java equality and hash-code contracts and keep both stable while stored. Key methods complete without throwing and do not call back into the table. Identity keys have no equality or hash-code requirement. |
| Primitive-keyed table | Every signed `long` is a key. Values in reference-valued maps may be null and are held by reference. |
| Lists | Zero-based indices and element counts. Primitive elements are signed `long`s. Reference elements are held by reference. |
| All mutable types | One owner at a time. Calls are sequenced by the owner, including slot walks and comparator calls. Instances provide no concurrent mutation or publication guarantee. |

## 2. Outputs

| Consumer | Output |
|---|---|
| JFR event dispatch and interning | Identity lookups and keyed caches, with insertion locations returned by the lookup. |
| Collectors | Membership, previous values, counts, totals, indexed samples and the signed indices or physical slots that address them. |
| Reports and ordering helpers | Slot scans, sorted ranges and detached reference-list snapshots. |
| Readers and collectors | Primitive domain sentinels and null-preserving widening. |

## 3. Rules

| Rule | Behaviour | Code | Test |
|---|---|---|---|
| **R1** | Object keys in `ObjObjHashMap`, `ObjLongHashMap` and `ObjHashSet` use `equals` and `hashCode`. Equal keys occupy one entry and keep the first stored key object. `IdentityObjObjHashMap` uses `==` and the identity hash, so equal but distinct objects are separate. Every object-key operation, including indexed insertion, rejects a null key with `NullPointerException` before checking an index or modifying the table. | [`keyIndex:65`](ObjObjHashMap.java#L65), [`keyIndex:44`](IdentityObjObjHashMap.java#L44), [`addAt:38`](ObjHashSet.java#L38) | [`identityMapUsesReferencesNotEquals:107`](../../../../../../test/java/dev/jfrq/core/coll/HashTablesTest.java#L107), [`nullKeysAreRejectedWithoutChangingTables:35`](../../../../../../test/java/dev/jfrq/core/coll/CollContractTest.java#L35), [`equalKeysKeepTheFirstReference:66`](../../../../../../test/java/dev/jfrq/core/coll/CollContractTest.java#L66) |
| **R2** | All signed `long` keys are valid. In `LongObjHashMap` the constructor's no-entry key defaults to `-1`. That value is also a valid key, kept at `slots() - 1`. It has its own presence state, counts towards `size()`, and uses none of the ordinary slots' insertion allowance. | [`keyIndex:75`](LongObjHashMap.java#L75), [`putAt:106`](LongObjHashMap.java#L106) | [`longObjHashMapStoresItsNoEntryKey:267`](../../../../../../test/java/dev/jfrq/core/coll/HashTablesTest.java#L267), [`specialLongKeyDoesNotUseAnOrdinarySlot:113`](../../../../../../test/java/dev/jfrq/core/coll/CollContractTest.java#L113) |
| **R3** | `get` returns the stored value. For a missing key it returns null in an object-valued map or `noEntryValue()` in `ObjLongHashMap` (default `-1`). Null object values and every `long` value are valid, including the absence answer itself. Use `contains`, the inverse `excludes`, or the sign of `keyIndex` to distinguish a stored absence answer from a missing entry. | [`get:54`](ObjLongHashMap.java#L54), [`get:46`](ObjObjHashMap.java#L46) | [`objLongHashMapMatchesHashMap:143`](../../../../../../test/java/dev/jfrq/core/coll/HashTablesTest.java#L143), [`storedAbsenceAnswersAreStillPresent:85`](../../../../../../test/java/dev/jfrq/core/coll/CollContractTest.java#L85) |
| **R4** | `put` inserts or replaces the value for a key. On object-valued maps it returns the previous value, or null if absent. `ObjLongHashMap.put` returns nothing. `increment(k, delta)` inserts `delta` for an absent key and otherwise adds it to the old value, using Java signed `long` wraparound. It returns the value now stored, including zero and values equal to the no-entry value. `ObjHashSet.add` returns true exactly when a previously absent element is added. | [`increment:64`](ObjLongHashMap.java#L64), [`put:81`](ObjObjHashMap.java#L81), [`add:28`](ObjHashSet.java#L28) | [`objLongHashMapMatchesHashMap:143`](../../../../../../test/java/dev/jfrq/core/coll/HashTablesTest.java#L143), [`objHashSetMatchesHashSet:190`](../../../../../../test/java/dev/jfrq/core/coll/HashTablesTest.java#L190), [`storedAbsenceAnswersAreStillPresent:85`](../../../../../../test/java/dev/jfrq/core/coll/CollContractTest.java#L85) |
| **R5** | `keyIndex(k)` returns a free slot `s >= 0` when absent, or `-s - 1` for the occupied slot. `putAt` and `addAt` take the free result for the same key. Object-valued `putAt` returns the supplied value even when inserting grows the table. `valueAt` takes a present result and throws `IllegalArgumentException` on a free result. `valueAtQuick` takes a present result and checks its sign only with `assert`. `removeAt` takes a present result. Use these results on the same table and before the next mutation, including the insertion itself. Results outside these preconditions have no defined behaviour. | [`keyIndex:65`](ObjObjHashMap.java#L65), [`putAt:93`](ObjObjHashMap.java#L93), [`valueAt:147`](ObjObjHashMap.java#L147), [`removeAt:135`](ObjLongHashMap.java#L135) | [`objObjHashMapGetOrInsertIdiom:80`](../../../../../../test/java/dev/jfrq/core/coll/HashTablesTest.java#L80), [`deletingFromAWrappedClusterPreservesItsSurvivors:133`](../../../../../../test/java/dev/jfrq/core/coll/CollContractTest.java#L133) |
| **R6** | `remove` on `ObjHashSet`, `ObjObjHashMap` or `ObjLongHashMap` returns true exactly when a present entry is removed, including one whose value equals the absence answer. `removeAt` performs the same deletion for a present index. Other keys stay reachable, including colliding entries on either side of slot zero. Reference keys and object values of the removed entry are released. Removal does not shrink the table. | [`removeAt:117`](ObjObjHashMap.java#L117), [`removeAt:135`](ObjLongHashMap.java#L135), [`remove:96`](ObjHashSet.java#L96) | [`objObjHashMapMatchesHashMap:49`](../../../../../../test/java/dev/jfrq/core/coll/HashTablesTest.java#L49), [`deletingFromAWrappedClusterPreservesItsSurvivors:133`](../../../../../../test/java/dev/jfrq/core/coll/CollContractTest.java#L133) |
| **R7** | An explicit table constructor takes an expected count of ordinary entries, with negative counts treated as zero. The initial ordinary slot count is the least power of two at least `max(16, 2 * count)`. A no-argument table constructor requests 16 entries, so starts with 32 ordinary slots. The insert that would take ordinary occupancy above half grows the ordinary slot count to double. Replacements, duplicate adds and the special key of R2 never grow it. Maximum ordinary capacity is `2^30` slots and `2^29` entries. A larger constructor request throws `IllegalArgumentException`. An insertion that would exceed the limit throws `IllegalStateException` before changing the table. Growth preserves the traversal rule of R17. These limits are independent of whether the VM has enough heap for a permitted allocation. | [`capacityFor:19`](Hashes.java#L19), [`grow:29`](Hashes.java#L29), [`putAt:93`](ObjObjHashMap.java#L93) | [`capacityArithmetic:330`](../../../../../../test/java/dev/jfrq/core/coll/HashTablesTest.java#L330), [`aTableSizedForNEntriesHoldsThemWithoutARehash:301`](../../../../../../test/java/dev/jfrq/core/coll/HashTablesTest.java#L301), [`specialLongKeyDoesNotUseAnOrdinarySlot:113`](../../../../../../test/java/dev/jfrq/core/coll/CollContractTest.java#L113) |
| **R8** | Scan a table with slots by visiting integers from zero through `slots() - 1`, testing `hasKeyAtSlot` before reading. In an unmodified table the scan sees each entry once. An empty slot's key is null for reference keys and the configured no-entry key for long keys. Its reference value is null. An empty special slot reports the no-entry key too. A free primitive value slot and any access outside the slot range have no defined result. A slot walk gives physical order, which can change on mutation, and has no insertion or sorted order guarantee. Do not mutate during a walk and do not retain slot addresses across mutations. `IdentityObjObjHashMap` exposes no slot walk. | [`slots:142`](ObjObjHashMap.java#L142), [`valueAtSlot:162`](ObjObjHashMap.java#L162), [`hasKeyAtSlot:59`](ObjLongHashMap.java#L59), [`slots:129`](LongObjHashMap.java#L129) | [`objObjHashMapMatchesHashMap:49`](../../../../../../test/java/dev/jfrq/core/coll/HashTablesTest.java#L49), [`longObjHashMapStoresItsNoEntryKey:267`](../../../../../../test/java/dev/jfrq/core/coll/HashTablesTest.java#L267), [`deletingFromAWrappedClusterPreservesItsSurvivors:133`](../../../../../../test/java/dev/jfrq/core/coll/CollContractTest.java#L133) |
| **R9** | On all collections `size()` counts logical entries or elements. `isEmpty()` is equivalent to `size() == 0`, and `notEmpty()` (where present) is its inverse. `clear()` resets membership and size, keeps capacity and configured sentinels, and releases stored object references. It is safe to repeat and the collection can be filled again. For `LongList`, previously written numbers can still be exposed under R12. | [`clear:31`](ObjObjHashMap.java#L31), [`clear:40`](LongObjHashMap.java#L40), [`clear:27`](IdentityObjObjHashMap.java#L27), [`clear:49`](ObjList.java#L49), [`clear:44`](LongList.java#L44) | [`clearReleasesReferencesAndKeepsCollectionsReusable:200`](../../../../../../test/java/dev/jfrq/core/coll/CollContractTest.java#L200), [`longListGrowsSortsAndSearches:57`](../../../../../../test/java/dev/jfrq/core/coll/ListsTest.java#L57) |
| **R10** | Lists are ordered sequences starting at index zero. Constructors default to capacity 16 and clamp smaller-than-one hints to one. `add` appends one element. `ObjList.addAll` appends the other list's current sequence in order, including when both lists are the same instance. A null source throws `NullPointerException` before any change. Reference elements may be null. `get` throws `IndexOutOfBoundsException` when `index < 0` or `index >= size()`. `getQuick` and `setQuick` take an index from zero inclusive to `size()` exclusive and check it only with `assert`. `ObjList.getLast()` throws `IndexOutOfBoundsException` on an empty list, exactly as `get(-1)` does. `LongList.getLast()` answers the configured no-entry value on an empty list (default `-1`). | [`addAll:31`](ObjList.java#L31), [`getLast:62`](ObjList.java#L62), [`getLast:69`](LongList.java#L69) | [`objListGrowsSortsAndClears:21`](../../../../../../test/java/dev/jfrq/core/coll/ListsTest.java#L21), [`longListGrowsSortsAndSearches:57`](../../../../../../test/java/dev/jfrq/core/coll/ListsTest.java#L57), [`objectListAppendsItselfAndSnapshotsDetach:285`](../../../../../../test/java/dev/jfrq/core/coll/CollContractTest.java#L285) |
| **R11** | List `checkCapacity(n)` ensures room for `n` elements without changing the logical sequence. A growth doubles the old capacity, at least to the requested count and at most to `Integer.MAX_VALUE - 8`. A negative `checkCapacity` or `setPos` request, or a request above that limit from any entry point including a constructor, throws `IllegalArgumentException` before changing the list or attempting allocation. A valid request may still fail if the VM cannot allocate it. A negative constructor hint is handled by R10. | [`checkCapacity:37`](LongList.java#L37), [`checkCapacity:42`](ObjList.java#L42) | [`impossibleListSizesFailWithoutChangingState:240`](../../../../../../test/java/dev/jfrq/core/coll/CollContractTest.java#L240), [`objListGrowsSortsAndClears:21`](../../../../../../test/java/dev/jfrq/core/coll/ListsTest.java#L21) |
| **R12** | `LongList.setPos(n)` sets the logical length to `n` after ensuring capacity (R11). `extendAndSet(i, v)` writes at `i` and grows the length to `max(size(), i + 1)`. It rejects negative `i` with `IndexOutOfBoundsException`, and index `Integer.MAX_VALUE - 8` or greater with `IllegalArgumentException`. Skipped or re-exposed slots hold their last written value, or zero if never written. Neither operation overwrites skipped slots. Refusals leave contents and size alone. | [`setPos:103`](LongList.java#L103), [`extendAndSet:49`](LongList.java#L49) | [`longListSparseWritesKeepEarlierContents:268`](../../../../../../test/java/dev/jfrq/core/coll/CollContractTest.java#L268), [`impossibleListSizesFailWithoutChangingState:240`](../../../../../../test/java/dev/jfrq/core/coll/CollContractTest.java#L240) |
| **R13** | `LongList.sort()` orders the logical sequence by signed numeric value, ascending. On a sorted list, `lowerBound(v)` returns the first index with value at least `v`, or `size()` when none exists, including zero for an empty list. For duplicates it returns the first matching index. `ObjList.sort(comparator)` sorts the logical sequence stably using the comparator, or natural order for a null comparator. The ordering must accept the elements and complete without mutating the list. If it throws, the ordering of the list after the call is unspecified. | [`sort:118`](LongList.java#L118), [`lowerBound:84`](LongList.java#L84), [`sort:92`](ObjList.java#L92) | [`longListGrowsSortsAndSearches:57`](../../../../../../test/java/dev/jfrq/core/coll/ListsTest.java#L57), [`sortKeepsTiesAndLowerBoundFindsTheFirstDuplicate:303`](../../../../../../test/java/dev/jfrq/core/coll/CollContractTest.java#L303) |
| **R14** | `ObjList.toList()` gives an unmodifiable, shallow snapshot in logical order, including the empty sequence, and throws `NullPointerException` if any logical element is null. Later list edits do not change the snapshot. Both list `toString()` methods print the logical sequence in square brackets, using `, ` as separator, normal Java element string conversion, and `[]` for empty. Callers of `toString()` supply elements whose own string conversion terminates. A cycle that needs this list's `toString()` again is outside that precondition. | [`toList:98`](ObjList.java#L98), [`toString:103`](ObjList.java#L103), [`toString:123`](LongList.java#L123) | [`objectListAppendsItselfAndSnapshotsDetach:285`](../../../../../../test/java/dev/jfrq/core/coll/CollContractTest.java#L285), [`longListGrowsSortsAndSearches:57`](../../../../../../test/java/dev/jfrq/core/coll/ListsTest.java#L57) |
| **R15** | `Nulls.INT_NULL` is `Integer.MIN_VALUE`, `LONG_NULL` is `Long.MIN_VALUE`, and `DOUBLE_NULL` is `Double.NaN` (use a NaN check). `intToLong` maps `INT_NULL` to `LONG_NULL` and sign-extends every other `int`. These are domain absence conventions independent of a collection's absence answers. | [`intToLong:17`](Nulls.java#L17) | [`nulls:94`](../../../../../../test/java/dev/jfrq/core/coll/ListsTest.java#L94), [`domainNullsAreIndependentOfCollectionAbsence:324`](../../../../../../test/java/dev/jfrq/core/coll/CollContractTest.java#L324) |
| **R16** | Package helpers used by tests follow the same arithmetic. `ceilPow2(n)` returns 1 for `n <= 1` and otherwise the least power of two at least `n`, for `n <= 2^30`. For a supported ordinary capacity `c`, `freeFor(c)` is `c / 2 + 1`, and `grow(c)` doubles it or refuses at `2^30` (R7). `mayMove(hole, next, home)` is true exactly when `home` is outside the cyclic interval `(hole, next]` on a probing ring, with the hole and next distinct. | [`ceilPow2:36`](Hashes.java#L36), [`freeFor:40`](Hashes.java#L40), [`mayMove:53`](Hashes.java#L53) | [`capacityArithmetic:330`](../../../../../../test/java/dev/jfrq/core/coll/HashTablesTest.java#L330) |
| **R17** | On growth, the new entry has its would-be free slot in the old ordinary range. In ascending order of those old slots, including that entry at its assigned position, place each entry in the first free slot from its home in the new range, wrapping at the end. The special long key remains outside the ordinary range. This preserves existing scan order for tie-sensitive consumers. | [`putAt:93`](ObjObjHashMap.java#L93), [`putAt:106`](LongObjHashMap.java#L106) | [`growthKeepsTheOldSlotOrderIncludingThePendingKey:177`](../../../../../../test/java/dev/jfrq/core/coll/CollContractTest.java#L177) |

## 4. Interface

<details>
<summary>Public surface and package helpers used by tests</summary>

```java
public interface Mutable {
    void clear();
}

public final class IdentityObjObjHashMap<K, V> implements Mutable {
    public IdentityObjObjHashMap(int initialCapacity);
    public void clear();
    public V get(K key);
    public boolean isEmpty();
    public int keyIndex(K key);
    public V put(K key, V value);
    public V putAt(int index, K key, V value);
    public int size();
    public V valueAtQuick(int index);
}

public final class ObjObjHashMap<K, V> implements Mutable {
    public ObjObjHashMap();
    public ObjObjHashMap(int initialCapacity);
    public void clear();
    public boolean contains(K key);
    public boolean excludes(K key);
    public V get(K key);
    public boolean hasKeyAtSlot(int slot);
    public boolean isEmpty();
    public K keyAtSlot(int slot);
    public int keyIndex(K key);
    public boolean notEmpty();
    public V put(K key, V value);
    public V putAt(int index, K key, V value);
    public boolean remove(K key);
    public void removeAt(int index);
    public int size();
    public int slots();
    public V valueAt(int index);
    public V valueAtQuick(int index);
    public V valueAtSlot(int slot);
}

public final class ObjLongHashMap<K> implements Mutable {
    public ObjLongHashMap();
    public ObjLongHashMap(int initialCapacity);
    public ObjLongHashMap(int initialCapacity, long noEntryValue);
    public void clear();
    public boolean contains(K key);
    public boolean excludes(K key);
    public long get(K key);
    public boolean hasKeyAtSlot(int slot);
    public long increment(K key, long delta);
    public boolean isEmpty();
    public K keyAtSlot(int slot);
    public int keyIndex(K key);
    public long noEntryValue();
    public boolean notEmpty();
    public void put(K key, long value);
    public void putAt(int index, K key, long value);
    public boolean remove(K key);
    public void removeAt(int index);
    public int size();
    public int slots();
    public long valueAt(int index);
    public long valueAtQuick(int index);
    public long valueAtSlot(int slot);
}

public final class LongObjHashMap<V> implements Mutable {
    public LongObjHashMap();
    public LongObjHashMap(int initialCapacity);
    public LongObjHashMap(int initialCapacity, long noEntryKey);
    public void clear();
    public boolean contains(long key);
    public boolean excludes(long key);
    public V get(long key);
    public boolean hasKeyAtSlot(int slot);
    public boolean isEmpty();
    public long keyAtSlot(int slot);
    public int keyIndex(long key);
    public boolean notEmpty();
    public V put(long key, V value);
    public V putAt(int index, long key, V value);
    public int size();
    public int slots();
    public V valueAt(int index);
    public V valueAtQuick(int index);
    public V valueAtSlot(int slot);
}

public final class ObjHashSet<T> implements Mutable {
    public ObjHashSet();
    public ObjHashSet(int initialCapacity);
    public boolean add(T value);
    public void addAt(int index, T value);
    public void clear();
    public boolean contains(T value);
    public boolean excludes(T value);
    public boolean hasKeyAtSlot(int slot);
    public boolean isEmpty();
    public T keyAtSlot(int slot);
    public int keyIndex(T value);
    public boolean notEmpty();
    public boolean remove(T value);
    public int size();
    public int slots();
}

public final class LongList implements Mutable {
    public LongList();
    public LongList(int capacity);
    public LongList(int capacity, long noEntryValue);
    public void add(long value);
    public void checkCapacity(int capacity);
    public void clear();
    public void extendAndSet(int index, long value);
    public long get(int index);
    public long getLast();
    public long getQuick(int index);
    public boolean isEmpty();
    public int lowerBound(long value);
    public boolean notEmpty();
    public void setPos(int size);
    public void setQuick(int index, long value);
    public int size();
    public void sort();
    public String toString();
}

public final class ObjList<T> implements Mutable {
    public ObjList();
    public ObjList(int capacity);
    public void add(T value);
    public void addAll(ObjList<? extends T> other);
    public void checkCapacity(int capacity);
    public void clear();
    public T get(int index);
    public T getLast();
    public T getQuick(int index);
    public boolean isEmpty();
    public boolean notEmpty();
    public void setQuick(int index, T value);
    public int size();
    public void sort(Comparator<? super T> comparator);
    public List<T> toList();
    public String toString();
}

public final class Nulls {
    public static final int INT_NULL = Integer.MIN_VALUE;
    public static final long LONG_NULL = Long.MIN_VALUE;
    public static final double DOUBLE_NULL = Double.NaN;
    public static long intToLong(int v);
}

final class Hashes {
    static final int MIN_CAPACITY = 16;
    static final int MAX_CAPACITY = 1 << 30;
    static final double LOAD_FACTOR = 0.5;
    static int capacityFor(int entries);
    static int ceilPow2(int n);
    static int freeFor(int capacity);
    static int grow(int capacity);
    static boolean mayMove(int hole, int next, int home);
    static int spread(int hash);
    static int spread(long key);
}
```

</details>

## 5. Exact texts

| Operation | Text |
|---|---|
| List `get(i)` outside the logical sequence, or empty `ObjList.getLast()` with `i = -1` | `index out of range [index=i, size=n]` |
| Negative sparse list index | `index out of range [index=i, size=n]` |
| Unrepresentable list capacity | `capacity out of range [capacity=n, max=2147483639]`, with `n` the full requested element count before narrowing |
| `valueAt(i)` with a non-negative index | `key is absent [keyIndex=i]` |
| Table constructor beyond the limit | `table cannot hold entries [entries=n, limit=536870912]` |
| Table insertion beyond the limit | `table is full [limit=536870912]` |

Null-key rejection, assertion failures and VM allocation errors have no fixed message. List formatting follows R14.

## 6. Worked cases

| Input | Expected answer | Rules and test |
|---|---|---|
| Put `("a", -1)` into a default `ObjLongHashMap`, then increment `"a"` by 2 | `get("a")` initially gives `-1` with membership true. Increment returns 1. A key never inserted also gives `-1`, with membership false. | R3–R4, [`storedAbsenceAnswersAreStillPresent:85`](../../../../../../test/java/dev/jfrq/core/coll/CollContractTest.java#L85) |
| Put the special key and eight ordinary keys in a `LongObjHashMap(0)` | Nine entries in 17 slots. The special key is in slot 16 and moves to slot 32 after the next ordinary insertion. | R2, R7–R8, [`specialLongKeyDoesNotUseAnOrdinarySlot:113`](../../../../../../test/java/dev/jfrq/core/coll/CollContractTest.java#L113) |
| Remove the middle of a colliding run that crosses slot zero | All survivors remain addressable and appear once in the next scan. | R5–R8, [`deletingFromAWrappedClusterPreservesItsSurvivors:133`](../../../../../../test/java/dev/jfrq/core/coll/CollContractTest.java#L133) |
| Append 7 and 8, clear, then write 12 at index 3 of a `LongList` | `[7, 8, 0, 12]`, and the empty list before the write answers its configured no-entry value at `getLast()`. | R9–R12, [`longListSparseWritesKeepEarlierContents:268`](../../../../../../test/java/dev/jfrq/core/coll/CollContractTest.java#L268) |

## 7. Performance

| Rule | Constraint |
|---|---|
| **P1** | Lookups, replacements, deletions and inserts without growth allocate no entry, wrapper or iterator. The get-or-insert path probes once, and increment and membership use one lookup. Primitive keys and values are stored unboxed. |
| **P2** | Tables use open addressing with linear probing, power-of-two ordinary capacities and backward-shift deletion. Keep storage proportional to slot count. Clearing retains the storage for reuse. |
| **P3** | Lists store elements in flat arrays. Append is amortised constant time. Indexed access is constant time, sorting is limited to the logical prefix, and sorted `lowerBound` is logarithmic. Snapshot and debug formatting may allocate. |
| **P4** | Choose a correct implementation that meets these limits, then prefer lower measured allocation and time on comparable loads. Treat a difference within 10% as equal and then prefer fewer lines. Keep the current implementation unless a rebuild is demonstrably better. |

## 8. Code standard

| Rule | Constraint |
|---|---|
| **S1** | The repository's Apply section governs the package. G-1.1–G-1.7 and G-1.11 govern primitive storage, absence, release, shape, indexing and growth. G-3.2 governs reuse. |
| **S2** | G-10.7 keeps capturing lambdas and streams out of per-event paths. G-10.4 and Apply §8 use short `///` comments citing the rules. Tests follow G-11.4 and G-11.7. |
| **S3** | Mix object hashes as `h ^ (h >>> 16)`. For the current long-key traversal order, fold `(int) (key ^ (key >>> 32))` then apply the same mix. This is the long-key G-1.5 gap recorded in Apply §5. Some callers use scan order to break ties, so a change of mix or rehash order needs a recording comparison. |
| **S4** | For compatibility with existing callers, `LongList.getLast()` keeps its empty sentinel and `ObjList.getLast()` keeps its indexed bounds exception. This is the package's existing departure from G-1.6's JDK-style empty-list behaviour. |

## 9. Rebuilding the package

The interface, rules and limits are fixed. The implementation uses the JDK only. Layout choices within the limits are
free, subject to R17 and byte-for-byte JSON on the recording comparison. The literal model compares contents independently of
physical slot order. Review uses the model, focused boundary tests and the command outputs.

One blind rebuild covered all ten original types. The first pass returned null from an empty `ObjList.getLast()` and
put the incoming key last during rehash. The unseen tests exposed the empty-list behaviour and a wrapped collision
exposed the order difference. R10 and section 5 now specify the exception, R17 places the incoming key at its
would-be old slot, and R11 and R14 clarify negative lengths and the caller's duty to supply terminating element
conversion.

The reconciled rebuild passed all 26 collection tests, including the seeded model tests. Both implementations
matched the baseline byte for byte on 120 successful JSON invocations across six recordings and two time windows.
The existing specialised implementation stays with the boundary fixes above. Comparative allocation and timing
were not measured.

## 10. Known defects and gaps

The repository tests check the production limits by arithmetic. Separate probes run insertion refusal and recovery on
all five table shapes with the limit reduced to 16 ordinary slots, and exercise `ObjList.addAll` refusal and recovery
with the list limit reduced to eight elements. The repository suite does not exercise those two refusals through their
insertion paths. No arrays at either production limit were allocated.

The VM's actual allocation limit can be below the arithmetic limits in R7 and R11. Allocation errors are outside the
normal recovery contract. The long-key mix in S3 is retained pending separate performance and output evidence.
