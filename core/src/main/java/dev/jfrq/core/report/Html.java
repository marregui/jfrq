// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.report;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.LongFunction;
import java.util.regex.Pattern;

import dev.jfrq.core.alloc.AllocationDiff;
import dev.jfrq.core.alloc.AllocationReport;
import dev.jfrq.core.coll.Nulls;
import dev.jfrq.core.health.HealthReport;
import dev.jfrq.core.hot.HotReport;
import dev.jfrq.core.io.IoReport;
import dev.jfrq.core.jfr.OutsideSpan;
import dev.jfrq.core.jfr.RecordingInfo;
import dev.jfrq.core.locks.ContentionReport;
import dev.jfrq.core.locks.Wait;
import dev.jfrq.core.model.Interval;
import dev.jfrq.core.model.SiteKey;
import dev.jfrq.core.model.Stack;
import dev.jfrq.core.model.ThreadRef;
import dev.jfrq.core.procs.ProcessReport;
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
import dev.jfrq.core.waits.WaitReport;

/**
 * Self-contained HTML reports: one file, no scripts, no external resources, so they can
 * be attached to a ticket and opened anywhere. Timelines are inline SVG.
 */
public final class Html {

    private static final int TIMELINE_WIDTH = 1000;
    private static final int ROW_HEIGHT = 22;
    private static final int LABEL_WIDTH = 220;
    /** Height of a timeline bar chart's plot; the tallest bucket fills it. */
    private static final int BAR_HEIGHT = 60;
    /**
     * Boxes drawn per timeline row. A recording with a 1 ms threshold can hold hundreds of
     * thousands of waits; the longest ones are the ones a reader can see anyway, and the
     * file stays a few hundred kilobytes instead of hundreds of megabytes.
     */
    static final int MAX_BOXES_PER_ROW = 2_000;

    private Html() {
    }

    /**
     * Rows listed in each stalls table at least, whatever {@code --top} says; the timeline
     * draws every stall, up to {@link #MAX_BOXES_PER_ROW} per thread.
     */
    static final int MIN_LISTED = 100;

    /** Frames a stack row shows. */
    static final int STACK_FRAMES = 12;

    /** Names listed in a cell before the rest become a count. */
    private static final int NAMES_SHOWN = 4;

    /** Package roots named on the line that explains {@code --app}. */
    private static final int PACKAGES_SHOWN = 4;

    public static String stalls(final StallReport report, final int top) {
        final Page p = new Page("jfrq stalls", report.info());
        p.kv("Gap", Durations.format(report.gapNanos()));
        final String headline = report.unseenHeadline();
        if (headline != null) {
            p.kv("Unseen", report.unseen().isEmpty() ? headline : headline + " (why: the last section)");
        }
        outsideKv(p, report.outside(), "stall");
        p.warnings(report.warnings());
        p.kv("Evidence", "event: exact to the event's timestamps; samples: as good as the sampling density; "
                + "silence: an absence of samples explained by what covered it");
        if (report.isNoThreadMatched()) {
            // The same sentence as the text report: an empty set of tables says nothing.
            p.kv("Threads", StallReport.NO_THREAD);
            pauses(p, report);
            return p.finish();
        }

        p.h2("Threads, most stalled first");
        final List<StallReport.ThreadSummary> stalled = report.stalledThreads();
        final List<StallReport.ThreadSummary> shown = stalled.size() > top ? stalled.subList(0, top) : stalled;
        final String rest = StallReport.notListed(stalled.size() - shown.size(),
                report.threads().size() - stalled.size());
        if (!rest.isEmpty()) {
            p.kv("Not listed", rest);
        }
        p.tableStart("Thread", "Samples", "Java cadence", "Native cadence", "Unseen below", "Stalls", "Stalled",
                "Worst");
        for (final StallReport.ThreadSummary t : shown) {
            p.row(t.thread().name(), t.samples(), Durations.formatOrDash(t.javaCadenceNanos()),
                    Durations.formatOrDash(t.nativeCadenceNanos()),
                    t.unseenBelow(report.info().span().duration()), t.stalls(),
                    Durations.format(t.stalledNanos()), Durations.format(t.worstNanos()));
        }
        p.tableEnd();

        p.h2("By verdict");
        p.tableStart("Verdict", "Stalls", "Stalled", "Worst");
        for (final StallReport.VerdictSummary v : report.byVerdict()) {
            p.row(v.verdict(), v.count(), Durations.format(v.totalNanos()), Durations.format(v.worstNanos()));
        }
        p.tableEnd();

        p.h2("Timeline");
        p.raw(stallTimeline(report));
        final List<String> names = new ArrayList<>();
        final List<Series> series = new ArrayList<>();
        final int columns = Math.min(stalled.size(), Math.min(top, TIMELINE_ROWS));
        final Function<ThreadRef, Series> timelines = report.timelines();
        for (final StallReport.ThreadSummary t : stalled.subList(0, columns)) {
            names.add(t.thread().name());
            series.add(timelines.apply(t.thread()));
        }
        timelineTable(p, report.info(), "stalled time", names, series, Html::duration);

        final List<Stall> explained = report.explained();
        final List<Stall> listed = StallReport.top(explained, Math.max(top, MIN_LISTED));
        p.h2(listed.size() < explained.size()
                ? "Stalls, longest first (" + listed.size() + " of " + explained.size() + ")"
                : "Stalls, longest first");
        stallTable(p, report, listed);

        // Their own section, because a gap with no evidence outranks anything explained and
        // says less than any of it.
        final List<Stall> gaps = report.unexplained();
        if (!gaps.isEmpty()) {
            final List<Stall> listedGaps = StallReport.top(gaps, Math.max(top, MIN_LISTED));
            p.h2(listedGaps.size() < gaps.size()
                    ? "Unexplained gaps, longest first (" + listedGaps.size() + " of " + gaps.size() + ")"
                    : "Unexplained gaps, longest first");
            p.kv("No evidence", "no blocking event and too few samples to say what the thread was doing. There are "
                    + report.info().eventCounts().getOrDefault("jdk.SocketWrite", 0L) + " jdk.SocketWrite events "
                    + RecordingSummary.scope(report.info()) + " (" + Durations.format(report.info().duration()) + ")"
                    + ": some HTTP stacks produce none, so a response being written is invisible here.");
            stallTable(p, report, listedGaps);
        }
        pauses(p, report);
        // Last, as in the text report: the headline above is the bound, these are its reasons.
        if (!report.unseen().isEmpty()) {
            p.h2("Unseen: why, and the setting that helps");
            p.para(StallReport.UNSEEN_SCOPE);
            for (final String u : report.unseen()) {
                p.kv("Why", u);
            }
        }
        return p.finish();
    }


    private static void pauses(final Page p, final StallReport report) {
        if (!report.pauses().isEmpty()) {
            p.h2("JVM-wide pauses ≥ gap");
            p.tableStart("At", "Duration", "Kind", "Detail");
            for (final Pause pause : report.pauses()) {
                p.row(Durations.at(pause.interval().start(), report.info().originNanos()),
                        Durations.format(pause.duration()), pause.kind().label(), pause.detail());
            }
            p.tableEnd();
        }
    }

    /** One row per stall, and one copy of each distinct stack: see {@code Text.rows}. */
    private static void stallTable(final Page p, final StallReport report, final List<Stall> stalls) {
        p.tableStart("#", "Thread", "At", "Duration", "Verdict", "Detail", "Evidence");
        final Map<String, Integer> firstPrinted = new HashMap<>();
        int n = 1;
        for (final Stall s : stalls) {
            final int row = n++;
            p.row(row, s.thread().name(), Durations.at(s.start(), report.info().originNanos()),
                    Durations.format(s.duration()), s.verdict(), s.detail(),
                    s.evidence().name().toLowerCase(Locale.ROOT));
            if (!s.meanwhile().isEmpty()) {
                final StringBuilder seen = new StringBuilder(Meanwhile.LABEL).append(':');
                for (final Meanwhile m : s.meanwhile()) {
                    seen.append("\n  ").append(m.describe());
                }
                p.noteRow(7, seen.toString());
            }
            if (s.stack().isEmpty()) {
                continue;
            }
            final Integer seen = firstPrinted.putIfAbsent(s.stack().pretty("", STACK_FRAMES), row);
            if (seen == null) {
                p.stackRow(7, s.stack());
            } else {
                p.noteRow(7, "same stack as #" + seen);
            }
        }
        p.tableEnd();
    }

    private static String stallTimeline(final StallReport report) {
        final Interval span = report.info().span();
        final List<String> labels = new ArrayList<>();
        final List<List<Box>> rows = new ArrayList<>();
        for (final StallReport.ThreadSummary t : report.threads()) {
            labels.add(t.thread().name());
            final List<Box> boxes = new ArrayList<>();
            for (final Stall s : report.stallsOf(t.thread())) {
                boxes.add(new Box(s.interval(), colour(s.verdict()),
                        s.verdict() + " " + Durations.format(s.duration()) + ": " + s.detail()));
            }
            rows.add(longest(boxes));
        }
        if (!report.pauses().isEmpty()) {
            labels.add("JVM pauses");
            final List<Box> boxes = new ArrayList<>();
            for (final Pause pause : report.pauses()) {
                boxes.add(new Box(pause.interval(), "#9e9e9e",
                        pause.kind().label() + " " + Durations.format(pause.duration()) + ": " + pause.detail()));
            }
            rows.add(longest(boxes));
        }
        final StringBuilder legend = new StringBuilder("<p class=\"legend\">");
        for (final Stall.Verdict v : Stall.Verdict.values()) {
            legend.append("<span class=\"key\"><i style=\"background:").append(colour(v))
                    .append("\"></i>").append(v.name()).append("</span> ");
        }
        legend.append("</p>");
        return timeline(span, report.info().originNanos(), labels, rows) + legend;
    }

    /** {@code sites} is how many of the places a lock was waited for from are listed under it. */
    public static String locks(final ContentionReport report, final int top, final int sites, final boolean bySite) {
        final Page p = new Page("jfrq locks", report.info());
        final String none = report.noContention();
        if (none != null) {
            // The same answer the text report gives, and for an idle process the same section
            // after it: empty tables under a zero total would say nothing about why.
            thresholds(p, report.info());
            p.raw("<p>" + escape(none) + "</p>\n");
            workWaits(p, report, top);
            return p.finish();
        }
        p.kv("Total blocked time", Durations.format(report.totalNanos()) + " across " + report.waits().size()
                + (report.waits().size() == 1 ? " wait" : " waits"));
        if (report.clippedCount() > 0) {
            p.kv("Clipped", report.clippedCount() + (report.clippedCount() == 1 ? " wait " : " waits ")
                    + report.info().clippedWhat() + "; " + report.info().clippedRule());
        }
        outsideKv(p, report.outside(), "wait");
        if (!report.moved().isEmpty()) {
            p.kv("Moved by the collector", Durations.format(report.movedNanos()) + " of it on locks the collector "
                    + "probably moved from under " + report.moved().size()
                    + (report.moved().size() == 1 ? " thread" : " threads"));
        }
        thresholds(p, report.info());

        if (bySite) {
            p.h2("Lock sites by total wait");
            p.tableStart("Site", "Kind", "Total", "Waits", "Instances", "Max", "Waiters");
            for (final ContentionReport.SiteStats s : report.lockSites(top)) {
                p.row(s.locks().size() == 1 ? s.locks().getFirst().pretty() : s.locks().size() + " lock instances",
                        s.kind().label(), Durations.format(s.totalNanos()), s.count(), s.locks().size(),
                        Durations.format(s.maxNanos()), names(s.waiters()));
                if (!s.longest().stack().isEmpty()) {
                    // The depth the rows were grouped at, the same as the text report's.
                    p.stackRow(7, s.longest().stack(), ContentionReport.SITE_FRAMES);
                }
            }
            p.tableEnd();
        } else {
            p.h2("Locks by total wait");
            p.tableStart("Lock", "Kind", "Total", "Waits", "Max", "Waiters", "Held by");
            for (final ContentionReport.LockStats l : report.locks(top)) {
                p.row(l.lock().pretty(), l.lock().kind().label(), Durations.format(l.totalNanos()), l.count(),
                        Durations.format(l.maxNanos()), names(l.waiters()), names(l.owners()));
                p.noteRow(7, ContentionReport.sitesLine(report.waitSites(l.lock()), sites));
                if (l.longest() != null && !l.longest().stack().isEmpty()) {
                    p.stackRow(7, l.longest().stack());
                }
            }
            p.tableEnd();
        }

        if (!report.moved().isEmpty()) {
            p.h2("Moved by the collector");
            p.raw("<p>" + escape("One thread's waits from one place, over addresses that changed only at GC pauses: "
                    + "probably one object the thread waits on for its own work, which JFR cannot prove. They are "
                    + "counted in the totals above.") + "</p>\n");
            p.tableStart("Thread", "Lock", "Addresses", "Waits", "Total", "By chance");
            for (final ContentionReport.MovedLock m : report.moved().subList(0, Math.min(top, report.moved().size()))) {
                p.row(m.waiter().name(), ClassNames.pretty(m.lockClass()), m.locks().size(), m.count(),
                        Durations.format(m.totalNanos()), Perch.odds(m.chanceLog10()));
                if (!m.stack().isEmpty()) {
                    p.stackRow(6, m.stack());
                }
            }
            p.tableEnd();
        }

        workWaits(p, report, top);

        p.h2("Threads by time blocked");
        p.tableStart("Thread", "Total", "Waits", "Max");
        for (final ContentionReport.ThreadStats t : report.waiters(top)) {
            p.row(t.thread().name(), Durations.format(t.totalNanos()), t.count(), Durations.format(t.maxNanos()));
        }
        p.tableEnd();

        p.h2("Timeline");
        p.raw(lockTimeline(report, top));
        lockBuckets(p, report, top, bySite);

        final List<ContentionReport.Convoy> convoys = report.convoys(5, top);
        if (!convoys.isEmpty()) {
            p.h2("Convoys: the holder was itself blocked");
            p.tableStart("At", "Chain");
            for (final ContentionReport.Convoy c : convoys) {
                final StringBuilder chain = new StringBuilder();
                for (final Wait w : c.links()) {
                    if (!chain.isEmpty()) {
                        chain.append(" → ");
                    }
                    chain.append(w.waiter().name()).append(" waited ").append(Durations.format(w.duration()))
                            .append(" for ").append(w.lock().pretty());
                    if (w.owner() != null) {
                        chain.append(' ').append(w.heldBy());
                    }
                }
                p.row(Durations.at(c.head().start(), report.info().originNanos()), chain.toString());
            }
            p.tableEnd();
        }

        p.h2("Longest waits");
        p.tableStart("At", "Duration", "Waiter", "Lock", "Held by");
        for (final Wait w : report.longest(top)) {
            p.row(Durations.at(w.start(), report.info().originNanos()), Durations.format(w.duration()),
                    w.waiter().name(), w.lock().pretty(), w.heldBy());
            if (!w.stack().isEmpty()) {
                p.stackRow(5, w.stack());
            }
        }
        p.tableEnd();
        return p.finish();
    }

    /**
     * The parks that were a worker waiting for its own queue, when there were any: after the
     * contention in the full report, and as the whole content of an idle process's.
     */
    private static void workWaits(final Page p, final ContentionReport report, final int top) {
        if (report.workWaits().isEmpty()) {
            return;
        }
        p.h2("Waiting for work: " + report.workWaitThreads()
                + (report.workWaitThreads() == 1 ? " thread" : " threads") + " parked on an empty queue");
        p.kv("Not contention", Durations.format(report.workWaitNanos()) + " across " + report.workWaits().size()
                + (report.workWaits().size() == 1 ? " park" : " parks") + ", kept out of the contention totals");
        if (report.perchCount() > 0) {
            p.kv("Recognised by shape", report.perchCount() + (report.perchCount() == 1 ? " lock" : " locks")
                    + " with one thread, no holder, and most of the recording parked there, or the same stack as "
                    + "a lock like that; the rest were recognised by a frame in the idle list. --idle none turns "
                    + "both off");
        }
        p.tableStart("Queue", "Total", "Parks", "Max", "Threads");
        for (final ContentionReport.LockStats l : report.workWaitLocks(top)) {
            p.row(l.lock().pretty(), Durations.format(l.totalNanos()), l.count(), Durations.format(l.maxNanos()),
                    names(l.waiters()));
        }
        p.tableEnd();
    }

    /** The contended wait of the first ranked locks, or of the first sites under {@code --by-site}, per bucket. */
    private static void lockBuckets(final Page p, final ContentionReport report, final int top, final boolean bySite) {
        final List<String> names = new ArrayList<>();
        final List<Series> series = new ArrayList<>();
        final int shown = Math.min(top, TIMELINE_ROWS);
        if (bySite) {
            int n = 1;
            for (final ContentionReport.SiteStats s : report.lockSites(shown)) {
                names.add("Site " + n++);
                series.add(report.timeline(s.locks()));
            }
        } else {
            for (final ContentionReport.LockStats l : report.locks(shown)) {
                names.add(l.lock().pretty());
                series.add(report.timeline(List.of(l.lock())));
            }
        }
        timelineTable(p, report.info(), "contended wait", names, series, Html::duration);
    }

    private static String lockTimeline(final ContentionReport report, final int top) {
        final Interval span = report.info().span();
        final List<String> labels = new ArrayList<>();
        final List<List<Box>> rows = new ArrayList<>();
        final Map<String, String> threadColours = new LinkedHashMap<>();
        for (final ContentionReport.LockStats l : report.locks(top)) {
            labels.add(l.lock().pretty());
            final List<Box> boxes = new ArrayList<>();
            for (final Wait w : report.waits()) {
                if (!w.lock().equals(l.lock())) {
                    continue;
                }
                final String colour = threadColours.computeIfAbsent(w.waiter().name(),
                        _ -> PALETTE[threadColours.size() % PALETTE.length]);
                boxes.add(new Box(w.interval(), colour, w.waiter().name() + " waited "
                        + Durations.format(w.duration()) + (w.owner() == null ? "" : ", " + w.heldBy())));
            }
            rows.add(longest(boxes));
        }
        final StringBuilder legend = new StringBuilder("<p class=\"legend\">");
        threadColours.forEach((name, colour) -> legend.append("<span class=\"key\"><i style=\"background:")
                .append(colour).append("\"></i>").append(escape(name)).append("</span> "));
        legend.append("</p>");
        return timeline(span, report.info().originNanos(), labels, rows) + legend;
    }

    /** {@code jfrq hot}: the same tables as the text, cut to the same limits; {@code sites} per family. */
    public static String hot(final HotReport r, final int top, final int sites) {
        final Page p = new Page("jfrq hot", r.info());
        p.kv("Sampling", RecordingSummary.settings(r.info(), r.event()));
        if (r.samples() == 0) {
            p.para(r.noSamples());
            return p.finish();
        }
        p.kv("Samples", r.samples() + " " + r.samplesAre() + ", in " + r.groups().size()
                + (r.groups().size() == 1 ? " family" : " families"));
        p.kv("Sites", Listing.sites(r.siteKey()));
        p.h2("By thread family");
        p.tableStart("Family", "Threads", "Samples", "Share", "Site", "Site samples", "Below");
        for (final HotReport.Group g : Json.top(r.groups(), top)) {
            boolean first = true;
            for (final HotReport.Site site : Json.top(g.sites(), sites)) {
                p.row(first ? g.name() : "", first ? g.threads() : "", first ? g.samples() : "",
                        first ? pct(r.share(g.samples())) : "", site.frame(), site.samples(),
                        Listing.listed(site.next(), Listing.BELOW_SHOWN));
                first = false;
            }
            if (g.sites().size() > sites) {
                p.row("", "", "", "", "(" + Listing.more(g.sites().size() - sites, "sites", "--sites") + ")",
                        Listing.rest(g.sites(), sites, HotReport.Site::samples), "");
            }
        }
        if (r.groups().size() > top) {
            p.row("(" + Listing.more(r.groups().size() - top, "families", "--top") + ")", "", "", "", "", "", "");
        }
        p.tableEnd();
        for (final HotReport.Group g : Json.top(r.groups(), top)) {
            if (!g.alsoMatches().isEmpty()) {
                p.para(RecordingSummary.alsoMatchesNote(g.name(), g.alsoMatches()));
            }
        }
        p.h2("Leaf methods");
        p.tableStart("Samples", "Share", "Method");
        for (final Count c : Json.top(r.leaves(), top)) {
            p.row(c.count(), pct(r.share(c.count())), c.name());
        }
        p.tableEnd();
        final List<String> names = new ArrayList<>(List.of("All"));
        final List<Series> series = new ArrayList<>(List.of(r.timeline()));
        for (final HotReport.Group g : Json.top(r.groups(), HotReport.TIMELINE_GROUPS)) {
            names.add(g.name());
            series.add(g.timeline());
        }
        timelineTable(p, r.info(), "samples", names, series, n -> n);
        return p.finish();
    }

    /**
     * {@code jfrq timeline}: the text's table, then one bar chart per quantity on the same axis. A
     * bucket whose quantity was not recorded has no bar and says {@code off} in the table.
     */
    public static String timeline(final TimelineReport r) {
        final RecordingInfo info = r.info();
        final Page p = new Page("jfrq timeline", info);
        p.kv("Sampling", RecordingSummary.settings(info, "jdk.ExecutionSample"));
        p.kv("Allocation", RecordingSummary.settings(info, "jdk.ObjectAllocationSample",
                "jdk.ObjectAllocationInNewTLAB"));
        p.kv("Locks", RecordingSummary.settings(info, "jdk.JavaMonitorEnter", "jdk.ThreadPark"));
        p.kv("GC pause", "JVM-wide: a collection stops every thread, so --thread does not select it");
        p.h2("Timeline (per " + Durations.format(r.bucketNanos()) + " from the window's start, UTC)");
        p.tableStart("From", "CPU samples", "GC pause", "Allocation", "Lock wait");
        for (int b = 0; b < r.buckets().size(); b++) {
            final TimelineReport.Bucket bucket = r.buckets().get(b);
            final String from = Durations.at(bucket.startNanos(), info.originNanos());
            p.row(RecordingSummary.timelineCells(b == r.buckets().size() - 1 && r.lastPartial()
                    ? from + " (partial)" : from, bucket.row()));
        }
        p.row(RecordingSummary.timelineCells("Total", r.totals()));
        p.tableEnd();
        p.para(RecordingSummary.TIMELINE_LEGEND + ".");
        for (final String note : r.notes()) {
            p.para(note + ".");
        }
        bars(p, r, "CPU samples", TimelineReport.Row::cpuSamples, Long::toString, 0);
        bars(p, r, "GC pause", TimelineReport.Row::gcPauseNanos, Durations::format, 1);
        bars(p, r, "Allocation", TimelineReport.Row::allocationBytes, Bytes::format, 2);
        bars(p, r, "Lock wait", TimelineReport.Row::lockWaitNanos, Durations::format, 3);
        return p.finish();
    }

    /** One quantity's bars, each as wide as its bucket and as tall as its share of the largest. */
    private static void bars(final Page p, final TimelineReport r, final String quantity,
                             final Function<TimelineReport.Row, TimelineReport.Cell> pick,
                             final LongFunction<String> format, final int colour) {
        p.h2(quantity);
        final List<TimelineReport.Bucket> buckets = r.buckets();
        if (buckets.isEmpty()) {
            return;
        }
        final long from = buckets.getFirst().startNanos();
        final long to = buckets.getLast().startNanos() + buckets.getLast().durationNanos();
        final double scale = to <= from ? 0 : (double) TIMELINE_WIDTH / (to - from);
        long max = 0;
        for (final TimelineReport.Bucket b : buckets) {
            max = Math.max(max, pick.apply(b.row()).value());
        }
        final StringBuilder svg = new StringBuilder();
        svg.append("<svg class=\"timeline\" viewBox=\"0 0 ").append(LABEL_WIDTH + TIMELINE_WIDTH + 10).append(' ')
                .append(BAR_HEIGHT + 20).append("\" xmlns=\"http://www.w3.org/2000/svg\">\n");
        svg.append("<text x=\"0\" y=\"15\" class=\"lbl\">").append(escape(quantity)).append("</text>\n");
        svg.append("<rect x=\"").append(LABEL_WIDTH).append("\" y=\"0\" width=\"").append(TIMELINE_WIDTH)
                .append("\" height=\"").append(BAR_HEIGHT).append("\" class=\"track\"/>\n");
        for (final TimelineReport.Bucket b : buckets) {
            final TimelineReport.Cell cell = pick.apply(b.row());
            if (cell.isOff() || max == 0) {
                continue;
            }
            final double height = (double) BAR_HEIGHT * cell.value() / max;
            svg.append("<rect x=\"").append(fmt(LABEL_WIDTH + (b.startNanos() - from) * scale))
                    .append("\" y=\"").append(fmt(BAR_HEIGHT - height)).append("\" width=\"")
                    .append(fmt(Math.max(1.5, b.durationNanos() * scale))).append("\" height=\"").append(fmt(height))
                    .append("\" fill=\"").append(PALETTE[colour]).append(cell.isPartial() ? "\" opacity=\"0.5" : "")
                    .append("\"><title>").append(escape(Durations.at(b.startNanos(), r.info().originNanos())))
                    .append(": ").append(escape(RecordingSummary.timelineCell(cell, format)))
                    .append("</title></rect>\n");
        }
        for (int t = 0; t <= 10; t++) {
            final double x = LABEL_WIDTH + t * (TIMELINE_WIDTH / 10.0);
            final long nanos = from - r.info().originNanos() + (long) ((to - from) * (t / 10.0));
            svg.append("<text x=\"").append(fmt(x)).append("\" y=\"").append(BAR_HEIGHT + 12)
                    .append("\" class=\"axis\">").append(Durations.offset(nanos)).append("</text>\n");
        }
        svg.append("</svg>\n");
        p.raw(svg.toString());
    }

    /**
     * A timeline table: one row per bucket, the bucket's start as an offset from the file's start
     * and the time of day, then one column per series, each value through {@code cell}. The series
     * share one cut; the last row says when the window's end cuts it short. Nothing without a series.
     */
    private static void timelineTable(final Page p, final RecordingInfo info, final String quantity,
                                      final List<String> names, final List<Series> series,
                                      final LongFunction<Object> cell) {
        if (series.isEmpty()) {
            return;
        }
        final Series cut = series.getFirst();
        p.h2("Timeline (" + quantity + " per " + Durations.format(cut.bucketNanos())
                + " from the window's start, UTC)");
        final List<String> headers = new ArrayList<>(List.of("From"));
        headers.addAll(names);
        p.tableStart(headers.toArray(String[]::new));
        for (int b = 0; b < cut.size(); b++) {
            final List<Object> cells = new ArrayList<>(headers.size());
            final String from = Durations.at(cut.bucketStartNanos(b), info.originNanos());
            cells.add(b == cut.size() - 1 && cut.isLastPartial() ? from + " (partial)" : from);
            for (final Series s : series) {
                cells.add(cell.apply(s.value(b)));
            }
            p.row(cells.toArray());
        }
        p.tableEnd();
    }

    /** Ranked rows given a column of their own in a waits, locks, stalls or io timeline, as hot's families. */
    private static final int TIMELINE_ROWS = HotReport.TIMELINE_GROUPS;

    /** The cell of a timeline of nanoseconds. */
    private static Object duration(final long nanos) {
        return Durations.format(nanos);
    }

    /** {@code jfrq procs}: the same tables as the text, cut to the same limits; {@code sites} per command. */
    public static String procs(final ProcessReport r, final int top, final int sites) {
        final Page p = new Page("jfrq procs", r.info());
        if (r.starts() == 0) {
            p.para("No process starts. jdk.ProcessStart is on in the 'default' and 'profile' settings; a recording "
                    + "made with either started no process in its span (with --thread, none by the threads it "
                    + "matches).");
            return p.finish();
        }
        p.kv("Processes", r.starts() + " started, " + r.perMinuteText(r.starts())
                + " per minute, " + r.commands().size() + (r.commands().size() == 1 ? " command" : " commands"));
        p.kv("Sites", "a command is the basename of the command line's first word; a site is " + r.siteKey());
        p.h2("By command");
        p.tableStart("Starts", "Per min", "Command", "Threads", "Sites", "Example");
        for (final ProcessReport.Command c : Json.top(r.commands(), top)) {
            p.row(c.starts(), r.perMinuteText(c.starts()), c.command(),
                    Listing.listed(c.threads(), ProcessReport.SHOWN), Listing.listed(c.sites(), sites), c.example());
        }
        if (r.commands().size() > top) {
            p.row("", "", "(" + Listing.more(r.commands().size() - top, "commands", "--top") + ")", "", "", "");
        }
        p.tableEnd();
        p.h2("By thread family");
        p.tableStart("Starts", "Per min", "Family", "Threads", "Commands");
        for (final ProcessReport.Family f : Json.top(r.families(), top)) {
            p.row(f.starts(), r.perMinuteText(f.starts()), f.name(), f.threads(),
                    Listing.listed(f.commands(), ProcessReport.SHOWN));
        }
        if (r.families().size() > top) {
            p.row("", "", "(" + Listing.more(r.families().size() - top, "families", "--top") + ")", "", "");
        }
        p.tableEnd();
        for (final ProcessReport.Family f : Json.top(r.families(), top)) {
            if (!f.alsoMatches().isEmpty()) {
                p.para(RecordingSummary.alsoMatchesNote(f.name(), f.alsoMatches()));
            }
        }
        return p.finish();
    }

    /** {@code jfrq waits}: the same table as the text, cut to the same limits; {@code sites} per class. */
    public static String waits(final WaitReport r, final int top, final int sites) {
        final Page p = new Page("jfrq waits", r.info());
        settingsKv(p, r.info(), "Thresholds", "jdk.JavaMonitorWait", "jdk.ThreadPark");
        if (r.waits() == 0) {
            p.para("No waits match. jdk.JavaMonitorWait and jdk.ThreadPark are on in the 'default' and 'profile' "
                    + "settings, for waits above the thresholds; check --thread and --class against 'jfrq info'.");
            return p.finish();
        }
        p.kv("Waited", r.summary());
        if (r.clipped() > 0) {
            p.kv("Note", r.clippedNote());
        }
        outsideKv(p, r.outside(), "wait");
        p.kv("Sites", Listing.sites(r.siteKey()));
        p.h2("By class waited on");
        p.tableStart("Event", "Class", "Total", "Waits", "Max", "Site", "Site total", "Site waits", "Below");
        for (final WaitReport.Monitor m : Json.top(r.classes(), top)) {
            boolean first = true;
            for (final WaitReport.Site site : Json.top(m.sites(), sites)) {
                p.row(first ? m.kind().label() : "", first ? ClassNames.pretty(m.className()) : "",
                        first ? Durations.format(m.totalNanos()) : "", first ? m.waits() : "",
                        first ? Durations.format(m.maxNanos()) : "", site.frame(), Durations.format(site.totalNanos()),
                        site.waits(), Listing.listed(site.below(), Listing.BELOW_SHOWN, WaitReport.Below::frame,
                                below -> Durations.format(Listing.sum(below, WaitReport.Below::totalNanos)) + " / "
                                        + Listing.sum(below, WaitReport.Below::waits)));
                first = false;
            }
            if (m.sites().size() > sites) {
                p.row("", "", "", "", "", "(" + Listing.more(m.sites().size() - sites, "sites", "--sites") + ")",
                        Durations.format(Listing.rest(m.sites(), sites, WaitReport.Site::totalNanos)),
                        Listing.rest(m.sites(), sites, WaitReport.Site::waits), "");
            }
        }
        if (r.classes().size() > top) {
            p.row("(" + Listing.more(r.classes().size() - top, "classes", "--top") + ")", "", "", "", "", "", "", "",
                    "");
        }
        p.tableEnd();
        final List<String> names = new ArrayList<>();
        final List<Series> series = new ArrayList<>();
        for (final WaitReport.Monitor m : Json.top(r.classes(), Math.min(top, TIMELINE_ROWS))) {
            names.add(ClassNames.pretty(m.className()));
            series.add(m.timeline());
        }
        timelineTable(p, r.info(), "wait time", names, series, Html::duration);
        return p.finish();
    }

    /**
     * {@code jfrq io}: the same tables as the text, cut to the same limits, each target whole;
     * {@code top} targets per kind, {@code sites} per target.
     */
    public static String io(final IoReport r, final int top, final int sites) {
        final Page p = new Page("jfrq io", r.info());
        final String[] types = IoReport.TYPES.toArray(String[]::new);
        settingsKv(p, r.info(), "Thresholds", types);
        final String throttles = r.info().hasSettings() ? RecordingSummary.throttles(r.info(), types) : "";
        if (!throttles.isEmpty()) {
            p.kv("Throttled", throttles);
        }
        if (r.operations() == 0) {
            p.para(r.noOperations());
            return p.finish();
        }
        p.kv("Recorded", r.totalsLine());
        p.kv("Note", r.recordedNote() + (r.sampledNote().isEmpty() ? "" : ". " + r.sampledNote())
                + (r.clipped() > 0 ? ". " + r.clippedNote() : "")
                + (r.outside().isEmpty() ? "" : ". " + r.outside().note("operation")));
        p.kv("Sites", "a site is " + r.siteKey());
        p.h2("By target");
        p.tableStart("Kind", "Target", "Total", "Ops", "Bytes", "Longest", "Threads", "Site", "Site total",
                "Site ops", "Site bytes");
        for (final IoReport.Kind kind : IoReport.Kind.values()) {
            final List<IoReport.Target> targets = r.targets(kind);
            for (final IoReport.Target t : Json.top(targets, top)) {
                boolean first = true;
                for (final IoReport.Site site : Json.top(t.sites(), sites)) {
                    p.row(first ? kind.label() : "", first ? t.target() : "",
                            first ? Durations.format(t.totalNanos()) : "", first ? t.operations() : "",
                            first ? Bytes.format(t.bytes()) : "", first ? Durations.format(t.maxNanos()) : "",
                            first ? Listing.listed(t.threads(), IoReport.SHOWN) : "", site.frame(),
                            Durations.format(site.totalNanos()), site.operations(), Bytes.format(site.bytes()));
                    first = false;
                }
                if (t.sites().size() > sites) {
                    p.row("", "", "", "", "", "", "",
                            "(" + Listing.more(t.sites().size() - sites, "sites", "--sites") + ")",
                            Durations.format(Listing.rest(t.sites(), sites, IoReport.Site::totalNanos)),
                            Listing.rest(t.sites(), sites, IoReport.Site::operations),
                            Bytes.format(Listing.rest(t.sites(), sites, IoReport.Site::bytes)));
                }
            }
            if (targets.size() > top) {
                p.row(kind.label(), "(" + Listing.more(targets.size() - top, "targets", "--top") + ")", "", "", "",
                        "", "", "", "", "", "");
            }
        }
        p.tableEnd();
        p.h2("By thread family");
        p.tableStart("Total", "Ops", "Bytes", "Family", "Threads");
        for (final IoReport.Family f : Json.top(r.families(), top)) {
            p.row(Durations.format(f.totalNanos()), f.operations(), Bytes.format(f.bytes()), f.name(), f.threads());
        }
        if (r.families().size() > top) {
            p.row("", "", "", "(" + Listing.more(r.families().size() - top, "families", "--top") + ")", "");
        }
        p.tableEnd();
        for (final IoReport.Family f : Json.top(r.families(), top)) {
            if (!f.alsoMatches().isEmpty()) {
                p.para(RecordingSummary.alsoMatchesNote(f.name(), f.alsoMatches()));
            }
        }
        p.h2("By site");
        p.tableStart("Total", "Ops", "Bytes", "Site");
        for (final IoReport.Site s : Json.top(r.sites(), top)) {
            p.row(Durations.format(s.totalNanos()), s.operations(), Bytes.format(s.bytes()), s.frame());
        }
        if (r.sites().size() > top) {
            p.row("", "", "", "(" + Listing.more(r.sites().size() - top, "sites", "--top") + ")");
        }
        p.tableEnd();
        final List<String> names = new ArrayList<>();
        final List<Series> series = new ArrayList<>();
        for (final IoReport.Target t : r.busiest(Math.min(top, TIMELINE_ROWS))) {
            names.add(t.kind().label() + " " + t.target());
            series.add(t.timeline());
        }
        timelineTable(p, r.info(), "I/O time", names, series, Html::duration);
        return p.finish();
    }

    public static String alloc(final AllocationReport report, final int top, final int sites, final SiteKey key) {
        final Page p = new Page("jfrq alloc", report.info());
        p.warnings(report.warnings());
        p.kv("Source", report.source());
        p.kv("Estimated allocation", Bytes.format(report.totalBytes()) + " over "
                + Durations.format(report.info().duration()) + " = " + Bytes.rate(report.rate())
                + " from " + report.samples() + " samples" + report.droppedNote());
        if (report.hasCounters()) {
            p.kv("JVM counters", Bytes.format(report.countedBytes()) + " on " + report.countedByThread().size()
                    + (report.countedByThread().size() == 1 ? " thread that has" : " threads that have")
                    + " one; the estimate for those, over the same stretches, is "
                    + Bytes.format(report.estimatedOnCountedThreads()) + (report.isEstimateErrorMaterial()
                    ? String.format(Locale.ROOT, " (%+.0f%%)", report.estimateError() * 100) : "")
                    + (report.totalBytes() > 0
                    ? String.format(Locale.ROOT, ", %.1f%% of the estimate above", report.countedCoverage() * 100)
                    : ""));
        } else if (report.classFiltered()) {
            p.kv("JVM counters", AllocationReport.NOT_BY_CLASS);
        } else if (report.isCounterOutsideWindow()) {
            p.kv("JVM counters", AllocationReport.NO_COUNTER_IN_WINDOW);
        }
        if (report.samples() == 0) {
            if (report.events() == 0) {
                p.para(report.noEvents());
            } else {
                p.para("Every thread was sampled once, and a thread's first sample carries its history from before "
                        + "the recording, so none is in the estimate (docs/design/alloc.md). Record for longer, "
                        + "or read the JVM's counters below.");
            }
            if (report.hasCounters()) {
                p.h2("By thread (JVM counters)");
                p.tableStart("Thread", "Counted");
                final List<Map.Entry<String, Long>> rows = new ArrayList<>(report.countedByThread().entrySet());
                rows.sort(Map.Entry.<String, Long>comparingByValue().reversed());
                for (final Map.Entry<String, Long> e : rows.subList(0, Math.min(top, rows.size()))) {
                    p.row(e.getKey(), Bytes.format(e.getValue()));
                }
                p.tableEnd();
            }
            return p.finish();
        }

        p.h2("By thread");
        p.tableStart("Thread", "Bytes", "Counted", "Rate", "Share", "Samples", "Top classes");
        for (final AllocationReport.Row<String> r : report.threads(top)) {
            final StringBuilder classes = new StringBuilder();
            for (final AllocationReport.Row<String> c : report.classesOf(r.key(), 3)) {
                if (!classes.isEmpty()) {
                    classes.append(", ");
                }
                classes.append(ClassNames.simple(c.key())).append(' ').append(pct(c.bytes(), r.bytes()));
            }
            p.row(r.key(), Bytes.format(r.bytes()), report.counted(r.key()).map(Bytes::format).orElse(""),
                    Bytes.rate(report.rate(r.bytes())), pct(r.share()), AllocationReport.Support.withVirtual(
                    report.support().samplesOfThread(r.key()), r.bytes(),
                    report.support().virtualBytesOfThread(r.key())),
                    classes);
        }
        p.tableEnd();

        p.h2("By class");
        p.tableStart("Class", "Bytes", "Rate", "Share", "Samples");
        for (final AllocationReport.Row<String> r : report.classes(top)) {
            p.row(ClassNames.pretty(r.key()), Bytes.format(r.bytes()), Bytes.rate(report.rate(r.bytes())),
                    pct(r.share()), AllocationReport.Support.withVirtual(report.support().samplesOfClass(r.key()),
                    r.bytes(), report.support().virtualBytesOfClass(r.key())));
        }
        p.tableEnd();

        p.h2("By site: " + key.description());
        final StringBuilder packages = new StringBuilder();
        for (final AllocationReport.Row<String> root : report.packageRoots(PACKAGES_SHOWN)) {
            packages.append(packages.isEmpty() ? "" : ", ").append(root.key()).append(' ').append(pct(root.share()));
        }
        if (!packages.isEmpty()) {
            p.kv("Packages", packages + (!key.fromApp()
                    ? " — --app PREFIX ranks by the innermost frame in one of them instead" : ""));
        }
        p.tableStart("Site", "Bytes", "Rate", "Share", "Samples");
        final List<AllocationReport.SiteRow> siteRows = report.sites(key, Integer.MAX_VALUE);
        for (final AllocationReport.SiteRow r : siteRows.subList(0, Math.min(sites, siteRows.size()))) {
            p.row(r.label() + (r.stacks() > 1 ? " (" + r.stacks() + " stacks, the biggest below)" : ""),
                    Bytes.format(r.bytes()), Bytes.rate(report.rate(r.bytes())), pct(r.share()),
                    AllocationReport.Support.withVirtual(r.samples(), r.bytes(), r.virtualBytes()));
            p.stackRow(5, r.stack());
        }
        if (siteRows.size() > sites) {
            p.row("(" + Listing.more(siteRows.size() - sites, "sites", "--sites") + ")", "", "", "", "");
        }
        p.tableEnd();
        return p.finish();
    }

    /**
     * {@code health}: {@code top} rows per table, and {@code sites} humongous sites and creating
     * paths per class, the rest summed on one row.
     */
    public static String health(final HealthReport r, final int top, final int sites) {
        final Page p = new Page("jfrq health", r.info());
        p.warnings(r.warnings());
        p.h2("Findings (from the JVM's own events, the most serious first)");
        boolean humongousListed = false;
        if (r.findings().isEmpty()) {
            p.kv("None", HealthReport.NO_FINDINGS);
        } else {
            p.tableStart("Finding", "Count", "What it means");
            for (final HealthReport.Finding f : r.findings()) {
                p.row(f.kind().name(), f.count(), f.text());
                if (f.kind() == HealthReport.Finding.Kind.HUMONGOUS_ALLOCATION) {
                    p.row("Humongous sites", "", r.humongous().basis());
                    humongousRows(p, r, sites);
                    humongousListed = true;
                }
            }
            p.tableEnd();
        }
        if (!humongousListed) {
            p.h2("Humongous allocations (" + r.humongous().basis() + ")");
            p.tableStart("Site", "Allocations", "Bytes");
            humongousRows(p, r, sites);
            p.tableEnd();
        }
        final HealthReport.Gc gc = r.gc();
        p.h2("GC");
        if (gc.count() == 0) {
            p.kv("Collections", "no jdk.GarbageCollection events " + RecordingSummary.scope(r.info()));
        } else {
            p.kv("Collections", gc.count() + " (" + HealthReport.counts(gc.collections()) + "); " + gc.oldCycles()
                    + " old-generation cycles");
            p.kv("Paused", Durations.format(gc.pauseNanos()) + " in " + Durations.format(r.info().span().duration())
                    + String.format(Locale.ROOT, ", %.2f%% of the time", 100.0 * gc.pauseNanos()
                    / Math.max(1, r.info().span().duration()))
                    + (gc.gcTimeRatio() == Nulls.INT_NULL ? "" : String.format(Locale.ROOT,
                    " (the JVM's goal: at most %.1f%%, GCTimeRatio %d)", 100.0 / (1 + gc.gcTimeRatio()),
                    gc.gcTimeRatio())));
            p.kv("Longest", Durations.format(gc.longestPauseNanos()) + (gc.pauseTargetNanos() == Nulls.LONG_NULL
                    ? " (no pause target set)" : " (target " + Durations.format(gc.pauseTargetNanos()) + ")"));
            if (gc.maxHeapBytes() != Nulls.LONG_NULL) {
                p.kv("Heap max", Bytes.format(gc.maxHeapBytes()));
            }
            p.kv("Causes", HealthReport.counts(gc.causes()) + gc.causesNote());
        }
        final String afterGc = r.heapAfterGcLine();
        if (!afterGc.isEmpty()) {
            p.kv("Heap after GC", afterGc);
        }
        vmOperations(p, r, top);
        p.h2("Trends (floor: the lowest value in the first and in the last third of the window)");
        if (r.trends().isEmpty()) {
            p.kv("None", HealthReport.NO_TRENDS + " " + RecordingSummary.scope(r.info()));
        } else {
            p.tableStart("Series", "Start", "End", "Min", "Max", "Mean", "Floor, first third", "Floor, last third");
            for (final HealthReport.Series s : r.trends()) {
                p.row(s.name(), s.format(s.start()), s.format(s.end()), s.format(s.min()), s.format(s.max()),
                        s.format(s.mean()), s.format(s.floorFirst()), s.format(s.floorLast()));
            }
            p.tableEnd();
        }
        final String threads = r.threads().sentence();
        if (!threads.isEmpty()) {
            p.kv("Threads", threads);
        }
        final String cpu = r.threadCpuLine();
        if (!cpu.isEmpty()) {
            p.kv("Thread CPU", cpu);
        }
        final String heap = r.heapNote();
        if (!heap.isEmpty()) {
            p.kv("Heap", heap);
        }
        if (!r.nativeMemory().isEmpty()) {
            p.h2("Native memory (" + HealthReport.NATIVE_MEMORY_RULE + ")");
            p.tableStart("Category", "Start", "End", "Min", "Max", "Floor, first third", "Floor, last third");
            for (final HealthReport.Series s
                    : r.nativeMemory().subList(0, (int) Math.min(top + 1L, r.nativeMemory().size()))) {
                p.row(s.name(), s.format(s.start()), s.format(s.end()), s.format(s.min()), s.format(s.max()),
                        s.format(s.floorFirst()), s.format(s.floorLast()));
            }
            p.tableEnd();
        }
        final HealthReport.Throwables t = r.throwables();
        p.h2("Throwables created (counted in the constructor: a rethrow does not count again)");
        final double rate = t.rate();
        p.kv("Created", Double.isNaN(rate) ? "unknown: jdk.ExceptionStatistics was not recorded twice"
                : String.format(Locale.ROOT, "%d in %s = %.1f/s, exactly", t.created(),
                Durations.format(t.createdNanos()), rate));
        p.kv("Events", t.samples() == 0 ? r.noThrows() : t.samples() + " jdk.JavaExceptionThrow"
                + (t.throttle() == null ? ", every one"
                : " (throttled at " + r.throttleInWords()
                + ": every one below that rate, a sample above it; the shares below are of the events)"));
        if (!t.errors().isEmpty()) {
            p.kv("Errors", HealthReport.counts(t.errors()));
        }
        if (t.samples() > 0) {
            p.tableStart("Class", "Events", "Share", "Per second", HealthReport.WHEN, "Example message");
            for (final HealthReport.ClassRow c : t.byClass().subList(0, Math.min(top, t.byClass().size()))) {
                p.row(ClassNames.pretty(c.className()), c.samples(), pct(c.share()),
                        Double.isNaN(rate) ? "" : String.format(Locale.ROOT, "~%.1f", c.share() * rate),
                        HealthReport.when(c, r.info().originNanos()), c.message() == null ? "" : c.message());
            }
            p.tableEnd();
            p.para("By site: " + t.siteRule());
            p.tableStart("Site", "Class", "Events", "Share");
            for (final HealthReport.SiteRow s : t.bySite().subList(0, Math.min(top, t.bySite().size()))) {
                p.row(s.site(), ClassNames.pretty(s.className()), s.samples(), pct(s.share()));
                p.stackRow(4, s.stack());
            }
            p.tableEnd();
        }
        throwablePaths(p, r, top, sites);
        return p.finish();
    }

    /** Three-column rows of the humongous sites, or of the note that says why there are none. */
    private static void humongousRows(final Page p, final HealthReport r, final int sites) {
        final List<HealthReport.AllocationSite> all = r.humongous().sites();
        if (all.isEmpty()) {
            p.row("", "", r.humongousNote());
            return;
        }
        for (final HealthReport.AllocationSite s : Json.top(all, sites)) {
            p.row(s.site(), s.count(), Bytes.format(s.bytes()));
            p.stackRow(3, s.stack());
        }
        if (all.size() > sites) {
            p.row("(" + Listing.more(all.size() - sites, "sites", "--sites") + ")",
                    Listing.rest(all, sites, HealthReport.AllocationSite::count),
                    Bytes.format(Listing.rest(all, sites, HealthReport.AllocationSite::bytes)));
        }
    }

    private static void vmOperations(final Page p, final HealthReport r, final int top) {
        final HealthReport.VmOperations v = r.vmOperations();
        final String threshold = r.vmOperationThreshold();
        p.h2("VM operations (" + HealthReport.VM_OPERATION_EVENT + (threshold.isEmpty() ? "" : ", " + threshold)
                + ", the most total time first)");
        if (v.byOperation().isEmpty()) {
            p.kv("None", HealthReport.NO_VM_OPERATIONS + " " + RecordingSummary.scope(r.info()));
        } else {
            p.tableStart("Operation", "Count", "Total", "Longest", "At a safepoint");
            for (final HealthReport.VmOperation o : Json.top(v.byOperation(), top)) {
                p.row(o.operation(), o.count(), Durations.format(o.totalNanos()), Durations.format(o.longestNanos()),
                        o.safepoint());
            }
            if (v.byOperation().size() > top) {
                p.row("(" + Listing.more(v.byOperation().size() - top, "operations", "--top") + ")",
                        Listing.rest(v.byOperation(), top, HealthReport.VmOperation::count),
                        Durations.format(Listing.rest(v.byOperation(), top, HealthReport.VmOperation::totalNanos)),
                        "", "");
            }
            p.tableEnd();
        }
        p.para(HealthReport.NO_HANDSHAKE + ".");
    }

    /** The creating paths of the classes {@code --throwable} names; nothing without it. */
    private static void throwablePaths(final Page p, final HealthReport r, final int top, final int sites) {
        final HealthReport.ThrowablePaths paths = r.throwablePaths();
        if (paths == null) {
            return;
        }
        p.h2("Creating paths of " + paths.glob() + " (below the construction, as by site)");
        if (paths.classes().isEmpty()) {
            p.kv("None", "no jdk.JavaExceptionThrow event of a class " + paths.glob() + " matches");
            return;
        }
        p.tableStart("Class / path", "Events");
        for (final HealthReport.ClassPaths c : Json.top(paths.classes(), top)) {
            p.row(ClassNames.pretty(c.className()), c.count());
            for (final HealthReport.PathRow row : Json.top(c.paths(), sites)) {
                p.row(row.site(), row.count());
                p.stackRow(2, row.stack());
            }
            if (c.paths().size() > sites) {
                p.row("(" + Listing.more(c.paths().size() - sites, "paths", "--sites") + ")",
                        Listing.rest(c.paths(), sites, HealthReport.PathRow::count));
            }
        }
        if (paths.classes().size() > top) {
            p.row("(" + Listing.more(paths.classes().size() - top, "classes", "--top") + ")",
                    Listing.rest(paths.classes(), top, HealthReport.ClassPaths::count));
        }
        p.tableEnd();
    }

    /** {@code health} over several recordings: one row each, then each one's findings. */
    public static String healthCompared(final List<HealthReport> reports) {
        final List<Path> files = new ArrayList<>(reports.size());
        for (final HealthReport r : reports) {
            files.add(r.info().file());
        }
        final List<String> labels = RecordingSummary.labels(files);
        final Page p = new Page("jfrq health of " + reports.size() + " recordings", String.join(", ", labels));
        p.para(HealthReport.COMPARED_RULE);
        p.tableStart(HealthReport.COMPARED.toArray(new String[0]));
        for (int i = 0; i < reports.size(); i++) {
            p.row(reports.get(i).comparedCells(labels.get(i)));
        }
        p.tableEnd();
        for (int i = 0; i < reports.size(); i++) {
            final HealthReport r = reports.get(i);
            p.h2(labels.get(i));
            p.kv("Recording", r.info().file().toString());
            if (r.info().isWindowed()) {
                p.kv("Window", RecordingSummary.window(r.info()));
            }
            p.warnings(r.info().warnings());
            p.warnings(r.warnings());
            if (r.findings().isEmpty()) {
                p.kv("Findings", "none");
            } else {
                p.tableStart("Finding", "Count", "What it means");
                for (final HealthReport.Finding f : r.findings()) {
                    p.row(f.kind().name(), f.count(), f.text());
                }
                p.tableEnd();
            }
        }
        return p.finish();
    }

    public static String info(final RecordingInfo info, final ThreadCensus.Result census) {
        return info(info, census, null, Integer.MAX_VALUE);
    }

    /**
     * {@code info}, its event types and thread families cut at {@code top}, with how the threads
     * {@code --thread} names were started when it was given ({@code starts}).
     */
    public static String info(final RecordingInfo info, final ThreadCensus.Result census,
                              final RecordingSummary.Starts starts, final int top) {
        final Page p = new Page("jfrq info", info);
        final String lives = RecordingSummary.lives(census);
        p.kv("Threads", info.threads().size() + " seen in events" + (lives.isEmpty() ? "" : "; " + lives));
        p.kv("Chunks", Integer.toString(info.chunks()));
        if (info.hasSettings()) {
            settingsKv(p, info, "Sampling", "jdk.ExecutionSample", "jdk.NativeMethodSample");
            settingsKv(p, info, "Thresholds", RecordingSummary.thresholded(info));
            final String throttles = RecordingSummary.throttles(info, RecordingSummary.throttled(info));
            if (!throttles.isEmpty()) {
                p.kv("Throttled", throttles);
            }
            settingsKv(p, info, "Allocation", "jdk.ObjectAllocationSample", "jdk.ObjectAllocationInNewTLAB");
        } else {
            p.kv("Settings", "unknown: the recording has no jdk.ActiveSetting events");
        }
        p.h2("Event types");
        p.tableStart("Event type", "Count", "Enabled", "Threshold", "Period", "Throttle");
        final List<Map.Entry<String, Long>> byCount = new ArrayList<>(info.eventCounts().entrySet());
        byCount.sort(Map.Entry.<String, Long>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()));
        for (final Map.Entry<String, Long> e : byCount.subList(0, Math.min(top, byCount.size()))) {
            final String type = e.getKey();
            p.row(type, e.getValue(), RecordingSummary.settingCell(info, type, "enabled"),
                    RecordingSummary.settingCell(info, type, "threshold"),
                    RecordingSummary.settingCell(info, type, "period"),
                    RecordingSummary.settingCell(info, type, "throttle"));
        }
        if (byCount.size() > top) {
            p.row("(" + Listing.more(byCount.size() - top, "event types", "--top") + ")", "", "", "", "", "");
        }
        p.tableEnd();

        final List<RecordingSummary.Family> families = RecordingSummary.threadFamilies(info, census);
        if (!families.isEmpty()) {
            p.h2("Threads (the names --thread matches)");
            p.tableStart(RecordingSummary.familyHeaders(census, families).toArray(new String[0]));
            for (final RecordingSummary.Family f : families.subList(0, Math.min(top, families.size()))) {
                p.row(RecordingSummary.familyCells(f, census, families));
            }
            p.tableEnd();
            if (families.size() > top) {
                p.para("(" + Listing.more(families.size() - top, "thread families", "--top") + ")");
            }
            for (final String note : RecordingSummary.familyNotes(census, families)) {
                p.para(note);
            }
        }
        if (starts != null) {
            p.h2("Starts of " + starts.glob());
            p.kv("Starts", RecordingSummary.startsLine(starts, info));
            if (starts.starts() > 0) {
                p.kv("Busiest", RecordingSummary.peaksLine(starts, info.originNanos()));
                p.para("Created by: " + RecordingSummary.CREATOR_RULE);
                p.tableStart("Site", "Starts", "Share", "Started from");
                for (final RecordingSummary.Creator c : starts.creators()) {
                    p.row(c.site(), c.starts(), String.format(Locale.ROOT, "%.1f%%", c.share() * 100),
                            names(c.parents()));
                    if (!c.stack().isEmpty()) {
                        p.stackRow(4, c.stack());
                    }
                }
                p.tableEnd();
            }
        }
        return p.finish();
    }

    /** One settings line of {@code info}, left out when none of {@code types} has a setting. */
    private static void settingsKv(final Page p, final RecordingInfo info, final String label, final String... types) {
        final String settings = RecordingSummary.settings(info, types);
        if (!settings.isEmpty()) {
            p.kv(label, settings);
        }
    }

    /** The note on what a whole read counted outside the span, {@code noun} naming one event; left out when none. */
    private static void outsideKv(final Page p, final OutsideSpan outside, final String noun) {
        if (!outside.isEmpty()) {
            p.kv("Note", outside.note(noun));
        }
    }

    /** {@code , window +1.000s ... } under {@code --from}/{@code --to}, else nothing. */
    private static String window(final RecordingInfo info) {
        return info.isWindowed() ? ", window " + RecordingSummary.window(info) : "";
    }

    public static String allocDiff(final AllocationDiff diff, final int top, final int sites, final SiteKey key) {
        final Page p = new Page("jfrq alloc diff", diff.current().info());
        p.kv("Baseline", diff.baseline().info().file().toString() + " (" + Bytes.rate(diff.baseline().rate()) + ")"
                + window(diff.baseline().info()));
        final List<String> baselineWarnings = new ArrayList<>();
        for (final String w : diff.baseline().info().warnings()) {
            baselineWarnings.add("baseline: " + w);
        }
        p.warnings(baselineWarnings);
        p.kv("Current", diff.current().info().file().toString() + " (" + Bytes.rate(diff.current().rate()) + ")"
                + window(diff.current().info()));
        p.warnings(diff.warnings());
        p.kv("Change", Bytes.signedRate(diff.total().delta()) + " (" + ratio(diff.total().ratio()) + ")");
        p.para("Rates are bytes/second so recordings of different length compare. The sample counts are the "
                + "evidence behind each change: a few hundred percent on a handful of samples "
                + "is noise, not a finding.");

        final AllocationReport.Support before = diff.baseline().support();
        final AllocationReport.Support after = diff.current().support();
        p.h2("By thread");
        deltaTable(p, "Thread", diff.threads(top), k -> k,
                k -> before.samplesOfThread(k) + " -> " + after.samplesOfThread(k));
        p.h2("By class");
        deltaTable(p, "Class", diff.classes(top), ClassNames::pretty,
                k -> before.samplesOfClass(k) + " -> " + after.samplesOfClass(k));
        p.h2("By site: " + key.description());
        p.tableStart("Site", "Before", "After", "Change", "Samples");
        final List<AllocationDiff.Delta<AllocationDiff.Site>> deltas = diff.sites(key, Integer.MAX_VALUE);
        for (final AllocationDiff.Delta<AllocationDiff.Site> d : deltas.subList(0, Math.min(sites, deltas.size()))) {
            p.row(d.key().label(), Bytes.rate(d.beforeRate()), Bytes.rate(d.afterRate()),
                    Bytes.signedRate(d.delta()) + " (" + ratio(d.ratio()) + ")",
                    d.key().beforeSamples() + " -> " + d.key().afterSamples());
            p.stackRow(5, d.key().stack());
        }
        if (deltas.size() > sites) {
            p.row("(" + Listing.more(deltas.size() - sites, "sites", "--sites") + ")", "", "", "", "");
        }
        p.tableEnd();
        return p.finish();
    }

    /** Rates on both sides, the change, and the samples behind each side, which say whether the change is noise. */
    private static <K> void deltaTable(final Page p, final String keyHeader, final List<AllocationDiff.Delta<K>> deltas,
                                       final Function<K, String> name, final Function<K, String> samples) {
        p.tableStart(keyHeader, "Before", "After", "Change", "Samples");
        for (final AllocationDiff.Delta<K> d : deltas) {
            p.row(name.apply(d.key()), Bytes.rate(d.beforeRate()), Bytes.rate(d.afterRate()),
                    Bytes.signedRate(d.delta()) + " (" + ratio(d.ratio()) + ")", samples.apply(d.key()));
        }
        p.tableEnd();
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

    static String pct(final double share) {
        return String.format(Locale.ROOT, "%.1f%%", share * 100);
    }

    static String pct(final long part, final long whole) {
        return whole == 0 ? "0%" : String.format(Locale.ROOT, "%.0f%%", 100.0 * part / whole);
    }

    private static void thresholds(final Page p, final RecordingInfo info) {
        final StringBuilder sb = new StringBuilder();
        for (final String t : List.of("jdk.JavaMonitorEnter", "jdk.ThreadPark")) {
            final String threshold = RecordingSummary.settingCell(info, t, "threshold");
            if (!threshold.isEmpty()) {
                sb.append(t).append(' ').append(threshold).append("; ");
            }
        }
        if (!sb.isEmpty()) {
            p.kv("Thresholds", sb.toString());
        }
    }

    /** Thread names, capped and folded the same way as the text report ({@link RecordingSummary#threadNames}). */
    private static String names(final Set<ThreadRef> threads) {
        return RecordingSummary.threadNames(threads, NAMES_SHOWN);
    }

    /** The {@link #MAX_BOXES_PER_ROW} longest boxes of a row, back in time order. */
    private static List<Box> longest(final List<Box> boxes) {
        if (boxes.size() <= MAX_BOXES_PER_ROW) {
            return boxes;
        }
        final List<Box> sorted = new ArrayList<>(boxes);
        sorted.sort(Comparator.comparingLong((Box b) -> b.interval().duration()).reversed());
        final List<Box> kept = new ArrayList<>(sorted.subList(0, MAX_BOXES_PER_ROW));
        kept.sort(Comparator.comparing(Box::interval));
        return kept;
    }

    private static final String[] PALETTE = {
            "#1f77b4", "#ff7f0e", "#2ca02c", "#d62728", "#9467bd", "#8c564b", "#e377c2", "#17becf"};

    static String colour(final Stall.Verdict v) {
        return switch (v) {
            case GC_PAUSE, SAFEPOINT -> "#9e9e9e";
            case BLOCKED_MONITOR -> "#d62728";
            case PARKED, OBJECT_WAIT -> "#e377c2";
            case SLEEP -> "#9467bd";
            case BLOCKING_IO -> "#ff7f0e";
            case BUSY -> "#1f77b4";
            case SATURATED -> "#17becf";
            case UNEXPLAINED -> "#bcbd22";
        };
    }

    private record Box(Interval interval, String colour, String title) {
    }

    /** The axis reads in offsets from {@code originNanos}, the recording's start, as every offset jfrq prints. */
    private static String timeline(final Interval span, final long originNanos, final List<String> labels,
            final List<List<Box>> rows) {
        final double scale = span.duration() <= 0 ? 0 : (double) TIMELINE_WIDTH / span.duration();
        final int height = rows.size() * ROW_HEIGHT + 20;
        final StringBuilder svg = new StringBuilder();
        svg.append("<svg class=\"timeline\" viewBox=\"0 0 ").append(LABEL_WIDTH + TIMELINE_WIDTH + 10).append(' ')
                .append(height).append("\" xmlns=\"http://www.w3.org/2000/svg\">\n");
        for (int r = 0; r < rows.size(); r++) {
            final int y = r * ROW_HEIGHT;
            svg.append("<text x=\"0\" y=\"").append(y + 15).append("\" class=\"lbl\">")
                    .append(escape(trunc(labels.get(r)))).append("</text>\n");
            svg.append("<rect x=\"").append(LABEL_WIDTH).append("\" y=\"").append(y + 3).append("\" width=\"")
                    .append(TIMELINE_WIDTH).append("\" height=\"").append(ROW_HEIGHT - 6)
                    .append("\" class=\"track\"/>\n");
            for (final Box b : rows.get(r)) {
                final double x = LABEL_WIDTH + (b.interval.start() - span.start()) * scale;
                final double w = Math.max(1.5, b.interval.duration() * scale);
                svg.append("<rect x=\"").append(fmt(x)).append("\" y=\"").append(y + 3)
                        .append("\" width=\"").append(fmt(w)).append("\" height=\"").append(ROW_HEIGHT - 6)
                        .append("\" fill=\"").append(b.colour)
                        .append("\"><title>").append(escape(b.title)).append("</title></rect>\n");
            }
        }
        final int axisY = rows.size() * ROW_HEIGHT + 12;
        for (int t = 0; t <= 10; t++) {
            final double x = LABEL_WIDTH + t * (TIMELINE_WIDTH / 10.0);
            final long nanos = span.start() - originNanos + (long) (span.duration() * (t / 10.0));
            svg.append("<text x=\"").append(fmt(x)).append("\" y=\"").append(axisY).append("\" class=\"axis\">")
                    .append(Durations.offset(nanos)).append("</text>\n");
        }
        svg.append("</svg>\n");
        return svg.toString();
    }

    private static String trunc(final String s) {
        return s.length() > 34 ? s.substring(0, 31) + "…" : s;
    }

    private static String fmt(final double d) {
        return String.format(Locale.ROOT, "%.1f", d);
    }

    static String escape(final String s) {
        int first = -1;
        for (int i = 0; i < s.length(); i++) {
            final char c = s.charAt(i);
            if (c == '<' || c == '>' || c == '&' || c == '"') {
                first = i;
                break;
            }
        }
        if (first < 0) {
            return s;
        }
        final StringBuilder sb = new StringBuilder(s.length() + 16);
        for (final char c : s.toCharArray()) {
            switch (c) {
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                case '&' -> sb.append("&amp;");
                case '"' -> sb.append("&quot;");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }

    /** Accumulates a page. */
    private static final class Page {
        private final StringBuilder sb = new StringBuilder();

        Page(final String title, final RecordingInfo info) {
            this(title, info.file().getFileName().toString());
            kv("Recording", info.file().toString());
            kv("Span", Durations.format(info.fileSpan().duration()) + " from "
                    + Instant.ofEpochSecond(0, info.originNanos()));
            if (info.isWindowed()) {
                kv("Window", RecordingSummary.window(info));
            }
            warnings(info.warnings());
        }

        /** A page about several recordings: each section names its own. */
        Page(final String title, final String subtitle) {
            sb.append("<!doctype html>\n<html><head><meta charset=\"utf-8\"><title>").append(escape(title))
                    .append(" · ").append(escape(subtitle)).append("</title>\n<style>\n")
                    .append(CSS).append("</style></head><body>\n<h1>").append(escape(title)).append("</h1>\n<dl>");
        }

        void kv(final String k, final String v) {
            sb.append("<dt>").append(escape(k)).append("</dt><dd>").append(escape(v)).append("</dd>\n");
        }

        void warnings(final List<String> warnings) {
            if (warnings.isEmpty()) {
                return;
            }
            sb.append("</dl><ul class=\"warn\">");
            for (final String w : warnings) {
                sb.append("<li>").append(escape(w)).append("</li>");
            }
            sb.append("</ul><dl>");
        }

        /** A sentence of explanation between the sections. */
        void para(final String text) {
            sb.append("</dl>\n<p>").append(escape(text)).append("</p>\n<dl>");
        }

        void h2(final String text) {
            sb.append("</dl>\n<h2>").append(escape(text)).append("</h2>\n<dl>");
        }

        void raw(final String html) {
            sb.append("</dl>\n").append(html).append("<dl>");
        }

        void tableStart(final String... headers) {
            sb.append("</dl>\n<table><thead><tr>");
            for (final String h : headers) {
                sb.append("<th>").append(escape(h)).append("</th>");
            }
            sb.append("</tr></thead><tbody>\n");
        }

        private static final Pattern NUMERIC =
                Pattern.compile("^[+\\-]?[0-9.]+( ?[a-zA-Zµ%/]+)?$");

        void row(final Object... cells) {
            sb.append("<tr>");
            for (final Object c : cells) {
                final String text = c == null ? "" : String.valueOf(c);
                final boolean numeric = !text.isEmpty() && (Character.isDigit(text.charAt(0)) || text.charAt(0) == '+'
                        || text.charAt(0) == '-') && NUMERIC.matcher(text).matches();
                sb.append(numeric ? "<td class=\"n\">" : "<td>").append(escape(text)).append("</td>");
            }
            sb.append("</tr>\n");
        }

        void stackRow(final int colspan, final Stack stack) {
            stackRow(colspan, stack, STACK_FRAMES);
        }

        void stackRow(final int colspan, final Stack stack, final int frames) {
            sb.append("<tr class=\"stack\"><td colspan=\"").append(colspan).append("\"><pre>")
                    .append(escape(stack.pretty("", frames))).append("</pre></td></tr>\n");
        }

        /** A line in a stack's place, for a stack that is already on the page. */
        void noteRow(final int colspan, final String text) {
            sb.append("<tr class=\"stack\"><td colspan=\"").append(colspan).append("\"><pre>")
                    .append(escape(text)).append("</pre></td></tr>\n");
        }

        void tableEnd() {
            sb.append("</tbody></table>\n<dl>");
        }

        String finish() {
            sb.append("</dl>\n<p class=\"foot\">Generated by jfrq.</p></body></html>\n");
            return sb.toString();
        }
    }

    private static final String CSS = """
            :root {
              color-scheme: light dark;
              --bg: #ffffff; --fg: #222222; --muted: #555555; --faint: #999999;
              --rule: #dddddd; --cell: #eeeeee; --head: #f5f5f5; --track: #f0f0f0;
              --warn-bg: #fff7e0; --warn-edge: #e6a700;
            }
            @media (prefers-color-scheme: dark) {
              :root {
                --bg: #121417; --fg: #e6e6e6; --muted: #b0b0b0; --faint: #808080;
                --rule: #333a42; --cell: #262b31; --head: #1c2025; --track: #1e2329;
                --warn-bg: #2e2513; --warn-edge: #b98900;
              }
            }
            body { font: 14px/1.4 -apple-system, Segoe UI, Helvetica, Arial, sans-serif; margin: 2em;
                   color: var(--fg); background: var(--bg); }
            h1 { font-size: 1.5em; } h2 { font-size: 1.15em; margin-top: 1.6em; border-bottom: 1px solid var(--rule); }
            dl { display: grid; grid-template-columns: max-content auto; gap: 0.2em 1em; margin: 0.6em 0; }
            dl:empty { display: none; }
            dt { font-weight: 600; } dd { margin: 0; }
            table { border-collapse: collapse; width: 100%; margin: 0.5em 0; }
            th, td { text-align: left; padding: 0.3em 0.6em; border-bottom: 1px solid var(--cell);
                     vertical-align: top; }
            th { background: var(--head); }
            td.n { text-align: right; font-variant-numeric: tabular-nums; white-space: nowrap; }
            tr.stack td { padding: 0 0.6em 0.6em 2em; border-bottom: 1px solid var(--cell); }
            pre { margin: 0; font: 12px/1.35 ui-monospace, SFMono-Regular, Menlo, monospace; color: var(--muted); }
            ul.warn { background: var(--warn-bg); border-left: 4px solid var(--warn-edge);
                      padding: 0.6em 1em 0.6em 2em; }
            svg.timeline { width: 100%; height: auto; font: 11px sans-serif; }
            svg .track { fill: var(--track); } svg .lbl { fill: var(--fg); }
            svg .axis { fill: var(--faint); text-anchor: middle; }
            p.legend .key { white-space: nowrap; }
            p.legend i { display: inline-block; width: 12px; height: 12px; margin: 0 4px 0 10px;
                         vertical-align: middle; }
            p.foot { color: var(--faint); margin-top: 3em; }
            """;
}
