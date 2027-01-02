// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.alloc;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import dev.jfrq.core.jfr.RecordingInfo;
import dev.jfrq.core.model.Frame;
import dev.jfrq.core.model.SiteKey;
import dev.jfrq.core.model.Stack;
import dev.jfrq.core.util.Bytes;
import dev.jfrq.core.util.TestOnly;

/// What one recording says about allocation. `CONTRACT.md` beside this file specifies every component, rule and text;
/// `R9` in a comment is its rule R9. The maps are the collector's own: no caller may change them.
public record AllocationReport(
        RecordingInfo info, String source, long totalBytes, long samples, long events,
        Map<String, Long> countedByThread,
        Map<String, Long> byThread, Map<String, Long> byClass, Map<Stack, Long> bySite,
        Map<String, Map<String, Long>> classByThread, Map<String, Map<Stack, Long>> siteByThread,
        Support support, Dropped virtualFirsts, Dropped carrierHistory,
        Map<String, Long> estimatedWhileCounted, boolean classFiltered, boolean filteredOut,
        boolean counterRead) {

    public static final String NO_COUNTER_IN_WINDOW = "none in the window: the JVM writes its allocation counters at "
            + "chunk edges, and a window inside one chunk holds no reading";
    public static final String NOT_BY_CLASS =
            "not shown under --class: the JVM's allocation counters are per thread and cover every class";

    /// Below this part of a row, the rest of the row would read as an error of the estimate: a pool thread's counter
    /// stood at 0 beside a row of 212 MB. The value is a choice, not a measurement (R21).
    static final double ROW_COVERED = 0.95;

    /// An error measured on less than a hundredth of the estimate says nothing about the rest: the counters are read a
    /// few milliseconds after sampling begins. The value is a choice, not a measurement (R22).
    private static final long MATERIAL_PART = 100;
    private static final double NANOS_PER_SECOND = 1e9;
    private static final String DEFAULT_PACKAGE = "(default package)";

    /// `estimatedWhileCounted` may be `null`: the whole-file estimate of the counted names then stands for it.
    public AllocationReport {
        if (estimatedWhileCounted == null) {
            estimatedWhileCounted = new HashMap<>();
            for (final String name : countedByThread.keySet()) {
                estimatedWhileCounted.put(name, byThread.getOrDefault(name, 0L));
            }
        }
    }

    @TestOnly
    public AllocationReport(final RecordingInfo info, final String source, final long totalBytes, final long samples,
            final long events, final Map<String, Long> countedByThread, final Map<String, Long> byThread,
            final Map<String, Long> byClass, final Map<Stack, Long> bySite,
            final Map<String, Map<String, Long>> classByThread, final Map<String, Map<Stack, Long>> siteByThread,
            final Support support, final Dropped virtualFirsts, final Dropped carrierHistory,
            final Map<String, Long> estimatedWhileCounted, final boolean classFiltered) {
        this(info, source, totalBytes, samples, events, countedByThread, byThread, byClass, bySite, classByThread,
                siteByThread, support, virtualFirsts, carrierHistory, estimatedWhileCounted, classFiltered, false,
                !countedByThread.isEmpty());
    }

    @TestOnly
    public AllocationReport(final RecordingInfo info, final String source, final long totalBytes, final long samples,
            final long events, final Map<String, Long> countedByThread, final Map<String, Long> byThread,
            final Map<String, Long> byClass, final Map<Stack, Long> bySite,
            final Map<String, Map<String, Long>> classByThread, final Map<String, Map<Stack, Long>> siteByThread,
            final Support support, final Dropped virtualFirsts) {
        this(info, source, totalBytes, samples, events, countedByThread, byThread, byClass, bySite, classByThread,
                siteByThread, support, virtualFirsts, Dropped.NONE, null, false);
    }

    @TestOnly
    public AllocationReport(final RecordingInfo info, final String source, final long totalBytes, final long samples,
            final long events, final Map<String, Long> countedByThread, final Map<String, Long> byThread,
            final Map<String, Long> byClass, final Map<Stack, Long> bySite,
            final Map<String, Map<String, Long>> classByThread, final Map<String, Map<Stack, Long>> siteByThread,
            final Support support) {
        this(info, source, totalBytes, samples, events, countedByThread, byThread, byClass, bySite, classByThread,
                siteByThread, support, Dropped.NONE);
    }

    public String noEvents() {
        return filteredOut
                ? "No allocation events of the threads and classes selected: --thread and --class match the names "
                        + "'jfrq alloc' prints without them."
                : "No allocation events. Record with the 'profile' settings, or enable jdk.ObjectAllocationSample.";
    }

    public List<String> warnings() {
        if (!hasDroppedVirtual()) {
            return List.of();
        }
        return List.of(virtualWarning(virtualCounts()) + "; a row's samples marked 'virtual' give the share of its "
                + "bytes from samples taken on virtual threads, which are its carriers' bytes");
    }

    public String droppedNote() {
        final long threads = events - samples - virtualFirsts.samples() - carrierHistory.samples();
        if (threads <= 0) {
            return "";
        }
        return "; the first sample of " + (threads == 1 ? "1 thread" : "each of " + threads + " threads")
                + " not seen starting in the recording is left out, as its weight can reach back before it";
    }

    public double seconds() {
        return Math.max(info.span().duration(), 1) / NANOS_PER_SECOND;
    }

    public double rate() {
        return rate(totalBytes);
    }

    public double rate(final long bytes) {
        return bytes / seconds();
    }

    public boolean hasCounters() {
        return !countedByThread.isEmpty();
    }

    public boolean isCounterOutsideWindow() {
        return info.isWindowed() && !classFiltered && !counterRead
                && info.isEnabledAt(AllocationCollector.THREAD_STATISTICS, info.endNanos());
    }

    public long countedBytes() {
        return sum(countedByThread);
    }

    public long estimatedOnCountedThreads() {
        return sum(estimatedWhileCounted);
    }

    public double countedCoverage() {
        return totalBytes == 0 ? 0 : (double) estimatedOnCountedThreads() / totalBytes;
    }

    public double estimateError() {
        final long growth = countedBytes();
        return growth == 0 ? 0 : (double) (estimatedOnCountedThreads() - growth) / growth;
    }

    public boolean isEstimateErrorMaterial() {
        return countedBytes() > 0 && estimatedOnCountedThreads() >= totalBytes / MATERIAL_PART;
    }

    /// Empty also for a counter that is there but covers too little of the thread's row (R21).
    public Optional<Long> counted(final String thread) {
        final long inStretch = estimatedWhileCounted.getOrDefault(thread, 0L);
        return inStretch >= ROW_COVERED * byThread.getOrDefault(thread, 0L)
                ? Optional.ofNullable(countedByThread.get(thread))
                : Optional.empty();
    }

    public List<Row<String>> threads(final int top) {
        return rank(byThread, top);
    }

    public List<Row<String>> classes(final int top) {
        return rank(byClass, top);
    }

    @TestOnly
    public List<Row<Stack>> sitesByStack(final int top) {
        return rank(bySite, top);
    }

    public List<SiteRow> sites(final SiteKey key, final int top) {
        return fold(key).values().stream()
                .sorted(Comparator.comparingLong(SiteRow::bytes).reversed().thenComparing(SiteRow::label))
                .limit(top)
                .toList();
    }

    public List<Row<String>> packageRoots(final int top) {
        final Map<String, Long> roots = new HashMap<>();
        bySite.forEach((stack, bytes) -> {
            final Frame culprit = stack.culpritOrNull();
            // A stack that is all JDK answers with its top frame.
            if (culprit != null && !culprit.isJdk()) {
                roots.merge(packageRoot(culprit.type()), bytes, Long::sum);
            }
        });
        return rank(roots, top);
    }

    public List<Row<String>> classesOf(final String thread, final int top) {
        return rank(classByThread.getOrDefault(thread, Map.of()), top);
    }

    public List<Row<Stack>> sitesOf(final String thread, final int top) {
        return rank(siteByThread.getOrDefault(thread, Map.of()), top);
    }

    boolean hasDroppedVirtual() {
        return virtualFirsts.samples() > 0 || carrierHistory.samples() > 0;
    }

    String virtualCounts() {
        if (!hasDroppedVirtual()) {
            return "none";
        }
        final long firsts = virtualFirsts.samples();
        final String counts = firsts + (firsts == 1 ? " first sample" : " first samples") + " of virtual threads, "
                + Bytes.format(virtualFirsts.bytes());
        final long later = carrierHistory.samples();
        return later == 0 ? counts : counts + ", and " + later + (later == 1 ? " later one" : " later ones")
                + " heavier than the recording's counted allocation, " + Bytes.format(carrierHistory.bytes());
    }

    static String virtualWarning(final String counts) {
        return "allocation on virtual threads is under-counted, and can still be over-counted: " + counts
                + ", not counted, because a sample is weighed by its carrier's allocation since the carrier was last "
                + "sampled, which can reach back before the recording; a virtual thread that moved to a carrier not "
                + "yet sampled carries that history on a later sample, kept when it weighs less than the recording's "
                + "counted allocation (docs/design/alloc.md)";
    }

    Map<String, SiteRow> fold(final SiteKey key) {
        final Map<String, Long> heaviest = new HashMap<>();
        final Map<String, SiteRow> rows = new HashMap<>();
        bySite.forEach((stack, bytes) -> {
            final String label = key.of(stack);
            final SiteRow row = rows.get(label);
            final boolean isShown = row == null || isShownBefore(stack, bytes, row.stack(), heaviest.get(label));
            if (isShown) {
                heaviest.put(label, bytes);
            }
            final long sum = bytes + (row == null ? 0 : row.bytes());
            rows.put(label, new SiteRow(label, isShown ? stack : row.stack(), sum, share(sum),
                    support.samplesOfSite(stack) + (row == null ? 0 : row.samples()),
                    1 + (row == null ? 0 : row.stacks()),
                    support.virtualBytesOfSite(stack) + (row == null ? 0 : row.virtualBytes())));
        });
        return rows;
    }

    <K> List<Row<K>> rank(final Map<K, Long> map, final int top) {
        final Comparator<Row<K>> byBytes = Comparator.comparingLong(Row::bytes);
        return map.entrySet().stream()
                .map(e -> new Row<>(e.getKey(), e.getValue(), share(e.getValue())))
                .sorted(byBytes.reversed().thenComparing(row -> row.key().toString()))
                .limit(top)
                .toList();
    }

    private static long sum(final Map<String, Long> map) {
        return map.values().stream().mapToLong(Long::longValue).sum();
    }

    /// The heavier stack, or the first by its text, so that the order of the map never shows (R18).
    private static boolean isShownBefore(final Stack stack, final long bytes, final Stack other,
            final long otherBytes) {
        return bytes > otherBytes || bytes == otherBytes && stack.toString().compareTo(other.toString()) < 0;
    }

    private static String packageRoot(final String type) {
        // The address of a hidden class can follow a dot, which is no package's.
        final String name = Frame.stableClass(type);
        final int end = name.lastIndexOf('.');
        if (end < 0) {
            return DEFAULT_PACKAGE;
        }
        final int second = name.indexOf('.', name.indexOf('.') + 1);
        return name.substring(0, second < 0 ? end : second);
    }

    private double share(final long bytes) {
        return (double) bytes / Math.max(totalBytes, 1);
    }

    /// Samples taken out of the estimate as history, and what they weighed.
    public record Dropped(long samples, long bytes) {

        public static final Dropped NONE = new Dropped(0, 0);
    }

    public record Row<K>(K key, long bytes, double share) {
    }

    /// Every stack of one name (R18); `stack` is the heaviest of the `stacks` it holds.
    public record SiteRow(String label, Stack stack, long bytes, double share, long samples, int stacks,
            long virtualBytes) {
    }

    /// What the bytes of each key rest on: how many samples, and how much of them from virtual threads (R11).
    public record Support(Map<String, Long> byThread, Map<String, Long> byClass, Map<Stack, Long> bySite,
            Map<String, Long> virtualBytesByThread, Map<String, Long> virtualBytesByClass,
            Map<Stack, Long> virtualBytesBySite) {

        public static final Support NONE = new Support(Map.of(), Map.of(), Map.of());

        public Support(final Map<String, Long> byThread, final Map<String, Long> byClass,
                final Map<Stack, Long> bySite) {
            this(byThread, byClass, bySite, Map.of(), Map.of(), Map.of());
        }

        public static String withVirtual(final long samples, final long bytes, final long virtualBytes) {
            return samples + virtualNote(bytes, virtualBytes);
        }

        public static String virtualNote(final long bytes, final long virtualBytes) {
            if (virtualBytes <= 0) {
                return "";
            }
            if (virtualBytes >= bytes) {
                return " (all virtual)";
            }
            final long percent = Math.round(100.0 * virtualBytes / bytes);
            // Never 100: that would say all of it.
            return percent < 1 ? " (<1% virtual)" : " (" + Math.min(percent, 99) + "% virtual)";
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

        public long virtualBytesOfThread(final String name) {
            return virtualBytesByThread.getOrDefault(name, 0L);
        }

        public long virtualBytesOfClass(final String name) {
            return virtualBytesByClass.getOrDefault(name, 0L);
        }

        public long virtualBytesOfSite(final Stack stack) {
            return virtualBytesBySite.getOrDefault(stack, 0L);
        }
    }
}
