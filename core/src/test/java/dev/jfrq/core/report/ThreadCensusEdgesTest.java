// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.report;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import dev.jfrq.core.jfr.RecordingInfo;
import dev.jfrq.core.model.Interval;
import dev.jfrq.core.model.ThreadRef;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/// Census batches and lifetime evidence can cover different parts of a JFR recording.
class ThreadCensusEdgesTest {

    private static final RecordingInfo SPAN = new RecordingInfo(Path.of("recording.jfr"), new Interval(0, 100), 1,
            Map.of(), Map.of(), Set.of(), List.of());

    /// A single batch near the recording's end cannot say which threads were alive at its start.
    @Test
    void aSingleLateBatchIsAnEndSnapshot() {
        final ThreadCensus census = new ThreadCensus();
        final ThreadRef worker = new ThreadRef(1, "worker");
        census.row(90, worker);
        census.finish(SPAN);
        assertNull(census.result().aliveAtStart());
        assertEquals(Set.of(worker), census.result().aliveAtEnd());
    }

    /// Seeing starts alone cannot establish complete lifetime counts when end events were absent.
    @Test
    void startEventsWithoutEndEventsLeaveLifetimeTotalsUnknown() {
        final ThreadCensus census = new ThreadCensus();
        final ThreadRef worker = new ThreadRef(1, "worker");
        census.life(10, worker, false);
        final RecordingInfo startsOnly = new RecordingInfo(SPAN.file(), SPAN.span(), 1,
                Map.of("jdk.ThreadStart", 1L), Map.of(), Set.of(), List.of());
        census.finish(startsOnly);
        assertNull(census.result().started());
        assertNull(census.result().ended());
        assertEquals(worker, census.result().startEvents().getFirst().thread());
    }
}
