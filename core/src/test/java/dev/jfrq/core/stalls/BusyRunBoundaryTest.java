// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.stalls;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import dev.jfrq.core.jfr.RecordingInfo;
import dev.jfrq.core.model.Interval;
import dev.jfrq.core.stalls.Stall.Verdict;
import dev.jfrq.core.stalls.Timeline.Block;
import dev.jfrq.core.stalls.Timeline.BlockKind;
import dev.jfrq.core.stalls.Timeline.Sample;
import dev.jfrq.core.stalls.Timeline.ThreadTimeline;

import static dev.jfrq.core.stalls.StallAnalysisTest.BURN;
import static dev.jfrq.core.stalls.StallAnalysisTest.LOOP;
import static dev.jfrq.core.stalls.StallAnalysisTest.MS;
import static dev.jfrq.core.stalls.StallAnalysisTest.block;
import static dev.jfrq.core.stalls.StallAnalysisTest.busy;
import static dev.jfrq.core.stalls.StallAnalysisTest.info;
import static org.junit.jupiter.api.Assertions.assertEquals;

/// A blocking event can remove the final sample from a run whose estimated end lies beyond it.
class BusyRunBoundaryTest {

    /// The remaining run after the socket read has no samples, so only the earlier run and the read are stalls.
    @Test
    void theTailOfASplitRunCannotBorrowSamplesFromBeforeTheSplit() {
        final RecordingInfo recording = info(600, Map.of("jdk.ExecutionSample",
                Map.of("enabled", "true", "period", "100 ms")), "jdk.ExecutionSample", "jdk.SocketRead");
        final List<Sample> samples = busy(100, 501, 100, BURN, false);
        final Block read = block(475, 525, BlockKind.SOCKET_READ, "from localhost:8080", null);
        final ThreadTimeline timeline = new ThreadTimeline(LOOP, samples, List.of(read));
        final StallReport report = new StallAnalysis(50 * MS).analyse(recording, List.of(timeline), List.of());

        final List<Stall> stalls = report.stallsOf(LOOP);
        assertEquals(List.of(Verdict.BUSY, Verdict.BLOCKING_IO), stalls.stream().map(Stall::verdict).toList());
        assertEquals(List.of(new Interval(100 * MS, 475 * MS), read.interval()),
                stalls.stream().map(Stall::interval).toList());
        assertEquals(425 * MS, report.threads().getFirst().stalledNanos());
    }
}
