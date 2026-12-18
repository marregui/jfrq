// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.timeline;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;
import jdk.jfr.consumer.RecordedEvent;

import dev.jfrq.core.alloc.AllocationCollector;
import dev.jfrq.core.alloc.AllocationReport;
import dev.jfrq.core.coll.LongList;
import dev.jfrq.core.health.HealthCollector;
import dev.jfrq.core.hot.HotCollector;
import dev.jfrq.core.hot.HotReport;
import dev.jfrq.core.jfr.EventKinds;
import dev.jfrq.core.jfr.Events;
import dev.jfrq.core.jfr.JfrReader;
import dev.jfrq.core.jfr.RecordingInfo;
import dev.jfrq.core.jfr.Transient;
import dev.jfrq.core.locks.ContentionCollector;
import dev.jfrq.core.locks.ContentionReport;
import dev.jfrq.core.locks.Wait;
import dev.jfrq.core.model.Interner;
import dev.jfrq.core.model.SiteKey;
import dev.jfrq.core.report.Series;
import dev.jfrq.core.stalls.IdleMatcher;
import dev.jfrq.core.timeline.TimelineReport.Bucket;
import dev.jfrq.core.timeline.TimelineReport.Cell;
import dev.jfrq.core.timeline.TimelineReport.Coverage;
import dev.jfrq.core.timeline.TimelineReport.Row;

/**
 * CPU samples, GC pause, allocation and lock wait per bucket of time, in one pass. Each quantity
 * is counted by the collector of the command that answers it alone, so a timeline's totals are
 * that command's: {@code hot}'s samples, {@code alloc}'s estimate, {@code locks}' blocked time
 * (every contended enter and park on a lock, none left out by {@code --min}), and {@code health}'s
 * GC pause over the window, placed in the buckets by {@link HealthCollector#pausedPerBucket}.
 */
public final class TimelineCollector implements JfrReader.Sink {

    private static final String[] CPU_TYPES = {EventKinds.nameOf(EventKinds.EXECUTION_SAMPLE)};
    private static final String[] GC_TYPES = {EventKinds.nameOf(EventKinds.GARBAGE_COLLECTION)};
    private static final String[] SAMPLE_TYPES = {AllocationCollector.SAMPLE};
    private static final String[] TLAB_TYPES = {AllocationCollector.IN_TLAB, AllocationCollector.OUTSIDE_TLAB};
    private static final String[] ALLOCATION_TYPES = {
            AllocationCollector.SAMPLE, AllocationCollector.IN_TLAB, AllocationCollector.OUTSIDE_TLAB};
    private static final String[] LOCK_TYPES = {ContentionCollector.MONITOR_ENTER, ContentionCollector.THREAD_PARK};

    private final long bucketNanos;
    private final HotCollector hot;
    private final ContentionCollector locks;
    private final AllocationCollector allocation;
    private final Set<String> types;
    /** Each collection's start, end, sum of pauses, longest pause and GC id, as {@code health} keeps them. */
    private final LongList pauses = new LongList(256);
    /** Each GC phase pause's start, end and GC id. */
    private final LongList phases = new LongList(256);
    /** Where each run read starts in {@link #pauses} and {@link #phases}. */
    private final LongList runs = new LongList(2);
    private Interner interner = new Interner();
    private TimelineReport report;

    /**
     * @param threads     whose CPU samples, allocation and lock waits count, by name ({@code --thread});
     *                    GC pauses stop every thread and are counted JVM-wide
     * @param bucketNanos the width of a bucket, positive, or {@link Series#AUTO}
     */
    public TimelineCollector(final Predicate<String> threads, final long bucketNanos) {
        this.bucketNanos = bucketNanos;
        this.hot = new HotCollector(threads, SiteKey.culpritMethod(), EventKinds.EXECUTION_SAMPLE, bucketNanos);
        this.locks = new ContentionCollector(0, threads, IdleMatcher.forWorkWaits());
        this.allocation = new AllocationCollector(threads, Optional.empty(), bucketNanos);
        final Set<String> all = new HashSet<>(hot.eventTypes());
        all.addAll(locks.eventTypes());
        all.addAll(allocation.eventTypes());
        all.add(GC_TYPES[0]);
        this.types = Set.copyOf(all);
    }

    @Override
    public void begin(final Interner interner) {
        this.interner = interner;
        hot.begin(interner);
        locks.begin(interner);
        allocation.begin(interner);
    }

    @Override
    public void run(final int run) {
        HealthCollector.addRun(runs, pauses, phases);
    }

    @Override
    public Set<String> eventTypes() {
        return types;
    }

    @Override
    public void accept(@Transient final RecordedEvent e) {
        accept(e, EventKinds.kindOf(e.getEventType().getName()));
    }

    @Override
    public void accept(@Transient final RecordedEvent e, final int kind) {
        switch (kind) {
            case EventKinds.EXECUTION_SAMPLE -> hot.accept(e, kind);
            case EventKinds.JAVA_MONITOR_ENTER, EventKinds.THREAD_PARK -> locks.accept(e, kind);
            case EventKinds.GC_PHASE_PAUSE -> {
                locks.accept(e, kind);
                HealthCollector.addPhasePause(phases, e, interner);
            }
            case EventKinds.GARBAGE_COLLECTION -> HealthCollector.addCollection(pauses, Events.startNanos(e), e,
                    interner);
            case EventKinds.OBJECT_ALLOCATION_SAMPLE, EventKinds.OBJECT_ALLOCATION_IN_NEW_TLAB,
                    EventKinds.OBJECT_ALLOCATION_OUTSIDE_TLAB, EventKinds.THREAD_ALLOCATION_STATISTICS,
                    EventKinds.THREAD_START -> allocation.accept(e, kind);
            default -> {
            }
        }
    }

    @Override
    public void finish(final RecordingInfo info) {
        hot.finish(info);
        locks.finish(info);
        allocation.finish(info);
        final HotReport samples = hot.report();
        final ContentionReport contention = locks.report();
        final Series cpu = samples.timeline();
        final Series bytes = allocation.timeline();
        final Series.Builder waited = Series.over(info.span(), bucketNanos);
        for (final Wait w : contention.waits()) {
            waited.span(w.start(), w.interval().end());
        }
        final Series lockWait = waited.build();
        final AllocationReport bytesReport = allocation.report();
        // The column follows the source alloc chose; with no event from either, any allocation
        // type recorded makes its 0 an answer.
        final String[] allocationTypes = bytesReport.source().equals(AllocationCollector.SAMPLE) ? SAMPLE_TYPES
                : bytesReport.events() > 0 ? TLAB_TYPES : ALLOCATION_TYPES;
        final Set<String> allocationMissing = allocationTypes == ALLOCATION_TYPES ? null : new TreeSet<>();
        final Set<String> lockMissing = new TreeSet<>();
        final long[] cpuChanges = changes(info, CPU_TYPES);
        final long[] gcChanges = changes(info, GC_TYPES);
        final long[] allocationChanges = changes(info, allocationTypes);
        final long[] lockChanges = changes(info, LOCK_TYPES);
        final long spanStartNanos = info.span().start();
        final long spanNanos = Math.max(0, info.span().end() - spanStartNanos);
        // Offsets from the window's start, never start + width: an epoch time plus a wide width
        // wraps past Long.MAX_VALUE.
        final long[] ends = new long[cpu.size()];
        long offsetNanos = 0;
        for (int i = 0; i < ends.length; i++) {
            offsetNanos += Math.min(cpu.bucketNanos(), spanNanos - offsetNanos);
            ends[i] = spanStartNanos + offsetNanos;
        }
        final boolean[] gcEstimated = new boolean[ends.length];
        final long[] gcPaused = HealthCollector.pausedPerBucket(pauses, phases, runs, info.span(),
                HealthCollector.phaseTimed(info), ends, gcEstimated);
        final List<Bucket> buckets = new ArrayList<>(ends.length);
        final Coverage[] seen = new Coverage[4];
        // The column's own sum, so the total always reads as the buckets added up.
        long gcNanos = 0;
        long from = spanStartNanos;
        for (int i = 0; i < ends.length; i++) {
            final long to = ends[i];
            final Coverage gc = coverage(info, GC_TYPES, gcChanges, from, to, null);
            final Row row = new Row(
                    cell(cpu.value(i), coverage(info, CPU_TYPES, cpuChanges, from, to, null)),
                    cell(gcPaused[i], gcEstimated[i] ? merge(gc, Coverage.PARTIAL) : gc),
                    cell(bytes.value(i),
                            coverage(info, allocationTypes, allocationChanges, from, to, allocationMissing)),
                    cell(lockWait.value(i), coverage(info, LOCK_TYPES, lockChanges, from, to, lockMissing)));
            seen[0] = merge(seen[0], row.cpuSamples().coverage());
            seen[1] = merge(seen[1], row.gcPauseNanos().coverage());
            seen[2] = merge(seen[2], row.allocationBytes().coverage());
            seen[3] = merge(seen[3], row.lockWaitNanos().coverage());
            gcNanos += row.gcPauseNanos().value();
            buckets.add(new Bucket(from, to - from, row));
            from = to;
        }
        final Row totals = new Row(cell(samples.samples(), seen[0]), cell(gcNanos, seen[1]),
                cell(bytesReport.totalBytes(), seen[2]), cell(contention.totalNanos(), seen[3]));
        final List<String> notes = new ArrayList<>(3);
        missing(notes, "GC pause", gcEstimated, "a collection with no jdk.GCPhasePause recorded has its sum of "
                + "pauses only, estimated where marked ~ and placed in the earliest time its span leaves unpaused");
        missing(notes, "Allocation", allocationMissing);
        missing(notes, "Lock wait", lockMissing);
        report = new TimelineReport(info, cpu.bucketNanos(), cpu.isLastPartial(), List.copyOf(buckets), totals,
                List.copyOf(notes));
    }

    /** Available after {@link JfrReader#read}. */
    public TimelineReport report() {
        if (report == null) {
            throw new IllegalStateException("no recording has been read");
        }
        return report;
    }

    private static Cell cell(final long value, final Coverage coverage) {
        return new Cell(coverage == Coverage.OFF ? 0 : value, coverage);
    }

    /** The coverage of a stretch made of two: full or off only when both are. */
    private static Coverage merge(final Coverage so, final Coverage next) {
        return so == null || so == next ? next : Coverage.PARTIAL;
    }

    /** When any of {@code types} was turned on or off inside the span, in time order. */
    private static long[] changes(final RecordingInfo info, final String[] types) {
        final TreeSet<Long> at = new TreeSet<>();
        for (final String type : types) {
            for (final RecordingInfo.Setting s : info.settingOver(type, "enabled")) {
                at.add(s.atNanos());
            }
        }
        final long[] out = new long[at.size()];
        int i = 0;
        for (final long t : at) {
            out[i++] = t;
        }
        return out;
    }

    /**
     * Whether a quantity was recorded over {@code [from, to)}, asked at the bucket's start and at
     * every change of setting inside it. With {@code missingOrNull}, the quantity needs every one
     * of its event types: while some are off it is partial, and their names are added there;
     * without, any one of them recording is enough. A file without settings says nothing about
     * them, and counts as recorded throughout.
     */
    private static Coverage coverage(final RecordingInfo info, final String[] types, final long[] changes,
            final long from, final long to, final Set<String> missingOrNull) {
        if (!info.hasSettings()) {
            return Coverage.FULL;
        }
        Coverage so = recorded(info, types, from, missingOrNull);
        for (final long t : changes) {
            if (t - from > 0 && to - t > 0) {
                so = merge(so, recorded(info, types, t, missingOrNull));
            }
        }
        return so;
    }

    private static Coverage recorded(final RecordingInfo info, final String[] types, final long atNanos,
            final Set<String> missingOrNull) {
        int on = 0;
        for (final String type : types) {
            if (info.isEnabledAt(type, atNanos)) {
                on++;
            }
        }
        if (on == 0) {
            return Coverage.OFF;
        }
        if (on == types.length || missingOrNull == null) {
            return Coverage.FULL;
        }
        for (final String type : types) {
            if (!info.isEnabledAt(type, atNanos)) {
                missingOrNull.add(type);
            }
        }
        return Coverage.PARTIAL;
    }

    /** Names the event types a column went without while another of its types recorded. */
    private static void missing(final List<String> notes, final String column, final Set<String> missingOrNull) {
        if (missingOrNull != null && !missingOrNull.isEmpty()) {
            notes.add(column + ": " + String.join(" and ", missingOrNull) + " not recorded where marked ~, so "
                    + "those buckets leave out what " + (missingOrNull.size() == 1 ? "it counts" : "they count"));
        }
    }

    private static void missing(final List<String> notes, final String column, final boolean[] marked,
            final String note) {
        for (final boolean m : marked) {
            if (m) {
                notes.add(column + ": " + note);
                return;
            }
        }
    }
}
