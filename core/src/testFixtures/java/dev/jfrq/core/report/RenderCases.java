// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.report;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import dev.jfrq.core.alloc.AllocationReport;
import dev.jfrq.core.coll.Nulls;
import dev.jfrq.core.health.HealthReport;
import dev.jfrq.core.health.ThreadCpu;
import dev.jfrq.core.hot.HotReport;
import dev.jfrq.core.jfr.RecordingInfo;
import dev.jfrq.core.model.Frame;
import dev.jfrq.core.model.Interval;
import dev.jfrq.core.model.SiteKey;
import dev.jfrq.core.model.Stack;
import dev.jfrq.core.procs.ProcessReport;
import dev.jfrq.core.util.Count;

/// Ranked rows with known totals, shared across the text, HTML and JSON renderers.
public final class RenderCases {

    private static final long SECOND_NANOS = 1_000_000_000L;
    private static final long MS = 1_000_000L;
    private static final String WORKER = "worker-*";
    private static final String SITE = "example.Run.start";
    private static final Stack STACK = new Stack(List.of(new Frame("example.Run", "start", 42, "Interpreted")), false);

    private RenderCases() {
    }

    public static ProcessReport processes() {
        final RecordingInfo info = info(new Interval(0, 30 * SECOND_NANOS));
        final List<Count> threads = List.of(new Count(WORKER, 3), new Count("worker-main", 1));
        final List<Count> sites = List.of(new Count(SITE, 3), new Count("example.Scan.start", 1));
        final ProcessReport.Command search = new ProcessReport.Command("search", 4,
                "search \"a&b <tag>\" " + "x".repeat(220), threads, sites);
        final ProcessReport.Command copy = new ProcessReport.Command("copy", 1, "copy ./data",
                List.of(new Count(WORKER, 1)), List.of(new Count(SITE, 1)));
        return new ProcessReport(info, 5, "the launching method", List.of(search, copy), List.of(
                new ProcessReport.Family(WORKER, 2, 4, List.of(new Count("search", 3), new Count("copy", 1)),
                        List.of("worker-main")),
                new ProcessReport.Family("worker-main", 1, 1, List.of(new Count("search", 1)), List.of())));
    }

    public static HotReport samples() {
        final RecordingInfo info = info(new Interval(SECOND_NANOS, 4 * SECOND_NANOS));
        final HotReport.Site wrapper = new HotReport.Site("example.Run.wrapper", 8,
                List.of(new Count("example.Run.read", 3), new Count("example.Run.parse", 2),
                        new Count("example.Run.store", 2), new Count("example.Run.retry", 1)));
        final HotReport.Site leaf = new HotReport.Site(SITE, 2, List.of(new Count(SiteKey.AT_SITE, 2)));
        final HotReport.Group a = new HotReport.Group(WORKER, 2, 10, List.of(wrapper, leaf),
                series(info.span(), 6, 3, 1), List.of("worker-main"));
        final HotReport.Group b = new HotReport.Group("worker-main", 1, 2, List.of(leaf),
                series(info.span(), 0, 1, 1), List.of());
        return new HotReport(info, "jdk.ExecutionSample", 12, "the application frame", series(info.span(), 6, 4, 2),
                List.of(a, b), List.of(new Count(SITE, 4), new Count("example.Run.read", 3)));
    }

    public static AllocationReport allocations() {
        return new AllocationReport(info(new Interval(0, 2 * SECOND_NANOS)), "jdk.ObjectAllocationSample",
                1000, 10, 10, Map.of("worker", 950L), Map.of("worker", 1000L), Map.of("[B", 1000L),
                Map.of(STACK, 1000L), Map.of("worker", Map.of("[B", 1000L)), Map.of("worker", Map.of(STACK, 1000L)),
                new AllocationReport.Support(Map.of("worker", 7L), Map.of("[B", 7L), Map.of(STACK, 7L)));
    }

    public static AllocationReport countersOnly() {
        return new AllocationReport(info(new Interval(0, 2 * SECOND_NANOS)), "jdk.ObjectAllocationSample",
                0, 0, 2, Map.of("worker", 950L, "background", 50L), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(),
                new AllocationReport.Support(Map.of(), Map.of(), Map.of()));
    }

    public static HealthReport health(final boolean matchingPaths) {
        final List<HealthReport.ClassPaths> classes = matchingPaths ? List.of(
                new HealthReport.ClassPaths("example.Timeout", 8, List.of(new HealthReport.PathRow(SITE, 5, STACK),
                        new HealthReport.PathRow("example.Scan.start", 3, Stack.EMPTY))),
                new HealthReport.ClassPaths("example.Other", 2,
                        List.of(new HealthReport.PathRow(SITE, 2, STACK)))) : List.of();
        final RecordingInfo info = new RecordingInfo(Path.of("fixture.jfr"), new Interval(0, 2 * SECOND_NANOS),
                1, Map.of(), Map.of("jdk.ExecuteVMOperation", Map.of("enabled", "true", "threshold", "1 ms")),
                Set.of(), List.of());
        return new HealthReport(info, List.of(), new HealthReport.Gc(Map.of(), Map.of(), 0, 0, 0,
                Nulls.INT_NULL, Nulls.LONG_NULL, Nulls.LONG_NULL), List.of(), new HealthReport.Threads(0, 0),
                new HealthReport.Throwables(0, 0, 0, null, List.of(), List.of(), Map.of(), HealthReport.SITE_RULE),
                ThreadCpu.Result.UNKNOWN, List.of(), List.of(),
                new HealthReport.Humongous(1024, 3, List.of(
                        new HealthReport.AllocationSite(SITE, 1600, 2, STACK),
                        new HealthReport.AllocationSite("example.Scan.start", 800, 1, Stack.EMPTY))),
                new HealthReport.VmOperations(6, List.of(
                        new HealthReport.VmOperation("Resize", 3, 12 * MS, 7 * MS, 2),
                        new HealthReport.VmOperation("Flush", 2, 4 * MS, 3 * MS, 0),
                        new HealthReport.VmOperation("Clean", 1, 2 * MS, 2 * MS, 1))),
                new HealthReport.ThrowablePaths("example.*", classes), null);
    }

    private static RecordingInfo info(final Interval span) {
        return new RecordingInfo(Path.of("fixture.jfr"), span, 1, Map.of(), Map.of(), Set.of(), List.of());
    }

    private static Series series(final Interval span, final long... values) {
        final Series.Builder builder = Series.over(span, SECOND_NANOS);
        for (int i = 0; i < values.length; i++) {
            builder.point(span.start() + i * SECOND_NANOS, values[i]);
        }
        return builder.build();
    }
}
