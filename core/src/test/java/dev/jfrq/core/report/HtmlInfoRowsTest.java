// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.report;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

import dev.jfrq.core.jfr.RecordingInfo;
import dev.jfrq.core.model.Interval;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Verifies the contents and rank cut of the info event table.
class HtmlInfoRowsTest {

    private static final Pattern TABLE = Pattern.compile(
            "<h2>Event types</h2>\\s*(?:<dl></dl>\\s*)?<table>(.*?)</table>", Pattern.DOTALL);
    private static final Pattern ROW = Pattern.compile("<tr>(.*?)</tr>", Pattern.DOTALL);
    private static final Pattern CELL = Pattern.compile("<td(?: [^>]*)?>(.*?)</td>", Pattern.DOTALL);

    /// The HTML event table lists the top rows by count with their exact settings, then one row naming how many
    /// were cut by `--top`.
    @Test
    void theEventTablePrintsExactValuesInRankOrderAndCountsTheOmittedRows() {
        final RecordingInfo info = new RecordingInfo(Path.of("info.jfr"), new Interval(0, 1_000_000_000L), 1,
                Map.of("jdk.JavaMonitorEnter", 17L, "jdk.ThreadPark", 17L, "jdk.SocketRead", 3L, "jdk.FileRead", 1L),
                Map.of("jdk.JavaMonitorEnter", Map.of("enabled", "true", "threshold", "1 ms"),
                        "jdk.ThreadPark", Map.of("enabled", "false", "threshold", "2 ms")),
                Set.of(), List.of());

        final String page = Html.info(info, ThreadCensus.Result.UNKNOWN, null, 2);
        final Matcher table = TABLE.matcher(page);
        assertTrue(table.find(), page);
        final List<List<String>> rows = new ArrayList<>();
        final Matcher row = ROW.matcher(table.group(1));
        while (row.find()) {
            final List<String> cells = CELL.matcher(row.group(1)).results().map(r -> r.group(1)).toList();
            if (!cells.isEmpty()) {
                rows.add(cells);
            }
        }
        assertEquals(List.of(
                List.of("jdk.JavaMonitorEnter", "17", "yes", "1.00 ms", "", ""),
                List.of("jdk.ThreadPark", "17", "no", "", "", ""),
                List.of("(2 more event types, --top to list them)", "", "", "", "", "")), rows);
    }
}
