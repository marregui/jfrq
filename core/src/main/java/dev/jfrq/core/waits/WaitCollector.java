// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.waits;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import jdk.jfr.consumer.RecordedEvent;

import dev.jfrq.core.coll.LongList;
import dev.jfrq.core.coll.ObjList;
import dev.jfrq.core.coll.ObjObjHashMap;
import dev.jfrq.core.jfr.Absent;
import dev.jfrq.core.jfr.EventKinds;
import dev.jfrq.core.jfr.Events;
import dev.jfrq.core.jfr.Fields;
import dev.jfrq.core.jfr.JfrReader;
import dev.jfrq.core.jfr.OutsideSpan;
import dev.jfrq.core.jfr.RecordingInfo;
import dev.jfrq.core.jfr.ThreadFilter;
import dev.jfrq.core.jfr.Transient;
import dev.jfrq.core.model.Interner;
import dev.jfrq.core.model.Interval;
import dev.jfrq.core.model.SiteKey;
import dev.jfrq.core.model.Stack;
import dev.jfrq.core.model.ThreadRef;
import dev.jfrq.core.report.Series;
import dev.jfrq.core.util.ClassNames;

/**
 * Collects {@code jdk.JavaMonitorWait} and {@code jdk.ThreadPark} from the waiting thread's side
 * into a {@link WaitReport}: by the class waited on ({@code monitorClass}, {@code parkedClass}),
 * by the frame a {@link SiteKey} names in the waiting stack, and by the frame below it
 * ({@link SiteKey#below}), the split {@code hot} makes of a site's samples.
 *
 * <p>The thread and class filters run once per thread and once per class, not per event. A kept
 * wait is its start, its end and its interned stack appended to its class's lists; the span the
 * time is clipped to is known only in {@link #finish}, which clips each wait the way
 * {@code locks} does ({@link RecordingInfo#clip}) and resolves the site once per distinct stack.
 * The notifier of a wait is not read: the question is what the waiting thread was doing.
 */
public final class WaitCollector implements JfrReader.Sink {

    public static final String MONITOR_WAIT = EventKinds.nameOf(EventKinds.JAVA_MONITOR_WAIT);
    public static final String THREAD_PARK = EventKinds.nameOf(EventKinds.THREAD_PARK);

    private static final Set<String> TYPES = Set.of(MONITOR_WAIT, THREAD_PARK);

    private final ThreadFilter threads;
    private final Predicate<String> classes;
    private final SiteKey key;
    private final long minNanos;
    private final long bucketNanos;
    private final ObjObjHashMap<String, Waits> waits = new ObjObjHashMap<>(64);
    private final ObjObjHashMap<String, Waits> parks = new ObjObjHashMap<>(64);
    private Interner interner = new Interner();
    private WaitReport report;

    /**
     * @param threads  which waiting threads are read, by name
     * @param classes  which classes waited on are read, by JVM name or as printed ({@code byte[]})
     * @param key      which frame of a waiting stack names its site
     * @param minNanos    the shortest wait counted, by its time inside the recording ({@code --min}); 0 counts all
     * @param bucketNanos each class's timeline resolution ({@code --bucket}), positive, or {@link Series#AUTO}
     */
    public WaitCollector(final Predicate<String> threads, final Predicate<String> classes, final SiteKey key,
            final long minNanos, final long bucketNanos) {
        this.threads = new ThreadFilter(threads);
        this.classes = classes;
        this.key = key;
        this.minNanos = minNanos;
        this.bucketNanos = bucketNanos;
    }

    @Override
    public void begin(final Interner interner) {
        this.interner = interner;
    }

    @Override
    public Set<String> eventTypes() {
        return TYPES;
    }

    @Override
    public void accept(@Transient final RecordedEvent e) {
        accept(e, EventKinds.kindOf(e.getEventType().getName()));
    }

    @Override
    public void accept(@Transient final RecordedEvent e, final int kind) {
        final boolean monitor = kind == EventKinds.JAVA_MONITOR_WAIT;
        if (!monitor && kind != EventKinds.THREAD_PARK) {
            return;
        }
        final ThreadRef thread = interner.thread(e);
        if (thread == null || !watches(thread)) {
            // Most events of a filtered pass are other threads': their class is not read.
            return;
        }
        final Waits into = waitsOf(monitor ? WaitReport.Kind.WAIT : WaitReport.Kind.PARK,
                Events.className(e, monitor ? Fields.MONITOR_CLASS : Fields.PARKED_CLASS, interner));
        if (into != null) {
            into.add(Events.startNanos(e), Events.endNanos(e), Events.stack(e, interner));
        }
    }

    /**
     * Whether {@code --thread} keeps {@code thread}'s waits: the first of the two steps
     * {@link #accept(RecordedEvent, int)} takes per event, asked once per event and decided once
     * per thread.
     */
    boolean watches(final ThreadRef thread) {
        return threads.passes(thread);
    }

    /**
     * The second step: where a wait on {@code cls} by a watched thread is kept, or {@code null}
     * when {@code --class} leaves the class out, decided once per class. A {@code null} class is
     * a park with no blocker object, {@link Absent#NO_BLOCKER}. {@link #accept(RecordedEvent, int)}
     * reads the class only of a watched thread's event, and the time and stack only of a wait kept here.
     */
    Waits waitsOf(final WaitReport.Kind kind, final String cls) {
        final ObjObjHashMap<String, Waits> byClass = kind == WaitReport.Kind.WAIT ? waits : parks;
        final String name = cls == null ? Absent.NO_BLOCKER : cls;
        final int index = byClass.keyIndex(name);
        if (index < 0) {
            return byClass.valueAtQuick(index);
        }
        final boolean kept = classes.test(name) || classes.test(ClassNames.pretty(name));
        return byClass.putAt(index, name, kept ? new Waits() : null);
    }

    @Override
    public void finish(final RecordingInfo info) {
        final List<WaitReport.Monitor> rows = new ArrayList<>();
        final long[] totals = new long[3];
        final OutsideSpan.Counter outside = new OutsideSpan.Counter(info);
        monitors(WaitReport.Kind.WAIT, waits, info, rows, totals, outside);
        monitors(WaitReport.Kind.PARK, parks, info, rows, totals, outside);
        rows.sort(Comparator.comparingLong(WaitReport.Monitor::totalNanos).reversed()
                .thenComparing(WaitReport.Monitor::className).thenComparing(WaitReport.Monitor::kind));
        report = new WaitReport(info, key.description(), minNanos, totals[0], totals[1], totals[2], outside.done(),
                List.copyOf(rows));
    }

    /**
     * A row per class of {@code byClass}, by {@link RecordingInfo#clip}; {@code totals}: time, waits, clipped;
     * {@code outside}: the time a whole read counted outside the span.
     */
    private void monitors(final WaitReport.Kind kind, final ObjObjHashMap<String, Waits> byClass,
            final RecordingInfo info, final List<WaitReport.Monitor> rows, final long[] totals,
            final OutsideSpan.Counter outside) {
        for (int s = 0, n = byClass.slots(); s < n; s++) {
            if (byClass.hasKeyAtSlot(s) && byClass.valueAtSlot(s) != null) {
                final WaitReport.Monitor row = monitor(kind, byClass.keyAtSlot(s), byClass.valueAtSlot(s), info,
                        totals, outside);
                if (row != null) {
                    rows.add(row);
                }
            }
        }
    }

    private WaitReport.Monitor monitor(final WaitReport.Kind kind, final String cls, final Waits w,
            final RecordingInfo info, final long[] totals, final OutsideSpan.Counter outside) {
        // Per distinct stack first: the site and the frame below it are resolved once per stack.
        final Map<Stack, Acc> byStack = new IdentityHashMap<>();
        final Series.Builder timeline = Series.over(info.span(), bucketNanos);
        for (int i = 0, n = w.stacks.size(); i < n; i++) {
            final Interval whole = new Interval(w.startsNanos.getQuick(i), w.endsNanos.getQuick(i));
            final Interval counted = info.clip(whole);
            final long insideNanos = counted.duration();
            if (insideNanos <= 0 || insideNanos < minNanos) {
                continue;
            }
            if (insideNanos < whole.duration()) {
                totals[2]++;
            }
            outside.add(counted);
            byStack.computeIfAbsent(w.stacks.getQuick(i), _ -> new Acc()).add(insideNanos);
            timeline.counted(counted.start(), counted.end());
        }
        if (byStack.isEmpty()) {
            return null;
        }
        final Acc all = new Acc();
        final Map<String, Acc> sites = new HashMap<>();
        final Map<String, Map<String, Acc>> belowSites = new HashMap<>();
        for (final Map.Entry<Stack, Acc> e : byStack.entrySet()) {
            final Stack stack = e.getKey();
            final Acc a = e.getValue();
            final int at = key.frameIndex(stack);
            final String site = key.of(stack);
            sites.computeIfAbsent(site, _ -> new Acc()).merge(a);
            belowSites.computeIfAbsent(site, _ -> new HashMap<>())
                    .computeIfAbsent(key.below(stack, at), _ -> new Acc()).merge(a);
            all.merge(a);
        }
        final List<WaitReport.Site> siteRows = new ArrayList<>(sites.size());
        for (final Map.Entry<String, Acc> e : sites.entrySet()) {
            final List<WaitReport.Below> below = new ArrayList<>();
            for (final Map.Entry<String, Acc> b : belowSites.get(e.getKey()).entrySet()) {
                below.add(new WaitReport.Below(b.getKey(), b.getValue().totalNanos, b.getValue().waits));
            }
            below.sort(Comparator.comparingLong(WaitReport.Below::totalNanos).reversed()
                    .thenComparing(WaitReport.Below::frame));
            final Acc a = e.getValue();
            siteRows.add(new WaitReport.Site(e.getKey(), a.totalNanos, a.waits, a.maxNanos, List.copyOf(below)));
        }
        siteRows.sort(Comparator.comparingLong(WaitReport.Site::totalNanos).reversed()
                .thenComparing(WaitReport.Site::frame));
        totals[0] += all.totalNanos;
        totals[1] += all.waits;
        return new WaitReport.Monitor(kind, cls, all.totalNanos, all.waits, all.maxNanos, List.copyOf(siteRows),
                timeline.build());
    }

    /** The answer, after {@link #finish}. */
    public WaitReport report() {
        if (report == null) {
            throw new IllegalStateException("finish() has not run");
        }
        return report;
    }

    /** One class's waits while reading, in file order: start, end and stack of each. */
    static final class Waits {

        private final LongList startsNanos = new LongList(64);
        private final LongList endsNanos = new LongList(64);
        private final ObjList<Stack> stacks = new ObjList<>(64);

        /** A wait; an end before the start (a clock step between the two reads) is taken as the start. */
        void add(final long startNanos, final long endNanos, final Stack stack) {
            startsNanos.add(startNanos);
            endsNanos.add(Math.max(startNanos, endNanos));
            stacks.add(stack);
        }
    }

    /** Time, count and longest of a group of waits, in {@link #finish}. */
    private static final class Acc {

        long totalNanos;
        long waits;
        long maxNanos;

        void add(final long nanos) {
            totalNanos += nanos;
            waits++;
            maxNanos = Math.max(maxNanos, nanos);
        }

        void merge(final Acc o) {
            totalNanos += o.totalNanos;
            waits += o.waits;
            maxNanos = Math.max(maxNanos, o.maxNanos);
        }
    }
}
