// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.report;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import dev.jfrq.core.model.SiteKey;

import static dev.jfrq.core.report.JsonTest.list;
import static dev.jfrq.core.report.JsonTest.map;
import static org.junit.jupiter.api.Assertions.assertEquals;

/// The JSON answers keep numeric units, ranks, and original counts independently of printed row limits.
class RankedJsonTest {

    /// Command and family rates use their own starts over the whole selected window.
    @Test
    void processRatesAndRowLimitsAreIndependent() {
        final Map<String, Object> doc = JsonParser.object(Json.procs(RenderCases.processes(), 1, "test"));
        final Map<String, Object> command = list(doc, "commands").getFirst();
        assertEquals(2L, doc.get("commandsFound"));
        assertEquals(1, list(doc, "commands").size());
        assertEquals(8.0, command.get("perMinute"));
        assertEquals(4L, command.get("starts"));
        assertEquals(2L, command.get("sitesFound"));
        assertEquals(List.of(Map.of("frame", "example.Run.start", "starts", 3L)), command.get("sites"));
        assertEquals(List.of("worker-main"), list(doc, "families").getFirst().get("alsoMatches"));
    }

    /// Whole-window and selected-family timelines keep distinct sample totals even with the same bucket width.
    @Test
    void hotSeriesCountTheSamplesOfTheirOwnScope() {
        final Map<String, Object> doc = JsonParser.object(Json.hot(RenderCases.samples(), 1, "test"));
        final Map<String, Object> family = list(doc, "families").getFirst();
        assertEquals(List.of(6L, 4L, 2L), doc.get("bucketTotals"));
        assertEquals(List.of(6L, 3L, 1L), family.get("timeline"));
        assertEquals(10L, family.get("samples"));
        assertEquals(2L, doc.get("familiesFound"));
        assertEquals(2L, family.get("sitesFound"));
        assertEquals(List.of(Map.of("frame", "example.Run.read", "samples", 3L)),
                list(family, "sites").getFirst().get("below"));
    }

    /// The allocation headline and thread, class and site rows retain both bytes and sample support.
    @Test
    void allocationFieldsKeepTheirNumericBasis() {
        final Map<String, Object> doc = JsonParser.object(Json.alloc(RenderCases.allocations(), 1,
                SiteKey.culpritMethod(), "test"));
        assertEquals(1000L, doc.get("estimatedBytes"));
        assertEquals(950L, doc.get("countedBytes"));
        assertEquals(500L, doc.get("bytesPerSecond"));
        final Map<String, Object> thread = list(doc, "threads").getFirst();
        assertEquals(7L, thread.get("samples"));
        assertEquals(List.of(Map.of("class", "[B", "bytes", 1000L)), thread.get("topClasses"));
        assertEquals(1000L, list(doc, "classes").getFirst().get("bytes"));
        assertEquals(7L, list(doc, "sites").getFirst().get("samples"));
        assertEquals("example.Run.start", list(doc, "sites").getFirst().get("site"));
    }

    /// A limit on throwable paths does not change the path and class counts reported to clients.
    @Test
    void throwablePathLimitsKeepTheTrueCounts() {
        final Map<String, Object> doc = JsonParser.object(Json.health(RenderCases.health(true), 1, 1, "test"));
        final Map<String, Object> paths = map(doc, "throwablePaths");
        assertEquals(2L, paths.get("classesFound"));
        final Map<String, Object> entry = list(paths, "classes").getFirst();
        assertEquals(8L, entry.get("events"));
        assertEquals(2L, entry.get("pathsFound"));
        assertEquals(1, list(entry, "paths").size());
        assertEquals(5L, list(entry, "paths").getFirst().get("events"));
    }
}
