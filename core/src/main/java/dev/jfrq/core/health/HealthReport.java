// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.health;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import dev.jfrq.core.coll.Nulls;
import dev.jfrq.core.jfr.EventKinds;
import dev.jfrq.core.jfr.RecordingInfo;
import dev.jfrq.core.model.SiteKey;
import dev.jfrq.core.model.Stack;
import dev.jfrq.core.util.Bytes;
import dev.jfrq.core.util.Durations;

/**
 * What {@code health} found: what the JVM reported about itself as trouble, the garbage
 * collector's account, how memory, threads and CPU moved across the window, and which
 * throwables were created where.
 *
 * <p>A finding is only ever one of {@link Finding.Kind}, each read from the JVM's own events:
 * an out-of-memory error Java code created, a collection that failed or took the whole heap, a line it draws for
 * itself (its GC time goal, its pause target) and crossed, a timed sleep or park that woke
 * long after its timeout, or a collection forced by something other than a full young
 * generation. A trend is not a finding: whether 3 MB of resident growth in four minutes
 * matters is the reader's call, so the numbers are reported and no verdict is attached to them.
 *
 * @param info       the recording
 * @param findings   in {@link Finding.Kind} order, the most serious first
 * @param gc         the collector's account
 * @param trends     heap after GC, resident set, live threads, JVM and machine CPU; a series the
 *                   recording has no events for is left out
 * @param threads    thread starts over the window
 * @param throwables the throwables created, by class and by site
 * @param threadCpu  the CPU the Java threads used, from their own readings
 * @param nativeMemory native memory NMT committed: the total first, then each category, largest at the
 *                   end first; empty when the JVM ran without NMT
 * @param warnings   what makes a figure here wrong, said once above everything else: a JVM CPU
 *                   total below what its own threads used
 * @param humongous  the allocations of more than half a G1 region, by site
 * @param vmOperations the VM operations the JVM ran, by operation
 * @param throwablePaths the call paths that created the throwables {@code --throwable} names; {@code null}
 *                   without the option
 * @param heapAfterGc the heap used after each collection, in time order, with no figure for one whose
 *                   {@code jdk.GCHeapSummary} is not in the file or the window; {@code null} when the
 *                   recording has no such summaries and did not enable them, or its collections are unknown
 */
public record HealthReport(RecordingInfo info, List<Finding> findings, Gc gc, List<Series> trends, Threads threads,
                           Throwables throwables, ThreadCpu.Result threadCpu, List<Series> nativeMemory,
                           List<String> warnings, Humongous humongous, VmOperations vmOperations,
                           ThrowablePaths throwablePaths, List<HeapAfterGc> heapAfterGc) {

    /** G1's concurrent marking cycle, reported as a collection of its own. */
    public static final String CONCURRENT_CYCLE = "G1Old";

    /** What both renderers say when the recording has none of the events a trend is read from. */
    public static final String NO_TRENDS = "no jdk.GCHeapSummary, jdk.ResidentSetSize, jdk.JavaThreadStatistics or "
            + "jdk.CPULoad events";

    /** What both renderers say when there is no finding. */
    public static final String NO_FINDINGS = "no OutOfMemoryError Java code created, no failed evacuation or full "
            + "collection, GC time and pauses within the JVM's goals, no timed sleep or park a second late, and no "
            + "collection forced by a humongous allocation, metaspace or System.gc()";

    /** What a throwable's site is, in the words both renderers print above the sites, without --app or --lines. */
    public static final String SITE_RULE = "the first frame outside the JDK below the throwable's own construction";

    /**
     * What a throwable's site is when {@code key} names it below the throwable's own construction:
     * {@link #SITE_RULE} for the default key, else the key's own words.
     */
    public static String siteRule(final SiteKey key) {
        final String rule = key.description();
        return rule.equals(SiteKey.culpritMethod().description()) ? SITE_RULE
                : "below the throwable's own construction, " + rule;
    }

    /** {@code G1New 37, G1Old 17}: a count per name, in the map's order. */
    public static String counts(final Map<String, Long> counts) {
        final StringBuilder sb = new StringBuilder();
        for (final Map.Entry<String, Long> e : counts.entrySet()) {
            sb.append(sb.isEmpty() ? "" : ", ").append(e.getKey()).append(' ').append(e.getValue());
        }
        return sb.toString();
    }

    /**
     * When a class's throwables were created, as both renderers print it under {@link #WHEN}:
     * {@code +5.111s, +5.972s, +605.594s} for the first, the median and the last, one offset when
     * there was one. The per-second rate is over the whole window, so this is what tells a
     * start-up burst from a steady trickle.
     */
    public static String when(final ClassRow c, final long startNanos) {
        final String first = Durations.offset(c.firstNanos() - startNanos);
        return c.firstNanos() == c.lastNanos() ? first : first + ", " + Durations.offset(c.medianNanos() - startNanos)
                + ", " + Durations.offset(c.lastNanos() - startNanos);
    }

    /** The column {@link #when} fills. */
    public static final String WHEN = "First, median, last";

    /** What both renderers say when no throwable is in the file and the settings cannot say why. */
    public static final String NO_THROWS = "no jdk.JavaExceptionThrow events: none was created, or the event was off "
            + "(both JDK 25 settings files enable it)";

    /**
     * The setting that records every throwable created, as {@code -XX:StartFlightRecording} and
     * {@code JFR.start} take it.
     */
    public static final String ENABLE_THROWS = "jdk.JavaExceptionThrow#enabled=true";

    /**
     * What both renderers say when no throwable is in the file: when the settings show the
     * event was off, the setting that turns it on, in the form both ways of starting a
     * recording accept (the {@code profile} settings of JDK 21 leave it off; JDK 25's turn it on).
     */
    public String noThrows() {
        if (!isThrowEventOff()) {
            return NO_THROWS;
        }
        final String off = info.isEnabledAnywhere(THROW_EVENT) || info.isUnknownAnywhere(THROW_EVENT, "enabled")
                ? "the event was off in part of " + info.spanName() + " (enabled "
                        + info.inWords(info.settingOver(THROW_EVENT, "enabled"), v -> v) + "), and none was "
                        + "created while it was on"
                : "the event was off in this recording";
        return "no jdk.JavaExceptionThrow events: " + off + ". To record the throwables "
                + "created, add " + ENABLE_THROWS + " to -XX:StartFlightRecording, or to jcmd <pid> JFR.start";
    }

    /**
     * Whether the settings show {@code jdk.JavaExceptionThrow} was off, in all of the span or part of
     * it, so that its absence says nothing about that part. A part where the setting is unknown is not off.
     */
    public boolean isThrowEventOff() {
        return throwables.samples() == 0 && isOffAnywhere(THROW_EVENT);
    }

    /** Whether the settings show the event type off somewhere in the span: an {@code enabled} known false. */
    private boolean isOffAnywhere(final String eventType) {
        for (final RecordingInfo.Setting s : info.settingOver(eventType, "enabled")) {
            if (s.value() != null && !Boolean.parseBoolean(s.value())) {
                return true;
            }
        }
        return false;
    }

    /**
     * The throttle of {@code jdk.JavaExceptionThrow} for both renderers: {@link Throwables#throttle},
     * or each value with where it starts when it changed in the span; {@code null} when unthrottled.
     */
    public String throttleInWords() {
        if (throwables.throttle() == null) {
            return null;
        }
        final List<RecordingInfo.Setting> over = info.settingOver(THROW_EVENT, "throttle");
        return over.size() > 1 ? info.inWords(over, v -> v) : throwables.throttle();
    }

    private static final String THROW_EVENT = "jdk.JavaExceptionThrow";

    public HealthReport {
        findings = List.copyOf(findings);
        trends = List.copyOf(trends);
        nativeMemory = List.copyOf(nativeMemory);
        warnings = List.copyOf(warnings);
        heapAfterGc = heapAfterGc == null ? null : List.copyOf(heapAfterGc);
    }

    /** The event that records an allocation outside a TLAB, the only one that names a humongous object's site. */
    public static final String OUTSIDE_TLAB_EVENT = EventKinds.nameOf(EventKinds.OBJECT_ALLOCATION_OUTSIDE_TLAB);

    /** The settings that record each allocation outside a TLAB with its stack, as both ways to start one take them. */
    public static final String ENABLE_HUMONGOUS = OUTSIDE_TLAB_EVENT + "#enabled=true,#stackTrace=true";

    /**
     * Whether the report names {@link #ENABLE_HUMONGOUS}: no event, and the event off in part of the span
     * or with no setting at all. A part where the setting is unknown is not off.
     */
    public boolean isOutsideTlabOff() {
        return humongous.events() == 0 && (isOffAnywhere(OUTSIDE_TLAB_EVENT)
                || info.settingOver(OUTSIDE_TLAB_EVENT, "enabled").isEmpty()
                && !info.isUnknownAnywhere(OUTSIDE_TLAB_EVENT, "enabled"));
    }

    /**
     * What every renderer says where the humongous sites go when it lists none, or {@code null}
     * when it lists some: the event was off (the settings of JDK 25 leave it off), the region
     * size, and so the threshold, is unknown, or no allocation reached it.
     */
    public String humongousNote() {
        if (!humongous.sites().isEmpty()) {
            return null;
        }
        if (humongous.events() == 0) {
            final boolean unknown = info.isUnknownAnywhere(OUTSIDE_TLAB_EVENT, "enabled");
            final List<RecordingInfo.Setting> over = info.settingOver(OUTSIDE_TLAB_EVENT, "enabled");
            if (!isOutsideTlabOff()) {
                return "no " + OUTSIDE_TLAB_EVENT + " events: " + (unknown ? "the setting is unknown in part of "
                        + info.spanName() + " (enabled " + (over.isEmpty() ? "unknown" : info.inWords(over, v -> v))
                        + "), and none was made where the event was on" : "the event was on and none was made");
            }
            final String off = over.isEmpty()
                    ? "the recording has no setting for it (both JDK 25 settings files leave it off)"
                    : info.isEnabledAnywhere(OUTSIDE_TLAB_EVENT) || unknown ? "the event was off in part of "
                            + info.spanName()
                            + " (enabled " + info.inWords(info.settingOver(OUTSIDE_TLAB_EVENT, "enabled"), v -> v)
                            + ")"
                    : "the event was off in this recording";
            return "no " + OUTSIDE_TLAB_EVENT + " events: " + off + ". To list where humongous objects are "
                    + "allocated, add " + ENABLE_HUMONGOUS + " to -XX:StartFlightRecording, or to jcmd <pid> JFR.start";
        }
        if (humongous.regionBytes() == Nulls.LONG_NULL) {
            return "the threshold, half a G1 region, could not be applied: the recording has no G1HeapRegionSize "
                    + "(jdk.UnsignedLongFlag) in " + info.spanName() + ", so the collector is not G1 or the flag "
                    + "lies outside it; " + humongous.events() + " " + OUTSIDE_TLAB_EVENT + " events not listed";
        }
        return "no allocation of more than " + Bytes.format(humongous.thresholdBytes()) + " (half a G1 region) among "
                + "the " + humongous.events() + " " + OUTSIDE_TLAB_EVENT + " events";
    }

    /** What the VM operation table leaves out, in the words every renderer prints under it. */
    public static final String NO_HANDSHAKE = "JDK 25 records no handshake event: work the JVM runs on one thread at "
            + "a time through a handshake, instead of stopping them all, is not in this table";

    /** The event that records a VM operation, as every renderer names it. */
    public static final String VM_OPERATION_EVENT = EventKinds.nameOf(EventKinds.EXECUTE_VM_OPERATION);

    /** What every renderer says when the recording has no VM operation. */
    public static final String NO_VM_OPERATIONS = "no " + VM_OPERATION_EVENT + " events";

    /**
     * {@code operations of 10 ms or more}: which operations the event recorded, from its threshold;
     * empty when the settings do not say.
     */
    public String vmOperationThreshold() {
        final List<RecordingInfo.Setting> over = info.settingOver(VM_OPERATION_EVENT, "threshold");
        return over.isEmpty() ? "" : "operations of " + info.inWords(over, v -> v) + " or more";
    }

    /**
     * {@code 83 collections, 83 matched by gcId; last 120 MB}: the heap after each collection as
     * every renderer prints it beside the JSON array; empty when there is none.
     */
    public String heapAfterGcLine() {
        if (heapAfterGc == null || heapAfterGc.isEmpty()) {
            return "";
        }
        long matched = 0;
        long lastUsed = Nulls.LONG_NULL;
        for (final HeapAfterGc h : heapAfterGc) {
            if (h.usedBytes() != Nulls.LONG_NULL) {
                matched++;
                lastUsed = h.usedBytes();
            }
        }
        return heapAfterGc.size() + (heapAfterGc.size() == 1 ? " collection, " : " collections, ") + matched
                + " matched by gcId to jdk.GCHeapSummary after GC"
                + (lastUsed == Nulls.LONG_NULL ? "" : "; last " + Bytes.format(lastUsed));
    }

    /** What the comparison table is, in the words both renderers print above it. */
    public static final String COMPARED_RULE = "one row each, in the order given; a range is the first value to "
            + "the last, heap after GC the floor of the first third to the floor of the last; run health on one "
            + "for its trends and throwables; under --from/--to, Start and Span are the window's";

    /** The columns of {@code health} over several recordings, both renderers': one row per recording. */
    public static final List<String> COMPARED = List.of("Recording", "Start", "Span", "Findings", "GC paused",
            "Longest pause", "Heap after GC, floors", "Resident set", "Live threads", "Threads started", "JVM CPU",
            "Java threads CPU", "Throwables/s");

    /**
     * This report's row under {@link #COMPARED}, named {@code label}: the figures a reader puts
     * side by side for the nodes of a cluster or a JVM's successive runs. A range is the first
     * value and the last, {@code 155 MB → 2.23 GB}; heap after GC is the floor of the first third
     * and of the last, the pair that says whether what was collected came back down; a dash is
     * a figure the recording cannot give.
     */
    public Object[] comparedCells(final String label) {
        final Series heap = series(HEAP_AFTER_GC);
        final Series rss = series(RESIDENT_SET);
        final Series live = series(LIVE_THREADS);
        final Series cpu = series(JVM_CPU);
        final double span = info.span().duration();
        final double rate = throwables.rate();
        return new Object[] {label, Instant.ofEpochSecond(0, info.startNanos()).truncatedTo(ChronoUnit.SECONDS),
                Durations.format(info.span().duration()), findings.size(),
                gc.count() == 0 || span <= 0 ? "—"
                        : String.format(Locale.ROOT, "%.2f%%", 100.0 * gc.pauseNanos() / span),
                gc.count() == 0 ? "—" : Durations.format(gc.longestPauseNanos()),
                heap == null ? "—" : heap.format(heap.floorFirst()) + " → " + heap.format(heap.floorLast()),
                range(rss), range(live), threads.started() == Nulls.LONG_NULL ? "—" : threads.started(),
                cpu == null ? "—" : cpu.format(cpu.mean()),
                threadCpu.isKnown() ? String.format(Locale.ROOT, "%.1f%%", threadCpu.share() * 100) : "—",
                Double.isNaN(rate) ? "—" : String.format(Locale.ROOT, "%.1f", rate)};
    }

    /** The trend named {@code name}, or {@code null} when the recording has none. */
    public Series series(final String name) {
        for (final Series s : trends) {
            if (s.name().equals(name)) {
                return s;
            }
        }
        return null;
    }

    private static String range(final Series s) {
        return s == null ? "—" : s.format(s.start()) + " → " + s.format(s.end());
    }

    /** What the native memory table is, in the words both renderers print above it. */
    public static final String NATIVE_MEMORY_RULE = "committed, by NMT category, from jdk.NativeMemoryUsage; the total "
            + "first. Resident set minus committed heap is not native growth: the heap becomes resident as it is "
            + "touched";

    /** The trend whose floor says the heap kept what it collected. */
    public static final String HEAP_AFTER_GC = "Heap after GC";
    /** The trend of the JVM's own CPU figure, {@code jdk.CPULoad}'s user and system. */
    public static final String JVM_CPU = "JVM CPU";
    public static final String RESIDENT_SET = "Resident set";
    public static final String LIVE_THREADS = "Live threads";

    /**
     * What both renderers say under the trends when the floor of heap after GC rose from the
     * first third of the window to the last: that the recording can say how much stayed, not
     * what holds it. {@code jdk.OldObjectSample} names where surviving objects were allocated,
     * which on one recording pointed at the code creating messages and not at the queue that
     * kept 510 000 of them; what holds an object is in a class histogram or a heap dump. Empty
     * when the floor did not rise as the trends print it: a rise their three figures round
     * away (748 MB to 748 MB, 204 KB on a flat heap) is not one to explain.
     */
    public String heapNote() {
        final Series s = series(HEAP_AFTER_GC);
        if (s == null || !(s.floorLast() > s.floorFirst())
                || s.format(s.floorLast()).equals(s.format(s.floorFirst()))) {
            return "";
        }
        return "The floor of heap after GC rose by " + Bytes.format((long) (s.floorLast() - s.floorFirst()))
                + ". What holds it is not in a JFR recording (jdk.OldObjectSample names where objects were "
                + "allocated, not what keeps them): jcmd <pid> GC.class_histogram, or a heap dump, says that.";
    }

    /**
     * {@code Java threads used 8.6% of the JVM's CPUs (jdk.ThreadCPULoad, 9208 readings; ...)}, as
     * both renderers print it under the trends; empty without readings.
     */
    public String threadCpuLine() {
        if (!threadCpu.isKnown()) {
            return "";
        }
        return String.format(Locale.ROOT,
                "Java threads used %.1f%% of the JVM's CPUs (jdk.ThreadCPULoad, %d reading%s%s)",
                threadCpu.share() * 100, threadCpu.readings(), threadCpu.readings() == 1 ? "" : "s",
                leftOut(threadCpu.leftOut()));
    }

    /**
     * {@code ; 20 readings left out ...}: what the CPU figures could not count, as every
     * renderer says it; empty when nothing was left out.
     */
    public static String leftOut(final long readings) {
        return readings == 0 ? "" : String.format(Locale.ROOT, "; %d reading%s left out: of threads whose "
                + "start is not in the file, read before any evaluation the file shows (alive before the recording) "
                + "or in a recording without jdk.ThreadStart, which cover a stretch not in the file; and of threads "
                + "native code attached, up to the first below one core, which hold CPU the native thread used "
                + "before the attach", readings,
                readings == 1 ? "" : "s");
    }

    /**
     * One condition the JVM reports about itself: code ran out of direct memory, it found no
     * room in the heap to copy live objects to, collected the whole heap in a pause, missed its own goals,
     * left a thread asleep long past its timeout, or was made to collect by something other than a full
     * young generation.
     *
     * @param count      how many times it happened in the window
     * @param firstNanos when it first happened, epoch nanoseconds; {@code Nulls.LONG_NULL} for a
     *                   finding about the window as a whole
     * @param lastNanos  when it last happened, likewise
     * @param text       the sentence both renderers print
     */
    public record Finding(Kind kind, long count, long firstNanos, long lastNanos, String text) {

        /**
         * The order is the ranking: an error the application saw before a GC it paid for, and
         * a heap with no room left before a heap merely collected whole. The JVM's own
         * {@code OutOfMemoryError} (the heap, metaspace) and {@code StackOverflowError} are
         * never recorded, as the JVM makes them without running their constructors; an
         * evacuation failure is the step before the first.
         */
        public enum Kind {
            OUT_OF_MEMORY,
            EVACUATION_FAILED,
            FULL_GC,
            GC_TIME_OVER_GOAL,
            PAUSE_OVER_TARGET,
            LATE_WAKEUP,
            HUMONGOUS_ALLOCATION,
            METASPACE_GC,
            SYSTEM_GC
        }
    }

    /**
     * The collector's account of the window.
     *
     * @param collections      per collector name ({@code G1New}, {@code G1Old}, {@code G1Full}), most first
     * @param causes           per cause ({@code G1 Evacuation Pause}), most first; a G1 concurrent cycle
     *                         ({@code G1Old}) is left out, as it carries the cause of the pause that started it
     * @param oldCycles        old-generation collections ({@code jdk.OldGarbageCollection}): for G1 the
     *                         concurrent marking cycles, which are routine, and every full collection
     * @param pauseNanos       the stop-the-world time, summed over every collection
     * @param longestPauseNanos the longest single pause
     * @param gcTimeRatio      the JVM's {@code GCTimeRatio}: it aims to spend at most
     *                         {@code 1 / (1 + ratio)} of the time collecting; {@code Nulls.INT_NULL} unknown
     * @param pauseTargetNanos {@code MaxGCPauseMillis}, when the collector has one; {@code Nulls.LONG_NULL} unset
     * @param maxHeapBytes     the heap's maximum size; {@code Nulls.LONG_NULL} unknown
     */
    public record Gc(Map<String, Long> collections, Map<String, Long> causes, long oldCycles, long pauseNanos,
                     long longestPauseNanos, int gcTimeRatio, long pauseTargetNanos, long maxHeapBytes) {

        public Gc {
            collections = ordered(collections);
            causes = ordered(causes);
        }

        /** Why the causes add up to fewer than the collections, when they do; empty otherwise. */
        public String causesNote() {
            return collections.containsKey(CONCURRENT_CYCLE) ? " (a G1 concurrent cycle carries the cause of the pause "
                    + "that started it and is not counted again)" : "";
        }

        public long count() {
            long n = 0;
            for (final long c : collections.values()) {
                n += c;
            }
            return n;
        }
    }

    /**
     * How one quantity moved across the window. The floor of a third is its lowest value
     * there: a heap after GC that leaks has a floor that rises from the first third to the
     * last, while one that is merely busy has peaks that come and go.
     *
     * @param name       {@code Heap after GC}
     * @param unit       what the values are
     * @param points     how many observations
     * @param floorFirst the lowest value in the first third of the observations; NaN under three
     * @param floorLast  the lowest value in the last third; NaN under three
     */
    public record Series(String name, Unit unit, int points, double start, double end, double min, double max,
                         double mean, double floorFirst, double floorLast) {

        public enum Unit {
            BYTES,
            COUNT,
            /** A share of the machine's CPU, 0 to 1. */
            FRACTION
        }

        /** One value as both renderers print it; a dash for a value the series does not have. */
        public String format(final double value) {
            if (Double.isNaN(value)) {
                return "—";
            }
            return switch (unit) {
                case BYTES -> Bytes.format((long) value);
                case COUNT -> String.format(Locale.ROOT, "%.0f", value);
                case FRACTION -> String.format(Locale.ROOT, "%.1f%%", value * 100);
            };
        }
    }

    /**
     * @param started threads started over the window, from the JVM's own running total
     *                ({@code jdk.JavaThreadStatistics}); {@code Nulls.LONG_NULL} unknown
     * @param peak    the most threads alive at once since the JVM started; {@code Nulls.LONG_NULL} unknown
     */
    public record Threads(long started, long peak) {

        /**
         * {@code 54 threads started in the window; at most 113 alive at once since the JVM
         * started}, as both renderers print it; empty when the starts are unknown.
         */
        public String sentence() {
            if (started == Nulls.LONG_NULL) {
                return "";
            }
            return started + (started == 1 ? " thread" : " threads") + " started in the window"
                    + (peak == Nulls.LONG_NULL ? "" : "; at most " + peak + " alive at once since the JVM started");
        }
    }

    /**
     * The throwables created in the window. JFR emits {@code jdk.JavaExceptionThrow} in the
     * {@code Throwable} constructor, so this counts creations: an object built only to capture
     * a stack trace counts, and a rethrow does not count again.
     *
     * @param created      every throwable created in the window, from {@code jdk.ExceptionStatistics}'
     *                     running total, with the second count the JDK gives each {@code Error} taken
     *                     back out; {@code Nulls.LONG_NULL} unknown
     * @param createdNanos the stretch that total covers, between its first and last reading
     * @param samples      {@code jdk.JavaExceptionThrow} events, one per throwable (an {@code Error}'s
     *                     second is skipped): every throwable when not throttled
     * @param throttle     the event's throttle ({@code 300/s}), or {@code null}: a throttled event is a sample
     * @param byClass      most first
     * @param bySite       most first
     * @param errors       {@code jdk.JavaErrorThrow} per class: the {@code Error}s, which are the ones
     *                     that end requests or threads
     * @param siteRule     what a site in {@code bySite} is, in the words the renderers print: see
     *                     {@link HealthReport#siteRule(SiteKey)}
     */
    public record Throwables(long created, long createdNanos, long samples, String throttle, List<ClassRow> byClass,
                             List<SiteRow> bySite, Map<String, Long> errors, String siteRule) {

        public Throwables {
            byClass = List.copyOf(byClass);
            bySite = List.copyOf(bySite);
            errors = ordered(errors);
        }

        /** Throwables created per second, exact; NaN when the running total was not recorded twice. */
        public double rate() {
            return created == Nulls.LONG_NULL || createdNanos <= 0 ? Double.NaN
                    : created * 1e9 / createdNanos;
        }
    }

    /**
     * @param className the JVM name of the throwable's class
     * @param samples   the events of that class
     * @param share     of all the events
     * @param message   the message of the first event of the class, as an example; {@code null} when that
     *                  one had none
     * @param firstNanos  when the first of them was created, epoch nanoseconds
     * @param medianNanos when half of them had been: a start-up burst has it near the first, a
     *                    steady rate near the middle of the window, whatever straggler comes last
     * @param lastNanos   when the last was
     */
    public record ClassRow(String className, long samples, double share, String message, long firstNanos,
                           long medianNanos, long lastNanos) {
    }

    /**
     * @param site      the frame {@link Throwables#siteRule()} names, by default the first frame outside the
     *                  JDK below the throwable's own construction, as {@code package.Class.method}; the
     *                  first frame there when every one is the JDK's
     * @param className the throwable's class: one site can create several
     * @param stack     the first stack seen there, from the end of the throwable's construction down
     */
    public record SiteRow(String site, String className, long samples, double share, Stack stack) {
    }

    /**
     * The allocations of more than half a G1 region, which G1 puts straight into the old generation as
     * humongous objects, read from {@code jdk.ObjectAllocationOutsideTLAB}.
     *
     * @param regionBytes G1's region size, from the {@code G1HeapRegionSize} flag ({@code jdk.UnsignedLongFlag});
     *                    {@code Nulls.LONG_NULL} when the file does not hold it: not G1, or the flag outside the
     *                    window
     * @param events      the outside-TLAB events read, whatever their size
     * @param sites       where the allocations of more than half a region were made, by the site key, most bytes
     *                    first; empty when the region size is unknown
     */
    public record Humongous(long regionBytes, long events, List<AllocationSite> sites) {

        public Humongous {
            sites = List.copyOf(sites);
        }

        /** Half a region: G1 makes an object larger than this humongous; {@code Nulls.LONG_NULL} unknown. */
        public long thresholdBytes() {
            return regionBytes == Nulls.LONG_NULL ? Nulls.LONG_NULL : regionBytes / 2;
        }

        /** What the sites were judged by, in the words every renderer prints above them. */
        public String basis() {
            final String size = regionBytes == Nulls.LONG_NULL ? "more than half a G1 region"
                    : "more than " + Bytes.format(thresholdBytes()) + ", half a " + Bytes.format(regionBytes)
                            + " G1 region";
            return OUTSIDE_TLAB_EVENT + ", " + size + ", of " + events + " events read";
        }
    }

    /**
     * @param site  the frame the site key names, {@code package.Class.method}
     * @param bytes the bytes allocated there in objects of more than half a region
     * @param count how many such objects
     * @param stack the first stack seen there
     */
    public record AllocationSite(String site, long bytes, long count, Stack stack) {
    }

    /**
     * The VM operations of the window, from {@code jdk.ExecuteVMOperation}.
     *
     * @param events      every operation event read
     * @param byOperation one row per operation, the most total time first
     */
    public record VmOperations(long events, List<VmOperation> byOperation) {

        public VmOperations {
            byOperation = List.copyOf(byOperation);
        }
    }

    /**
     * @param operation    the operation's name, {@code G1CollectForAllocation}
     * @param count        how many ran
     * @param totalNanos   their time inside the span, summed
     * @param longestNanos the longest of them inside the span
     * @param atSafepoint  how many ran at a safepoint, with every Java thread stopped
     */
    public record VmOperation(String operation, long count, long totalNanos, long longestNanos, long atSafepoint) {

        /** {@code yes}, {@code no} or {@code 3 of 5}: whether they ran at a safepoint, as the renderers say it. */
        public String safepoint() {
            return atSafepoint == count ? "yes" : atSafepoint == 0 ? "no" : atSafepoint + " of " + count;
        }
    }

    /**
     * The call paths that created the throwables of the classes {@code --throwable} names.
     *
     * @param glob    the option as given
     * @param classes one entry per matching class, the most events first
     */
    public record ThrowablePaths(String glob, List<ClassPaths> classes) {

        public ThrowablePaths {
            classes = List.copyOf(classes);
        }
    }

    /**
     * @param className the JVM name of the class
     * @param count     its {@code jdk.JavaExceptionThrow} events
     * @param paths     the distinct paths below the throwable's own construction, the most events first
     */
    public record ClassPaths(String className, long count, List<PathRow> paths) {

        public ClassPaths {
            paths = List.copyOf(paths);
        }
    }

    /**
     * One call path: the stack from the frame the site key names down, frames compared by the
     * key's names, so {@code --lines} splits a path by line and {@code --app} starts it in the
     * application.
     *
     * @param site  the path's first frame, as the site key names it
     * @param count the events that came down this path
     * @param stack the path, its site on top
     */
    public record PathRow(String site, long count, Stack stack) {
    }

    /**
     * The heap after one collection.
     *
     * @param gcId      the collection's id
     * @param atNanos   when the heap was measured, epoch nanoseconds: the {@code jdk.GCHeapSummary} after the
     *                  collection, else the collection's end
     * @param usedBytes the heap used then; {@code Nulls.LONG_NULL} when no summary has the collection's id
     */
    public record HeapAfterGc(long gcId, long atNanos, long usedBytes) {
    }

    /** An unmodifiable copy that keeps the order it was given: most first. */
    private static Map<String, Long> ordered(final Map<String, Long> counts) {
        return Collections.unmodifiableMap(new LinkedHashMap<>(counts));
    }
}
