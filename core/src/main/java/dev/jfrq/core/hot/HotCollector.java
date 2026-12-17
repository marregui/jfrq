// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.hot;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import jdk.jfr.consumer.RecordedEvent;

import dev.jfrq.core.coll.IdentityObjObjHashMap;
import dev.jfrq.core.coll.LongList;
import dev.jfrq.core.coll.ObjLongHashMap;
import dev.jfrq.core.coll.ObjObjHashMap;
import dev.jfrq.core.jfr.EventKinds;
import dev.jfrq.core.jfr.Events;
import dev.jfrq.core.jfr.JfrReader;
import dev.jfrq.core.jfr.RecordingInfo;
import dev.jfrq.core.jfr.Transient;
import dev.jfrq.core.model.Interner;
import dev.jfrq.core.model.SiteKey;
import dev.jfrq.core.model.Stack;
import dev.jfrq.core.model.ThreadRef;
import dev.jfrq.core.report.RecordingSummary;
import dev.jfrq.core.util.Count;
import dev.jfrq.core.util.Listing;

/**
 * Where the CPU went: {@code jdk.ExecutionSample} by thread family, by the frame a {@link SiteKey}
 * names in each sampled stack and the frame below it, by leaf method, and over time.
 *
 * <p>Each sample is counted against its stack, per family; the key and the frames below it are
 * resolved once per distinct stack in {@link #finish}, not per sample, because a recording
 * holds orders of magnitude more samples than stacks. A family is the threads of one
 * {@link RecordingSummary#glob}, named by what {@code --thread} takes to select it
 * ({@link RecordingSummary#selector}): {@code AWT-EventQueue-0} and {@code AWT-EventQueue-1} are
 * one row, {@code AWT-EventQueue-*}; {@code pool-3-thread-7} and {@code pool-4-thread-1} another.
 * The per-sample path is two probes into pre-sized tables and one append of the sample's time; a
 * thread {@code --thread} leaves out is decided once, and its samples are not counted anywhere.
 *
 * <p>Only threads running Java code are in {@code jdk.ExecutionSample}; a thread in native code
 * is in {@code jdk.NativeMethodSample}, which says where it is, not that it uses CPU, so it is
 * not read ({@code docs/design/hot.md}).
 */
public final class HotCollector implements JfrReader.Sink {

    public static final String EXECUTION_SAMPLE = EventKinds.nameOf(EventKinds.EXECUTION_SAMPLE);

    private static final Set<String> TYPES = Set.of(EXECUTION_SAMPLE);

    /**
     * The most timeline buckets a report holds per family: a bucket asked for that would make
     * more over the samples' span is widened to fit, and the report gives the width it used.
     */
    static final int MAX_BUCKETS = 1_000;

    private final Predicate<String> threads;
    private final SiteKey key;
    private final long bucketNanos;
    /** Each thread's family, {@code null} for a thread the filter leaves out. */
    private final IdentityObjObjHashMap<ThreadRef, Family> byThread = new IdentityObjObjHashMap<>(256);
    private final ObjObjHashMap<String, Family> byName = new ObjObjHashMap<>(64);
    private Interner interner = new Interner();
    private HotReport report;

    /**
     * @param threads     which threads' samples count, by name ({@code --thread})
     * @param key         which frame of a sampled stack names its site: the innermost non-JDK
     *                    frame, or the innermost under {@code --app}'s prefixes
     * @param bucketNanos the timeline's resolution, positive
     */
    public HotCollector(final Predicate<String> threads, final SiteKey key, final long bucketNanos) {
        if (bucketNanos <= 0) {
            throw new IllegalArgumentException("bucket must be positive: " + bucketNanos);
        }
        this.threads = threads;
        this.key = key;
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
        if (kind != EventKinds.EXECUTION_SAMPLE) {
            return;
        }
        final ThreadRef thread = interner.thread(e);
        if (thread != null) {
            sample(thread, Events.startNanos(e), Events.stack(e, interner));
        }
    }

    /** A sample whose fields are already read: what {@link #accept(RecordedEvent, int)} does, for tests. */
    void sample(final ThreadRef thread, final long timeNanos, final Stack stack) {
        final int index = byThread.keyIndex(thread);
        final Family family = index < 0 ? byThread.valueAtQuick(index) : byThread.putAt(index, thread, family(thread));
        if (family == null) {
            return;
        }
        family.stacks.increment(stack, 1);
        family.times.add(timeNanos);
    }

    /**
     * The family {@code thread} belongs to, made on its first thread, or {@code null} for a thread
     * the filter leaves out: once per thread, not per sample.
     */
    private Family family(final ThreadRef thread) {
        if (!threads.test(thread.name())) {
            return null;
        }
        final String glob = RecordingSummary.glob(thread.name());
        final int index = byName.keyIndex(glob);
        final Family family = index < 0 ? byName.valueAtQuick(index) : byName.putAt(index, glob, new Family());
        family.threads.add(thread);
        return family;
    }

    @Override
    public void finish(final RecordingInfo info) {
        long firstNanos = Long.MAX_VALUE;
        long lastNanos = Long.MIN_VALUE;
        long total = 0;
        for (int s = 0, n = byName.slots(); s < n; s++) {
            if (byName.hasKeyAtSlot(s)) {
                final LongList times = byName.valueAtSlot(s).times;
                for (int i = 0, m = times.size(); i < m; i++) {
                    final long timeNanos = times.getQuick(i);
                    firstNanos = Math.min(firstNanos, timeNanos);
                    lastNanos = Math.max(lastNanos, timeNanos);
                }
                total += times.size();
            }
        }
        // A whole multiple of the bucket asked for, so buckets stay aligned to the clock, wide enough that
        // the span fits MAX_BUCKETS - 1 of them and the aligned ends add at most one.
        final long widthNanos = total == 0 ? bucketNanos
                : Math.multiplyExact(Math.ceilDiv(Math.ceilDiv(lastNanos - firstNanos + 1, MAX_BUCKETS - 1), bucketNanos),
                        bucketNanos);
        final long originNanos = total == 0 ? 0 : Math.floorDiv(firstNanos, widthNanos) * widthNanos;
        final int buckets = total == 0 ? 0
                : (int) ((Math.floorDiv(lastNanos, widthNanos) * widthNanos - originNanos) / widthNanos + 1);
        final Map<String, List<ThreadRef>> members = new HashMap<>();
        for (int s = 0, n = byName.slots(); s < n; s++) {
            if (byName.hasKeyAtSlot(s)) {
                members.put(byName.keyAtSlot(s), byName.valueAtSlot(s).threads);
            }
        }
        final Map<String, Long> leaves = new HashMap<>();
        final List<HotReport.Group> groups = new ArrayList<>(byName.size());
        for (int s = 0, n = byName.slots(); s < n; s++) {
            if (byName.hasKeyAtSlot(s)) {
                groups.add(group(byName.keyAtSlot(s), byName.valueAtSlot(s), members, leaves, originNanos, widthNanos,
                        buckets));
            }
        }
        groups.sort(Comparator.comparingLong(HotReport.Group::samples).reversed()
                .thenComparing(HotReport.Group::name));
        report = new HotReport(info, total, key.description(), widthNanos, originNanos, buckets, List.copyOf(groups),
                Count.ranked(leaves));
    }

    private HotReport.Group group(final String glob, final Family family, final Map<String, List<ThreadRef>> members,
            final Map<String, Long> leaves, final long originNanos, final long widthNanos, final int buckets) {
        final Map<String, Map<String, Long>> sites = new HashMap<>();
        final ObjLongHashMap<Stack> stacks = family.stacks;
        for (int s = 0, n = stacks.slots(); s < n; s++) {
            if (stacks.hasKeyAtSlot(s)) {
                final Stack stack = stacks.keyAtSlot(s);
                final long samples = stacks.valueAtSlot(s);
                final int at = key.frameIndex(stack);
                sites.computeIfAbsent(key.of(stack), _ -> new HashMap<>())
                        .merge(key.below(stack, at), samples, Long::sum);
                leaves.merge(at < 0 ? SiteKey.NO_STACK : key.name(stack.frameQuick(0)), samples, Long::sum);
            }
        }
        final List<HotReport.Site> rows = new ArrayList<>(sites.size());
        for (final Map.Entry<String, Map<String, Long>> e : sites.entrySet()) {
            final List<Count> next = Count.ranked(e.getValue());
            rows.add(new HotReport.Site(e.getKey(), Listing.sum(next, Count::count), next));
        }
        rows.sort(Comparator.comparingLong(HotReport.Site::samples).reversed().thenComparing(HotReport.Site::frame));
        final long[] timeline = new long[buckets];
        final LongList times = family.times;
        for (int i = 0, n = times.size(); i < n; i++) {
            timeline[(int) ((times.getQuick(i) - originNanos) / widthNanos)]++;
        }
        final List<Long> perBucket = new ArrayList<>(buckets);
        for (final long count : timeline) {
            perBucket.add(count);
        }
        final List<ThreadRef> threadsOf = family.threads;
        return new HotReport.Group(RecordingSummary.selector(threadsOf.getFirst().name(), threadsOf.size()),
                threadsOf.size(), times.size(), List.copyOf(rows), List.copyOf(perBucket),
                RecordingSummary.alsoMatches(glob, members));
    }

    /** The answer, after {@link #finish}. */
    public HotReport report() {
        if (report == null) {
            throw new IllegalStateException("finish() has not run");
        }
        return report;
    }

    /** One family's samples while reading: per distinct stack, each sample's time for the timeline, its threads. */
    private static final class Family {

        final ObjLongHashMap<Stack> stacks = new ObjLongHashMap<>(256);
        final LongList times = new LongList(1024);
        final List<ThreadRef> threads = new ArrayList<>(4);
    }
}
