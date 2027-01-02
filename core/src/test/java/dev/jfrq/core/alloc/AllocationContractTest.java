// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.alloc;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;

import dev.jfrq.core.jfr.RecordingInfo;
import dev.jfrq.core.model.Frame;
import dev.jfrq.core.model.Interval;
import dev.jfrq.core.model.SiteKey;
import dev.jfrq.core.model.Stack;
import dev.jfrq.core.model.ThreadRef;
import dev.jfrq.core.report.Series;
import dev.jfrq.core.util.Glob;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The rules of `CONTRACT.md` at their edges: each test names the rule it holds.
class AllocationContractTest {

    private static final long S = AllocationTest.S;
    private static final long MS = 1_000_000L;
    private static final Stack SITE = AllocationTest.SITE_A;
    private static final ThreadRef CARRIER = new ThreadRef(1, "carrier");
    private static final ThreadRef WORKER = new ThreadRef(2, "worker");
    private static final ThreadRef VIRTUAL = new ThreadRef(3, "vt", true);

    private static AllocationCollector collector() {
        return new AllocationCollector(Glob.any(), Optional.empty(), Series.AUTO);
    }

    private static AllocationReport finish(final AllocationCollector c) {
        c.finish(AllocationTest.info("a.jfr", 10));
        return c.report();
    }

    /// The carrier's counter grows by `growth` between the two times.
    private static void counted(final AllocationCollector c, final long fromNanos, final long toNanos,
            final long growth) {
        c.counter(CARRIER, fromNanos, 1_000);
        c.counter(CARRIER, toNanos, 1_000 + growth);
    }

    /// R2: a weightless sample does not choose the family, so the TLAB events keep their timeline and their counters.
    @Test
    void aWeightlessSampleLeavesTheTlabEventsTheirTimes() {
        final AllocationCollector c = collector();
        c.started(WORKER, S);
        c.sample(WORKER, 0, 0, "[B", SITE);
        c.tlab(WORKER, 2 * S, 500, "[B", SITE);
        c.counter(WORKER, 5 * S, 500);
        final AllocationReport r = finish(c);
        assertEquals(AllocationCollector.IN_TLAB + " + " + AllocationCollector.OUTSIDE_TLAB, r.source());
        assertEquals(Map.of("worker", 500L), r.estimatedWhileCounted());
        assertEquals(500, c.timeline().sum());
    }

    /// R2: nor does a weightless sample that `--thread` leaves out.
    @Test
    void aWeightlessSampleLeftOutDoesNotChooseTheFamily() {
        final AllocationCollector c = new AllocationCollector(Glob.of("worker"), Optional.empty());
        c.sample(CARRIER, 1, 0, "[B", SITE);
        c.tlab(WORKER, 2, 700, "[B", SITE);
        final AllocationReport r = finish(c);
        assertEquals(700, r.totalBytes());
        assertFalse(r.filteredOut());
    }

    /// R3: without a thread there is no first sample to leave out, and the absent names have their own rows.
    @Test
    void anEventWithoutThreadOrClassIsCountedUnderItsOwnName() {
        final AllocationCollector c = collector();
        c.sample(null, S, 100, null, Stack.EMPTY);
        c.sample(null, 2 * S, 50, null, Stack.EMPTY);
        final AllocationReport r = finish(c);
        assertEquals(Map.of("(no thread)", 150L), r.byThread());
        assertEquals(Map.of("?", 150L), r.byClass());
        assertEquals(Map.of(Stack.EMPTY, 150L), r.bySite());
    }

    /// R4: of two samples of one time, the first to arrive is the thread's first.
    @Test
    void ofTwoSamplesOfOneTimeTheFirstToArriveIsLeftOut() {
        final AllocationCollector c = collector();
        c.sample(WORKER, 3 * S, 1, "[B", SITE);
        c.sample(WORKER, S, 20, "[B", SITE);
        c.sample(WORKER, S, 300, "[B", SITE);
        assertEquals(301, finish(c).totalBytes());
    }

    /// R7: two threads of one name each lose their own first sample, and share a row.
    @Test
    void threadsThatShareANameAreCorrectedOneByOne() {
        final AllocationCollector c = collector();
        final ThreadRef twin = new ThreadRef(9, "worker");
        c.sample(WORKER, S, 1, "[B", SITE);
        c.sample(WORKER, 2 * S, 20, "[B", SITE);
        c.sample(twin, 3 * S, 300, "[B", SITE);
        c.sample(twin, 4 * S, 4_000, "[B", SITE);
        final AllocationReport r = finish(c);
        assertEquals(Map.of("worker", 4_020L), r.byThread());
        assertEquals(2, r.support().samplesOfThread("worker"));
    }

    /// R9: a sample equal to the bound stays, one byte more is history.
    @Test
    void theBoundItselfStays() {
        final AllocationCollector c = collector();
        counted(c, 0, 9 * S, 500);
        c.sample(VIRTUAL, S, 1, "[B", SITE);
        c.sample(VIRTUAL, 2 * S, 500, "[B", SITE);
        c.sample(VIRTUAL, 3 * S, 501, "[B", SITE);
        final AllocationReport r = finish(c);
        assertEquals(500, r.totalBytes());
        assertEquals(new AllocationReport.Dropped(1, 501), r.carrierHistory());
    }

    /// R9: counters that did not grow are a bound of 0, not the absence of one.
    @Test
    void countersThatDidNotGrowBoundEverythingTheyCover() {
        final AllocationCollector c = collector();
        counted(c, 0, 9 * S, 0);
        c.sample(VIRTUAL, S, 1, "[B", SITE);
        c.sample(VIRTUAL, 2 * S, 7, "[B", SITE);
        assertEquals(new AllocationReport.Dropped(1, 7), finish(c).carrierHistory());
    }

    /// R9: a window over one chunk edge reads the counters twice within milliseconds. What they grew by there says
    /// nothing about a sample taken seconds away.
    @Test
    void aSampleOutsideTheCountedTimeIsNotHeldAgainstTheBound() {
        final AllocationCollector c = collector();
        counted(c, 5 * S, 5 * S + 5 * MS, 10);
        c.sample(VIRTUAL, S, 1, "[B", SITE);
        c.sample(VIRTUAL, 2 * S, 1_000, "[B", SITE);
        c.sample(VIRTUAL, 5 * S - 1, 2_000, "[B", SITE);
        c.sample(VIRTUAL, 5 * S, 50_000, "[B", SITE);
        c.sample(VIRTUAL, 5 * S + 5 * MS, 60_000, "[B", SITE);
        c.sample(VIRTUAL, 5 * S + 5 * MS + 1, 4_000, "[B", SITE);
        final AllocationReport r = finish(c);
        assertEquals(7_000, r.totalBytes());
        assertEquals(new AllocationReport.Dropped(2, 110_000), r.carrierHistory());
    }

    /// R9: a thread born early has a long stretch, but the carriers were still counted for milliseconds only.
    @Test
    void aBirthDoesNotLengthenTheCountedTime() {
        final AllocationCollector c = collector();
        c.started(WORKER, 10 * MS);
        c.counter(WORKER, 5 * S, 20);
        counted(c, 5 * S, 5 * S + 5 * MS, 10);
        c.sample(VIRTUAL, S, 1, "[B", SITE);
        c.sample(VIRTUAL, 2 * S, 1_000, "[B", SITE);
        assertEquals(1_000, finish(c).totalBytes());
    }

    /// R9: a carrier missing from the first reading started later, so all it ever allocated is part of the bound.
    @Test
    void aThreadMissingFromTheFirstReadingAddsAllItAllocated() {
        final AllocationCollector c = collector();
        counted(c, 0, 9 * S, 10);
        c.counter(WORKER, 5 * S, 700);
        c.sample(VIRTUAL, S, 1, "[B", SITE);
        c.sample(VIRTUAL, 2 * S, 710, "[B", SITE);
        c.sample(VIRTUAL, 3 * S, 711, "[B", SITE);
        final AllocationReport r = finish(c);
        assertEquals(710, r.totalBytes());
        assertEquals(new AllocationReport.Dropped(1, 711), r.carrierHistory());
        assertEquals(Map.of("carrier", 10L), r.countedByThread());
    }

    /// R9: the first reading of a recording comes a little after its first samples, which it still covers.
    @Test
    void aFirstReadingWithin100MillisecondsCoversTheStart() {
        for (final long lateNanos : new long[] {0, 1}) {
            final AllocationCollector c = collector();
            counted(c, 100 * MS + lateNanos, 9 * S, 10);
            c.sample(VIRTUAL, 0, 1, "[B", SITE);
            c.sample(VIRTUAL, 50 * MS, 900, "[B", SITE);
            assertEquals(lateNanos == 0 ? 0 : 900, finish(c).totalBytes());
        }
    }

    /// R10: however many samples are over the bound, all of them are history.
    @Test
    void everySampleOverTheBoundIsTested() {
        final AllocationCollector c = collector();
        counted(c, 0, 9 * S, 100);
        c.sample(VIRTUAL, S, 1, "[B", SITE);
        for (int i = 0; i < 700; i++) {
            c.sample(VIRTUAL, 2 * S + i, 1_000 + i, "[B", SITE);
        }
        c.sample(VIRTUAL, 3 * S, 60, "[B", SITE);
        final AllocationReport r = finish(c);
        assertEquals(60, r.totalBytes());
        assertEquals(700, r.carrierHistory().samples());
    }

    /// R10: a twin of the first sample, of the same time and weight, is a later sample.
    @Test
    void aTwinOfTheFirstSampleIsTestedToo() {
        final AllocationCollector c = collector();
        counted(c, 0, 9 * S, 100);
        c.sample(VIRTUAL, 2 * S, 5_000, "[B", SITE);
        c.sample(VIRTUAL, 2 * S, 5_000, "[B", SITE);
        final AllocationReport r = finish(c);
        assertEquals(0, r.totalBytes());
        assertEquals(new AllocationReport.Dropped(1, 5_000), r.virtualFirsts());
        assertEquals(new AllocationReport.Dropped(1, 5_000), r.carrierHistory());
    }

    /// R12: a negative reading, a reading of a virtual thread and a virtual thread's start change nothing.
    @Test
    void readingsTheJvmDoesNotWriteAreIgnored() {
        final AllocationCollector c = collector();
        c.counter(WORKER, 0, -1);
        c.counter(WORKER, S, 100);
        c.counter(VIRTUAL, 0, 0);
        c.counter(VIRTUAL, 9 * S, 5);
        c.started(VIRTUAL, 0);
        c.sample(VIRTUAL, S, 1, "[B", SITE);
        c.sample(VIRTUAL, 2 * S, 700, "[B", SITE);
        final AllocationReport r = finish(c);
        assertEquals(Map.of(), r.countedByThread());
        assertEquals(700, r.totalBytes());
        assertEquals(new AllocationReport.Dropped(1, 1), r.virtualFirsts());
    }

    /// R14: a TLAB bucket of 100 ms is in the stretch when its middle is.
    @Test
    void aTlabBucketCountsWhereItsMiddleIs() {
        for (final long endMillis : new long[] {5_049, 5_050}) {
            final AllocationCollector c = collector();
            c.started(WORKER, S);
            c.tlab(WORKER, 4_999 * MS, 1, "[B", SITE);
            c.tlab(WORKER, 5_099 * MS, 20, "[B", SITE);
            c.tlab(WORKER, 5_100 * MS, 300, "[B", SITE);
            c.counter(WORKER, endMillis * MS, 21);
            assertEquals(endMillis == 5_050 ? 21 : 1, finish(c).estimatedOnCountedThreads());
        }
    }

    /// R18, R20: equal rows are in the order of their text, and so is the stack a site shows.
    @Test
    void equalRowsAreInTheOrderOfTheirText() {
        final Stack one = stack("a.B", 1);
        final Stack two = stack("a.B", 2);
        final Stack other = stack("a.A", 9);
        final AllocationReport r = AllocationTest.report("a.jfr", 1, Map.of("c", 5L, "a", 5L, "b", 5L, "d", 9L),
                Map.of("Y", 5L, "X", 5L), Map.of(two, 5L, one, 5L, other, 10L));
        assertEquals(List.of("d", "a", "b", "c"), r.threads(9).stream().map(AllocationReport.Row::key).toList());
        assertEquals(List.of("X"), r.classes(1).stream().map(AllocationReport.Row::key).toList());
        assertEquals(List.of(other, one, two), r.sitesByStack(9).stream().map(AllocationReport.Row::key).toList());
        final List<AllocationReport.SiteRow> sites = r.sites(SiteKey.culpritMethod(), 9);
        assertEquals(List.of("a.A.m", "a.B.m"), sites.stream().map(AllocationReport.SiteRow::label).toList());
        assertEquals(one, sites.getLast().stack());
    }

    /// R21: 95 % of the row in the stretch is enough to show its counter, less is not.
    @Test
    void aRowShowsItsCounterFrom95Percent() {
        for (final int inside : new int[] {94, 95}) {
            final AllocationCollector c = collector();
            c.started(WORKER, S);
            c.sample(WORKER, 2 * S, inside, "[B", SITE);
            c.counter(WORKER, 5 * S, 90);
            c.sample(WORKER, 6 * S, 100 - inside, "[B", SITE);
            assertEquals(inside == 95 ? Optional.of(90L) : Optional.empty(), finish(c).counted("worker"));
        }
    }

    /// R22: the error is worth showing from a hundredth of the estimate.
    @Test
    void theErrorIsMaterialFromOnePercent() {
        for (final long estimate : new long[] {99, 100}) {
            final AllocationReport r = new AllocationReport(AllocationTest.info("a.jfr", 1), "x", 10_099, 2, 2,
                    Map.of("a", 1L), Map.of("a", estimate), Map.of(), Map.of(), Map.of(), Map.of(),
                    AllocationReport.Support.NONE);
            assertEquals(estimate == 100, r.isEstimateErrorMaterial());
        }
    }

    /// R26: a window is said to hold no reading only when it holds none, also of the threads `--thread` leaves out.
    @Test
    void aReadingOfAThreadLeftOutIsStillAReading() {
        for (final boolean read : new boolean[] {false, true}) {
            final AllocationCollector c = new AllocationCollector(Glob.of("vt"), Optional.empty());
            if (read) {
                c.counter(CARRIER, 5 * S, 1_000);
            }
            c.sample(VIRTUAL, 6 * S, 1, "[B", SITE);
            c.finish(new RecordingInfo(Path.of("w.jfr"), new Interval(4 * S, 8 * S), 2, Map.of(),
                    Map.of(AllocationCollector.THREAD_STATISTICS, Map.of("enabled", "true")), Set.of(), List.of(),
                    new Interval(0, 10 * S), Map.of()));
            assertFalse(c.report().hasCounters());
            assertEquals(read, c.report().counterRead());
            assertEquals(!read, c.report().isCounterOutsideWindow());
        }
    }

    /// R26: a setting can change between chunks, and the one that counts is that of the window's end.
    @Test
    void theCounterSettingIsReadAtTheWindowsEnd() {
        for (final boolean onInWindow : new boolean[] {false, true}) {
            final AllocationCollector c = collector();
            final List<RecordingInfo.Setting> history = List.of(
                    new RecordingInfo.Setting(0, "enabled", Boolean.toString(onInWindow)),
                    new RecordingInfo.Setting(9 * S, "enabled", Boolean.toString(!onInWindow)));
            c.finish(new RecordingInfo(Path.of("w.jfr"), new Interval(4 * S, 8 * S), 2, Map.of(),
                    Map.of(AllocationCollector.THREAD_STATISTICS, Map.of("enabled", Boolean.toString(!onInWindow))),
                    Set.of(), List.of(), new Interval(0, 10 * S),
                    Map.of(AllocationCollector.THREAD_STATISTICS, history)));
            assertEquals(onInWindow, c.report().isCounterOutsideWindow());
        }
    }

    /// R27: the timeline holds what counts, where it was taken, and nothing of what was left out.
    @Test
    void theTimelineAddsUpToTheEstimate() {
        final AllocationCollector c = new AllocationCollector(Glob.any(), Optional.empty(), S);
        counted(c, 0, 9 * S, 100);
        c.sample(WORKER, S, 1_000, "[B", SITE);
        c.sample(WORKER, 2 * S, 20, "[B", SITE);
        c.sample(VIRTUAL, 3 * S, 3_000, "[B", SITE);
        c.sample(VIRTUAL, 4 * S, 4_000, "[B", SITE);
        c.sample(VIRTUAL, 5 * S, 50, "[B", SITE);
        assertEquals(70, finish(c).totalBytes());
        assertEquals(70, c.timeline().sum());
        assertEquals(20, c.timeline().value(2));
        assertEquals(50, c.timeline().value(5));
    }

    /// Section 1: a negative width other than the one that asks for no timeline is refused.
    @Test
    void aNegativeBucketIsRefused() {
        final AllocationCollector c = new AllocationCollector(Glob.any(), Optional.empty(), -5);
        assertThrows(IllegalArgumentException.class, () -> c.finish(AllocationTest.info("a.jfr", 10)));
    }

    /// R30: in a comparison too, rows that changed by the same amount are in the order of their text.
    @Test
    void equalChangesAreInTheOrderOfTheirText() {
        final AllocationReport before = AllocationTest.report("a.jfr", 1, Map.of("b", 10L, "c", 5L), Map.of(),
                Map.of());
        final AllocationReport after = AllocationTest.report("b.jfr", 1, Map.of("a", 10L, "c", 5L), Map.of(),
                Map.of());
        assertEquals(List.of("a", "b", "c"), new AllocationDiff(before, after).threads(9).stream()
                .map(AllocationDiff.Delta::key).toList());
    }

    /// R32: the warning of two recordings is one sentence that counts both sides.
    @Test
    void theWarningOfTwoRecordingsIsGivenOnce() {
        final AllocationCollector c = collector();
        c.sample(VIRTUAL, S, 300, "[B", SITE);
        final AllocationReport some = finish(c);
        final AllocationReport none = finish(collector());
        assertEquals(List.of(), new AllocationDiff(none, none).warnings());
        final List<String> warnings = new AllocationDiff(none, some).warnings();
        assertEquals(1, warnings.size());
        assertTrue(warnings.getFirst().contains("baseline none; current 1 first sample of virtual threads, 300 B"),
                warnings.getFirst());
    }

    private static Stack stack(final String type, final int line) {
        return new Stack(List.of(new Frame(type, "m", line, "JIT compiled")), false);
    }
}
