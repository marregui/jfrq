// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.alloc;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import dev.jfrq.core.jfr.EventKinds;
import dev.jfrq.core.jfr.RecordingInfo;
import dev.jfrq.core.model.Frame;
import dev.jfrq.core.model.SiteKey;
import dev.jfrq.core.model.Stack;
import dev.jfrq.core.util.Bytes;
import dev.jfrq.core.util.TestOnly;

/**
 * Estimated allocation pressure, by thread, class and site, from one recording.
 *
 * <p>Every number is an estimate derived from sampled events (see {@link #source()});
 * the estimates are statistically sound for ranking and for sizeable shares, not for
 * the last few percent.
 *
 * @param info       the recording the report was built from
 * @param source     the event type the estimate is based on, e.g. {@code jdk.ObjectAllocationSample}
 * @param totalBytes estimated bytes allocated over the recording
 * @param samples    number of allocation events in the estimate
 * @param events     number of allocation events seen, including each thread's discarded first sample
 * @param countedByThread per thread name, what the JVM's own counter ({@code jdk.ThreadAllocationStatistics})
 *                   grew by between its first reading, or the thread's start, and its last; a
 *                   thread that lived between two counter events is absent
 * @param byThread   estimated bytes per thread name
 * @param byClass    estimated bytes per allocated class (JVM name)
 * @param bySite     estimated bytes per allocation stack
 * @param classByThread per thread name, bytes per class
 * @param siteByThread  per thread name, bytes per stack
 * @param support    how many samples stand behind each row: a rate built on a handful of
 *                   them is noise, and a percentage printed next to it reads as a finding
 * @param virtualFirsts the first samples of virtual threads left out of the estimate; see {@link #warnings()}
 * @param carrierHistory later samples of virtual threads left out because each outweighs every thread's counted
 *                   allocation in the recording, so its carrier's history reaches back before it; see {@link #warnings()}
 * @param estimatedWhileCounted per name in {@code countedByThread}, the estimate over the same stretch as
 *                   the counter, so the two compare like for like; {@code null} for the whole-file
 *                   estimate of those names, which is what a report built by hand has
 * @param classFiltered whether {@code --class} kept only some classes: the counters cover every class, so
 *                   {@code countedByThread} is then empty and {@link #NOT_BY_CLASS} says why
 * @param filteredOut whether {@code --thread} or {@code --class} left events out: with no sample left,
 *                   the answer is that the filters selected none, not that the recording has none
 */
public record AllocationReport(
        RecordingInfo info,
        String source,
        long totalBytes,
        long samples,
        long events,
        Map<String, Long> countedByThread,
        Map<String, Long> byThread,
        Map<String, Long> byClass,
        Map<Stack, Long> bySite,
        Map<String, Map<String, Long>> classByThread,
        Map<String, Map<Stack, Long>> siteByThread,
        Support support,
        Dropped virtualFirsts,
        Dropped carrierHistory,
        Map<String, Long> estimatedWhileCounted,
        boolean classFiltered,
        boolean filteredOut) {

    /** A report no filter cut down: what a report built by hand is. */
    @TestOnly
    public AllocationReport(
            final RecordingInfo info,
            final String source,
            final long totalBytes,
            final long samples,
            final long events,
            final Map<String, Long> countedByThread,
            final Map<String, Long> byThread,
            final Map<String, Long> byClass,
            final Map<Stack, Long> bySite,
            final Map<String, Map<String, Long>> classByThread,
            final Map<String, Map<Stack, Long>> siteByThread,
            final Support support,
            final Dropped virtualFirsts,
            final Dropped carrierHistory,
            final Map<String, Long> estimatedWhileCounted,
            final boolean classFiltered
    ) {
        this(info, source, totalBytes, samples, events, countedByThread, byThread, byClass, bySite, classByThread,
                siteByThread, support, virtualFirsts, carrierHistory, estimatedWhileCounted, classFiltered, false);
    }

    /** What text and HTML say when no allocation event is in the answer. */
    public String noEvents() {
        return filteredOut ? "No allocation events of the threads and classes selected: --thread and --class match "
                + "the names 'jfrq alloc' prints without them."
                : "No allocation events. Record with the 'profile' settings, or enable jdk.ObjectAllocationSample.";
    }

    /**
     * A thread's row shows its counter only when the stretch the counter covers holds this
     * much of the row's estimate: set beside the whole-file estimate, the counter of a pool
     * thread started after the first reading showed 0 against 212 MB.
     */
    static final double ROW_COVERED = 0.95;

    public AllocationReport {
        if (estimatedWhileCounted == null) {
            final Map<String, Long> whole = new HashMap<>(countedByThread.size() * 2);
            for (final String thread : countedByThread.keySet()) {
                whole.put(thread, byThread.getOrDefault(thread, 0L));
            }
            estimatedWhileCounted = whole;
        }
    }

    /** A report whose estimate over the counters' stretches is the whole file's, as one built by hand. */
    public AllocationReport(final RecordingInfo info, final String source, final long totalBytes, final long samples,
            final long events, final Map<String, Long> countedByThread, final Map<String, Long> byThread,
            final Map<String, Long> byClass, final Map<Stack, Long> bySite,
            final Map<String, Map<String, Long>> classByThread, final Map<String, Map<Stack, Long>> siteByThread,
            final Support support, final Dropped virtualFirsts) {
        this(info, source, totalBytes, samples, events, countedByThread, byThread, byClass, bySite, classByThread,
                siteByThread, support, virtualFirsts, Dropped.NONE, null, false);
    }

    /** A report with no virtual-thread samples, or from events that have no history to drop. */
    public AllocationReport(final RecordingInfo info, final String source, final long totalBytes, final long samples,
            final long events, final Map<String, Long> countedByThread, final Map<String, Long> byThread,
            final Map<String, Long> byClass, final Map<Stack, Long> bySite,
            final Map<String, Map<String, Long>> classByThread, final Map<String, Map<Stack, Long>> siteByThread,
            final Support support) {
        this(info, source, totalBytes, samples, events, countedByThread, byThread, byClass, bySite, classByThread,
                siteByThread, support, Dropped.NONE, Dropped.NONE, null, false);
    }

    /**
     * Samples left out of the estimate, and the bytes they weighed.
     *
     * @param samples how many
     * @param bytes   their summed weight, which can include allocation from before the recording
     */
    public record Dropped(long samples, long bytes) {
        public static final Dropped NONE = new Dropped(0, 0);
    }

    /**
     * Samples per key, alongside the bytes. The estimate weights every sample by the bytes
     * it stands for, so two rows of equal size can rest on 2 000 samples and on 3; only the
     * count says which. The {@code virtualBytes} maps hold, per key, the bytes of the samples
     * taken on virtual threads: such a sample is weighed by what its carrier allocated since
     * the carrier was last sampled, whichever thread did it, so that part of a row can be far
     * from what its own code allocated ({@link #warnings()}).
     */
    public record Support(Map<String, Long> byThread, Map<String, Long> byClass, Map<Stack, Long> bySite,
            Map<String, Long> virtualBytesByThread, Map<String, Long> virtualBytesByClass,
            Map<Stack, Long> virtualBytesBySite) {
        public static final Support NONE = new Support(Map.of(), Map.of(), Map.of());

        /** Support with no virtual-thread samples. */
        public Support(final Map<String, Long> byThread, final Map<String, Long> byClass,
                final Map<Stack, Long> bySite) {
            this(byThread, byClass, bySite, Map.of(), Map.of(), Map.of());
        }

        /**
         * {@code samples} as text and HTML print them, with the share of the row's {@code bytes}
         * that came from samples taken on virtual threads: {@code 84}, {@code 84 (all virtual)},
         * {@code 482 (95% virtual)}. Bytes, not samples: one heavy virtual sample can carry most
         * of a row that has hundreds of light ones.
         */
        public static String withVirtual(final long samples, final long bytes, final long virtualBytes) {
            return samples + virtualNote(bytes, virtualBytes);
        }

        /** What {@link #withVirtual} adds: {@code " (all virtual)"}, {@code " (95% virtual)"}, or nothing. */
        public static String virtualNote(final long bytes, final long virtualBytes) {
            if (virtualBytes <= 0) {
                return "";
            }
            if (virtualBytes >= bytes) {
                return " (all virtual)";
            }
            final long pct = Math.round(100.0 * virtualBytes / bytes);
            return pct < 1 ? " (<1% virtual)" : " (" + Math.min(pct, 99) + "% virtual)";
        }

        public long virtualBytesOfThread(final String name) {
            return virtualBytesByThread.getOrDefault(name, 0L);
        }

        public long virtualBytesOfClass(final String name) {
            return virtualBytesByClass.getOrDefault(name, 0L);
        }

        public long virtualBytesOfSite(final Stack stack) {
            return virtualBytesBySite.getOrDefault(stack, 0L);
        }

        public long samplesOfThread(final String name) {
            return byThread.getOrDefault(name, 0L);
        }

        public long samplesOfClass(final String name) {
            return byClass.getOrDefault(name, 0L);
        }

        public long samplesOfSite(final Stack stack) {
            return bySite.getOrDefault(stack, 0L);
        }
    }

    /** A ranked row: key, bytes and share of the report total. */
    public record Row<K>(K key, long bytes, double share) {
    }

    /**
     * A ranked site: what the fold called it, the stack that stands for it, and the evidence
     * behind the whole row.
     *
     * @param label   the name the stacks were summed under, e.g. {@code com.example.Parser.parse}
     * @param stack   the biggest single stack in the row, printed under it
     * @param samples the samples behind every stack in the row, not only {@code stack}
     * @param stacks  how many distinct stacks were summed
     * @param virtualBytes of {@code bytes}, those from samples taken on virtual threads, weighed by their carrier
     */
    public record SiteRow(String label, Stack stack, long bytes, double share, long samples, int stacks,
            long virtualBytes) {
    }

    /**
     * What the reader must know before trusting the numbers below, one sentence each.
     *
     * <p>A virtual thread's sample is weighed by its carrier's allocation since the carrier
     * was last sampled, which for a carrier's first sample in the recording reaches back
     * before it. The collector drops every virtual thread's first sample, and every later one
     * heavier than all the allocation the threads' counters saw, so allocation on virtual
     * threads is mostly missing, and the line says how much was left out. It also says the
     * opposite error remains: carrier history under that bound, on a later sample, is kept.
     */
    public List<String> warnings() {
        return virtualFirsts.samples() == 0 && carrierHistory.samples() == 0
                ? List.of() : List.of(virtualWarning(virtualCounts()) + "; a row's samples marked 'virtual' give "
                + "the share of its bytes from samples taken on virtual threads, which are its carriers' bytes");
    }

    /**
     * {@code 42 first samples of virtual threads, 40.9 MB}, then {@code and 2 later ones heavier than the
     * recording's counted allocation, 7.60 GB} when there were such, or {@code none} when there were neither.
     */
    String virtualCounts() {
        final long n = virtualFirsts.samples();
        final long h = carrierHistory.samples();
        if (n == 0 && h == 0) {
            return "none";
        }
        final String firsts = n + " first sample" + (n == 1 ? "" : "s") + " of virtual threads, "
                + Bytes.format(virtualFirsts.bytes());
        return h == 0 ? firsts : firsts + ", and " + h + " later one" + (h == 1 ? "" : "s")
                + " heavier than the recording's counted allocation, " + Bytes.format(carrierHistory.bytes());
    }

    /**
     * {@code ; the first sample of each of 103 threads not seen starting in the
     * recording is left out, …}, or empty: why {@link #samples()} is short of {@link #events()} for platform
     * threads. The virtual threads' first samples have a warning of their own.
     */
    public String droppedNote() {
        final long platform = events - samples - virtualFirsts.samples() - carrierHistory.samples();
        if (platform <= 0) {
            return "";
        }
        return "; the first sample of " + (platform == 1 ? "1 thread" : "each of " + platform + " threads")
                + " not seen starting in the recording is left out, as its weight can reach back before it";
    }

    /** The virtual-thread warning around what was left out, said once however many recordings it covers. */
    static String virtualWarning(final String counts) {
        return "allocation on virtual threads is under-counted, and can still be over-counted: " + counts
                + ", not counted, because a sample is weighed by its carrier's allocation since the carrier was last "
                + "sampled, which can reach back before the recording; a virtual thread that moved to a carrier not "
                + "yet sampled carries that history on a later sample, kept when it weighs less than the recording's "
                + "counted allocation (docs/design/alloc.md)";
    }

    public double seconds() {
        return Math.max(info.span().duration(), 1) / 1e9;
    }

    /** Estimated bytes per second over the whole recording. */
    public double rate() {
        return totalBytes / seconds();
    }

    /** Whether the recording carries the JVM's own allocation counters for at least one thread. */
    public boolean hasCounters() {
        return !countedByThread.isEmpty();
    }

    /**
     * Whether the recording has the JVM's allocation counters but the window holds no reading of
     * them: they are written at chunk edges only, so {@link #NO_COUNTER_IN_WINDOW} says why. The
     * setting is read at the window's end: a chunk writes its settings a moment after it starts.
     */
    public boolean isCounterOutsideWindow() {
        return !hasCounters() && !classFiltered && info.isWindowed()
                && info.isEnabledAt(EventKinds.nameOf(EventKinds.THREAD_ALLOCATION_STATISTICS), info.endNanos());
    }

    /**
     * What to say when a window has no counter: the JVM writes {@code jdk.ThreadAllocationStatistics}
     * at chunk edges only, so a window inside one chunk holds none even where the file does.
     */
    public static final String NO_COUNTER_IN_WINDOW = "none in the window: the JVM writes its allocation counters "
            + "at chunk edges, and a window inside one chunk holds no reading";

    /**
     * What to say of the counters under {@code --class}: {@code jdk.ThreadAllocationStatistics}
     * counts a thread's allocation of every class, so it cannot be set beside an estimate of some.
     */
    public static final String NOT_BY_CLASS = "not shown under --class: the JVM's allocation counters are per "
            + "thread and cover every class";

    /** The JVM's counters summed over the threads that have one. */
    public long countedBytes() {
        long total = 0;
        for (final long b : countedByThread.values()) {
            total += b;
        }
        return total;
    }

    /**
     * The estimate restricted to the threads that have a counter, and to the stretch each
     * counter covers, so the two compare like for like.
     */
    public long estimatedOnCountedThreads() {
        long total = 0;
        for (final long b : estimatedWhileCounted.values()) {
            total += b;
        }
        return total;
    }

    /**
     * The share of the estimate that the counters can speak for: the estimate on the
     * counted threads over the whole estimate. A thread that started and ended between two
     * counter events has no counter, so in a recording where short-lived pool threads did
     * most of the allocating, {@link #estimateError()} is a statement about a minority of
     * the report and reading it as the error of the whole would be wrong.
     */
    public double countedCoverage() {
        return totalBytes > 0 ? (double) estimatedOnCountedThreads() / totalBytes : 0;
    }

    /**
     * How far the estimate is from the JVM's counters on the threads that have one, as a
     * signed fraction of the counters ({@code 0.07} means the estimate is 7 % high); 0 when
     * nothing was counted.
     */
    public double estimateError() {
        final long counted = countedBytes();
        return counted > 0 ? (double) (estimatedOnCountedThreads() - counted) / counted : 0;
    }

    /**
     * Whether {@link #estimateError()} says anything: the counted threads must carry at
     * least 1 % of the estimate. Below that the two numbers differ by start-up noise (the
     * counters are read a few milliseconds after sampling begins) and a percentage would
     * only alarm. What those threads carry is their estimate, not their counters: a thread
     * whose counter grew by a gigabyte while it was sampled for one megabyte of a
     * 200 MB estimate is half a percent of the report, and the error measured on it is
     * a statement about that half percent.
     */
    public boolean isEstimateErrorMaterial() {
        return countedBytes() > 0 && estimatedOnCountedThreads() >= totalBytes / 100;
    }

    /**
     * The JVM's counter for a thread's row, when the stretch it covers holds nearly all the
     * row's estimate ({@link #ROW_COVERED}); otherwise the two would not be about the same bytes.
     */
    public Optional<Long> counted(final String thread) {
        final Long counted = countedByThread.get(thread);
        final long whole = byThread.getOrDefault(thread, 0L);
        return counted == null || estimatedWhileCounted.getOrDefault(thread, 0L) < ROW_COVERED * whole
                ? Optional.empty() : Optional.of(counted);
    }

    public double rate(final long bytes) {
        return bytes / seconds();
    }

    public List<Row<String>> threads(final int top) {
        return rank(byThread, top);
    }

    public List<Row<String>> classes(final int top) {
        return rank(byClass, top);
    }

    /** Sites ranked one stack at a time, which is what {@link AllocationDiff} matches on. */
    public List<Row<Stack>> sitesByStack(final int top) {
        return rank(bySite, top);
    }

    /**
     * Allocation sites ranked by bytes, every stack that {@code key} names the same summed
     * into one row. A logical site reaches the sampler down many paths, and one row per path
     * turns a fifth of the heap into a dozen rows of two percent.
     *
     * <p>The samples are summed with the bytes. A row whose bytes are the sum of ten stacks
     * and whose support is one of them says the most important row in the report rests on
     * three samples when it rests on thousands.
     */
    public List<SiteRow> sites(final SiteKey key, final int top) {
        final List<SiteRow> rows = new ArrayList<>(fold(key).values());
        rows.sort(Comparator.comparingLong(SiteRow::bytes).reversed().thenComparing(SiteRow::label));
        return rows.size() > top ? List.copyOf(rows.subList(0, top)) : List.copyOf(rows);
    }

    /**
     * The same fold unranked, by label, so {@link AllocationDiff} can compare two reports
     * row for row without either of them being ranked first.
     */
    Map<String, SiteRow> fold(final SiteKey key) {
        final Map<String, Fold> folds = new HashMap<>();
        for (final Map.Entry<Stack, Long> e : bySite.entrySet()) {
            folds.computeIfAbsent(key.of(e.getKey()), _ -> new Fold())
                    .add(e.getKey(), e.getValue(), support.samplesOfSite(e.getKey()),
                            support.virtualBytesOfSite(e.getKey()));
        }
        final double total = Math.max(totalBytes, 1);
        final Map<String, SiteRow> rows = new LinkedHashMap<>(folds.size());
        folds.forEach((label, f) -> rows.put(label,
                new SiteRow(label, f.best, f.bytes, f.bytes / total, f.samples, f.stacks, f.virtualBytes)));
        return rows;
    }

    /**
     * The non-JDK package roots the allocation came from, by bytes: the first two segments of
     * each culprit's class, which is the form {@code --app} takes. A reader who has never
     * seen the application before learns from its own report what to point the option at.
     */
    public List<Row<String>> packageRoots(final int top) {
        final Map<String, Long> bytes = new HashMap<>();
        for (final Map.Entry<Stack, Long> e : bySite.entrySet()) {
            final Frame culprit = e.getKey().culpritOrNull();
            if (culprit != null && !culprit.isJdk()) {
                bytes.merge(root(culprit.type()), e.getValue(), Long::sum);
            }
        }
        return rank(bytes, top);
    }

    private static String root(final String type) {
        final int first = type.indexOf('.');
        if (first < 0) {
            return "(default package)";
        }
        final int second = type.indexOf('.', first + 1);
        return second < 0 ? type.substring(0, first) : type.substring(0, second);
    }

    public List<Row<String>> classesOf(final String thread, final int top) {
        return rank(classByThread.getOrDefault(thread, Map.of()), top);
    }

    public List<Row<Stack>> sitesOf(final String thread, final int top) {
        return rank(siteByThread.getOrDefault(thread, Map.of()), top);
    }

    /** Ranks a map by value; shares are relative to the report's total, not the map's. */
    <K> List<Row<K>> rank(final Map<K, Long> map, final int top) {
        final List<Row<K>> rows = new ArrayList<>(map.size());
        final double total = Math.max(totalBytes, 1);
        for (final Map.Entry<K, Long> e : map.entrySet()) {
            rows.add(new Row<>(e.getKey(), e.getValue(), e.getValue() / total));
        }
        rows.sort(Comparator.<Row<K>>comparingLong(Row::bytes).reversed());
        return rows.size() > top ? List.copyOf(rows.subList(0, top)) : List.copyOf(rows);
    }

    /** One row while the sites are being folded: its totals and its biggest single stack. */
    private static final class Fold {

        private Stack best;
        private long bestBytes = -1;
        private long bytes;
        private long samples;
        private long virtualBytes;
        private int stacks;

        void add(final Stack stack, final long stackBytes, final long stackSamples, final long stackVirtualBytes) {
            bytes += stackBytes;
            samples += stackSamples;
            virtualBytes += stackVirtualBytes;
            stacks++;
            // The stack printed under a row is its biggest contributor, so the lines a reader
            // sees are the ones most of the row's bytes came through.
            if (stackBytes > bestBytes) {
                bestBytes = stackBytes;
                best = stack;
            }
        }
    }
}
