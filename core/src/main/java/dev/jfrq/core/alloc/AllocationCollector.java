// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.alloc;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import jdk.jfr.consumer.RecordedEvent;

import dev.jfrq.core.alloc.AllocationReport.Dropped;
import dev.jfrq.core.alloc.AllocationReport.Support;
import dev.jfrq.core.coll.LongList;
import dev.jfrq.core.coll.Nulls;
import dev.jfrq.core.coll.ObjList;
import dev.jfrq.core.coll.ObjLongHashMap;
import dev.jfrq.core.coll.ObjObjHashMap;
import dev.jfrq.core.jfr.Absent;
import dev.jfrq.core.jfr.EventKinds;
import dev.jfrq.core.jfr.Events;
import dev.jfrq.core.jfr.Fields;
import dev.jfrq.core.jfr.JfrReader;
import dev.jfrq.core.jfr.RecordingInfo;
import dev.jfrq.core.jfr.Transient;
import dev.jfrq.core.model.Interner;
import dev.jfrq.core.model.Stack;
import dev.jfrq.core.model.ThreadRef;
import dev.jfrq.core.report.Series;
import dev.jfrq.core.util.ClassNames;
import dev.jfrq.core.util.Glob;
import dev.jfrq.core.util.TestOnly;

/// Adds up the allocation events of one recording, as `CONTRACT.md` beside this file specifies; `R9` in a comment is
/// its rule R9.
///
/// Each pair of thread and class, and of thread and stack, has one entry in a flat list, added to as events arrive.
/// The totals per thread, class and stack are sums of those entries, so an event touches no others. What a rule can
/// decide only at the end is kept per sample, and [#finish] takes history back out of the entries.
public final class AllocationCollector implements JfrReader.Sink {

    public static final String SAMPLE = EventKinds.nameOf(EventKinds.OBJECT_ALLOCATION_SAMPLE);
    public static final String IN_TLAB = EventKinds.nameOf(EventKinds.OBJECT_ALLOCATION_IN_NEW_TLAB);
    public static final String OUTSIDE_TLAB = EventKinds.nameOf(EventKinds.OBJECT_ALLOCATION_OUTSIDE_TLAB);
    public static final String THREAD_STATISTICS = EventKinds.nameOf(EventKinds.THREAD_ALLOCATION_STATISTICS);
    public static final String THREAD_START = EventKinds.nameOf(EventKinds.THREAD_START);

    /// Fine against a stretch of seconds, and twenty longs a second for a thread that never stops (R14).
    static final long TLAB_BUCKET_NANOS = 100_000_000L;

    /// How far apart two moments of reading every thread's counter are at least, and how late the first may be: it
    /// follows the first samples of a recording by a few milliseconds (R9).
    private static final long FIRST_READING_NANOS = 100_000_000L;
    private static final long NO_TIMELINE = -1L;
    private static final String NO_CLASS = "?";
    private static final ThreadRef NO_THREAD = new ThreadRef(-1, Absent.NO_THREAD);

    /// The record of a thread whose first sample is not in the estimate, or that has none.
    private static final int NO_RECORD = -1;
    private static final long KEPT = 1;
    private static final long LEFT_OUT = 0;

    /// An entry of [#entries]: what one pair allocated, and the index in [#threads] of its thread.
    private static final int BYTES = 0;
    private static final int SAMPLES = 1;
    private static final int THREAD = 2;

    private final Predicate<String> threadNames;
    /// `null` keeps every class: it is tested for every event, where an `Optional` has no place.
    private final Glob classNames;
    private final long timelineBucketNanos;
    private final ObjLongHashMap<String> classVerdicts = new ObjLongHashMap<>();
    private final ObjObjHashMap<ThreadRef, Counter> counters = new ObjObjHashMap<>(256);

    // The family that answers so far (R1): a field added here is reset in startSamples too.
    private final ObjObjHashMap<ThreadRef, ThreadEntries> threadsByRef = new ObjObjHashMap<>(256);
    private final ObjList<ThreadEntries> threads = new ObjList<>(256);
    private final LongList entries = new LongList(4096);
    private final Column timesNanos = new Column();
    private final Column weights = new Column();
    /// The class entry of a sample in the high half, its stack entry in the low one. TLAB events have none.
    private final Column places = new Column();
    private boolean isSampled;
    private boolean isFilteredOut;
    private long events;

    private Interner interner;
    private boolean isCounterRead;
    private AllocationReport report;
    private Series timeline;

    public AllocationCollector(final Predicate<String> threads, final Optional<Glob> classes) {
        this(threads, classes, NO_TIMELINE);
    }

    public AllocationCollector(final Predicate<String> threads, final Optional<Glob> classes,
            final long timelineBucketNanos) {
        this.threadNames = threads;
        this.classNames = classes.orElse(null);
        this.timelineBucketNanos = timelineBucketNanos;
    }

    @Override
    public void begin(final Interner interner) {
        this.interner = interner;
    }

    @Override
    public Set<String> eventTypes() {
        return Set.of(SAMPLE, IN_TLAB, OUTSIDE_TLAB, THREAD_STATISTICS, THREAD_START);
    }

    @Override
    public void accept(@Transient final RecordedEvent e) {
        accept(e, EventKinds.kindOf(e.getEventType().getName()));
    }

    @Override
    public void accept(@Transient final RecordedEvent e, final int kind) {
        switch (kind) {
            case EventKinds.OBJECT_ALLOCATION_SAMPLE -> allocation(e, Fields.WEIGHT, true);
            case EventKinds.OBJECT_ALLOCATION_IN_NEW_TLAB -> allocation(e, Fields.TLAB_SIZE, false);
            case EventKinds.OBJECT_ALLOCATION_OUTSIDE_TLAB -> allocation(e, Fields.ALLOCATION_SIZE, false);
            case EventKinds.THREAD_ALLOCATION_STATISTICS -> counter(Events.thread(e, Fields.THREAD, interner),
                    Events.startNanos(e), Events.longOr(e, Fields.ALLOCATED, Nulls.LONG_NULL, interner));
            case EventKinds.THREAD_START -> started(interner.thread(e), Events.startNanos(e));
            default -> {
            }
        }
    }

    private void allocation(@Transient final RecordedEvent e, final int weightField, final boolean isSample) {
        if (isSampled && !isSample) {
            return;
        }
        final long weight = Events.longOr(e, weightField, 0, interner);
        if (weight <= 0) {
            return;
        }
        final long timeNanos = Events.startNanos(e);
        final ThreadEntries thread = arrive(interner.thread(e), timeNanos, isSample);
        if (thread.passes) {
            add(thread, timeNanos, weight, Events.className(e, Fields.OBJECT_CLASS, interner),
                    Events.stack(e, interner));
        }
    }

    @TestOnly
    void sample(final ThreadRef thread, final long timeNanos, final long weight, final String cls, final Stack site) {
        allocation(thread, timeNanos, weight, cls, site, true);
    }

    @TestOnly
    void tlab(final ThreadRef thread, final long timeNanos, final long size, final String cls, final Stack site) {
        allocation(thread, timeNanos, size, cls, site, false);
    }

    private void allocation(final ThreadRef ref, final long timeNanos, final long weight, final String cls,
            final Stack site, final boolean isSample) {
        if (weight <= 0 || isSampled && !isSample) {
            return;
        }
        final ThreadEntries thread = arrive(ref, timeNanos, isSample);
        if (thread.passes) {
            add(thread, timeNanos, weight, cls, site);
        }
    }

    /// Dates the thread of an event, before any filter (R15, R16). Its class and stack are read only if it passes (P1).
    private ThreadEntries arrive(final ThreadRef ref, final long timeNanos, final boolean isSample) {
        if (isSample && !isSampled) {
            startSamples();
        }
        final ThreadRef key = ref == null ? NO_THREAD : ref;
        final int index = threadsByRef.keyIndex(key);
        final ThreadEntries thread;
        if (index < 0) {
            thread = threadsByRef.valueAtQuick(index);
        } else {
            thread = new ThreadEntries(key, threads.size(), threadNames.test(key.name()));
            threads.add(thread);
            threadsByRef.putAt(index, key, thread);
        }
        if (ref != null && (thread.firstNanos == Nulls.LONG_NULL || timeNanos < thread.firstNanos)) {
            thread.firstNanos = timeNanos;
            // The record this event gets if the filters keep it.
            thread.firstRecord = thread.passes ? weights.size() : NO_RECORD;
        }
        isFilteredOut |= !thread.passes;
        return thread;
    }

    /// The first sample ends the TLAB family: what it added up is no part of the answer (R1).
    private void startSamples() {
        isSampled = true;
        isFilteredOut = false;
        events = 0;
        threadsByRef.clear();
        threads.clear();
        entries.clear();
        timesNanos.clear();
        weights.clear();
    }

    private void add(final ThreadEntries thread, final long timeNanos, final long weight, final String cls,
            final Stack site) {
        final String className = cls == null ? NO_CLASS : cls;
        if (classNames != null && !keeps(className)) {
            isFilteredOut = true;
            if (thread.firstRecord == weights.size()) {
                thread.firstRecord = NO_RECORD;
            }
            return;
        }
        events++;
        final int classEntry = addTo(thread.classes, className, thread.index, weight);
        final int stackEntry = addTo(thread.stacks, site == null ? Stack.EMPTY : site, thread.index, weight);
        if (isSampled) {
            places.add((long) classEntry << Integer.SIZE | stackEntry);
        } else if (!thread.isVirtual) {
            thread.addToBucket(Math.floorDiv(timeNanos, TLAB_BUCKET_NANOS), weight);
        }
        if (isSampled || timelineBucketNanos != NO_TIMELINE) {
            timesNanos.add(timeNanos);
            weights.add(weight);
        }
    }

    /// The pattern runs once per class, not once per event.
    private boolean keeps(final String className) {
        final int index = classVerdicts.keyIndex(className);
        if (index < 0) {
            return classVerdicts.valueAtQuick(index) == KEPT;
        }
        final boolean isKept = classNames.test(className) || classNames.test(ClassNames.pretty(className));
        classVerdicts.putAt(index, className, isKept ? KEPT : LEFT_OUT);
        return isKept;
    }

    private <K> int addTo(final ObjLongHashMap<K> entryOf, final K key, final int thread, final long weight) {
        final int index = entryOf.keyIndex(key);
        if (index < 0) {
            final int entry = (int) entryOf.valueAtQuick(index);
            entries.setQuick(entry + BYTES, entries.getQuick(entry + BYTES) + weight);
            entries.setQuick(entry + SAMPLES, entries.getQuick(entry + SAMPLES) + 1);
            return entry;
        }
        final int entry = entries.size();
        entryOf.putAt(index, key, entry);
        entries.add(weight);
        entries.add(1);
        entries.add(thread);
        return entry;
    }

    void counter(final ThreadRef thread, final long timeNanos, final long allocated) {
        if (allocated < 0) {
            return;
        }
        isCounterRead = true;
        if (thread != null && !thread.isVirtual()) {
            counterOf(thread).read(timeNanos, allocated);
        }
    }

    void started(final ThreadRef thread, final long timeNanos) {
        if (thread != null && !thread.isVirtual()) {
            counterOf(thread).startNanos = timeNanos;
        }
    }

    private Counter counterOf(final ThreadRef thread) {
        final int index = counters.keyIndex(thread);
        return index < 0 ? counters.valueAtQuick(index) : counters.putAt(index, thread, new Counter());
    }

    @Override
    public void finish(final RecordingInfo info) {
        final CountedTime counted = countedTime(info.span().start());
        final Dropped virtualFirsts = isSampled ? dropFirsts() : Dropped.NONE;
        final Series.Builder series =
                timelineBucketNanos == NO_TIMELINE ? null : Series.over(info.span(), timelineBucketNanos);
        final Dropped carrierHistory = replay(counted, series);
        timeline = series == null ? null : series.build();
        report = publish(info, virtualFirsts, carrierHistory);
    }

    /// Ends every stretch before anything is taken out (R34).
    private CountedTime countedTime(final long spanStartNanos) {
        long fromNanos = Long.MAX_VALUE;
        long toNanos = Long.MIN_VALUE;
        for (int slot = 0, n = counters.slots(); slot < n; slot++) {
            if (!counters.hasKeyAtSlot(slot)) {
                continue;
            }
            final Counter counter = counters.valueAtSlot(slot);
            final ThreadEntries thread = threadsByRef.get(counters.keyAtSlot(slot));
            counter.close(thread == null ? Nulls.LONG_NULL : thread.firstNanos);
            if (thread != null) {
                thread.counter = counter;
            }
            // The readings, not the stretches: one thread's birth says nothing about when the carriers were counted.
            if (counter.readings > 0) {
                fromNanos = Math.min(fromNanos, counter.firstReadingNanos);
                toNanos = Math.max(toNanos, counter.highestNanos);
            }
        }
        long bound = 0;
        boolean isCounted = false;
        for (int slot = 0, n = counters.slots(); slot < n; slot++) {
            final Counter counter = counters.valueAtSlot(slot);
            if (counter == null || counter.readings == 0) {
                continue;
            }
            // Every live thread is read at once, so one missing from the first reading had allocated nothing then.
            final boolean isLate = counter.firstReadingNanos - fromNanos > FIRST_READING_NANOS;
            if (isLate || counter.hasStretch) {
                isCounted = true;
                bound += isLate ? counter.highest : counter.growth();
            }
        }
        if (!isCounted) {
            return new CountedTime(0, Long.MAX_VALUE, Long.MIN_VALUE);
        }
        final boolean isFromStart = fromNanos <= spanStartNanos + FIRST_READING_NANOS;
        return new CountedTime(bound, isFromStart ? Long.MIN_VALUE : fromNanos, toNanos);
    }

    /// Takes out the first sample of every thread not born in the file (R5, R6, R8).
    private Dropped dropFirsts() {
        long samples = 0;
        long bytes = 0;
        for (int i = 0, n = threads.size(); i < n; i++) {
            final ThreadEntries thread = threads.getQuick(i);
            final boolean isBorn = thread.counter != null && thread.counter.isBorn;
            if (thread.firstRecord != NO_RECORD && !isBorn) {
                final long weight = takeOut(thread.firstRecord);
                if (thread.isVirtual) {
                    samples++;
                    bytes += weight;
                }
            }
        }
        return new Dropped(samples, bytes);
    }

    /// Goes through the events once more, now that the stretches are known: takes carrier history out (R9), adds up
    /// what fell in the stretches (R13) and fills the timeline (R27).
    private Dropped replay(final CountedTime counted, final Series.Builder series) {
        long samples = 0;
        long bytes = 0;
        for (int i = 0, n = weights.size(); i < n; i++) {
            final long weight = weights.getQuick(i);
            final long timeNanos = timesNanos.getQuick(i);
            if (weight == 0) {
                continue;
            }
            if (isSampled) {
                final int classEntry = (int) (places.getQuick(i) >>> Integer.SIZE);
                final ThreadEntries thread = threads.getQuick((int) entries.getQuick(classEntry + THREAD));
                if (thread.isVirtual && counted.isHistory(timeNanos, weight)) {
                    samples++;
                    bytes += takeOut(i);
                    continue;
                }
                if (thread.counter != null) {
                    thread.counter.addIfInside(timeNanos, weight);
                }
            }
            if (series != null) {
                series.point(timeNanos, weight);
            }
        }
        if (!isSampled) {
            for (int i = 0, n = threads.size(); i < n; i++) {
                threads.getQuick(i).addBucketsInside();
            }
        }
        return new Dropped(samples, bytes);
    }

    private long takeOut(final int record) {
        final long weight = weights.getQuick(record);
        final long place = places.getQuick(record);
        takeFrom((int) (place >>> Integer.SIZE), weight);
        takeFrom((int) place, weight);
        weights.setQuick(record, 0);
        return weight;
    }

    private void takeFrom(final int entry, final long weight) {
        entries.setQuick(entry + BYTES, entries.getQuick(entry + BYTES) - weight);
        entries.setQuick(entry + SAMPLES, entries.getQuick(entry + SAMPLES) - 1);
    }

    private AllocationReport publish(final RecordingInfo info, final Dropped virtualFirsts,
            final Dropped carrierHistory) {
        final Totals<String> byThread = new Totals<>();
        final Totals<String> byClass = new Totals<>();
        final Totals<Stack> bySite = new Totals<>();
        final Map<String, Map<String, Long>> classByThread = new HashMap<>();
        final Map<String, Map<Stack, Long>> siteByThread = new HashMap<>();
        for (int i = 0, n = threads.size(); i < n; i++) {
            final ThreadEntries thread = threads.getQuick(i);
            final boolean isMarked = isSampled && thread.isVirtual;
            publish(thread.name, thread.classes, isMarked, byClass, classByThread, byThread);
            publish(thread.name, thread.stacks, isMarked, bySite, siteByThread, null);
        }
        final Map<String, Long> growth = new HashMap<>();
        final Map<String, Long> estimatedWhileCounted = new HashMap<>();
        // A counter covers every class (R16).
        for (int slot = 0, n = classNames != null ? 0 : counters.slots(); slot < n; slot++) {
            final Counter counter = counters.valueAtSlot(slot);
            if (counter != null && counter.hasStretch && threadNames.test(counters.keyAtSlot(slot).name())) {
                final String name = counters.keyAtSlot(slot).name();
                growth.merge(name, counter.growth(), Long::sum);
                estimatedWhileCounted.merge(name, counter.insideBytes, Long::sum);
            }
        }
        final Support support = new Support(byThread.column(Totals.SAMPLES), byClass.column(Totals.SAMPLES),
                bySite.column(Totals.SAMPLES), byThread.column(Totals.VIRTUAL_BYTES),
                byClass.column(Totals.VIRTUAL_BYTES), bySite.column(Totals.VIRTUAL_BYTES));
        return new AllocationReport(info, isSampled ? SAMPLE : IN_TLAB + " + " + OUTSIDE_TLAB,
                byThread.sum(Totals.BYTES), byThread.sum(Totals.SAMPLES), events, growth,
                byThread.column(Totals.BYTES), byClass.column(Totals.BYTES), bySite.column(Totals.BYTES),
                classByThread, siteByThread, support, virtualFirsts, carrierHistory, estimatedWhileCounted,
                classNames != null, isFilteredOut, isCounterRead);
    }

    /// Adds one thread's entries to the totals of their keys, and to `byThread` unless it is `null`. An entry with
    /// nothing left gives no row (R5).
    private <K> void publish(final String name, final ObjLongHashMap<K> entryOf, final boolean isMarked,
            final Totals<K> byKey, final Map<String, Map<K, Long>> keyByThread, final Totals<String> byThread) {
        Map<K, Long> ofThread = keyByThread.get(name);
        long threadBytes = 0;
        long threadSamples = 0;
        for (int slot = 0, n = entryOf.slots(); slot < n; slot++) {
            if (!entryOf.hasKeyAtSlot(slot)) {
                continue;
            }
            final int entry = (int) entryOf.valueAtSlot(slot);
            final long samples = entries.getQuick(entry + SAMPLES);
            if (samples == 0) {
                continue;
            }
            final K key = entryOf.keyAtSlot(slot);
            final long bytes = entries.getQuick(entry + BYTES);
            if (ofThread == null) {
                ofThread = HashMap.newHashMap(entryOf.size());
                keyByThread.put(name, ofThread);
            }
            ofThread.merge(key, bytes, Long::sum);
            byKey.add(key, bytes, samples, isMarked);
            threadBytes += bytes;
            threadSamples += samples;
        }
        if (byThread != null && threadSamples > 0) {
            byThread.add(name, threadBytes, threadSamples, isMarked);
        }
    }

    public AllocationReport report() {
        if (report == null) {
            throw new IllegalStateException("no recording has been read");
        }
        return report;
    }

    public Series timeline() {
        if (timeline == null) {
            throw new IllegalStateException(
                    "no timeline: no bucket was asked for, or no recording has been read");
        }
        return timeline;
    }

    /// The growth of all counters together and when it was counted, both ends included (R9).
    private record CountedTime(long boundBytes, long fromNanos, long toNanos) {

        boolean isHistory(final long timeNanos, final long weight) {
            return weight > boundBytes && timeNanos >= fromNanos && timeNanos <= toNanos;
        }
    }

    /// A long per event, in chunks: a list that doubles copies itself, which allocates up to four times what it holds.
    private static final class Column {

        private static final int CHUNK_BITS = 12;
        private static final int CHUNK_SIZE = 1 << CHUNK_BITS;
        private static final int CHUNK_MASK = CHUNK_SIZE - 1;

        private final ObjList<LongList> chunks = new ObjList<>();
        private LongList last;
        private int size;

        void add(final long value) {
            if ((size & CHUNK_MASK) == 0) {
                last = new LongList(CHUNK_SIZE);
                chunks.add(last);
            }
            last.add(value);
            size++;
        }

        void clear() {
            chunks.clear();
            last = null;
            size = 0;
        }

        long getQuick(final int index) {
            return chunks.getQuick(index >>> CHUNK_BITS).getQuick(index & CHUNK_MASK);
        }

        void setQuick(final int index, final long value) {
            chunks.getQuick(index >>> CHUNK_BITS).setQuick(index & CHUNK_MASK, value);
        }

        int size() {
            return size;
        }
    }

    /// One thread (R7): where its entries are, and when it was first seen.
    private static final class ThreadEntries {

        private final String name;
        private final boolean isVirtual;
        private final int index;
        private final boolean passes;
        private final ObjLongHashMap<String> classes = new ObjLongHashMap<>();
        private final ObjLongHashMap<Stack> stacks = new ObjLongHashMap<>();
        private long firstNanos = Nulls.LONG_NULL;
        private int firstRecord = NO_RECORD;
        /// Set by [#finish]; `null` for a thread without a counter reading or a start.
        private Counter counter;
        /// Bucket numbers in ascending order and the bytes of each, `null` until a TLAB event needs them (R14).
        private LongList buckets;
        private LongList bucketBytes;

        ThreadEntries(final ThreadRef ref, final int index, final boolean passes) {
            this.name = ref.name();
            this.isVirtual = ref.isVirtual();
            this.index = index;
            this.passes = passes;
        }

        /// A thread's events come nearly in time order, so the bucket is the last one; any other is searched for, so
        /// that no bucket is ever held twice (P3).
        void addToBucket(final long bucket, final long size) {
            if (buckets == null) {
                buckets = new LongList();
                bucketBytes = new LongList();
            }
            final int last = buckets.size() - 1;
            final int at = last >= 0 && buckets.getQuick(last) == bucket ? last : buckets.lowerBound(bucket);
            if (at > last || buckets.getQuick(at) != bucket) {
                buckets.add(bucket);
                bucketBytes.add(0);
                for (int i = last; i >= at; i--) {
                    buckets.setQuick(i + 1, buckets.getQuick(i));
                    bucketBytes.setQuick(i + 1, bucketBytes.getQuick(i));
                }
                buckets.setQuick(at, bucket);
                bucketBytes.setQuick(at, 0);
            }
            bucketBytes.setQuick(at, bucketBytes.getQuick(at) + size);
        }

        void addBucketsInside() {
            if (buckets == null || counter == null) {
                return;
            }
            for (int i = 0, n = buckets.size(); i < n; i++) {
                final long middleNanos = buckets.getQuick(i) * TLAB_BUCKET_NANOS + TLAB_BUCKET_NANOS / 2;
                counter.addIfInside(middleNanos, bucketBytes.getQuick(i));
            }
        }
    }

    /// The birth and the counter of one platform thread. [#close] turns its lowest and highest reading into its
    /// stretch (R12).
    private static final class Counter {

        private long startNanos = Nulls.LONG_NULL;
        private long readings;
        private long firstReadingNanos;
        private long lowest;
        private long lowestNanos;
        private long highest;
        private long highestNanos;
        private boolean isBorn;
        private boolean hasStretch;
        private long insideBytes;

        void read(final long timeNanos, final long allocated) {
            final boolean isFirst = readings++ == 0;
            if (isFirst || timeNanos < firstReadingNanos) {
                firstReadingNanos = timeNanos;
            }
            if (isFirst || allocated < lowest || allocated == lowest && timeNanos < lowestNanos) {
                lowest = allocated;
                lowestNanos = timeNanos;
            }
            if (isFirst || allocated > highest || allocated == highest && timeNanos > highestNanos) {
                highest = allocated;
                highestNanos = timeNanos;
            }
        }

        /// A start that a reading or a sample precedes is not the thread's birth (R6).
        void close(final long firstSampleNanos) {
            isBorn = startNanos != Nulls.LONG_NULL
                    && (readings == 0 || startNanos <= firstReadingNanos)
                    && (firstSampleNanos == Nulls.LONG_NULL || startNanos <= firstSampleNanos);
            hasStretch = readings > 1 || isBorn && readings == 1;
            if (isBorn) {
                lowest = 0;
                lowestNanos = startNanos;
            }
        }

        long growth() {
            return highest - lowest;
        }

        void addIfInside(final long timeNanos, final long bytes) {
            if (hasStretch && timeNanos >= lowestNanos && timeNanos <= highestNanos) {
                insideBytes += bytes;
            }
        }
    }

    /// The totals of the report's keys, one entry per key.
    private static final class Totals<K> {

        private static final int BYTES = 0;
        private static final int SAMPLES = 1;
        private static final int VIRTUAL_BYTES = 2;
        private static final int STRIDE = 3;

        private final ObjLongHashMap<K> entryOf = new ObjLongHashMap<>();
        private final LongList values = new LongList();

        void add(final K key, final long bytes, final long samples, final boolean isVirtual) {
            final int index = entryOf.keyIndex(key);
            final int entry;
            if (index < 0) {
                entry = (int) entryOf.valueAtQuick(index);
            } else {
                entry = values.size();
                entryOf.putAt(index, key, entry);
                values.add(0);
                values.add(0);
                values.add(0);
            }
            values.setQuick(entry + BYTES, values.getQuick(entry + BYTES) + bytes);
            values.setQuick(entry + SAMPLES, values.getQuick(entry + SAMPLES) + samples);
            if (isVirtual) {
                values.setQuick(entry + VIRTUAL_BYTES, values.getQuick(entry + VIRTUAL_BYTES) + bytes);
            }
        }

        /// One value of every key that has it: a key without virtual bytes is absent from that map.
        Map<K, Long> column(final int column) {
            final Map<K, Long> map = HashMap.newHashMap(entryOf.size());
            for (int slot = 0, n = entryOf.slots(); slot < n; slot++) {
                if (entryOf.hasKeyAtSlot(slot)) {
                    final long value = values.getQuick((int) entryOf.valueAtSlot(slot) + column);
                    if (value != 0) {
                        map.put(entryOf.keyAtSlot(slot), value);
                    }
                }
            }
            return map;
        }

        long sum(final int column) {
            long sum = 0;
            for (int i = column, n = values.size(); i < n; i += STRIDE) {
                sum += values.getQuick(i);
            }
            return sum;
        }
    }
}
