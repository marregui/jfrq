// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.report;

import java.util.List;

import org.junit.jupiter.api.Test;

import dev.jfrq.core.hot.HotReport;
import dev.jfrq.core.procs.ProcessReport;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The HTML reports preserve evidence when a ranked list is shortened or empty.
class RankedHtmlTest {

    /// A process command's example is literal text, including shell characters.
    @Test
    void theProcessExampleIsEscapedAsText() {
        final String page = Html.procs(RenderCases.processes(), 8, 8);
        assertTrue(page.contains("search &quot;a&amp;b &lt;tag&gt;&quot;"), page);
        assertFalse(page.contains("<tag>"), page);
    }

    /// The process report names both kinds of rows left out under --top and retains the selector warning.
    @Test
    void processLimitsAndSelectorOverlapStayVisible() {
        final String page = Html.procs(RenderCases.processes(), 1, 1);
        assertTrue(page.contains("<td>(1 more command, --top to list them)</td>"), page);
        assertTrue(page.contains("<td>(1 more family, --top to list them)</td>"), page);
        assertTrue(page.contains("also matches worker-main"), page);
    }

    /// An empty process report gives the cause without empty tables.
    @Test
    void noProcessStartsHasAnExplanation() {
        final ProcessReport report = new ProcessReport(RenderCases.processes().info(), 0, "launch", List.of(), List.of());
        final String page = Html.procs(report, 1, 1);
        assertTrue(page.contains("No process starts."), page);
        assertFalse(page.contains("<h2>By command</h2>"), page);
    }

    /// Samples from sites cut from a family's table are summed under the visible site.
    @Test
    void hotFoldsTheRemainingSiteSamples() {
        final String page = Html.hot(RenderCases.samples(), 1, 1);
        assertTrue(page.contains("<td>(1 more site, --sites to list them)</td><td class=\"n\">2</td>"), page);
        assertTrue(page.contains("<td>(1 more family, --top to list them)</td>"), page);
    }

    /// An empty stack sample query reports the missing evidence before returning.
    @Test
    void emptyHotReportsTheSampler() {
        final HotReport sample = RenderCases.samples();
        final HotReport empty = new HotReport(sample.info(), sample.event(), 0, sample.siteKey(), sample.timeline(),
                List.of(), List.of());
        final String page = Html.hot(empty, 1, 1);
        assertTrue(page.contains("No execution samples."), page);
        assertFalse(page.contains("<h2>Leaf methods</h2>"), page);
    }

    /// Folded throwable paths retain the event count in the HTML table.
    @Test
    void throwablePathsFoldOmittedEvents() {
        final String page = Html.health(RenderCases.health(true), 1, 1);
        assertTrue(page.contains("<td>(1 more path, --sites to list them)</td><td class=\"n\">3</td>"), page);
        assertTrue(page.contains("<td>(1 more class, --top to list them)</td><td class=\"n\">2</td>"), page);
        assertTrue(page.contains("example.Run.start"), page);
    }
}
