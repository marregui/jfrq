// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.report;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import dev.jfrq.core.io.IoReport;
import dev.jfrq.core.jfr.OutsideSpan;
import dev.jfrq.core.jfr.RecordingInfo;
import dev.jfrq.core.locks.ContentionReport;
import dev.jfrq.core.locks.Wait;
import dev.jfrq.core.model.Interval;
import dev.jfrq.core.model.Stack;
import dev.jfrq.core.model.ThreadRef;
import dev.jfrq.core.waits.WaitReport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Reports keep the accounting and recording settings that qualify a result.
class HeaderEdgeRenderingTest {
    private static final long MS = 1_000_000;
    private static final Interval SPAN = new Interval(100 * MS, 500 * MS);
    private static final OutsideSpan TAIL = new OutsideSpan(0, 0, 1, 25 * MS);

    /// A lock wait cut at the start of a whole read reports both its counted duration and the reason.
    @Test
    void locksExplainsTheClippedStart() {
        final Wait.LockKey lock = new Wait.LockKey("example.Lock", 42, Wait.Kind.MONITOR_ENTER);
        final Wait wait = new Wait(new Interval(75 * MS, 150 * MS), new ThreadRef(1, "worker"), lock,
                new ThreadRef(2, "holder"), Stack.EMPTY);
        final String page = Html.locks(new ContentionReport(info(), List.of(wait)), 1, 1, false);
        assertTrue(page.contains("<dt>Total blocked time</dt><dd>50.0 ms across 1 wait</dd>"));
        assertTrue(page.contains("<dt>Clipped</dt><dd>1 wait began before the recording; "
                + "the time before its start is not counted</dd>"));
    }

    /// The waits page gives the tail time next to the answer that includes it.
    @Test
    void waitsNamesTheIncludedTail() {
        final WaitReport report = new WaitReport(info(), "site", 0, 75 * MS, 1, 0, TAIL, List.of());
        final String page = Html.waits(report, 1, 1);
        assertTrue(page.contains("1 wait runs 25.0 ms past the end the file states; that time is counted"));
    }

    /// For an operation crossing both edges, the page gives both rules beside the counted time.
    @Test
    void ioNamesBothEdgesForAStraddlingOperation() {
        final String page = Html.io(io(), 1, 1);
        assertTrue(page.contains("1 operation began before the recording; the time before its start is not counted,"
                + " and its bytes whole"));
        assertTrue(page.contains("1 operation runs 25.0 ms past the end the file states; that time is counted"));
    }

    /// JSON preserves the measured tail as a count and a duration, separate from the clipped count.
    @Test
    void ioJsonKeepsTheTailCountAndTime() {
        final Map<String, Object> answer = JsonParser.object(Json.io(io(), 1, "test"));
        assertEquals(1L, answer.get("clippedOperations"));
        assertEquals(Map.of("beforeStart", 0L, "beforeStartNanos", 0L, "pastEnd", 1L, "pastEndNanos", 25 * MS),
                answer.get("outsideSpan"));
    }

    /// A threshold alone would conceal the part of the window where the event was disabled.
    @Test
    void thresholdSummaryQualifiesAValueWithItsEnabledHistory() {
        final String type = "jdk.FileRead";
        final RecordingInfo file = new RecordingInfo(Path.of("events.jfr"), SPAN, 1, Map.of(), Map.of(), Set.of(),
                List.of(), SPAN, Map.of(type, List.of(
                        new RecordingInfo.Setting(SPAN.start(), "enabled", "true"),
                        new RecordingInfo.Setting(SPAN.start(), "threshold", "20 ms"),
                        new RecordingInfo.Setting(300 * MS, "enabled", "false"))), false);
        final String summary = RecordingSummary.settings(file, type);
        assertTrue(summary.contains("FileRead 20.0 ms ("), summary);
        assertTrue(summary.contains("on from +0.000s, off from +0.200s)"), summary);
    }

    private static RecordingInfo info() {
        return new RecordingInfo(Path.of("events.jfr"), SPAN, 1, Map.of(), Map.of(), Set.of(), List.of());
    }

    private static IoReport io() {
        final IoReport.Total total = new IoReport.Total(IoReport.Kind.FILE_READ, 425 * MS, 1, 4096);
        return new IoReport(info(), "site", 0, 1, 1, TAIL, List.of(total), List.of(), List.of(), List.of());
    }
}
