// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.cli;

import java.util.List;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

import dev.jfrq.core.model.SiteKey;
import dev.jfrq.core.procs.ProcessReport;
import dev.jfrq.core.report.RenderCases;

import static dev.jfrq.cli.TextTest.section;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Text tables disclose what was omitted and keep missing evidence distinct from a measured zero.
class RankedTextTest {

    /// VM operation totals for omitted rows are retained, and mixed safepoints name the fraction.
    @Test
    void vmOperationsFoldCountsAndTime() {
        final String table = section(Text.health(RenderCases.health(true), 1, 1), "VM OPERATIONS");
        row(table, "Resize\\s+3\\s+12\\.0 ms\\s+7\\.00 ms\\s+2 of 3");
        row(table, "\\(2 more operations, --top to list them\\)\\s+3\\s+6\\.00 ms");
    }

    /// With every operation shown, an all-safepoint operation and a no-safepoint operation differ.
    @Test
    void vmOperationsDistinguishAllFromNoneAtSafepoints() {
        final String table = section(Text.health(RenderCases.health(true), 3, 1), "VM OPERATIONS");
        row(table, "Flush\\s+2\\s+4\\.00 ms\\s+3\\.00 ms\\s+no");
        row(table, "Clean\\s+1\\s+2\\.00 ms\\s+2\\.00 ms\\s+yes");
    }

    /// The omitted throwable paths and classes retain distinct event totals.
    @Test
    void throwablePathsFoldTheirOwnCounts() {
        final String table = section(Text.health(RenderCases.health(true), 1, 1), "CREATING PATHS");
        row(table, "8\\s+example\\.Timeout");
        row(table, "5\\s+example\\.Run\\.start");
        row(table, "3\\s+\\(1 more path, --sites to list them\\)");
        row(table, "2\\s+\\(1 more class, --top to list them\\)");
    }

    /// A filter that selected no creation events says which class pattern it tried.
    @Test
    void noThrowableMatchNamesTheRequestedPattern() {
        final String table = section(Text.health(RenderCases.health(false), 1, 1), "CREATING PATHS");
        row(table, "no jdk\\.JavaExceptionThrow event of a class example\\.\\* matches");
    }

    /// An omitted humongous site retains its allocation bytes and object count.
    @Test
    void humongousSitesFoldBytesAndObjects() {
        final String table = section(Text.health(RenderCases.health(true), 1, 1), "HUMONGOUS ALLOCATIONS");
        row(table, "800 B\\s+1\\s+\\(1 more site, --sites to list them\\)");
    }

    /// Without in-window samples the JVM's counter table still supplies evidence, in descending order.
    @Test
    void allocationCountersRemainWhenSamplesCannotEstimate() {
        final String text = Text.alloc(RenderCases.countersOnly(), 1, 1, SiteKey.culpritMethod());
        final String table = section(text, "BY THREAD (JVM counters)");
        row(table, "worker\\s+950 B");
        assertFalse(table.contains("background"), table);
        assertTrue(text.contains("Every thread was sampled once"), text);
    }

    /// A process report that shortens its rankings names the omitted commands and families.
    @Test
    void processRankingsDiscloseTheOmittedRows() {
        final String text = Text.procs(RenderCases.processes(), 1, 1);
        row(text, "1 more command, --top to list them");
        row(text, "1 more family, --top to list them");
        assertTrue(text.contains("also matches worker-main"), text);
    }

    /// A command line example is capped independently of which command rows fit.
    @Test
    void processExampleIsShortenedWithAnEllipsis() {
        final String text = Text.procs(RenderCases.processes(), 5, 1);
        assertTrue(text.lines().anyMatch(line -> line.contains("search \"a&b <tag>\"") && line.endsWith("…")), text);
    }

    /// When no process started, the answer states that evidence and omits the ranked tables.
    @Test
    void noProcessesReturnsAnExplanationWithoutTables() {
        final ProcessReport empty = new ProcessReport(RenderCases.processes().info(), 0, "launch", List.of(), List.of());
        final String text = Text.procs(empty, 1, 1);
        assertTrue(text.contains("No process starts."), text);
        assertFalse(text.contains("BY COMMAND"), text);
    }

    /// The short list below a site keeps the count for the fourth child as an omitted row.
    @Test
    void hotFoldsCountsBelowTheSite() {
        final String text = Text.hot(RenderCases.samples(), 1, 2);
        final String table = section(text, "BY THREAD FAMILY");
        row(table, "1\\s+\\(1 more below\\)");
        assertFalse(table.contains("example.Run.retry"), table);
    }

    private static void row(final String table, final String regex) {
        assertTrue(Pattern.compile("^\\s*" + regex + "\\s*$", Pattern.MULTILINE).matcher(table).find(), table);
    }
}
