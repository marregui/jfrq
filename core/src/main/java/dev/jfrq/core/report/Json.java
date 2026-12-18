// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.report;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

import dev.jfrq.core.alloc.AllocationDiff;
import dev.jfrq.core.alloc.AllocationReport;
import dev.jfrq.core.coll.Nulls;
import dev.jfrq.core.health.HealthReport;
import dev.jfrq.core.health.ThreadCpu;
import dev.jfrq.core.hot.HotReport;
import dev.jfrq.core.io.IoReport;
import dev.jfrq.core.jfr.OutsideSpan;
import dev.jfrq.core.jfr.RecordingInfo;
import dev.jfrq.core.locks.ContentionReport;
import dev.jfrq.core.locks.Wait;
import dev.jfrq.core.model.Frame;
import dev.jfrq.core.model.SiteKey;
import dev.jfrq.core.model.Stack;
import dev.jfrq.core.model.ThreadRef;
import dev.jfrq.core.procs.ProcessReport;
import dev.jfrq.core.stalls.Meanwhile;
import dev.jfrq.core.stalls.Stall;
import dev.jfrq.core.stalls.StallCollector;
import dev.jfrq.core.stalls.StallReport;
import dev.jfrq.core.stalls.Timeline.Pause;
import dev.jfrq.core.timeline.TimelineReport;
import dev.jfrq.core.util.Count;
import dev.jfrq.core.waits.WaitReport;

/**
 * The reports as JSON, for a program rather than a person: {@code --json}. Built from the same
 * report objects as the text and the HTML, and bounded by the same {@code --top}, so the three
 * cannot disagree; every list that was cut says how many it had.
 *
 * <p>The field names are the contract, described in {@code docs/JSON.md} and versioned by
 * {@link #SCHEMA}: a field is added without a version change, and renamed, removed or given
 * another meaning only with one. Units are in the names ({@code durationNanos}, {@code bytes},
 * {@code bytesPerSecond}); instants are ISO-8601 in UTC, with {@code offsetNanos} from the
 * recording's start beside them; a value the recording cannot give is {@code null}, never 0.
 */
public final class Json {

    /** The schema version: bumped when a field is renamed, removed or changes meaning. */
    public static final int SCHEMA = 2;
    /** Frames per stack, as the HTML report prints them; the culprit is named apart when deeper. */
    static final int STACK_FRAMES = 12;

    private Json() {
    }

    // --------------------------------------------------------------------------- health

    public static String health(final HealthReport r, final int top, final int sites, final String version) {
        final Writer w = envelope("health", version, r.info());
        healthFields(w, r, top, sites);
        return w.finish();
    }

    /**
     * {@code health} over several recordings: the envelope without a recording, and a
     * {@code reports} array of one {@code health} document each, minus the fields the envelope
     * already gives, in the order given.
     */
    public static String healthCompared(final List<HealthReport> reports, final int top, final int sites,
                                        final String version) {
        final Writer w = new Writer();
        w.object();
        w.name("tool").value("jfrq");
        w.name("version").value(version);
        w.name("schema").value(SCHEMA);
        w.name("command").value("health");
        w.name("reports").array();
        for (final HealthReport r : reports) {
            w.object();
            recording(w, r.info());
            healthFields(w, r, top, sites);
            w.end();
        }
        w.end();
        return w.finish();
    }

    private static void series(final Writer w, final HealthReport.Series s) {
        w.object();
        w.name("series").value(s.name());
        w.name("unit").value(s.unit().name());
        w.name("points").value(s.points());
        w.name("start").value(s.start());
        w.name("end").value(s.end());
        w.name("min").value(s.min());
        w.name("max").value(s.max());
        w.name("mean").value(s.mean());
        w.name("floorFirstThird").value(s.floorFirst());
        w.name("floorLastThird").value(s.floorLast());
        w.end();
    }

    /** Every field of a {@code health} document after its envelope. */
    private static void healthFields(final Writer w, final HealthReport r, final int top, final int sites) {
        w.name("warnings").strings(r.warnings());
        w.name("findings").array();
        for (final HealthReport.Finding f : r.findings()) {
            w.object();
            w.name("kind").value(f.kind().name());
            w.name("count").value(f.count());
            w.name("first").value(f.firstNanos() == Nulls.LONG_NULL ? null : iso(f.firstNanos()));
            w.name("firstOffsetNanos").value(f.firstNanos() == Nulls.LONG_NULL ? Nulls.LONG_NULL
                    : f.firstNanos() - r.info().originNanos());
            w.name("last").value(f.lastNanos() == Nulls.LONG_NULL ? null : iso(f.lastNanos()));
            w.name("lastOffsetNanos").value(f.lastNanos() == Nulls.LONG_NULL ? Nulls.LONG_NULL
                    : f.lastNanos() - r.info().originNanos());
            w.name("text").value(f.text());
            w.end();
        }
        w.end();
        final HealthReport.Gc gc = r.gc();
        // A count of 0 is a count only when the event was recorded, all of the span: otherwise the file cannot say.
        final boolean collected = gc.count() > 0 || r.info().isEnabledThroughout("jdk.GarbageCollection");
        w.name("gc").object();
        w.name("collections").value(collected ? gc.count() : Nulls.LONG_NULL);
        w.name("byCollector").object();
        for (final Map.Entry<String, Long> e : gc.collections().entrySet()) {
            w.name(e.getKey()).value(e.getValue());
        }
        w.end();
        w.name("byCause").object();
        for (final Map.Entry<String, Long> e : gc.causes().entrySet()) {
            w.name(e.getKey()).value(e.getValue());
        }
        w.end();
        w.name("oldCycles").value(gc.oldCycles() > 0 || r.info().isEnabledThroughout("jdk.OldGarbageCollection")
                ? gc.oldCycles() : Nulls.LONG_NULL);
        w.name("pauseNanos").value(collected ? gc.pauseNanos() : Nulls.LONG_NULL);
        w.name("pauseShare").value(collected && r.info().span().duration() > 0
                ? (double) gc.pauseNanos() / r.info().span().duration() : Double.NaN);
        w.name("longestPauseNanos").value(collected ? gc.longestPauseNanos() : Nulls.LONG_NULL);
        w.name("gcTimeRatio").value(intOrNull(gc.gcTimeRatio()));
        w.name("pauseTargetNanos").value(gc.pauseTargetNanos());
        w.name("maxHeapBytes").value(gc.maxHeapBytes());
        w.end();
        w.name("trends").array();
        for (final HealthReport.Series s : r.trends()) {
            series(w, s);
        }
        w.end();
        w.name("threadsStarted").value(r.threads().started());
        w.name("threadsPeak").value(r.threads().peak());
        final ThreadCpu.Result cpu = r.threadCpu();
        w.name("threadCpu").object();
        w.name("share").value(cpu.share());
        w.name("readings").value(cpu.isKnown() ? cpu.readings() : Nulls.LONG_NULL);
        w.name("readingsLeftOut").value(cpu.isKnown() ? cpu.leftOut() : Nulls.LONG_NULL);
        w.end();
        w.name("nativeMemory").array();
        for (final HealthReport.Series s : top(r.nativeMemory(), top + 1L)) {
            series(w, s);
        }
        w.end();
        w.name("nativeMemoryCategories").value(Math.max(0, r.nativeMemory().size() - 1));
        final HealthReport.Throwables t = r.throwables();
        w.name("throwables").object();
        w.name("created").value(t.created());
        w.name("createdNanos").value(t.created() == Nulls.LONG_NULL ? Nulls.LONG_NULL : t.createdNanos());
        w.name("perSecond").value(t.rate());
        final boolean thrown = t.samples() > 0 || r.info().isEnabledThroughout("jdk.JavaExceptionThrow");
        w.name("events").value(thrown ? t.samples() : Nulls.LONG_NULL);
        w.name("throttle").value(t.throttle());
        settingChanges(w, r.info(), "throttleChanges", "throttle", "jdk.JavaExceptionThrow");
        w.name("enableWith").value(r.isThrowEventOff() ? HealthReport.ENABLE_THROWS : null);
        w.name("errors").object();
        for (final Map.Entry<String, Long> e : t.errors().entrySet()) {
            w.name(e.getKey()).value(e.getValue());
        }
        w.end();
        w.name("classesFound").value(thrown ? t.byClass().size() : Nulls.LONG_NULL);
        w.name("byClass").array();
        for (final HealthReport.ClassRow c : top(t.byClass(), top)) {
            w.object();
            w.name("class").value(c.className());
            w.name("events").value(c.samples());
            w.name("share").value(c.share());
            w.name("perSecond").value(c.share() * t.rate());
            w.name("first").value(iso(c.firstNanos()));
            w.name("firstOffsetNanos").value(c.firstNanos() - r.info().originNanos());
            w.name("medianOffsetNanos").value(c.medianNanos() - r.info().originNanos());
            w.name("last").value(iso(c.lastNanos()));
            w.name("lastOffsetNanos").value(c.lastNanos() - r.info().originNanos());
            w.name("message").value(c.message());
            w.end();
        }
        w.end();
        w.name("sitesFound").value(thrown ? t.bySite().size() : Nulls.LONG_NULL);
        w.name("bySite").array();
        for (final HealthReport.SiteRow s : top(t.bySite(), top)) {
            w.object();
            w.name("site").value(s.site());
            w.name("class").value(s.className());
            w.name("events").value(s.samples());
            w.name("share").value(s.share());
            stack(w, s.stack());
            w.end();
        }
        w.end();
        w.end();
        humongous(w, r, sites);
        vmOperations(w, r, top);
        throwablePaths(w, r, top, sites);
        heapAfterGc(w, r);
    }

    /** The humongous allocation sites, {@code sites} of them, the most bytes first. */
    private static void humongous(final Writer w, final HealthReport r, final int sites) {
        final HealthReport.Humongous h = r.humongous();
        w.name("humongous").object();
        w.name("regionBytes").value(h.regionBytes());
        w.name("thresholdBytes").value(h.thresholdBytes());
        w.name("events").value(h.events());
        w.name("enableWith").value(r.isOutsideTlabOff() ? HealthReport.ENABLE_HUMONGOUS : null);
        w.name("note").value(r.humongousNote());
        w.name("sitesFound").value(h.sites().size());
        w.name("sites").array();
        for (final HealthReport.AllocationSite s : top(h.sites(), sites)) {
            w.object();
            w.name("site").value(s.site());
            w.name("bytes").value(s.bytes());
            w.name("count").value(s.count());
            stack(w, s.stack());
            w.end();
        }
        w.end();
        w.end();
    }

    /** The VM operations, {@code top} of them, the most total time first. */
    private static void vmOperations(final Writer w, final HealthReport r, final int top) {
        final HealthReport.VmOperations v = r.vmOperations();
        w.name("vmOperations").object();
        w.name("events").value(v.events());
        w.name("operationsFound").value(v.byOperation().size());
        final String threshold = r.vmOperationThreshold();
        w.name("threshold").value(threshold.isEmpty() ? null : threshold);
        w.name("note").value(HealthReport.NO_HANDSHAKE);
        w.name("byOperation").array();
        for (final HealthReport.VmOperation o : top(v.byOperation(), top)) {
            w.object();
            w.name("operation").value(o.operation());
            w.name("count").value(o.count());
            w.name("totalNanos").value(o.totalNanos());
            w.name("longestNanos").value(o.longestNanos());
            w.name("atSafepoint").value(o.atSafepoint());
            w.end();
        }
        w.end();
        w.end();
    }

    /** The creating paths of the classes {@code --throwable} names; {@code null} without it. */
    private static void throwablePaths(final Writer w, final HealthReport r, final int top, final int sites) {
        final HealthReport.ThrowablePaths p = r.throwablePaths();
        w.name("throwablePaths");
        if (p == null) {
            w.nullValue();
            return;
        }
        w.object();
        w.name("glob").value(p.glob());
        w.name("classesFound").value(p.classes().size());
        w.name("classes").array();
        for (final HealthReport.ClassPaths c : top(p.classes(), top)) {
            w.object();
            w.name("class").value(c.className());
            w.name("events").value(c.count());
            w.name("pathsFound").value(c.paths().size());
            w.name("paths").array();
            for (final HealthReport.PathRow row : top(c.paths(), sites)) {
                w.object();
                w.name("site").value(row.site());
                w.name("events").value(row.count());
                stack(w, row.stack());
                w.end();
            }
            w.end();
            w.end();
        }
        w.end();
        w.end();
    }

    /** The heap used after each collection, by GC id; {@code null} without {@code jdk.GCHeapSummary}. */
    private static void heapAfterGc(final Writer w, final HealthReport r) {
        w.name("heapAfterGc");
        if (r.heapAfterGc() == null) {
            w.nullValue();
            return;
        }
        w.array();
        for (final HealthReport.HeapAfterGc h : r.heapAfterGc()) {
            w.object();
            w.name("gcId").value(h.gcId());
            w.name("atOffsetNanos").value(h.atNanos() - r.info().originNanos());
            w.name("usedBytes").value(h.usedBytes());
            w.end();
        }
        w.end();
    }

    // ----------------------------------------------------------------------------- info

    public static String info(final RecordingInfo info, final ThreadCensus.Result census, final String version) {
        return info(info, census, null, Integer.MAX_VALUE, version);
    }

    /**
     * {@code info}, its event types and thread families cut at {@code top}, with {@code starts}
     * when {@code --thread} was given; {@code "starts": null} otherwise.
     */
    public static String info(final RecordingInfo info, final ThreadCensus.Result census,
                              final RecordingSummary.Starts starts, final int top, final String version) {
        final Writer w = envelope("info", version, info);
        w.name("threadsSeen").value(info.threads().size());
        w.name("threadsAlive").object();
        w.name("atStart").value(size(census.aliveAtStart()));
        w.name("started").value(census.starts());
        w.name("ended").value(census.ends());
        w.name("atEnd").value(size(census.aliveAtEnd()));
        w.end();
        w.name("settingsKnown").value(info.hasSettings());
        w.name("thresholded").strings(List.of(RecordingSummary.thresholded(info)));
        w.name("throttled").strings(List.of(RecordingSummary.throttled(info)));
        final List<Map.Entry<String, Long>> byCount = new ArrayList<>(info.eventCounts().entrySet());
        byCount.sort(Map.Entry.<String, Long>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()));
        w.name("eventTypesFound").value(byCount.size());
        w.name("eventTypes").array();
        for (final Map.Entry<String, Long> e : top(byCount, top)) {
            final String type = e.getKey();
            w.object();
            w.name("type").value(type);
            w.name("count").value(e.getValue());
            w.name("enabled").value(info.setting(type, "enabled").map(Boolean::parseBoolean).orElse(null));
            w.name("thresholdNanos").value(info.thresholdNanos(type));
            w.name("period").value(info.setting(type, "period").orElse(null));
            w.name("periodNanos").value(info.periodNanos(type));
            w.name("throttle").value(info.throttle(type).orElse(null));
            changes(w, info, type);
            w.end();
        }
        w.end();
        final List<RecordingSummary.Family> families = RecordingSummary.threadFamilies(info, census);
        w.name("threadFamiliesFound").value(families.size());
        w.name("threadFamilies").array();
        for (final RecordingSummary.Family f : top(families, top)) {
            w.object();
            w.name("family").value(f.name());
            w.name("glob").value(f.count() > 1 ? RecordingSummary.glob(f.example())
                    : RecordingSummary.literal(f.example()));
            w.name("threads").value(f.count());
            w.name("seen").value(f.seen());
            w.name("virtual").value(f.virtual());
            w.name("aliveAtStart").value(intOrNull(f.aliveAtStart()));
            w.name("started").value(intOrNull(f.started()));
            w.name("ended").value(intOrNull(f.ended()));
            w.name("aliveAtEnd").value(intOrNull(f.aliveAtEnd()));
            w.name("attached").value(intOrNull(f.attached()));
            w.name("cpuShare").value(f.cpu());
            w.name("example").value(f.example());
            w.name("alsoMatches").strings(f.alsoMatches());
            w.end();
        }
        w.end();
        final ThreadCpu.Result cpu = census.cpu();
        w.name("threadCpu").object();
        w.name("share").value(cpu.share());
        w.name("readings").value(cpu.isKnown() ? cpu.readings() : Nulls.LONG_NULL);
        w.name("readingsLeftOut").value(cpu.isKnown() ? cpu.leftOut() : Nulls.LONG_NULL);
        w.end();
        w.name("starts");
        if (starts == null) {
            w.nullValue();
        } else {
            starts(w, starts, info);
        }
        return w.finish();
    }

    /**
     * {@code changes}, only for an event type a setting of which changed in the span: each value of
     * each such setting with where it starts to apply ({@link RecordingInfo#settingOver}), in setting
     * name order. The fields beside it hold the value in force at the span's end, as they did before
     * a setting could change. A setting unknown in part of the span is listed too: {@code null} from
     * where it is unknown.
     */
    private static void changes(final Writer w, final RecordingInfo info, final String type) {
        boolean open = false;
        for (final String name : info.settings().getOrDefault(type, Map.of()).keySet()) {
            final List<RecordingInfo.Setting> over = info.settingOver(type, name);
            if (over.size() < 2) {
                continue;
            }
            if (!open) {
                w.name("changes").array();
                open = true;
            }
            for (final RecordingInfo.Setting s : over) {
                w.object();
                w.name("setting").value(name);
                w.name("atOffsetNanos").value(s.atNanos() - info.originNanos());
                w.name("value").value(s.value());
                w.end();
            }
        }
        if (open) {
            w.end();
        }
    }

    /**
     * {@code field}, only when {@code setting} changed in the span for one of {@code types}: per such type,
     * each value with where it starts to apply ({@link RecordingInfo#settingOver}), {@code null} where unknown. The
     * value printed beside it stays the one in force at the span's end.
     */
    private static void settingChanges(final Writer w, final RecordingInfo info, final String field,
            final String setting, final String... types) {
        boolean open = false;
        for (final String type : types) {
            final List<RecordingInfo.Setting> over = info.settingOver(type, setting);
            if (over.size() < 2) {
                continue;
            }
            if (!open) {
                w.name(field).object();
                open = true;
            }
            w.name(type).array();
            for (final RecordingInfo.Setting s : over) {
                w.object();
                w.name("atOffsetNanos").value(s.atNanos() - info.originNanos());
                w.name("value").value(s.value());
                w.end();
            }
            w.end();
        }
        if (open) {
            w.end();
        }
    }

    private static void starts(final Writer w, final RecordingSummary.Starts s, final RecordingInfo info) {
        w.object();
        w.name("glob").value(s.glob());
        w.name("threads").value(s.threads());
        w.name("starts").value(s.starts());
        w.name("attached").value(s.attached());
        w.name("first").value(s.starts() == 0 ? null : iso(s.firstNanos()));
        w.name("firstOffsetNanos").value(s.starts() == 0 ? Nulls.LONG_NULL : s.firstNanos() - info.originNanos());
        w.name("last").value(s.starts() == 0 ? null : iso(s.lastNanos()));
        w.name("lastOffsetNanos").value(s.starts() == 0 ? Nulls.LONG_NULL : s.lastNanos() - info.originNanos());
        w.name("peaks").array();
        for (final RecordingSummary.Peak p : List.of(s.burst(), s.second())) {
            w.object();
            w.name("windowNanos").value(p.windowNanos());
            w.name("count").value(p.count());
            w.name("start").value(p.count() == 0 ? null : iso(p.startNanos()));
            w.name("offsetNanos").value(p.count() == 0 ? Nulls.LONG_NULL : p.startNanos() - info.originNanos());
            w.end();
        }
        w.end();
        w.name("creatorsFound").value(s.creatorsFound());
        w.name("creators").array();
        for (final RecordingSummary.Creator c : s.creators()) {
            w.object();
            w.name("site").value(c.site());
            w.name("starts").value(c.starts());
            w.name("share").value(c.share());
            w.name("parents").strings(names(c.parents()));
            stack(w, c.stack());
            w.end();
        }
        w.end();
        w.end();
    }

    /**
     * {@code outsideSpan}: how many reported events a whole read counted with time before the span's start and
     * past its end, and that time; zeros when none, and always on a windowed read.
     */
    private static void outsideSpan(final Writer w, final OutsideSpan o) {
        w.name("outsideSpan").object();
        w.name("beforeStart").value(o.beforeStart());
        w.name("beforeStartNanos").value(o.beforeStartNanos());
        w.name("pastEnd").value(o.pastEnd());
        w.name("pastEndNanos").value(o.pastEndNanos());
        w.end();
    }

    // --------------------------------------------------------------------------- stalls

    public static String stalls(final StallReport r, final int top, final String version) {
        final Writer w = envelope("stalls", version, r.info());
        final RecordingInfo info = r.info();
        w.name("gapNanos").value(r.gapNanos());
        // How far short of its timeout a sleep or park may read and still be a timer waiting it out.
        w.name("timerMargin").value(1.0 / StallCollector.TIMER_MARGIN_PARTS);
        outsideSpan(w, r.outside());
        w.name("samplingPeriodNanos").object();
        w.name("java").value(info.periodNanos("jdk.ExecutionSample"));
        w.name("native").value(info.periodNanos("jdk.NativeMethodSample"));
        w.end();
        w.name("thresholdNanos").object();
        for (final String type : new String[] {"jdk.JavaMonitorEnter", "jdk.ThreadPark", "jdk.JavaMonitorWait",
                "jdk.ThreadSleep", "jdk.SocketRead", "jdk.SocketWrite", "jdk.FileRead", "jdk.FileWrite"}) {
            w.name(type).value(info.thresholdNanos(type));
        }
        w.end();
        settingChanges(w, info, "samplingPeriodChanges", "period", "jdk.ExecutionSample", "jdk.NativeMethodSample");
        settingChanges(w, info, "thresholdChanges", "threshold", "jdk.JavaMonitorEnter", "jdk.ThreadPark",
                "jdk.JavaMonitorWait", "jdk.ThreadSleep", "jdk.SocketRead", "jdk.SocketWrite", "jdk.FileRead",
                "jdk.FileWrite");
        w.name("threadsMatched").value(r.threads().size());
        w.name("unseenHeadline").value(r.unseenHeadline());
        w.name("unseen").strings(r.unseen());
        w.name("warnings").strings(r.warnings());
        w.name("byVerdict").array();
        for (final StallReport.VerdictSummary v : r.byVerdict()) {
            w.object();
            w.name("verdict").value(v.verdict().name());
            w.name("stalls").value(v.count());
            w.name("stalledNanos").value(v.totalNanos());
            w.name("worstNanos").value(v.worstNanos());
            w.end();
        }
        w.end();
        final List<StallReport.ThreadSummary> stalled = r.stalledThreads();
        final List<StallReport.ThreadSummary> shown = top(stalled, top);
        w.name("threadsWithStalls").value(stalled.size());
        w.name("threadsWithoutStalls").value(r.threads().size() - stalled.size());
        w.name("threads").array();
        final Function<ThreadRef, Series> timelines = r.timelines();
        for (final StallReport.ThreadSummary t : shown) {
            w.object();
            thread(w, t.thread());
            w.name("samples").value(t.samples());
            w.name("javaCadenceNanos").value(positiveOrNull(t.javaCadenceNanos()));
            w.name("nativeCadenceNanos").value(positiveOrNull(t.nativeCadenceNanos()));
            w.name("sight").value(t.sight().name());
            w.name("unseenBelowNanos").value(t.sight() == StallReport.Sight.CLEAR ? null
                    : positiveOrNull(t.unseenBelowNanos()));
            w.name("stalls").value(t.stalls());
            w.name("stalledNanos").value(t.stalledNanos());
            w.name("worstNanos").value(t.worstNanos());
            series(w, timelines.apply(t.thread()), info);
            w.end();
        }
        w.end();
        final List<Stall> explained = r.explained();
        w.name("stallsFound").value(explained.size());
        w.name("stalls").array();
        for (final Stall s : top(explained, top)) {
            stall(w, s, info);
        }
        w.end();
        final List<Stall> gaps = r.unexplained();
        w.name("unexplainedFound").value(gaps.size());
        w.name("unexplained").array();
        for (final Stall s : top(gaps, top)) {
            stall(w, s, info);
        }
        w.end();
        w.name("pausesFound").value(r.pauses().size());
        w.name("pauses").array();
        for (final Pause p : top(r.pauses(), top)) {
            w.object();
            instant(w, p.interval().start(), info);
            w.name("durationNanos").value(p.duration());
            w.name("kind").value(p.kind().name());
            w.name("detail").value(p.detail());
            w.end();
        }
        w.end();
        return w.finish();
    }

    private static void stall(final Writer w, final Stall s, final RecordingInfo info) {
        w.object();
        w.name("thread").value(s.thread().name());
        instant(w, s.start(), info);
        w.name("durationNanos").value(s.duration());
        w.name("verdict").value(s.verdict().name());
        w.name("evidence").value(s.evidence().name());
        w.name("detail").value(s.detail());
        w.name("samples").value(s.samples());
        w.name("holder").value(s.holder().name());
        stack(w, s.stack());
        w.name("meanwhile").array();
        for (final Meanwhile m : s.meanwhile()) {
            w.object();
            w.name("thread").value(m.thread().name());
            w.name("javaSamples").value(m.javaSamples());
            w.name("nativeSamples").value(m.nativeSamples());
            w.name("frame").value(m.frame());
            w.name("frameSamples").value(m.frameSamples());
            w.name("site").value(m.siteOrNull());
            w.end();
        }
        w.end();
        w.end();
    }

    // ---------------------------------------------------------------------------- locks

    public static String locks(final ContentionReport r, final int top, final boolean bySite, final String version) {
        final Writer w = envelope("locks", version, r.info());
        final RecordingInfo info = r.info();
        w.name("thresholdNanos").object();
        w.name("jdk.JavaMonitorEnter").value(info.thresholdNanos("jdk.JavaMonitorEnter"));
        w.name("jdk.ThreadPark").value(info.thresholdNanos("jdk.ThreadPark"));
        w.end();
        settingChanges(w, info, "thresholdChanges", "threshold", "jdk.JavaMonitorEnter", "jdk.ThreadPark");
        w.name("siteKey").value(r.siteKey());
        w.name("noContention").value(r.noContention());
        w.name("blockedNanos").value(r.totalNanos());
        w.name("waits").value(r.waits().size());
        w.name("clippedWaits").value(r.clippedCount());
        outsideSpan(w, r.outside());
        w.name("movedNanos").value(r.movedNanos());
        w.name("movedByCollector").array();
        for (final ContentionReport.MovedLock m : top(r.moved(), top)) {
            w.object();
            w.name("thread").value(m.waiter().name());
            w.name("threadId").value(m.waiter().id());
            w.name("class").value(m.lockClass());
            final List<String> addresses = new ArrayList<>(m.locks().size());
            for (final Wait.LockKey lock : m.locks()) {
                addresses.add(lock.pretty());
            }
            w.name("locks").strings(addresses);
            w.name("waits").value(m.count());
            w.name("totalNanos").value(m.totalNanos());
            w.name("chanceLog10").value(Math.round(m.chanceLog10() * 10) / 10.0);
            stack(w, m.stack());
            w.end();
        }
        w.end();
        if (bySite) {
            final List<ContentionReport.SiteStats> sites = r.lockSites(Integer.MAX_VALUE);
            w.name("sitesFound").value(sites.size());
            w.name("sites").array();
            for (final ContentionReport.SiteStats s : top(sites, top)) {
                w.object();
                w.name("kind").value(s.kind().name());
                w.name("totalNanos").value(s.totalNanos());
                w.name("waits").value(s.count());
                w.name("maxNanos").value(s.maxNanos());
                final List<String> locks = new ArrayList<>(s.locks().size());
                for (final Wait.LockKey lock : s.locks()) {
                    locks.add(lock.pretty());
                }
                w.name("locks").strings(locks);
                w.name("waiters").strings(names(s.waiters()));
                w.name("heldBy").strings(names(s.owners()));
                series(w, r.timeline(s.locks()), info);
                w.name("stack");
                stackValue(w, s.longest().stack(), ContentionReport.SITE_FRAMES);
                w.end();
            }
            w.end();
        } else {
            final List<ContentionReport.LockStats> locks = r.locks(Integer.MAX_VALUE);
            w.name("locksFound").value(locks.size());
            w.name("locks").array();
            for (final ContentionReport.LockStats l : top(locks, top)) {
                w.object();
                lockStats(w, l);
                series(w, r.timeline(List.of(l.lock())), info);
                final List<ContentionReport.WaitSite> sites = r.waitSites(l.lock());
                w.name("sitesFound").value(sites.size());
                w.name("sites").array();
                for (final ContentionReport.WaitSite s : top(sites, top)) {
                    w.object();
                    w.name("site").value(s.site());
                    w.name("totalNanos").value(s.totalNanos());
                    w.name("waits").value(s.count());
                    w.end();
                }
                w.end();
                w.end();
            }
            w.end();
        }
        final List<ContentionReport.ThreadStats> waiters = r.waiters(Integer.MAX_VALUE);
        w.name("threadsFound").value(waiters.size());
        w.name("threads").array();
        final double span = Math.max(1, info.span().duration());
        for (final ContentionReport.ThreadStats t : top(waiters, top)) {
            w.object();
            thread(w, t.thread());
            w.name("totalNanos").value(t.totalNanos());
            w.name("waits").value(t.count());
            w.name("maxNanos").value(t.maxNanos());
            w.name("share").value(t.totalNanos() / span);
            w.end();
        }
        w.end();
        w.name("convoys").array();
        for (final ContentionReport.Convoy c : r.convoys(5, top)) {
            w.array();
            for (final Wait link : c.links()) {
                wait(w, link, info, false);
            }
            w.end();
        }
        w.end();
        w.name("waitingForWork").object();
        w.name("threads").value(r.workWaitThreads());
        w.name("parks").value(r.workWaits().size());
        w.name("totalNanos").value(r.workWaitNanos());
        w.name("byShape").value(r.perchCount());
        final List<ContentionReport.LockStats> queues = r.workWaitLocks(Integer.MAX_VALUE);
        w.name("queuesFound").value(queues.size());
        w.name("queues").array();
        for (final ContentionReport.LockStats l : top(queues, top)) {
            w.object();
            lockStats(w, l);
            w.end();
        }
        w.end();
        w.end();
        w.name("longest").array();
        for (final Wait wait : r.longest(top)) {
            wait(w, wait, info, true);
        }
        w.end();
        return w.finish();
    }

    /** A lock's fields, inside an object the caller opens and closes. */
    private static void lockStats(final Writer w, final ContentionReport.LockStats l) {
        w.name("lock").value(l.lock().pretty());
        w.name("class").value(l.lock().className());
        w.name("kind").value(l.lock().kind().name());
        w.name("totalNanos").value(l.totalNanos());
        w.name("waits").value(l.count());
        w.name("maxNanos").value(l.maxNanos());
        w.name("waiters").strings(names(l.waiters()));
        w.name("heldBy").strings(names(l.owners()));
        stack(w, l.longest().stack());
    }

    private static void wait(final Writer w, final Wait wait, final RecordingInfo info, final boolean withStack) {
        w.object();
        w.name("waiter").value(wait.waiter().name());
        instant(w, wait.start(), info);
        w.name("durationNanos").value(wait.duration());
        w.name("lock").value(wait.lock().pretty());
        w.name("heldBy").value(wait.owner() == null ? null : wait.owner().name());
        w.name("handedOnThrough").strings(names(wait.via(), false));
        if (withStack) {
            stack(w, wait.stack());
        }
        w.end();
    }

    // ---------------------------------------------------------------------------- alloc

    /**
     * {@code jfrq hot}: the families, each with its sites and the frames below them, the leaf
     * methods and each listed family's timeline, every list cut to {@code top}; {@code event} names
     * the samples counted, {@code jdk.NativeMethodSample} under {@code --native}.
     */
    public static String hot(final HotReport r, final int top, final String version) {
        final Writer w = envelope("hot", version, r.info());
        w.name("event").value(r.event());
        w.name("samples").value(r.samples());
        w.name("siteKey").value(r.siteKey());
        w.name("bucketNanos").value(r.bucketNanos());
        w.name("buckets").array();
        for (int b = 0; b < r.buckets(); b++) {
            w.value(r.bucketStart(b).toString());
        }
        w.end();
        w.name("bucketTotals").array();
        for (int b = 0; b < r.buckets(); b++) {
            w.value(r.bucketTotal(b));
        }
        w.end();
        w.name("familiesFound").value(r.groups().size());
        w.name("families").array();
        for (final HotReport.Group g : top(r.groups(), top)) {
            w.object();
            w.name("family").value(g.name());
            w.name("threads").value(g.threads());
            w.name("samples").value(g.samples());
            w.name("share").value(r.share(g.samples()));
            w.name("sitesFound").value(g.sites().size());
            w.name("sites").array();
            for (final HotReport.Site site : top(g.sites(), top)) {
                w.object();
                w.name("frame").value(site.frame());
                w.name("samples").value(site.samples());
                w.name("belowFound").value(site.next().size());
                w.name("below").array();
                counts(w, top(site.next(), top));
                w.end();
                w.end();
            }
            w.end();
            w.name("timeline").array();
            for (int b = 0; b < g.timeline().size(); b++) {
                w.value(g.timeline().value(b));
            }
            w.end();
            series(w, g.timeline(), r.info());
            w.name("alsoMatches").strings(g.alsoMatches());
            w.end();
        }
        w.end();
        w.name("leavesFound").value(r.leaves().size());
        w.name("leaves").array();
        counts(w, top(r.leaves(), top));
        w.end();
        return w.finish();
    }

    private static void counts(final Writer w, final List<Count> counts) {
        counts(w, counts, "frame", "samples");
    }

    /**
     * {@code jfrq procs}: the process starts by command, each with its thread families and sites,
     * and by thread family, every list cut to {@code top}; rates are per minute of the span.
     */
    public static String procs(final ProcessReport r, final int top, final String version) {
        final Writer w = envelope("procs", version, r.info());
        w.name("processStarts").value(r.starts());
        w.name("perMinute").value(r.perMinute(r.starts()));
        w.name("siteKey").value(r.siteKey());
        w.name("commandsFound").value(r.commands().size());
        w.name("commands").array();
        for (final ProcessReport.Command c : top(r.commands(), top)) {
            w.object();
            w.name("command").value(c.command());
            w.name("starts").value(c.starts());
            w.name("perMinute").value(r.perMinute(c.starts()));
            w.name("example").value(c.example());
            w.name("familiesFound").value(c.threads().size());
            w.name("families").array();
            counts(w, top(c.threads(), top), "family", "starts");
            w.end();
            w.name("sitesFound").value(c.sites().size());
            w.name("sites").array();
            counts(w, top(c.sites(), top), "frame", "starts");
            w.end();
            w.end();
        }
        w.end();
        w.name("familiesFound").value(r.families().size());
        w.name("families").array();
        for (final ProcessReport.Family f : top(r.families(), top)) {
            w.object();
            w.name("family").value(f.name());
            w.name("threads").value(f.threads());
            w.name("starts").value(f.starts());
            w.name("perMinute").value(r.perMinute(f.starts()));
            w.name("commandsFound").value(f.commands().size());
            w.name("commands").array();
            counts(w, top(f.commands(), top), "command", "starts");
            w.end();
            w.name("alsoMatches").strings(f.alsoMatches());
            w.end();
        }
        w.end();
        return w.finish();
    }

    /** Each count as an object: its name under {@code nameField}, its count under {@code countField}. */
    private static void counts(final Writer w, final List<Count> counts, final String nameField,
            final String countField) {
        for (final Count c : counts) {
            w.object();
            w.name(nameField).value(c.name());
            w.name(countField).value(c.count());
            w.end();
        }
    }

    /**
     * {@code jfrq waits}: the waits by event type and class waited on, each split by site and by the
     * frame below the site, every list cut to {@code top}.
     */
    public static String waits(final WaitReport r, final int top, final String version) {
        final Writer w = envelope("waits", version, r.info());
        final RecordingInfo info = r.info();
        w.name("thresholdNanos").object();
        w.name("jdk.JavaMonitorWait").value(info.thresholdNanos("jdk.JavaMonitorWait"));
        w.name("jdk.ThreadPark").value(info.thresholdNanos("jdk.ThreadPark"));
        w.end();
        settingChanges(w, info, "thresholdChanges", "threshold", "jdk.JavaMonitorWait", "jdk.ThreadPark");
        w.name("siteKey").value(r.siteKey());
        w.name("minNanos").value(r.minNanos());
        w.name("totalNanos").value(r.totalNanos());
        w.name("waits").value(r.waits());
        w.name("clippedWaits").value(r.clipped());
        outsideSpan(w, r.outside());
        w.name("classesFound").value(r.classes().size());
        w.name("classes").array();
        for (final WaitReport.Monitor m : top(r.classes(), top)) {
            w.object();
            w.name("kind").value(m.kind().name());
            w.name("class").value(m.className());
            w.name("totalNanos").value(m.totalNanos());
            w.name("waits").value(m.waits());
            w.name("maxNanos").value(m.maxNanos());
            series(w, m.timeline(), info);
            w.name("sitesFound").value(m.sites().size());
            w.name("sites").array();
            for (final WaitReport.Site site : top(m.sites(), top)) {
                w.object();
                w.name("frame").value(site.frame());
                w.name("totalNanos").value(site.totalNanos());
                w.name("waits").value(site.waits());
                w.name("maxNanos").value(site.maxNanos());
                w.name("belowFound").value(site.below().size());
                w.name("below").array();
                for (final WaitReport.Below b : top(site.below(), top)) {
                    w.object();
                    w.name("frame").value(b.frame());
                    w.name("totalNanos").value(b.totalNanos());
                    w.name("waits").value(b.waits());
                    w.end();
                }
                w.end();
                w.end();
            }
            w.end();
            w.end();
        }
        w.end();
        return w.finish();
    }

    /**
     * {@code jfrq io}: the operations by kind and target, each target split by thread family, by site
     * and by {@code --bucket}, then by thread family and by site over every kind; every list cut to {@code top}, each
     * target whole.
     */
    public static String io(final IoReport r, final int top, final String version) {
        final Writer w = envelope("io", version, r.info());
        final RecordingInfo info = r.info();
        final String[] types = IoReport.TYPES.toArray(String[]::new);
        w.name("thresholdNanos").object();
        for (final String type : types) {
            w.name(type).value(info.thresholdNanos(type));
        }
        w.end();
        settingChanges(w, info, "thresholdChanges", "threshold", types);
        w.name("throttles").object();
        for (final String type : types) {
            w.name(type);
            final String throttle = info.throttle(type).orElse("");
            if (throttle.isEmpty()) {
                w.nullValue();
            } else {
                w.value(throttle);
            }
        }
        w.end();
        settingChanges(w, info, "throttleChanges", "throttle", types);
        w.name("siteKey").value(r.siteKey());
        w.name("minNanos").value(r.minNanos());
        w.name("eventsRead").value(r.eventsRead());
        w.name("operations").value(r.operations());
        w.name("clippedOperations").value(r.clipped());
        outsideSpan(w, r.outside());
        w.name("kinds").array();
        for (final IoReport.Total t : r.totals()) {
            final List<IoReport.Target> targets = r.targets(t.kind());
            w.object();
            w.name("kind").value(t.kind().name());
            w.name("eventType").value(t.kind().eventType());
            // Throttled anywhere in the span: the figures of this kind are of a sample.
            w.name("sampled").value(info.isThrottledAnywhere(t.kind().eventType()));
            w.name("totalNanos").value(t.totalNanos());
            w.name("operations").value(t.operations());
            w.name("bytes").value(t.bytes());
            w.name("targetsFound").value(targets.size());
            w.name("targets").array();
            for (final IoReport.Target target : top(targets, top)) {
                w.object();
                w.name("target").value(target.target());
                w.name("totalNanos").value(target.totalNanos());
                w.name("operations").value(target.operations());
                w.name("bytes").value(target.bytes());
                w.name("maxNanos").value(target.maxNanos());
                series(w, target.timeline(), info);
                w.name("familiesFound").value(target.threads().size());
                w.name("families").array();
                counts(w, top(target.threads(), top), "family", "operations");
                w.end();
                w.name("sitesFound").value(target.sites().size());
                w.name("sites").array();
                ioSites(w, top(target.sites(), top));
                w.end();
                w.end();
            }
            w.end();
            w.end();
        }
        w.end();
        w.name("familiesFound").value(r.families().size());
        w.name("families").array();
        for (final IoReport.Family f : top(r.families(), top)) {
            w.object();
            w.name("family").value(f.name());
            w.name("threads").value(f.threads());
            w.name("totalNanos").value(f.totalNanos());
            w.name("operations").value(f.operations());
            w.name("bytes").value(f.bytes());
            w.name("alsoMatches").strings(f.alsoMatches());
            w.end();
        }
        w.end();
        w.name("sitesFound").value(r.sites().size());
        w.name("sites").array();
        ioSites(w, top(r.sites(), top));
        w.end();
        return w.finish();
    }

    private static void ioSites(final Writer w, final List<IoReport.Site> sites) {
        for (final IoReport.Site s : sites) {
            w.object();
            w.name("frame").value(s.frame());
            w.name("totalNanos").value(s.totalNanos());
            w.name("operations").value(s.operations());
            w.name("bytes").value(s.bytes());
            w.end();
        }
    }

    public static String alloc(final AllocationReport r, final int top, final SiteKey key, final String version) {
        final Writer w = envelope("alloc", version, r.info());
        estimate(w, r);
        final List<AllocationReport.Row<String>> threads = r.threads(Integer.MAX_VALUE);
        w.name("threadsFound").value(threads.size());
        w.name("threads").array();
        for (final AllocationReport.Row<String> row : top(threads, top)) {
            w.object();
            w.name("thread").value(row.key());
            w.name("bytes").value(row.bytes());
            w.name("countedBytes").value(r.counted(row.key()).orElse(null));
            w.name("bytesPerSecond").value(Math.round(r.rate(row.bytes())));
            w.name("share").value(row.share());
            w.name("samples").value(r.support().samplesOfThread(row.key()));
            w.name("virtualBytes").value(r.support().virtualBytesOfThread(row.key()));
            w.name("topClasses").array();
            for (final AllocationReport.Row<String> c : r.classesOf(row.key(), 3)) {
                w.object();
                w.name("class").value(c.key());
                w.name("bytes").value(c.bytes());
                w.end();
            }
            w.end();
            w.end();
        }
        w.end();
        final List<AllocationReport.Row<String>> classes = r.classes(Integer.MAX_VALUE);
        w.name("classesFound").value(classes.size());
        w.name("classes").array();
        for (final AllocationReport.Row<String> row : top(classes, top)) {
            w.object();
            w.name("class").value(row.key());
            w.name("bytes").value(row.bytes());
            w.name("bytesPerSecond").value(Math.round(r.rate(row.bytes())));
            w.name("share").value(row.share());
            w.name("samples").value(r.support().samplesOfClass(row.key()));
            w.name("virtualBytes").value(r.support().virtualBytesOfClass(row.key()));
            w.end();
        }
        w.end();
        w.name("siteKey").value(key.description());
        final List<AllocationReport.Row<String>> roots = r.packageRoots(Integer.MAX_VALUE);
        w.name("packagesFound").value(roots.size());
        w.name("packages").array();
        for (final AllocationReport.Row<String> root : top(roots, top)) {
            w.object();
            w.name("package").value(root.key());
            w.name("share").value(root.share());
            w.end();
        }
        w.end();
        final List<AllocationReport.SiteRow> rows = r.sites(key, Integer.MAX_VALUE);
        w.name("sitesFound").value(rows.size());
        w.name("sites").array();
        for (final AllocationReport.SiteRow row : top(rows, top)) {
            w.object();
            w.name("site").value(row.label());
            w.name("bytes").value(row.bytes());
            w.name("bytesPerSecond").value(Math.round(r.rate(row.bytes())));
            w.name("share").value(row.share());
            w.name("samples").value(row.samples());
            w.name("virtualBytes").value(row.virtualBytes());
            w.name("stacks").value(row.stacks());
            stack(w, row.stack());
            w.end();
        }
        w.end();
        return w.finish();
    }

    private static void estimate(final Writer w, final AllocationReport r) {
        w.name("warnings").strings(r.warnings());
        w.name("source").value(r.source());
        w.name("samples").value(r.samples());
        w.name("events").value(r.events());
        w.name("estimatedBytes").value(r.totalBytes());
        w.name("bytesPerSecond").value(Math.round(r.rate()));
        w.name("counted").value(r.hasCounters());
        if (r.hasCounters()) {
            w.name("countedBytes").value(r.countedBytes());
            w.name("countedThreads").value(r.countedByThread().size());
            w.name("estimatedOnCountedThreads").value(r.estimatedOnCountedThreads());
            w.name("estimateError").value(r.estimateError());
        } else if (r.classFiltered()) {
            w.name("countedNote").value(AllocationReport.NOT_BY_CLASS);
        }
    }

    public static String allocDiff(final AllocationDiff d, final int top, final SiteKey key, final String version) {
        final Writer w = envelope("alloc", version, d.current().info());
        w.name("baseline").object();
        recording(w, d.baseline().info());
        estimate(w, d.baseline());
        w.end();
        w.name("current").object();
        estimate(w, d.current());
        w.end();
        w.name("change").object();
        delta(w, d.total());
        w.end();
        final List<AllocationDiff.Delta<String>> threads = d.threads(Integer.MAX_VALUE);
        w.name("threadsFound").value(threads.size());
        w.name("threads").array();
        for (final AllocationDiff.Delta<String> x : top(threads, top)) {
            w.object();
            w.name("thread").value(x.key());
            delta(w, x);
            w.name("samplesBefore").value(d.baseline().support().samplesOfThread(x.key()));
            w.name("samplesAfter").value(d.current().support().samplesOfThread(x.key()));
            w.end();
        }
        w.end();
        final List<AllocationDiff.Delta<String>> classes = d.classes(Integer.MAX_VALUE);
        w.name("classesFound").value(classes.size());
        w.name("classes").array();
        for (final AllocationDiff.Delta<String> x : top(classes, top)) {
            w.object();
            w.name("class").value(x.key());
            delta(w, x);
            w.name("samplesBefore").value(d.baseline().support().samplesOfClass(x.key()));
            w.name("samplesAfter").value(d.current().support().samplesOfClass(x.key()));
            w.end();
        }
        w.end();
        w.name("siteKey").value(key.description());
        final List<AllocationDiff.Delta<AllocationDiff.Site>> deltas = d.sites(key, Integer.MAX_VALUE);
        w.name("sitesFound").value(deltas.size());
        w.name("sites").array();
        for (final AllocationDiff.Delta<AllocationDiff.Site> x : top(deltas, top)) {
            w.object();
            w.name("site").value(x.key().label());
            delta(w, x);
            w.name("samplesBefore").value(x.key().beforeSamples());
            w.name("samplesAfter").value(x.key().afterSamples());
            stack(w, x.key().stack());
            w.end();
        }
        w.end();
        return w.finish();
    }

    /** Rates before and after, their difference, and the relative change; {@code null} where nothing was before. */
    private static void delta(final Writer w, final AllocationDiff.Delta<?> x) {
        w.name("bytesPerSecondBefore").value(Math.round(x.beforeRate()));
        w.name("bytesPerSecondAfter").value(Math.round(x.afterRate()));
        w.name("bytesPerSecondChange").value(Math.round(x.delta()));
        w.name("ratio").value(x.ratio());
    }

    // ------------------------------------------------------------------------- timeline

    /**
     * {@code jfrq timeline}: the buckets, then one object per quantity whose {@code values} and
     * {@code partial} arrays line up with {@code buckets[]}. A value is a number, or {@code null}
     * where the quantity's events were not recorded over the bucket; {@code partial} is
     * {@code true} where they were recorded over part of it only. {@code total} and
     * {@code totalPartial} say the same of the window. {@code notes} are the sentences text and
     * HTML print under the table, saying what the partial marks rest on.
     */
    public static String timeline(final TimelineReport r, final String version) {
        final RecordingInfo info = r.info();
        final Writer w = envelope("timeline", version, info);
        w.name("bucketNanos").value(r.bucketNanos());
        w.name("lastPartial").value(r.lastPartial());
        w.name("gcPauseJvmWide").value(true);
        w.name("buckets").array();
        for (int b = 0; b < r.buckets().size(); b++) {
            final TimelineReport.Bucket bucket = r.buckets().get(b);
            w.object();
            instant(w, bucket.startNanos(), info);
            w.name("durationNanos").value(bucket.durationNanos());
            w.name("lastPartial").value(r.lastPartial() && b == r.buckets().size() - 1);
            w.end();
        }
        w.end();
        timelineColumn(w, "cpuSamples", r, TimelineReport.Row::cpuSamples);
        timelineColumn(w, "gcPauseNanos", r, TimelineReport.Row::gcPauseNanos);
        timelineColumn(w, "allocationBytes", r, TimelineReport.Row::allocationBytes);
        timelineColumn(w, "lockWaitNanos", r, TimelineReport.Row::lockWaitNanos);
        w.name("notes").strings(r.notes());
        return w.finish();
    }

    private static void timelineColumn(final Writer w, final String name, final TimelineReport r,
            final Function<TimelineReport.Row, TimelineReport.Cell> column) {
        w.name(name).object();
        w.name("values").array();
        for (final TimelineReport.Bucket b : r.buckets()) {
            timelineValue(w, column.apply(b.row()));
        }
        w.end();
        w.name("partial").array();
        for (final TimelineReport.Bucket b : r.buckets()) {
            w.value(column.apply(b.row()).isPartial());
        }
        w.end();
        final TimelineReport.Cell total = column.apply(r.totals());
        w.name("total");
        timelineValue(w, total);
        w.name("totalPartial").value(total.isPartial());
        w.end();
    }

    private static void timelineValue(final Writer w, final TimelineReport.Cell cell) {
        if (cell.isOff()) {
            w.nullValue();
        } else {
            w.value(cell.value());
        }
    }

    // --------------------------------------------------------------------------- shared

    /** The fields every document starts with: what produced it, and the recording it is about. */
    private static Writer envelope(final String command, final String version, final RecordingInfo info) {
        final Writer w = new Writer();
        w.object();
        w.name("tool").value("jfrq");
        w.name("version").value(version);
        w.name("schema").value(SCHEMA);
        w.name("command").value(command);
        recording(w, info);
        return w;
    }

    /**
     * {@code recording}, the file's span whatever the window, and {@code window}, the part the
     * answer covers: the file's span again without {@code --from}/{@code --to}.
     */
    private static void recording(final Writer w, final RecordingInfo info) {
        w.name("recording").object();
        w.name("file").value(info.file().getFileName().toString());
        // Two runs' recordings often share a name; a --baseline document tells them apart by this.
        w.name("path").value(info.file().toString());
        w.name("start").value(iso(info.fileSpan().start()));
        w.name("end").value(iso(info.fileSpan().end()));
        w.name("durationNanos").value(info.fileSpan().duration());
        w.name("chunks").value(info.chunks());
        w.name("warnings").strings(info.warnings());
        w.end();
        w.name("window").object();
        w.name("start").value(iso(info.startNanos()));
        w.name("startOffsetNanos").value(info.startNanos() - info.originNanos());
        w.name("end").value(iso(info.endNanos()));
        w.name("endOffsetNanos").value(info.endNanos() - info.originNanos());
        w.name("durationNanos").value(info.span().duration());
        w.end();
    }

    private static void thread(final Writer w, final ThreadRef t) {
        w.name("thread").value(t.name());
        w.name("threadId").value(t.id());
        w.name("virtual").value(t.isVirtual());
    }

    /**
     * {@code "series": {"bucketNanos", "startOffsetNanos", "values", "lastPartial"}}: a ranked row's
     * quantity per {@code --bucket}, the first bucket's start as an offset from the file's start.
     */
    private static void series(final Writer w, final Series s, final RecordingInfo info) {
        w.name("series").object();
        w.name("bucketNanos").value(s.bucketNanos());
        w.name("startOffsetNanos").value(s.startNanos() - info.originNanos());
        w.name("values").array();
        for (int b = 0; b < s.size(); b++) {
            w.value(s.value(b));
        }
        w.end();
        w.name("lastPartial").value(s.isLastPartial());
        w.end();
    }

    private static void instant(final Writer w, final long nanos, final RecordingInfo info) {
        w.name("start").value(iso(nanos));
        w.name("offsetNanos").value(nanos - info.originNanos());
    }

    private static void stack(final Writer w, final Stack stack) {
        w.name("stack");
        stackValue(w, stack, STACK_FRAMES);
    }

    /**
     * {@code {"frames": [...], "culprit": ..., "truncated": ...}}: the innermost frames as a
     * stack trace prints them, the innermost frame outside the JDK named apart because it may
     * be deeper than the frames kept, and whether frames were left out; {@code null} for none.
     */
    private static void stackValue(final Writer w, final Stack stack, final int frames) {
        if (stack.isEmpty()) {
            w.nullValue();
            return;
        }
        final int shown = Math.min(frames, stack.depth());
        w.object();
        w.name("frames").array();
        for (int i = 0; i < shown; i++) {
            w.value(stack.frameQuick(i).pretty());
        }
        w.end();
        final Frame culprit = stack.culpritOrNull();
        w.name("culprit").value(culprit == null ? null : culprit.stableName());
        w.name("truncated").value(shown < stack.depth() || stack.isTruncated());
        w.end();
    }

    static String iso(final long epochNanos) {
        return Instant.ofEpochSecond(0, epochNanos).toString();
    }

    private static List<String> names(final Collection<ThreadRef> threads) {
        return names(threads, true);
    }

    /** The threads' names, in name order or, for a chain, in its own order. */
    private static List<String> names(final Collection<ThreadRef> threads, final boolean sorted) {
        final List<String> out = new ArrayList<>(threads.size());
        for (final ThreadRef t : threads) {
            out.add(t.name());
        }
        if (sorted) {
            out.sort(null);
        }
        return out;
    }

    /** The first {@code n} of {@code list}; {@link Html} cuts its tables with it too. */
    static <T> List<T> top(final List<T> list, final long n) {
        return list.size() > n ? list.subList(0, (int) n) : list;
    }

    private static Integer size(final Collection<?> c) {
        return c == null ? null : c.size();
    }

    private static Integer intOrNull(final int v) {
        return v == Nulls.INT_NULL ? null : v;
    }

    private static Long positiveOrNull(final long v) {
        return v > 0 ? v : null;
    }

    /**
     * A streaming writer that places the commas: {@link #object()} and {@link #array()} open a
     * container, {@link #end()} closes the innermost, {@link #name} precedes a member's value.
     * Numbers that JSON cannot carry (NaN, infinities) and absent values are {@code null};
     * a {@code long} of {@link Nulls#LONG_NULL} is absent too.
     */
    static final class Writer {
        private final StringBuilder sb = new StringBuilder(4096);
        /** One entry per open container: whether it has a member yet, and its opening bracket. */
        private final List<Boolean> started = new ArrayList<>();
        private final StringBuilder openers = new StringBuilder();
        private boolean afterName;

        Writer object() {
            open('{');
            return this;
        }

        Writer array() {
            open('[');
            return this;
        }

        private void open(final char c) {
            separate();
            sb.append(c);
            started.add(false);
            openers.append(c);
        }

        Writer end() {
            final int last = started.size() - 1;
            started.remove(last);
            sb.append(openers.charAt(last) == '{' ? '}' : ']');
            openers.setLength(last);
            return this;
        }

        Writer name(final String name) {
            separate();
            string(name);
            sb.append(':');
            afterName = true;
            return this;
        }

        private void separate() {
            if (afterName) {
                afterName = false;
                return;
            }
            final int last = started.size() - 1;
            if (last >= 0) {
                if (started.get(last)) {
                    sb.append(',');
                }
                started.set(last, true);
            }
        }

        void value(final String v) {
            separate();
            if (v == null) {
                sb.append("null");
            } else {
                string(v);
            }
        }

        void value(final long v) {
            separate();
            sb.append(v == Nulls.LONG_NULL ? "null" : Long.toString(v));
        }

        void value(final Long v) {
            if (v == null) {
                nullValue();
            } else {
                value(v.longValue());
            }
        }

        void value(final Integer v) {
            if (v == null) {
                nullValue();
            } else {
                value(v.longValue());
            }
        }

        void value(final double v) {
            separate();
            sb.append(Double.isFinite(v) ? Double.toString(v) : "null");
        }

        void value(final boolean v) {
            separate();
            sb.append(v);
        }

        void value(final Boolean v) {
            if (v == null) {
                nullValue();
            } else {
                value(v.booleanValue());
            }
        }

        void nullValue() {
            separate();
            sb.append("null");
        }

        void strings(final List<String> values) {
            array();
            for (final String v : values) {
                value(v);
            }
            end();
        }

        private void string(final String s) {
            sb.append('"');
            for (int i = 0, n = s.length(); i < n; i++) {
                final char c = s.charAt(i);
                switch (c) {
                    case '"' -> sb.append("\\\"");
                    case '\\' -> sb.append("\\\\");
                    case '\n' -> sb.append("\\n");
                    case '\r' -> sb.append("\\r");
                    case '\t' -> sb.append("\\t");
                    default -> {
                        if (c < 0x20) {
                            sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                        } else {
                            sb.append(c);
                        }
                    }
                }
            }
            sb.append('"');
        }

        String finish() {
            end();
            if (!started.isEmpty()) {
                throw new IllegalStateException(started.size() + " containers left open");
            }
            return sb.append('\n').toString();
        }
    }
}
