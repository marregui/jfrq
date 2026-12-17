// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.cli;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import dev.jfrq.core.jfr.RecordingInfo;
import dev.jfrq.core.model.Interval;
import dev.jfrq.core.model.ThreadRef;
import dev.jfrq.core.report.Html;
import dev.jfrq.core.report.Json;
import dev.jfrq.core.report.JsonParser;
import dev.jfrq.core.report.ThreadCensus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The `info --top` renderers see identical event and thread counts, with the largest row last by name.
class InfoTopTest {

    @Test
    void topKeepsTheLargestEventTypeAndFamilyAndCountsTheRest() {
        final RecordingInfo info = new RecordingInfo(Path.of("info.jfr"), new Interval(0, 1_000_000_000), 1,
                Map.of("example.Aardvark", 1L, "example.Zebra", 9L), Map.of(),
                Set.of(new ThreadRef(1, "aardvark"), new ThreadRef(2, "zebra-1"), new ThreadRef(3, "zebra-2")),
                List.of());
        final ThreadCensus.Result census = ThreadCensus.Result.UNKNOWN;
        final String text = Text.info(info, census, null, 1);
        final String html = Html.info(info, census, null, 1);
        for (final String output : List.of(text, html)) {
            assertTrue(output.contains("example.Zebra"), output);
            assertTrue(output.contains("zebra-*"), output);
            assertFalse(output.contains("example.Aardvark"), output);
            assertFalse(output.contains("aardvark"), output);
            assertTrue(output.contains("1 more event type"), output);
            assertTrue(output.contains("1 more thread family"), output);
        }
        final Map<String, Object> json = JsonParser.object(Json.info(info, census, null, 1, "test"));
        assertEquals(2L, json.get("eventTypesFound"));
        assertEquals(2L, json.get("threadFamiliesFound"));
        final List<?> types = assertInstanceOf(List.class, json.get("eventTypes"));
        final List<?> families = assertInstanceOf(List.class, json.get("threadFamilies"));
        assertEquals(1, types.size());
        assertEquals(1, families.size());
        assertEquals("example.Zebra", assertInstanceOf(Map.class, types.getFirst()).get("type"));
        assertEquals("zebra-*", assertInstanceOf(Map.class, families.getFirst()).get("glob"));
    }
}
