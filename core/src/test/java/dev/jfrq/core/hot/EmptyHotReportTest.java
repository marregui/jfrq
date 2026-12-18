// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.hot;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import dev.jfrq.core.jfr.EventKinds;
import dev.jfrq.core.jfr.RecordingInfo;
import dev.jfrq.core.model.Interval;
import dev.jfrq.core.model.SiteKey;
import dev.jfrq.core.report.Series;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// An empty native answer uses the native sampler's evidence when suggesting what to do next.
class EmptyHotReportTest {

    /// With Java sampling off and native sampling on, an empty native query points to the filters.
    @Test
    void anEnabledNativeSamplerDoesNotAskForAnotherRecording() {
        final RecordingInfo info = new RecordingInfo(Path.of("native.jfr"), new Interval(0, 1_000_000_000L), 1,
                Map.of(), Map.of("jdk.ExecutionSample", Map.of("enabled", "false"),
                        "jdk.NativeMethodSample", Map.of("enabled", "true")), Set.of(), List.of());
        final HotCollector collector = new HotCollector(_ -> false, SiteKey.culpritMethod(),
                EventKinds.NATIVE_METHOD_SAMPLE, Series.AUTO);
        collector.finish(info);
        final HotReport report = collector.report();
        assertEquals(0, report.samples());
        assertTrue(report.noSamples().contains("jdk.NativeMethodSample was on"), report.noSamples());
        assertTrue(report.noSamples().contains("--thread"), report.noSamples());
        assertFalse(report.noSamples().contains("Record with"), report.noSamples());
    }
}
