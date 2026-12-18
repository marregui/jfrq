// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.cli;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.LongFunction;

import dev.jfrq.core.alloc.AllocationDiff;
import dev.jfrq.core.alloc.AllocationReport;
import dev.jfrq.core.coll.Nulls;
import dev.jfrq.core.health.HealthReport;
import dev.jfrq.core.hot.HotReport;
import dev.jfrq.core.io.IoReport;
import dev.jfrq.core.jfr.RecordingInfo;
import dev.jfrq.core.locks.ContentionReport;
import dev.jfrq.core.locks.Wait;
import dev.jfrq.core.model.SiteKey;
import dev.jfrq.core.model.ThreadRef;
import dev.jfrq.core.procs.ProcessReport;
import dev.jfrq.core.report.RecordingSummary;
import dev.jfrq.core.report.Series;
import dev.jfrq.core.report.ThreadCensus;
import dev.jfrq.core.stalls.Meanwhile;
import dev.jfrq.core.stalls.Perch;
import dev.jfrq.core.stalls.Stall;
import dev.jfrq.core.stalls.StallReport;
import dev.jfrq.core.stalls.Timeline.Pause;
import dev.jfrq.core.timeline.TimelineReport;
import dev.jfrq.core.util.Bytes;
import dev.jfrq.core.util.ClassNames;
import dev.jfrq.core.util.Count;
import dev.jfrq.core.util.Durations;
import dev.jfrq.core.util.Listing;
import dev.jfrq.core.util.TextTable;
import dev.jfrq.core.waits.WaitReport;

/** Terminal rendering of every report. Plain text, paste-able into a ticket. */
final class Text {

    private static final int STACK_FRAMES = 6;
    /** Names listed before the rest become a count. */
    private static final int NAMES_SHOWN = 4;
    /** Package roots named on the line that explains {@code --app}. */
    private static final int PACKAGES_SHOWN = 4;

    private Text() {
    }

    static String header(final RecordingInfo info) {
        final StringBuilder sb = new StringBuilder(String.format(Locale.ROOT, "Recording  %s  %s  starting %s\n",
                info.file().getFileName(), Durations.format(info.fileSpan().duration()),
                Instant.ofEpochSecond(0, info.originNanos())));
        if (info.isWindowed()) {
            sb.append("Window     ").append(RecordingSummary.window(info)).append('\n');
        }
        for (final String w : info.warnings()) {
            sb.append("WARNING    ").append(w).append('\n');
        }
        return sb.toString();
    }

    static String settingsLine(final RecordingInfo info, final String label, final String... types) {
        if (!info.hasSettings()) {
            return String.format(Locale.ROOT, "%-10s unknown: the recording has no jdk.ActiveSetting events\n", label);
        }
        return line(label, RecordingSummary.settings(info, types));
    }

    private static String line(final String label, final String settings) {
        return settings.isEmpty() ? "" : String.format(Locale.ROOT, "%-10s %s\n", label, settings);
    }

    static String info(final RecordingInfo info, final ThreadCensus.Result census) {
        return info(info, census, null, Integer.MAX_VALUE);
    }

    /**
     * {@code info}, its event types and thread families cut at {@code top}, with how the threads
     * {@code --thread} names were started when it was given.
     */
    static String info(final RecordingInfo info, final ThreadCensus.Result census, final RecordingSummary.Starts starts,
            final int top) {
        final StringBuilder sb = new StringBuilder(header(info));
        final String lives = RecordingSummary.lives(census);
        sb.append(String.format(Locale.ROOT, "%-10s %d seen in events%s\n", "Threads", info.threads().size(),
                lives.isEmpty() ? "" : "; " + lives));
        sb.append(String.format(Locale.ROOT, "%-10s %d\n", "Chunks", info.chunks()));
        sb.append(settingsLine(info, "Sampling", "jdk.ExecutionSample", "jdk.NativeMethodSample"));
        // Derived, not a whitelist: this line exists to answer "did the settings I asked for
        // take effect", and a fixed list answers it for the events someone thought of in 2026.
        sb.append(settingsLine(info, "Thresholds", RecordingSummary.thresholded(info)));
        sb.append(info.hasSettings()
                ? line("Throttled", RecordingSummary.throttles(info, RecordingSummary.throttled(info)))
                : settingsLine(info, "Throttled"));
        sb.append(settingsLine(info, "Allocation", "jdk.ObjectAllocationSample", "jdk.ObjectAllocationInNewTLAB"));
        sb.append('\n');
        final TextTable t = new TextTable("Event type", "Count", "Enabled", "Threshold", "Period").numeric(1);
        final List<Map.Entry<String, Long>> byCount = new ArrayList<>(info.eventCounts().entrySet());
        byCount.sort(Map.Entry.<String, Long>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()));
        for (final Map.Entry<String, Long> e : byCount.subList(0, Math.min(top, byCount.size()))) {
            final String type = e.getKey();
            t.row(type, e.getValue(), RecordingSummary.settingCell(info, type, "enabled"),
                    RecordingSummary.settingCell(info, type, "threshold"),
                    RecordingSummary.settingCell(info, type, "period"));
        }
        sb.append(t.render());
        if (byCount.size() > top) {
            sb.append("(").append(Listing.more(byCount.size() - top, "event types", "--top")).append(")\n");
        }
        sb.append(threadFamilies(info, census, top));
        if (starts != null) {
            sb.append(starts(starts, info));
        }
        return sb.toString();
    }

    /** {@code info --thread}: when the matching threads were started, at the busiest, and by which code. */
    static String starts(final RecordingSummary.Starts s, final RecordingInfo info) {
        final StringBuilder sb = new StringBuilder("\nSTARTS OF ").append(s.glob()).append('\n');
        sb.append(String.format(Locale.ROOT, "  %-8s %s\n", "Starts",
                RecordingSummary.startsLine(s, info)));
        if (s.starts() == 0) {
            return sb.toString();
        }
        sb.append(String.format(Locale.ROOT, "  %-8s %s\n", "Busiest",
                RecordingSummary.peaksLine(s, info.originNanos())));
        sb.append(String.format(Locale.ROOT, "\n  CREATED BY (%s)%s\n", RecordingSummary.CREATOR_RULE,
                s.creatorsFound() > s.creators().size()
                        ? ", showing " + s.creators().size() + " of " + s.creatorsFound()
                        : ""));
        int n = 1;
        for (final RecordingSummary.Creator c : s.creators()) {
            sb.append(String.format(Locale.ROOT, "  %2d  %6d  %6s  %s\n", n++, c.starts(), pct(c.share()), c.site()));
            if (!c.parents().isEmpty()) {
                sb.append("        started from ").append(names(c.parents())).append('\n');
            }
            sb.append(c.stack().pretty("        ", STACK_FRAMES));
        }
        return sb.toString();
    }

    /** The threads in the file by family ({@link RecordingSummary#threadFamilies}): what {@code --thread} matches. */
    static String threadFamilies(final RecordingInfo info, final ThreadCensus.Result census, final int top) {
        final List<RecordingSummary.Family> families = RecordingSummary.threadFamilies(info, census);
        if (families.isEmpty()) {
            return "";
        }
        final StringBuilder sb = new StringBuilder("\nTHREADS (the names --thread matches)\n");
        final List<String> headers = RecordingSummary.familyHeaders(census, families);
        final int[] numeric = new int[headers.size() - 2];
        for (int i = 0; i < numeric.length; i++) {
            numeric[i] = i + 1;
        }
        final TextTable table = new TextTable(headers.toArray(new String[0])).numeric(numeric);
        for (final RecordingSummary.Family f : families.subList(0, Math.min(top, families.size()))) {
            table.row(RecordingSummary.familyCells(f, census, families));
        }
        sb.append(table.render("  "));
        if (families.size() > top) {
            sb.append("  (").append(Listing.more(families.size() - top, "thread families", "--top")).append(")\n");
        }
        for (final String note : RecordingSummary.familyNotes(census, families)) {
            sb.append("  ").append(note).append('\n');
        }
        return sb.toString();
    }

    /**
     * {@code health}: {@code top} rows per table, and {@code sites} humongous sites and creating
     * paths per class, the rest summed on one line.
     */
    static String health(final HealthReport r, final int top, final int sites) {
        final StringBuilder sb = new StringBuilder(header(r.info()));
        for (final String w : r.warnings()) {
            sb.append("WARNING    ").append(w).append('\n');
        }
        sb.append("\nFINDINGS (from the JVM's own events, the most serious first)\n");
        if (r.findings().isEmpty()) {
            sb.append("  none: ").append(HealthReport.NO_FINDINGS).append('\n');
        }
        int n = 1;
        boolean humongousListed = false;
        for (final HealthReport.Finding f : r.findings()) {
            sb.append(String.format(Locale.ROOT, "  %2d  %s\n", n++, f.text()));
            if (f.kind() == HealthReport.Finding.Kind.HUMONGOUS_ALLOCATION) {
                sb.append("      Humongous sites (").append(r.humongous().basis()).append(", the most bytes first)\n");
                sb.append(humongous(r, sites, "      "));
                humongousListed = true;
            }
        }
        if (!humongousListed) {
            sb.append("\nHUMONGOUS ALLOCATIONS (").append(r.humongous().basis()).append(", the most bytes first)\n");
            sb.append(humongous(r, sites, "  "));
        }

        final HealthReport.Gc gc = r.gc();
        sb.append("\nGC\n");
        if (gc.count() == 0) {
            sb.append("  no jdk.GarbageCollection events ").append(RecordingSummary.scope(r.info())).append('\n');
        } else {
            sb.append(String.format(Locale.ROOT, "  %-12s %d (%s); %d old-generation cycle%s\n", "Collections",
                    gc.count(), HealthReport.counts(gc.collections()), gc.oldCycles(), gc.oldCycles() == 1 ? "" : "s"));
            sb.append(String.format(Locale.ROOT, "  %-12s %s in %s, %.2f%% of the time%s\n", "Paused",
                    Durations.format(gc.pauseNanos()), Durations.format(r.info().span().duration()),
                    100.0 * gc.pauseNanos() / Math.max(1, r.info().span().duration()),
                    gc.gcTimeRatio() == Nulls.INT_NULL ? "" : String.format(Locale.ROOT,
                            " (the JVM's goal: at most %.1f%%, GCTimeRatio %d)", 100.0 / (1 + gc.gcTimeRatio()),
                            gc.gcTimeRatio())));
            sb.append(String.format(Locale.ROOT, "  %-12s %s%s\n", "Longest", Durations.format(gc.longestPauseNanos()),
                    gc.pauseTargetNanos() == Nulls.LONG_NULL ? " (no pause target set)"
                            : " (target " + Durations.format(gc.pauseTargetNanos()) + ")"));
            if (gc.maxHeapBytes() != Nulls.LONG_NULL) {
                sb.append(String.format(Locale.ROOT, "  %-12s %s\n", "Heap max", Bytes.format(gc.maxHeapBytes())));
            }
            sb.append(String.format(Locale.ROOT, "  %-12s %s\n", "Causes",
                    HealthReport.counts(gc.causes()) + gc.causesNote()));
        }
        final String afterGc = r.heapAfterGcLine();
        if (!afterGc.isEmpty()) {
            sb.append(String.format(Locale.ROOT, "  %-12s %s\n", "After GC", afterGc));
        }
        sb.append(vmOperations(r, top));

        sb.append("\nTRENDS (floor: the lowest value in the first and in the last third of the window; a floor that "
                + "rises is growth that did not come back down)\n");
        if (r.trends().isEmpty()) {
            sb.append("  ").append(HealthReport.NO_TRENDS).append(' ').append(RecordingSummary.scope(r.info()))
                    .append('\n');
        } else {
            final TextTable trends = new TextTable("Series", "Start", "End", "Min", "Max", "Mean", "Floor, first third",
                    "Floor, last third").numeric(1, 2, 3, 4, 5, 6, 7);
            for (final HealthReport.Series s : r.trends()) {
                trends.row(s.name(), s.format(s.start()), s.format(s.end()), s.format(s.min()), s.format(s.max()),
                        s.format(s.mean()), s.format(s.floorFirst()), s.format(s.floorLast()));
            }
            sb.append(trends.render("  "));
        }
        final String threads = r.threads().sentence();
        if (!threads.isEmpty()) {
            sb.append("  ").append(threads).append('\n');
        }
        final String cpu = r.threadCpuLine();
        if (!cpu.isEmpty()) {
            sb.append("  ").append(cpu).append('\n');
        }
        final String heap = r.heapNote();
        if (!heap.isEmpty()) {
            sb.append("  ").append(heap).append('\n');
        }
        sb.append(nativeMemory(r, top));
        sb.append(throwables(r, top));
        sb.append(throwablePaths(r, top, sites));
        return sb.toString();
    }

    /** The humongous sites, {@code sites} of them with a short stack each, or why there are none. */
    private static String humongous(final HealthReport r, final int sites, final String indent) {
        final List<HealthReport.AllocationSite> all = r.humongous().sites();
        if (all.isEmpty()) {
            return indent + r.humongousNote() + '\n';
        }
        final StringBuilder sb = new StringBuilder();
        for (final HealthReport.AllocationSite s : shown(all, sites)) {
            sb.append(String.format(Locale.ROOT, "%s%10s  %6d  %s\n", indent, Bytes.format(s.bytes()), s.count(),
                    s.site()));
            sb.append(s.stack().pretty(indent + "      ", STACK_FRAMES));
        }
        if (all.size() > sites) {
            sb.append(String.format(Locale.ROOT, "%s%10s  %6d  (%s)\n", indent,
                    Bytes.format(Listing.rest(all, sites, HealthReport.AllocationSite::bytes)),
                    Listing.rest(all, sites, HealthReport.AllocationSite::count),
                    Listing.more(all.size() - sites, "sites", "--sites")));
        }
        return sb.toString();
    }

    private static String vmOperations(final HealthReport r, final int top) {
        final HealthReport.VmOperations v = r.vmOperations();
        final String threshold = r.vmOperationThreshold();
        final StringBuilder sb = new StringBuilder("\nVM OPERATIONS (").append(HealthReport.VM_OPERATION_EVENT)
                .append(threshold.isEmpty() ? "" : ", " + threshold).append(", the most total time first)\n");
        if (v.byOperation().isEmpty()) {
            sb.append("  ").append(HealthReport.NO_VM_OPERATIONS).append(' ').append(RecordingSummary.scope(r.info()))
                    .append('\n');
        } else {
            final TextTable table = new TextTable("Operation", "Count", "Total", "Longest", "At a safepoint")
                    .numeric(1, 2, 3);
            for (final HealthReport.VmOperation o : shown(v.byOperation(), top)) {
                table.row(o.operation(), o.count(), Durations.format(o.totalNanos()),
                        Durations.format(o.longestNanos()), o.safepoint());
            }
            if (v.byOperation().size() > top) {
                table.row("(" + Listing.more(v.byOperation().size() - top, "operations", "--top") + ")",
                        Listing.rest(v.byOperation(), top, HealthReport.VmOperation::count),
                        Durations.format(Listing.rest(v.byOperation(), top, HealthReport.VmOperation::totalNanos)),
                        "", "");
            }
            sb.append(table.render("  "));
        }
        sb.append("  ").append(HealthReport.NO_HANDSHAKE).append('\n');
        return sb.toString();
    }

    /** The creating paths of the classes {@code --throwable} names, as short stacks; empty without it. */
    private static String throwablePaths(final HealthReport r, final int top, final int sites) {
        final HealthReport.ThrowablePaths paths = r.throwablePaths();
        if (paths == null) {
            return "";
        }
        final StringBuilder sb = new StringBuilder("\nCREATING PATHS (").append(paths.glob())
                .append(": below the construction, as by site, the most events first)\n");
        if (paths.classes().isEmpty()) {
            return sb.append("  no jdk.JavaExceptionThrow event of a class ").append(paths.glob())
                    .append(" matches\n").toString();
        }
        for (final HealthReport.ClassPaths c : shown(paths.classes(), top)) {
            sb.append(String.format(Locale.ROOT, "  %6d  %s\n", c.count(), ClassNames.pretty(c.className())));
            for (final HealthReport.PathRow row : shown(c.paths(), sites)) {
                sb.append(String.format(Locale.ROOT, "  %10d  %s\n", row.count(), row.site()));
                sb.append(row.stack().pretty("              ", STACK_FRAMES));
            }
            if (c.paths().size() > sites) {
                sb.append(String.format(Locale.ROOT, "  %10d  (%s)\n",
                        Listing.rest(c.paths(), sites, HealthReport.PathRow::count),
                        Listing.more(c.paths().size() - sites, "paths", "--sites")));
            }
        }
        if (paths.classes().size() > top) {
            sb.append(String.format(Locale.ROOT, "  %6d  (%s)\n",
                    Listing.rest(paths.classes(), top, HealthReport.ClassPaths::count),
                    Listing.more(paths.classes().size() - top, "classes", "--top")));
        }
        return sb.toString();
    }

    /**
     * {@code health} over several recordings: one row each, then what each one's JVM reported.
     * The trends and throwables of one recording are its own report; this is the comparison.
     */
    static String healthCompared(final List<HealthReport> reports) {
        final List<Path> files = new ArrayList<>(reports.size());
        for (final HealthReport r : reports) {
            files.add(r.info().file());
        }
        final List<String> labels = RecordingSummary.labels(files);
        final StringBuilder sb = new StringBuilder("HEALTH OF ").append(reports.size()).append(" RECORDINGS (")
                .append(HealthReport.COMPARED_RULE).append(")\n");
        final TextTable table = new TextTable(HealthReport.COMPARED.toArray(new String[0]))
                .numeric(3, 4, 5, 9, 10, 11, 12);
        for (int i = 0; i < reports.size(); i++) {
            table.row(reports.get(i).comparedCells(labels.get(i)));
        }
        sb.append(table.render("  "));
        for (int i = 0; i < reports.size(); i++) {
            final HealthReport r = reports.get(i);
            sb.append('\n').append(labels.get(i)).append('\n');
            if (r.info().isWindowed()) {
                sb.append("  Window   ").append(RecordingSummary.window(r.info())).append('\n');
            }
            for (final String w : r.info().warnings()) {
                sb.append("  WARNING  ").append(w).append('\n');
            }
            for (final String w : r.warnings()) {
                sb.append("  WARNING  ").append(w).append('\n');
            }
            if (r.findings().isEmpty()) {
                sb.append("  no findings\n");
            }
            int n = 1;
            for (final HealthReport.Finding f : r.findings()) {
                sb.append(String.format(Locale.ROOT, "  %2d  %s\n", n++, f.text()));
            }
        }
        return sb.toString();
    }

    /** NMT's committed memory, the total and the largest categories; empty without NMT. */
    private static String nativeMemory(final HealthReport r, final int top) {
        if (r.nativeMemory().isEmpty()) {
            return "";
        }
        final StringBuilder sb = new StringBuilder("\nNATIVE MEMORY (").append(HealthReport.NATIVE_MEMORY_RULE)
                .append(")\n");
        final TextTable table = new TextTable("Category", "Start", "End", "Min", "Max", "Floor, first third",
                "Floor, last third").numeric(1, 2, 3, 4, 5, 6);
        for (final HealthReport.Series s
                : r.nativeMemory().subList(0, (int) Math.min(top + 1L, r.nativeMemory().size()))) {
            table.row(s.name(), s.format(s.start()), s.format(s.end()), s.format(s.min()), s.format(s.max()),
                    s.format(s.floorFirst()), s.format(s.floorLast()));
        }
        sb.append(table.render("  "));
        if (r.nativeMemory().size() > top + 1L) {
            sb.append("  ... ").append(r.nativeMemory().size() - top - 1).append(" more categories\n");
        }
        return sb.toString();
    }

    private static String throwables(final HealthReport r, final int top) {
        final HealthReport.Throwables t = r.throwables();
        final StringBuilder sb = new StringBuilder(
                "\nTHROWABLES CREATED (jdk.JavaExceptionThrow fires in the constructor: "
                + "an object made only for its stack trace counts, a rethrow does not)\n");
        final double rate = t.rate();
        sb.append(String.format(Locale.ROOT, "  %-8s %s\n", "Created", Double.isNaN(rate)
                ? "unknown: jdk.ExceptionStatistics was not recorded twice"
                : String.format(Locale.ROOT,
                        "%d in %s = %.1f/s, exactly (jdk.ExceptionStatistics, its first reading to its last)",
                        t.created(),
                        Durations.format(t.createdNanos()), rate)));
        if (t.samples() == 0) {
            sb.append("  ").append(r.noThrows()).append('\n');
        } else {
            sb.append(String.format(Locale.ROOT, "  %-8s %d jdk.JavaExceptionThrow%s\n", "Events", t.samples(),
                    t.throttle() == null ? ", every one" : " (throttled at " + r.throttleInWords()
                            + ": every one below that rate, a sample above it; the shares below are of the events)"));
        }
        if (!t.errors().isEmpty()) {
            sb.append(String.format(Locale.ROOT, "  %-8s %s (jdk.JavaErrorThrow)\n", "Errors",
                    HealthReport.counts(t.errors())));
        }
        if (t.samples() == 0) {
            return sb.toString();
        }
        sb.append("\n  BY CLASS\n");
        final TextTable classes = new TextTable("Class", "Events", "Share", "Per second", HealthReport.WHEN,
                "Example message").numeric(1, 2, 3);
        for (final HealthReport.ClassRow c : t.byClass().subList(0, Math.min(top, t.byClass().size()))) {
            classes.row(ClassNames.pretty(c.className()), c.samples(), pct(c.share()),
                    Double.isNaN(rate) ? "" : String.format(Locale.ROOT, "~%.1f", c.share() * rate),
                    HealthReport.when(c, r.info().originNanos()),
                    c.message() == null ? "" : c.message().replace('\n', ' '));
        }
        sb.append(classes.render("    "));
        sb.append("\n  BY SITE (").append(t.siteRule()).append(")\n");
        int n = 1;
        for (final HealthReport.SiteRow s : t.bySite().subList(0, Math.min(top, t.bySite().size()))) {
            sb.append(String.format(Locale.ROOT, "  %2d  %6d  %6s  %s  %s\n", n++, s.samples(), pct(s.share()),
                    s.site(), ClassNames.pretty(s.className())));
            sb.append(s.stack().pretty("        ", STACK_FRAMES));
        }
        return sb.toString();
    }

    /** {@code G1New 37, G1Old 17}, in the order the map has them. */
    static String alloc(final AllocationReport r, final int top, final int sites, final SiteKey key) {
        final StringBuilder sb = new StringBuilder(header(r.info()));
        for (final String w : r.warnings()) {
            sb.append("WARNING    ").append(w).append('\n');
        }
        sb.append(String.format(Locale.ROOT, "%-10s %s (%d samples%s)\n", "Source", r.source(), r.samples(),
                r.droppedNote()));
        sb.append(String.format(Locale.ROOT, "%-10s %s over %s = %s\n", "Estimate", Bytes.format(r.totalBytes()),
                Durations.format(r.info().duration()), Bytes.rate(r.rate())));
        if (r.hasCounters()) {
            sb.append(String.format(Locale.ROOT, "%-10s %s by the JVM's own counters on the %d %s one; the "
                    + "estimate for those, over the same stretches, is %s%s%s\n", "Counted",
                    Bytes.format(r.countedBytes()), r.countedByThread().size(),
                    r.countedByThread().size() == 1 ? "thread that has" : "threads that have",
                    Bytes.format(r.estimatedOnCountedThreads()), errorNote(r), coverageNote(r)));
        } else if (r.classFiltered()) {
            sb.append(String.format(Locale.ROOT, "%-10s %s\n", "Counted", AllocationReport.NOT_BY_CLASS));
        } else if (r.isCounterOutsideWindow()) {
            sb.append(String.format(Locale.ROOT, "%-10s %s\n", "Counted", AllocationReport.NO_COUNTER_IN_WINDOW));
        }
        if (r.samples() == 0) {
            if (r.events() == 0) {
                sb.append('\n').append(r.noEvents()).append('\n');
            } else {
                sb.append("""

                        Every thread was sampled once, and a thread's first sample carries its history from before \
                        the recording, so none is in the estimate (docs/design/alloc.md). Record for longer, \
                        or read the JVM's counters below.
                        """);
            }
            if (r.hasCounters()) {
                sb.append("\nBY THREAD (JVM counters)\n");
                final TextTable counted = new TextTable("Thread", "Counted").numeric(1);
                final List<Map.Entry<String, Long>> rows = new ArrayList<>(r.countedByThread().entrySet());
                rows.sort(Map.Entry.<String, Long>comparingByValue().reversed());
                for (final Map.Entry<String, Long> e : rows.subList(0, Math.min(top, rows.size()))) {
                    counted.row(e.getKey(), Bytes.format(e.getValue()));
                }
                sb.append(counted.render("  "));
            }
            return sb.toString();
        }

        sb.append("\nBY THREAD\n");
        final TextTable threads = new TextTable("Thread", "Bytes", "Counted", "Rate", "Share", "Samples", "Top classes")
                .numeric(1, 2, 3, 4, 5);
        for (final AllocationReport.Row<String> row : r.threads(top)) {
            final StringBuilder classes = new StringBuilder();
            for (final AllocationReport.Row<String> c : r.classesOf(row.key(), 3)) {
                if (!classes.isEmpty()) {
                    classes.append(", ");
                }
                classes.append(ClassNames.simple(c.key())).append(' ')
                        .append(String.format(Locale.ROOT, "%.0f%%", 100.0 * c.bytes() / Math.max(1, row.bytes())));
            }
            threads.row(row.key(), Bytes.format(row.bytes()), r.counted(row.key()).map(Bytes::format).orElse(""),
                    Bytes.rate(r.rate(row.bytes())), pct(row.share()), AllocationReport.Support.withVirtual(
                    r.support().samplesOfThread(row.key()), row.bytes(),
                    r.support().virtualBytesOfThread(row.key())), classes);
        }
        sb.append(threads.render("  "));

        sb.append("\nBY CLASS\n");
        final TextTable classes = new TextTable("Class", "Bytes", "Rate", "Share", "Samples").numeric(1, 2, 3, 4);
        for (final AllocationReport.Row<String> row : r.classes(top)) {
            classes.row(ClassNames.pretty(row.key()), Bytes.format(row.bytes()), Bytes.rate(r.rate(row.bytes())),
                    pct(row.share()), AllocationReport.Support.withVirtual(r.support().samplesOfClass(row.key()),
                    row.bytes(), r.support().virtualBytesOfClass(row.key())));
        }
        sb.append(classes.render("  "));

        sb.append("\nBY SITE (").append(key.description()).append("; every path through it is one row)\n");
        sb.append(packages(r, key));
        int n = 1;
        final List<AllocationReport.SiteRow> rows = r.sites(key, Integer.MAX_VALUE);
        for (final AllocationReport.SiteRow row : rows.subList(0, Math.min(sites, rows.size()))) {
            sb.append(String.format(Locale.ROOT, "  %2d  %10s  %10s  %6s  %d sample%s%s  %s%s\n", n++,
                    Bytes.format(row.bytes()), Bytes.rate(r.rate(row.bytes())), pct(row.share()),
                    row.samples(), row.samples() == 1 ? "" : "s",
                    AllocationReport.Support.virtualNote(row.bytes(), row.virtualBytes()), row.label(),
                    row.stacks() > 1 ? "  (" + row.stacks() + " stacks, the biggest below)" : ""));
            sb.append(row.stack().pretty("        ", STACK_FRAMES));
        }
        if (rows.size() > sites) {
            sb.append("  (").append(Listing.more(rows.size() - sites, "sites", "--sites")).append(")\n");
        }
        return sb.toString();
    }

    /**
     * The line that makes {@code --app} usable by a reader who has never seen the application:
     * its own report names the packages it could be pointed at. The hint is left out once
     * {@code --app} is in use.
     */
    private static String packages(final AllocationReport r, final SiteKey key) {
        final List<AllocationReport.Row<String>> roots = r.packageRoots(PACKAGES_SHOWN);
        if (roots.isEmpty()) {
            return "";
        }
        final StringBuilder sb = new StringBuilder();
        for (final AllocationReport.Row<String> root : roots) {
            if (!sb.isEmpty()) {
                sb.append(", ");
            }
            sb.append(root.key()).append(' ').append(pct(root.share()));
        }
        final String hint = !key.fromApp()
                ? "  (--app PREFIX ranks by the innermost frame in one of them instead)" : "";
        return "  Packages " + sb + hint + "\n";
    }

    /** A recording by its file name, or by its path as given when the other side has the same name. */
    private static Object label(final RecordingInfo info, final boolean path) {
        return path ? info.file() : info.file().getFileName();
    }

    /** A recording's length, or under {@code --from}/{@code --to} the window it was read in. */
    private static String span(final RecordingInfo info) {
        return info.isWindowed() ? "window " + RecordingSummary.window(info) : Durations.format(info.duration());
    }

    static String allocDiff(final AllocationDiff d, final int top, final int sites, final SiteKey key) {
        final StringBuilder sb = new StringBuilder();
        // Two files of one name, from two runs' directories, are told apart by their paths.
        final Path baseline = d.baseline().info().file();
        final Path current = d.current().info().file();
        final boolean sameName = baseline.getFileName().equals(current.getFileName()) && !baseline.equals(current);
        sb.append(String.format(Locale.ROOT, "%-10s %s  %s  %s\n", "Baseline", label(d.baseline().info(), sameName),
                span(d.baseline().info()), Bytes.rate(d.baseline().rate())));
        for (final String w : d.baseline().info().warnings()) {
            sb.append("WARNING    baseline: ").append(w).append('\n');
        }
        sb.append(String.format(Locale.ROOT, "%-10s %s  %s  %s\n", "Current", label(d.current().info(), sameName),
                span(d.current().info()), Bytes.rate(d.current().rate())));
        for (final String w : d.current().info().warnings()) {
            sb.append("WARNING    current: ").append(w).append('\n');
        }
        for (final String w : d.warnings()) {
            sb.append("WARNING    ").append(w).append('\n');
        }
        sb.append(String.format(Locale.ROOT, "%-10s %s (%s)\n", "Change", Bytes.signedRate(d.total().delta()),
                ratio(d.total().ratio())));
        sb.append("Rates are bytes/second so recordings of different length compare. The sample counts are the "
                + "evidence behind each\nchange: a few hundred percent on a handful of samples is noise, not a "
                + "finding.\n");

        sb.append("\nBY THREAD\n");
        final TextTable threads = new TextTable("Thread", "Before", "After", "Change", "", "Samples").numeric(1, 2, 3);
        for (final AllocationDiff.Delta<String> x : d.threads(top)) {
            threads.row(x.key(), Bytes.rate(x.beforeRate()), Bytes.rate(x.afterRate()), Bytes.signedRate(x.delta()),
                    ratio(x.ratio()), d.baseline().support().samplesOfThread(x.key()) + " -> "
                            + d.current().support().samplesOfThread(x.key()));
        }
        sb.append(threads.render("  "));

        sb.append("\nBY CLASS\n");
        final TextTable classes = new TextTable("Class", "Before", "After", "Change", "", "Samples").numeric(1, 2, 3);
        for (final AllocationDiff.Delta<String> x : d.classes(top)) {
            classes.row(ClassNames.pretty(x.key()), Bytes.rate(x.beforeRate()), Bytes.rate(x.afterRate()),
                    Bytes.signedRate(x.delta()), ratio(x.ratio()),
                    d.baseline().support().samplesOfClass(x.key()) + " -> "
                            + d.current().support().samplesOfClass(x.key()));
        }
        sb.append(classes.render("  "));

        sb.append("\nBY SITE (").append(key.description()).append("; every path through it is one row)\n");
        int n = 1;
        final List<AllocationDiff.Delta<AllocationDiff.Site>> deltas = d.sites(key, Integer.MAX_VALUE);
        for (final AllocationDiff.Delta<AllocationDiff.Site> x : deltas.subList(0, Math.min(sites, deltas.size()))) {
            sb.append(String.format(Locale.ROOT, "  %2d  %10s -> %-10s %10s (%s)  %d -> %d samples  %s\n", n++,
                    Bytes.rate(x.beforeRate()), Bytes.rate(x.afterRate()), Bytes.signedRate(x.delta()),
                    ratio(x.ratio()), x.key().beforeSamples(), x.key().afterSamples(), x.key().label()));
            sb.append(x.key().stack().pretty("        ", STACK_FRAMES));
        }
        if (deltas.size() > sites) {
            sb.append("  (").append(Listing.more(deltas.size() - sites, "sites", "--sites")).append(")\n");
        }
        return sb.toString();
    }

    /** {@code sites} is how many of the places a lock was waited for from are listed under it. */
    static String locks(final ContentionReport r, final int top, final int sites, final boolean bySite) {
        final StringBuilder sb = new StringBuilder(header(r.info()));
        sb.append(settingsLine(r.info(), "Thresholds", "jdk.JavaMonitorEnter", "jdk.ThreadPark"));
        final String none = r.noContention();
        if (none != null) {
            // When every wait that got this far was a worker waiting for its own queue, that is
            // the answer rather than an empty report: an idle node has no contention, and the
            // section below is all there is to say about it, so it is what gets said.
            sb.append('\n').append(none).append('\n');
            sb.append(waitingForWork(r, top));
            return sb.toString();
        }
        sb.append(String.format(Locale.ROOT, "%-10s %s across %d wait%s\n", "Blocked", Durations.format(r.totalNanos()),
                r.waits().size(), r.waits().size() == 1 ? "" : "s"));
        if (r.clippedCount() > 0) {
            sb.append(String.format(Locale.ROOT, "%-10s %d wait%s %s; %s\n",
                    "Note", r.clippedCount(), r.clippedCount() == 1 ? "" : "s", r.info().clippedWhat(),
                    r.info().clippedRule()));
        }
        sb.append(line("Note", r.outside().note("wait")));
        if (!r.moved().isEmpty()) {
            sb.append(String.format(Locale.ROOT, "%-10s %s of it on locks the collector probably moved from under "
                            + "%d thread%s: see MOVED BY THE COLLECTOR\n", "Moved", Durations.format(r.movedNanos()),
                    r.moved().size(), r.moved().size() == 1 ? "" : "s"));
        }

        if (bySite) {
            sb.append(lockSites(r, top));
        } else {
            sb.append("\nLOCKS BY TOTAL WAIT\n");
            final List<ContentionReport.LockStats> ranked = r.locks(top);
            final TextTable locks = new TextTable("Lock", "Kind", "Total", "Waits", "Max", "Waiters", "Held by")
                    .numeric(2, 3, 4);
            for (final ContentionReport.LockStats l : ranked) {
                locks.row(l.lock().pretty(), l.lock().kind().label(), Durations.format(l.totalNanos()), l.count(),
                        Durations.format(l.maxNanos()), names(l.waiters()), names(l.owners()));
            }
            sb.append(locks.render("  "));

            // Without this a row above is a name nobody can act on: a hot lock of many short waits
            // never reaches LONGEST WAITS, which is where the only other stack is.
            if (!ranked.isEmpty()) {
                sb.append("\nWHERE THEY WAITED (the longest wait for each lock above)\n");
                for (final ContentionReport.StackGroup g : r.lockStacks(top, STACK_FRAMES)) {
                    // Lock names are long (a fully qualified class and an address), so several of
                    // them go one per line under a count rather than end to end across the page.
                    if (g.locks().size() == 1) {
                        sb.append(String.format(Locale.ROOT, "  %s  %s\n", g.locks().getFirst().pretty(),
                                Durations.format(g.longest().duration())));
                        sb.append("    ").append(ContentionReport.sitesLine(r.waitSites(g.locks().getFirst()), sites))
                                .append('\n');
                    } else {
                        sb.append(String.format(Locale.ROOT, "  %d locks with this stack, longest %s\n",
                                g.locks().size(), Durations.format(g.longest().duration())));
                        for (final Wait.LockKey lock : shown(g.locks())) {
                            sb.append("    ").append(lock.pretty()).append('\n');
                            sb.append("      ").append(ContentionReport.sitesLine(r.waitSites(lock), sites))
                                    .append('\n');
                        }
                        if (g.locks().size() > NAMES_SHOWN) {
                            // The folded locks' waits are placed too, summed by site, as HTML and JSON list them.
                            sb.append("    (+").append(g.locks().size() - NAMES_SHOWN).append(" more)\n");
                            sb.append("      ").append(ContentionReport.sitesLine(r.waitSites(
                                    g.locks().subList(NAMES_SHOWN, g.locks().size())), sites)).append('\n');
                        }
                    }
                    sb.append(g.longest().stack().pretty("        ", STACK_FRAMES));
                }
            }
        }
        sb.append(lockTimeline(r, top, bySite));

        sb.append(movedByCollector(r, top));

        sb.append("\nTHREADS BY TIME BLOCKED\n");
        final TextTable threads = new TextTable("Thread", "Total", "Waits", "Max", "Share").numeric(1, 2, 3, 4);
        final double span = Math.max(1, r.info().span().duration());
        for (final ContentionReport.ThreadStats t : r.waiters(top)) {
            threads.row(t.thread().name(), Durations.format(t.totalNanos()), t.count(), Durations.format(t.maxNanos()),
                    pct(t.totalNanos() / span));
        }
        sb.append(threads.render("  "));

        final List<ContentionReport.Convoy> convoys = r.convoys(5, top);
        if (!convoys.isEmpty()) {
            sb.append("\nCONVOYS (the holder was itself blocked)\n");
            for (final ContentionReport.Convoy c : convoys) {
                sb.append("  ").append(Durations.at(c.head().start(), r.info().originNanos())).append("  ");
                boolean first = true;
                for (final Wait w : c.links()) {
                    if (!first) {
                        sb.append("\n              -> ");
                    }
                    first = false;
                    sb.append(w.waiter().name()).append(" waited ").append(Durations.format(w.duration()))
                            .append(" for ").append(w.lock().pretty());
                    if (w.owner() != null) {
                        sb.append(' ').append(w.heldBy());
                    }
                }
                sb.append('\n');
            }
        }

        sb.append(waitingForWork(r, top));

        sb.append("\nLONGEST WAITS\n");
        int n = 1;
        for (final Wait w : r.longest(top)) {
            sb.append(String.format(Locale.ROOT, "  %2d  %s  %8s  %s waited for %s%s\n", n++,
                    Durations.at(w.start(), r.info().originNanos()), Durations.format(w.duration()),
                    w.waiter().name(), w.lock().pretty(), w.owner() == null ? "" : " " + w.heldBy()));
            sb.append(w.stack().pretty("        ", STACK_FRAMES));
        }
        return sb.toString();
    }

    /**
     * The parks that are a worker waiting for its own queue: not contention, and on an idle
     * process the only thing the recording has to say. Empty when nothing was classified that
     * way, so both the ordinary report and the no-contention one can simply append it.
     */
    private static String waitingForWork(final ContentionReport r, final int top) {
        if (r.workWaits().isEmpty()) {
            return "";
        }
        final StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT, "\nWAITING FOR WORK (not contention: %d thread%s parked on an empty "
                        + "queue, %s across %d park%s)\n", r.workWaitThreads(), r.workWaitThreads() == 1 ? "" : "s",
                Durations.format(r.workWaitNanos()), r.workWaits().size(),
                r.workWaits().size() == 1 ? "" : "s"));
        if (r.perchCount() > 0) {
            sb.append(String.format(Locale.ROOT, "  %d of these lock%s recognised by shape rather than by name: "
                            + "one thread, no holder,\n  most of the recording parked there — or the same stack "
                            + "as a lock like that. Pass --idle none to see them all.\n",
                    r.perchCount(), r.perchCount() == 1 ? " was" : "s were"));
        }
        final TextTable idle = new TextTable("Queue", "Total", "Parks", "Max", "Threads").numeric(1, 2, 3);
        for (final ContentionReport.LockStats l : r.workWaitLocks(top)) {
            idle.row(l.lock().pretty(), Durations.format(l.totalNanos()), l.count(),
                    Durations.format(l.maxNanos()), names(l.waiters()));
        }
        return sb.append(idle.render("  ")).toString();
    }

    /** The contended wait of the first ranked locks, or of the first sites under {@code --by-site}, per bucket. */
    private static String lockTimeline(final ContentionReport r, final int top, final boolean bySite) {
        final List<String> names = new ArrayList<>();
        final List<Series> series = new ArrayList<>();
        final int shown = Math.min(top, TIMELINE_ROWS);
        if (bySite) {
            int n = 1;
            for (final ContentionReport.SiteStats s : r.lockSites(shown)) {
                names.add("Site " + n++);
                series.add(r.timeline(s.locks()));
            }
        } else {
            for (final ContentionReport.LockStats l : r.locks(shown)) {
                names.add(l.lock().pretty());
                series.add(r.timeline(List.of(l.lock())));
            }
        }
        return timeline(r.info(), "contended wait", names, series, Text::duration);
    }

    /**
     * {@code --by-site}: one row per stack instead of one per lock instance. Fifteen queues
     * of the same kind are one site with fifteen instances, not fifteen rows a reader has to
     * recognise as one and add up.
     */
    private static String lockSites(final ContentionReport r, final int top) {
        final StringBuilder sb = new StringBuilder(
                "\nLOCK SITES BY TOTAL WAIT (one row per stack; without --by-site each instance has its own row)\n");
        int n = 1;
        for (final ContentionReport.SiteStats s : r.lockSites(top)) {
            sb.append(String.format(Locale.ROOT, "  %2d  %-8s %10s across %d wait%s, %d lock instance%s, longest %s\n",
                    n++, s.kind().label(), Durations.format(s.totalNanos()), s.count(), s.count() == 1 ? "" : "s",
                    s.locks().size(), s.locks().size() == 1 ? "" : "s", Durations.format(s.maxNanos())));
            sb.append(String.format(Locale.ROOT, "      waited by %s%s\n", names(s.waiters()),
                    s.owners().isEmpty() ? "" : ", held by " + names(s.owners())));
            if (s.locks().size() == 1) {
                sb.append("      ").append(s.locks().getFirst().pretty()).append('\n');
            }
            // The depth the rows were grouped at, so what one row stands for is what it prints.
            sb.append(s.longest().stack().pretty("        ", ContentionReport.SITE_FRAMES));
        }
        return sb.toString();
    }

    /**
     * The waits one thread made from one place over addresses the collector probably moved one
     * object to: counted in the totals above, since timing is the only evidence they are one
     * object, and labelled here with it.
     */
    private static String movedByCollector(final ContentionReport r, final int top) {
        if (r.moved().isEmpty()) {
            return "";
        }
        final StringBuilder sb = new StringBuilder("\nMOVED BY THE COLLECTOR (one thread's waits from one place, over "
                + "addresses that changed only at GC pauses: probably one object the thread waits on for its own work, "
                + "which JFR cannot prove; counted above)\n");
        final TextTable moved = new TextTable("Thread", "Lock", "Addresses", "Waits", "Total", "By chance")
                .numeric(2, 3, 4);
        final List<ContentionReport.MovedLock> shown = r.moved().subList(0, Math.min(top, r.moved().size()));
        for (final ContentionReport.MovedLock m : shown) {
            moved.row(m.waiter().name(), ClassNames.pretty(m.lockClass()), m.locks().size(), m.count(),
                    Durations.format(m.totalNanos()), Perch.odds(m.chanceLog10()));
        }
        sb.append(moved.render("  "));
        for (final ContentionReport.MovedLock m : shown) {
            sb.append("  ").append(m.waiter().name()).append('\n');
            sb.append(m.stack().pretty("        ", STACK_FRAMES));
        }
        return sb.toString();
    }

    /** {@code sites}: the sites listed per family, {@code --sites}. */
    static String hot(final HotReport r, final int top, final int sites) {
        final StringBuilder sb = new StringBuilder(header(r.info()));
        sb.append(settingsLine(r.info(), "Sampling", r.event()));
        if (r.samples() == 0) {
            sb.append('\n').append(r.noSamples()).append('\n');
            return sb.toString();
        }
        sb.append(String.format(Locale.ROOT, "%-10s %d %s, in %d %s\n", "Samples", r.samples(), r.samplesAre(),
                r.groups().size(), r.groups().size() == 1 ? "family" : "families"));
        sb.append(wrap(Listing.sites(r.siteKey()), String.format(Locale.ROOT, "%-10s ", "Sites"), " ".repeat(11)));

        sb.append("\nBY THREAD FAMILY\n");
        for (final HotReport.Group g : shown(r.groups(), top)) {
            sb.append(String.format(Locale.ROOT, "%8d %6s  %s%s\n", g.samples(), pct(r.share(g.samples())), g.name(),
                    g.threads() == 1 ? "" : " (" + g.threads() + " threads)"));
            for (final HotReport.Site site : shown(g.sites(), sites)) {
                sb.append(String.format(Locale.ROOT, "%17d  %s\n", site.samples(), site.frame()));
                if (site.next().size() == 1 && site.next().getFirst().name().equals(SiteKey.AT_SITE)) {
                    continue;
                }
                for (final Count c : shown(site.next(), Listing.BELOW_SHOWN)) {
                    sb.append(String.format(Locale.ROOT, "%24d    %s\n", c.count(), c.name()));
                }
                if (site.next().size() > Listing.BELOW_SHOWN) {
                    sb.append(String.format(Locale.ROOT, "%24d    (%d more below)\n",
                            Listing.rest(site.next(), Listing.BELOW_SHOWN, Count::count),
                            site.next().size() - Listing.BELOW_SHOWN));
                }
            }
            if (g.sites().size() > sites) {
                sb.append(String.format(Locale.ROOT, "%17d  (%s)\n",
                        Listing.rest(g.sites(), sites, HotReport.Site::samples),
                        Listing.more(g.sites().size() - sites, "sites", "--sites")));
            }
        }
        if (r.groups().size() > top) {
            sb.append("  ").append(Listing.more(r.groups().size() - top, "families", "--top")).append('\n');
        }
        for (final HotReport.Group g : shown(r.groups(), top)) {
            if (!g.alsoMatches().isEmpty()) {
                sb.append("  ").append(RecordingSummary.alsoMatchesNote(g.name(), g.alsoMatches())).append('\n');
            }
        }

        sb.append("\nLEAF METHODS\n");
        final TextTable leaves = new TextTable("Samples", "Share", "Method").numeric(0, 1);
        for (final Count c : shown(r.leaves(), top)) {
            leaves.row(c.count(), pct(r.share(c.count())), c.name());
        }
        sb.append(leaves.render("  "));

        final List<String> names = new ArrayList<>(List.of("All"));
        final List<Series> series = new ArrayList<>(List.of(r.timeline()));
        for (final HotReport.Group g : shown(r.groups(), HotReport.TIMELINE_GROUPS)) {
            names.add(g.name());
            series.add(g.timeline());
        }
        sb.append(timeline(r.info(), "samples", names, series, n -> n));
        return sb.toString();
    }

    /**
     * A TIMELINE section: one row per bucket, the bucket's start as an offset from the file's
     * start and the time of day, then one column per series, each value through {@code cell}.
     * The series share one cut, the report's window at one width; the last row says when the
     * window's end cuts it short. Empty without a series.
     */
    private static String timeline(final RecordingInfo info, final String quantity, final List<String> names,
                                   final List<Series> series, final LongFunction<Object> cell) {
        if (series.isEmpty()) {
            return "";
        }
        final Series cut = series.getFirst();
        final StringBuilder sb = new StringBuilder(String.format(Locale.ROOT,
                "\nTIMELINE (%s per %s from the window's start, UTC)\n", quantity,
                Durations.format(cut.bucketNanos())));
        final List<String> headers = new ArrayList<>(List.of("From"));
        headers.addAll(names);
        final int[] numeric = new int[names.size()];
        for (int i = 0; i < numeric.length; i++) {
            numeric[i] = i + 1;
        }
        final TextTable table = new TextTable(headers.toArray(String[]::new)).numeric(numeric);
        for (int b = 0; b < cut.size(); b++) {
            final List<Object> cells = new ArrayList<>(headers.size());
            final String from = Durations.at(cut.bucketStartNanos(b), info.originNanos());
            cells.add(b == cut.size() - 1 && cut.isLastPartial() ? from + " (partial)" : from);
            for (final Series s : series) {
                cells.add(cell.apply(s.value(b)));
            }
            table.row(cells.toArray());
        }
        sb.append(table.render("  "));
        return sb.toString();
    }

    /**
     * {@code timeline}: one row per bucket, its start as an offset that pastes into {@code --from},
     * then the four quantities, and their totals. A quantity whose events were not recorded over a
     * bucket says {@code off}, not 0; one recorded over part of it is marked {@code ~}.
     */
    static String timeline(final TimelineReport r) {
        final RecordingInfo info = r.info();
        final StringBuilder sb = new StringBuilder(header(info));
        sb.append(settingsLine(info, "Sampling", "jdk.ExecutionSample"));
        sb.append(settingsLine(info, "Allocation", "jdk.ObjectAllocationSample", "jdk.ObjectAllocationInNewTLAB"));
        sb.append(settingsLine(info, "Locks", "jdk.JavaMonitorEnter", "jdk.ThreadPark"));
        sb.append(String.format(Locale.ROOT, "%-10s %s\n", "GC pause",
                "JVM-wide: a collection stops every thread, so --thread does not select it"));
        sb.append(String.format(Locale.ROOT, "\nTIMELINE (per %s from the window's start, UTC)\n",
                Durations.format(r.bucketNanos())));
        final TextTable table = new TextTable("From", "CPU samples", "GC pause", "Allocation", "Lock wait")
                .numeric(1, 2, 3, 4);
        boolean marked = false;
        for (int b = 0; b < r.buckets().size(); b++) {
            final TimelineReport.Bucket bucket = r.buckets().get(b);
            final String from = Durations.at(bucket.startNanos(), info.originNanos());
            table.row(RecordingSummary.timelineCells(b == r.buckets().size() - 1 && r.lastPartial()
                    ? from + " (partial)" : from, bucket.row()));
            marked |= isMarked(bucket.row());
        }
        table.row(RecordingSummary.timelineCells("Total", r.totals()));
        sb.append(table.render("  "));
        if (marked || isMarked(r.totals())) {
            sb.append("  ").append(RecordingSummary.TIMELINE_LEGEND).append('\n');
        }
        for (final String note : r.notes()) {
            sb.append("  ").append(note).append('\n');
        }
        return sb.toString();
    }

    private static boolean isMarked(final TimelineReport.Row row) {
        return row.cpuSamples().coverage() != TimelineReport.Coverage.FULL
                || row.gcPauseNanos().coverage() != TimelineReport.Coverage.FULL
                || row.allocationBytes().coverage() != TimelineReport.Coverage.FULL
                || row.lockWaitNanos().coverage() != TimelineReport.Coverage.FULL;
    }

    /** The cell of a timeline of nanoseconds. */
    private static Object duration(final long nanos) {
        return Durations.format(nanos);
    }

    /** Example command lines are cut to this many characters; JSON has them whole. */
    private static final int EXAMPLE_CHARS = 100;
    /** Columns a file path or socket address takes in an {@code io} row before its middle is cut. */
    private static final int TARGET_CHARS = 60;

    /** {@code sites}: the sites listed per command, {@code --sites}. */
    static String procs(final ProcessReport r, final int top, final int sites) {
        final StringBuilder sb = new StringBuilder(header(r.info()));
        if (r.starts() == 0) {
            sb.append("\nNo process starts. jdk.ProcessStart is on in the 'default' and 'profile' settings; a "
                    + "recording made with either started no process in its span (with --thread, none by the "
                    + "threads it matches).\n");
            return sb.toString();
        }
        sb.append(String.format(Locale.ROOT, "%-10s %d started, %s per minute, %d command%s\n", "Processes",
                r.starts(), r.perMinuteText(r.starts()), r.commands().size(), r.commands().size() == 1 ? "" : "s"));
        sb.append(wrap("a command is the basename of the command line's first word; a site is " + r.siteKey(),
                String.format(Locale.ROOT, "%-10s ", "Sites"), " ".repeat(11)));

        sb.append("\nBY COMMAND\n");
        for (final ProcessReport.Command c : shown(r.commands(), top)) {
            sb.append(String.format(Locale.ROOT, "%8d %8s/min  %s\n", c.starts(), r.perMinuteText(c.starts()),
                    c.command()));
            sb.append("                    threads  ").append(Listing.listed(c.threads(), ProcessReport.SHOWN))
                    .append('\n');
            sb.append("                    sites    ").append(Listing.listed(c.sites(), sites)).append('\n');
            final String example = c.example().length() > EXAMPLE_CHARS
                    ? c.example().substring(0, EXAMPLE_CHARS - 1) + "…" : c.example();
            sb.append("                    e.g.     ").append(example).append('\n');
        }
        if (r.commands().size() > top) {
            sb.append("  ").append(Listing.more(r.commands().size() - top, "commands", "--top")).append('\n');
        }

        sb.append("\nBY THREAD FAMILY\n");
        final TextTable families = new TextTable("Starts", "Per min", "Family", "Threads", "Commands")
                .numeric(0, 1, 3);
        for (final ProcessReport.Family f : shown(r.families(), top)) {
            families.row(f.starts(), r.perMinuteText(f.starts()), f.name(),
                    f.threads(), Listing.listed(f.commands(), ProcessReport.SHOWN));
        }
        sb.append(families.render("  "));
        if (r.families().size() > top) {
            sb.append("  ").append(Listing.more(r.families().size() - top, "families", "--top")).append('\n');
        }
        for (final ProcessReport.Family f : shown(r.families(), top)) {
            if (!f.alsoMatches().isEmpty()) {
                sb.append("  ").append(RecordingSummary.alsoMatchesNote(f.name(), f.alsoMatches())).append('\n');
            }
        }
        return sb.toString();
    }

    /** {@code sites}: the sites listed per class, {@code --sites}. */
    static String waits(final WaitReport r, final int top, final int sites) {
        final StringBuilder sb = new StringBuilder(header(r.info()));
        sb.append(settingsLine(r.info(), "Thresholds", "jdk.JavaMonitorWait", "jdk.ThreadPark"));
        if (r.waits() == 0) {
            sb.append("\nNo waits match. jdk.JavaMonitorWait and jdk.ThreadPark are on in the 'default' and "
                    + "'profile' settings, for waits above the thresholds; check --thread and --class against "
                    + "'jfrq info'.\n");
            return sb.toString();
        }
        sb.append(String.format(Locale.ROOT, "%-10s %s\n", "Waited", r.summary()));
        if (r.clipped() > 0) {
            sb.append(String.format(Locale.ROOT, "%-10s %s\n", "Note", r.clippedNote()));
        }
        sb.append(line("Note", r.outside().note("wait")));
        sb.append(wrap(Listing.sites(r.siteKey()), String.format(Locale.ROOT, "%-10s ", "Sites"), " ".repeat(11)));

        sb.append("\nBY CLASS WAITED ON (wait: Object.wait on the monitor's class; park: LockSupport.park on the "
                + "blocker's)\n");
        int n = 1;
        for (final WaitReport.Monitor m : shown(r.classes(), top)) {
            sb.append(String.format(Locale.ROOT, "  %2d  %-4s  %s  %s across %d wait%s, longest %s\n", n++,
                    m.kind().label(), ClassNames.pretty(m.className()), Durations.format(m.totalNanos()), m.waits(),
                    m.waits() == 1 ? "" : "s", Durations.format(m.maxNanos())));
            for (final WaitReport.Site site : shown(m.sites(), sites)) {
                sb.append(String.format(Locale.ROOT, "%18s %7d  %s\n", Durations.format(site.totalNanos()),
                        site.waits(), site.frame()));
                if (site.below().size() == 1 && site.below().getFirst().frame().equals(SiteKey.AT_SITE)) {
                    continue;
                }
                for (final WaitReport.Below b : shown(site.below(), Listing.BELOW_SHOWN)) {
                    sb.append(String.format(Locale.ROOT, "%26s %7d    %s\n", Durations.format(b.totalNanos()),
                            b.waits(), b.frame()));
                }
                if (site.below().size() > Listing.BELOW_SHOWN) {
                    final List<WaitReport.Below> rest = site.below().subList(Listing.BELOW_SHOWN, site.below().size());
                    sb.append(String.format(Locale.ROOT, "%26s %7d    (%d more below)\n",
                            Durations.format(Listing.sum(rest, WaitReport.Below::totalNanos)),
                            Listing.sum(rest, WaitReport.Below::waits), rest.size()));
                }
            }
            if (m.sites().size() > sites) {
                sb.append(String.format(Locale.ROOT, "%18s %7d  (%s)\n",
                        Durations.format(Listing.rest(m.sites(), sites, WaitReport.Site::totalNanos)),
                        Listing.rest(m.sites(), sites, WaitReport.Site::waits),
                        Listing.more(m.sites().size() - sites, "sites", "--sites")));
            }
        }
        if (r.classes().size() > top) {
            sb.append("  ").append(Listing.more(r.classes().size() - top, "classes", "--top")).append('\n');
        }
        final List<String> names = new ArrayList<>();
        final List<Series> series = new ArrayList<>();
        for (final WaitReport.Monitor m : shown(r.classes(), Math.min(top, TIMELINE_ROWS))) {
            names.add(ClassNames.pretty(m.className()));
            series.add(m.timeline());
        }
        sb.append(timeline(r.info(), "wait time", names, series, Text::duration));
        return sb.toString();
    }

    /** Ranked rows given a column of their own in a waits, locks, stalls or io timeline, as hot's families. */
    private static final int TIMELINE_ROWS = HotReport.TIMELINE_GROUPS;

    /** {@code sites}: the sites listed per target, {@code --sites}; {@code top} bounds each kind's targets. */
    static String io(final IoReport r, final int top, final int sites) {
        final StringBuilder sb = new StringBuilder(header(r.info()));
        final String[] types = IoReport.TYPES.toArray(String[]::new);
        sb.append(settingsLine(r.info(), "Thresholds", types));
        sb.append(r.info().hasSettings() ? line("Throttled", RecordingSummary.throttles(r.info(), types)) : "");
        if (r.operations() == 0) {
            sb.append('\n').append(wrap(r.noOperations(), "", ""));
            return sb.toString();
        }
        final String rest = " ".repeat(11);
        sb.append(wrap(r.totalsLine(), String.format(Locale.ROOT, "%-10s ", "Recorded"), rest));
        sb.append(wrap(r.recordedNote(), String.format(Locale.ROOT, "%-10s ", "Note"), rest));
        if (!r.sampledNote().isEmpty()) {
            sb.append(wrap(r.sampledNote(), rest, rest));
        }
        if (r.clipped() > 0) {
            sb.append(wrap(r.clippedNote(), rest, rest));
        }
        sb.append(wrap(r.outside().note("operation"), rest, rest));
        sb.append(wrap("a site is " + r.siteKey(), String.format(Locale.ROOT, "%-10s ", "Sites"), rest));

        for (final IoReport.Kind kind : IoReport.Kind.values()) {
            final List<IoReport.Target> targets = r.targets(kind);
            if (targets.isEmpty()) {
                continue;
            }
            sb.append(String.format(Locale.ROOT, "\n%s (%d target%s)\n", kind.label().toUpperCase(Locale.ROOT),
                    targets.size(), targets.size() == 1 ? "" : "s"));
            int n = 1;
            for (final IoReport.Target t : shown(targets, top)) {
                sb.append(String.format(Locale.ROOT, "  %2d  %s  %s, longest %s\n", n++, middle(t.target()),
                        IoReport.measure(t.totalNanos(), t.operations(), t.bytes()), Durations.format(t.maxNanos())));
                sb.append("                    threads  ").append(Listing.listed(t.threads(), IoReport.SHOWN))
                        .append('\n');
                for (final IoReport.Site site : shown(t.sites(), sites)) {
                    sb.append(String.format(Locale.ROOT, "%18s %7d %10s  %s\n", Durations.format(site.totalNanos()),
                            site.operations(), Bytes.format(site.bytes()), site.frame()));
                }
                if (t.sites().size() > sites) {
                    sb.append(String.format(Locale.ROOT, "%18s %7d %10s  (%s)\n",
                            Durations.format(Listing.rest(t.sites(), sites, IoReport.Site::totalNanos)),
                            Listing.rest(t.sites(), sites, IoReport.Site::operations),
                            Bytes.format(Listing.rest(t.sites(), sites, IoReport.Site::bytes)),
                            Listing.more(t.sites().size() - sites, "sites", "--sites")));
                }
            }
            if (targets.size() > top) {
                sb.append("  ").append(Listing.more(targets.size() - top, "targets", "--top")).append('\n');
            }
        }

        sb.append("\nBY THREAD FAMILY\n");
        final TextTable families = new TextTable("Total", "Ops", "Bytes", "Family", "Threads").numeric(0, 1, 2, 4);
        for (final IoReport.Family f : shown(r.families(), top)) {
            families.row(Durations.format(f.totalNanos()), f.operations(), Bytes.format(f.bytes()), f.name(),
                    f.threads());
        }
        sb.append(families.render("  "));
        if (r.families().size() > top) {
            sb.append("  ").append(Listing.more(r.families().size() - top, "families", "--top")).append('\n');
        }
        for (final IoReport.Family f : shown(r.families(), top)) {
            if (!f.alsoMatches().isEmpty()) {
                sb.append("  ").append(RecordingSummary.alsoMatchesNote(f.name(), f.alsoMatches())).append('\n');
            }
        }

        sb.append("\nBY SITE\n");
        final TextTable bySite = new TextTable("Total", "Ops", "Bytes", "Site").numeric(0, 1, 2);
        for (final IoReport.Site s : shown(r.sites(), top)) {
            bySite.row(Durations.format(s.totalNanos()), s.operations(), Bytes.format(s.bytes()), s.frame());
        }
        sb.append(bySite.render("  "));
        if (r.sites().size() > top) {
            sb.append("  ").append(Listing.more(r.sites().size() - top, "sites", "--top")).append('\n');
        }
        final List<String> names = new ArrayList<>();
        final List<Series> series = new ArrayList<>();
        for (final IoReport.Target t : r.busiest(Math.min(top, TIMELINE_ROWS))) {
            names.add(t.kind().label() + " " + middle(t.target()));
            series.add(t.timeline());
        }
        sb.append(timeline(r.info(), "I/O time", names, series, Text::duration));
        return sb.toString();
    }

    /** A target's name in at most {@link #TARGET_CHARS}, its middle cut: a path's file name is its end. */
    static String middle(final String target) {
        if (target.length() <= TARGET_CHARS) {
            return target;
        }
        final int head = (TARGET_CHARS - 1) / 2;
        return target.substring(0, head) + "…" + target.substring(target.length() - (TARGET_CHARS - 1 - head));
    }

    static String stalls(final StallReport r, final int top) {
        final StringBuilder sb = new StringBuilder(header(r.info()));
        sb.append(settingsLine(r.info(), "Sampling", "jdk.ExecutionSample", "jdk.NativeMethodSample"));
        sb.append(settingsLine(r.info(), "Thresholds", "jdk.JavaMonitorEnter", "jdk.ThreadPark", "jdk.ThreadSleep",
                "jdk.SocketRead", "jdk.FileRead"));
        sb.append(String.format(Locale.ROOT, "%-10s %s\n", "Gap", Durations.format(r.gapNanos())));
        if (r.isNoThreadMatched()) {
            // Warnings still matter here (they name the matching threads there was nothing on),
            // and so do the JVM-wide pauses, which stop every thread whichever were asked about.
            for (final String w : r.warnings()) {
                sb.append("WARNING    ").append(w).append('\n');
            }
            sb.append('\n').append(StallReport.NO_THREAD).append('\n');
            sb.append(pauses(r, top));
            return sb.toString();
        }
        // A count, not the roll call: thirteen dispatchers made this one line 1200 characters wide,
        // and every name on it is in the PER THREAD table below, with the same samples and cadence.
        sb.append(String.format(Locale.ROOT, "%-10s %d matched\n", "Threads", r.threads().size()));
        // The verdict on the question comes before the stalls, and before the warnings: "0 found"
        // on threads the recording cannot see into is not an answer.
        // The bound first, on one short line; the reasons and the setting that helps close the
        // report, so that up to three long sentences do not stand between the reader and the stalls.
        final List<String> unseen = r.unseen();
        final String headline = r.unseenHeadline();
        if (headline != null) {
            sb.append(String.format(Locale.ROOT, "%-10s %s%s\n", "Unseen", headline,
                    unseen.isEmpty() ? "" : " (UNSEEN below)"));
        }
        sb.append(line("Note", r.outside().note("stall")));
        for (final String w : r.warnings()) {
            sb.append("WARNING    ").append(w).append('\n');
        }

        // Summary first, as the HTML page is: the totals and who stalled, then the evidence.
        if (!r.stalls().isEmpty()) {
            sb.append("\nBY VERDICT\n");
            final TextTable verdicts = new TextTable("Verdict", "Stalls", "Stalled", "Worst").numeric(1, 2, 3);
            for (final StallReport.VerdictSummary v : r.byVerdict()) {
                verdicts.row(v.verdict(), v.count(), Durations.format(v.totalNanos()),
                        Durations.format(v.worstNanos()));
            }
            sb.append(verdicts.render("  "));
        }
        sb.append(perThread(r, top));

        final List<Stall> explained = r.explained();
        final List<Stall> shown = StallReport.top(explained, top);
        sb.append(String.format(Locale.ROOT, "\nSTALLS >= %s: %d found%s, longest first\n",
                Durations.format(r.gapNanos()), explained.size(),
                shown.size() < explained.size() ? ", showing " + shown.size() : ""));
        if (explained.isEmpty()) {
            sb.append(unseen.isEmpty() ? "  none\n" : "  none this recording can show: see Unseen above\n");
        }
        sb.append(rows(r, shown));

        // Ranked apart, not hidden: an unexplained gap is a long number with nothing under it,
        // and next to an explained stall it wins every comparison it should lose.
        final List<Stall> gaps = r.unexplained();
        if (!gaps.isEmpty()) {
            final List<Stall> shownGaps = StallReport.top(gaps, top);
            sb.append(String.format(Locale.ROOT, "\nUNEXPLAINED GAPS >= %s: %d found%s, longest first\n",
                    Durations.format(r.gapNanos()), gaps.size(),
                    shownGaps.size() < gaps.size() ? ", showing " + shownGaps.size() : ""));
            sb.append(blindSpotNote(r.info()));
            sb.append(rows(r, shownGaps));
        }
        sb.append(pauses(r, top));
        final List<String> names = new ArrayList<>();
        final List<Series> series = new ArrayList<>();
        final Function<ThreadRef, Series> timelines = r.timelines();
        for (final StallReport.ThreadSummary t : shown(r.stalledThreads(), Math.min(top, TIMELINE_ROWS))) {
            names.add(t.thread().name());
            series.add(timelines.apply(t.thread()));
        }
        sb.append(timeline(r.info(), "stalled time", names, series, Text::duration));
        if (!unseen.isEmpty()) {
            sb.append("\nUNSEEN (why, and the setting that helps)\n");
            sb.append(wrap(StallReport.UNSEEN_SCOPE, "  ", "  "));
            for (final String u : unseen) {
                sb.append(wrap(u, "  - ", "    "));
            }
        }
        return sb.toString();
    }

    /** Columns a sentence of prose is wrapped at. */
    static final int PROSE_WIDTH = 100;

    /**
     * {@code text} broken at spaces into lines of at most {@link #PROSE_WIDTH} columns, the
     * first starting with {@code first} and the rest with {@code rest}; a word longer than a
     * line stands on its own.
     */
    static String wrap(final String text, final String first, final String rest) {
        final StringBuilder sb = new StringBuilder();
        String indent = first;
        int from = 0;
        while (from < text.length()) {
            final int room = PROSE_WIDTH - indent.length();
            int to = text.length();
            if (to - from > room) {
                to = text.lastIndexOf(' ', from + room);
                if (to <= from) {
                    to = text.indexOf(' ', from + room);
                    to = to < 0 ? text.length() : to;
                }
            }
            sb.append(indent).append(text, from, to).append('\n');
            from = to + 1;
            indent = rest;
        }
        return sb.toString();
    }

    /**
     * The threads that stalled, most stalled first, at most {@code top}; the rest, and the
     * threads with no stall, counted on one line rather than listed.
     */
    private static String perThread(final StallReport r, final int top) {
        final List<StallReport.ThreadSummary> stalled = r.stalledThreads();
        final List<StallReport.ThreadSummary> shown = stalled.size() > top ? stalled.subList(0, top) : stalled;
        final StringBuilder sb = new StringBuilder("\nPER THREAD (most stalled first; cadence: median interval between "
                + "samples, which bounds what can be seen)\n");
        if (!shown.isEmpty()) {
            final TextTable summary = new TextTable("Thread", "Samples", "Java cadence", "Native cadence",
                    "Unseen below", "Stalls", "Stalled", "Share", "Worst").numeric(1, 2, 3, 4, 5, 6, 7, 8);
            final double span = Math.max(1, r.info().span().duration());
            for (final StallReport.ThreadSummary t : shown) {
                summary.row(t.thread().name(), t.samples(), Durations.formatOrDash(t.javaCadenceNanos()),
                        Durations.formatOrDash(t.nativeCadenceNanos()), t.unseenBelow(r.info().span().duration()),
                        t.stalls(),
                        Durations.format(t.stalledNanos()), pct(t.stalledNanos() / span),
                        Durations.format(t.worstNanos()));
            }
            sb.append(summary.render("  "));
        }
        final String rest = StallReport.notListed(stalled.size() - shown.size(), r.threads().size() - stalled.size());
        if (!rest.isEmpty()) {
            sb.append("  ").append(rest).append('\n');
        }
        return sb.toString();
    }

    private static String pauses(final StallReport r, final int top) {
        if (r.pauses().isEmpty()) {
            return "";
        }
        final StringBuilder sb = new StringBuilder("\nJVM-WIDE PAUSES >= gap (stop every thread)\n");
        final List<Pause> pauses = r.pauses();
        for (int i = 0; i < Math.min(top, pauses.size()); i++) {
            final Pause p = pauses.get(i);
            sb.append(String.format(Locale.ROOT, "  %s  %8s  %s: %s\n", Durations.at(p.interval().start(),
                    r.info().originNanos()), Durations.format(p.duration()), p.kind().label(), p.detail()));
        }
        if (pauses.size() > top) {
            sb.append("  ... ").append(pauses.size() - top).append(" more\n");
        }
        return sb.toString();
    }

    /**
     * One numbered line per stall. Each keeps its own row — they are separate occurrences, not
     * one aggregate — but a stack is printed once: one lock convoying two event loops filled
     * five consecutive rows with the same six frames.
     */
    private static String rows(final StallReport r, final List<Stall> stalls) {
        final StringBuilder sb = new StringBuilder();
        final Map<String, Integer> firstPrinted = new java.util.HashMap<>();
        int n = 1;
        for (final Stall s : stalls) {
            final int row = n++;
            sb.append(String.format(Locale.ROOT, "  %2d  %-22s %s  %8s  %-15s %s%s\n", row, s.thread().name(),
                    Durations.at(s.start(), r.info().originNanos()), Durations.format(s.duration()),
                    s.verdict(), s.detail(), evidence(s)));
            if (!s.meanwhile().isEmpty()) {
                sb.append("        ").append(Meanwhile.LABEL).append(":\n");
                for (final Meanwhile m : s.meanwhile()) {
                    sb.append("          ").append(m.describe()).append('\n');
                }
            }
            final String stack = s.stack().pretty("        ", STACK_FRAMES);
            if (stack.isEmpty()) {
                continue;
            }
            final Integer seen = firstPrinted.putIfAbsent(stack, row);
            if (seen == null) {
                sb.append(stack);
            } else {
                sb.append(String.format(Locale.ROOT, "        same stack as #%d\n", seen));
            }
        }
        return sb.toString();
    }

    /**
     * What a gap with no evidence most often is. The socket count is a fact about the file and
     * it can be near zero on a server that streamed gigabytes: an HTTP stack that writes a
     * response through its own buffering produces no {@code jdk.SocketWrite} at all, so time
     * spent in one lands here with nothing under it.
     */
    static String blindSpotNote(final RecordingInfo info) {
        final long writes = info.eventCounts().getOrDefault("jdk.SocketWrite", 0L);
        return String.format(Locale.ROOT, "  No blocking event and too few samples to say what the thread was doing.\n"
                        + "  There %s %d jdk.SocketWrite event%s %s (%s): some HTTP stacks produce none, so a\n"
                        + "  response being written is invisible here.\n", writes == 1 ? "is" : "are", writes,
                writes == 1 ? "" : "s", RecordingSummary.scope(info), Durations.format(info.duration()));
    }

    /** {@code " (+7%)"} when the counted threads carry enough of the estimate for the comparison to mean something. */
    static String errorNote(final AllocationReport r) {
        return r.isEstimateErrorMaterial() ? String.format(Locale.ROOT, " (%+.0f%%)", r.estimateError() * 100) : "";
    }

    /** How much of the estimate the counters cover, so the error above is read against the right total. */
    static String coverageNote(final AllocationReport r) {
        return r.totalBytes() > 0 ? ", " + pct(r.countedCoverage()) + " of the estimate above" : "";
    }

    /** How a stall was found, for anything less exact than an event: {@code  [samples]}, {@code  [silence]}. */
    static String evidence(final Stall s) {
        return s.evidence() == Stall.Evidence.EVENT ? "" : " [" + s.evidence().name().toLowerCase(Locale.ROOT) + "]";
    }

    static String pct(final double share) {
        return String.format(Locale.ROOT, "%.1f%%", share * 100);
    }

    /** {@code +25%}, {@code -96%}, {@code ×2349} beyond tenfold, {@code new} from nothing. */
    static String ratio(final double r) {
        if (Double.isInfinite(r)) {
            return "new";
        }
        if (r >= 10) {
            return String.format(Locale.ROOT, "×%.0f", r + 1);
        }
        return String.format(Locale.ROOT, "%+.0f%%", r * 100);
    }

    /**
     * Thread names, capped: a lock on a hundred-thread server listed every distinct waiter
     * on one line, 3,630 characters of it, and the count is the information a reader wants
     * ({@link RecordingSummary#threadNames}).
     */
    static String names(final Set<ThreadRef> threads) {
        return RecordingSummary.threadNames(threads, NAMES_SHOWN);
    }

    /** The head of a list under the same cap every other name list uses. */
    static <T> List<T> shown(final List<T> all) {
        return shown(all, NAMES_SHOWN);
    }

    static <T> List<T> shown(final List<T> all, final int n) {
        return all.size() > n ? all.subList(0, n) : all;
    }
}
