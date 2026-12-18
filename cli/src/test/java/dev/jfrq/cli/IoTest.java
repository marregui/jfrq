// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.cli;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import jdk.jfr.Recording;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.jfrq.core.io.IoReport;
import dev.jfrq.core.report.JsonParser;
import dev.jfrq.core.report.Series;
import dev.jfrq.core.util.Durations;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// `jfrq io` end to end on a recording of one thread writing a file from two lines: the options it refuses,
/// `--sites`, `--bucket`, and the totals text, HTML and JSON print.
class IoTest {

    @TempDir
    static Path dir;
    static Path recording;
    static Path written;

    /// Writes `to` twice, from two lines, so `--lines` makes two sites of one target.
    static void writeTwice(final Path to) throws IOException {
        try (final OutputStream out = new FileOutputStream(to.toFile())) {
            out.write(new byte[64]);
            out.write(new byte[32]);
        }
    }

    @BeforeAll
    static void record() throws Exception {
        recording = dir.resolve("io.jfr");
        written = dir.resolve("written.bin");
        try (final Recording r = new Recording()) {
            r.enable("jdk.ActiveSetting");
            for (final String type : IoReport.TYPES) {
                r.enable(type).withThreshold(Duration.ZERO).withStackTrace();
            }
            r.setDestination(recording);
            r.start();
            final Thread worker = Thread.ofPlatform().name("io-cli-worker").start(() -> {
                try {
                    writeTwice(written);
                } catch (final IOException e) {
                    throw new IllegalStateException(e);
                }
            });
            assertTrue(worker.join(Duration.ofSeconds(60)), "the writer never finished");
            r.stop();
        }
    }

    /// `--class` and the other options of other commands are usage errors.
    @Test
    void anotherCommandsOptionIsAUsageError() {
        for (final String option : List.of("--class", "--idle", "--baseline")) {
            final MainTest.Run r = MainTest.run("io", recording.toString(), option, "x");
            assertEquals(2, r.status(), option + ": " + r.err());
        }
        assertEquals(0, MainTest.run("io", "--help").status());
        assertTrue(MainTest.run("--help").out().contains("io"));
    }

    /// `--sites 1` lists the busier of the target's two sites and sums the other as one line.
    @Test
    void sitesBeyondTheLimitAreSummed() {
        final MainTest.Run r = MainTest.run("io", recording.toString(), "--thread", "io-cli-*", "--lines",
                "--sites", "1");
        assertEquals(0, r.status(), r.err());
        assertTrue(r.out().contains("FILE WRITE (1 target)"), r.out());
        assertTrue(r.out().contains("2 ops, 96 B"), r.out());
        assertTrue(r.out().contains("1 more site, --sites to list them"), r.out());
        // BY SITE lists both sites once whatever --sites says; the target's own list adds the busier one only.
        // Busier is by time, and which of the two writes took longer is the machine's call, not the test's.
        final List<Integer> perLine = List.of(occurrences(r.out(), "IoTest.writeTwice:41"),
                occurrences(r.out(), "IoTest.writeTwice:42"));
        assertTrue(perLine.equals(List.of(2, 1)) || perLine.equals(List.of(1, 2)), perLine + "\n" + r.out());
        final MainTest.Run all = MainTest.run("io", recording.toString(), "--thread", "io-cli-*", "--lines");
        assertTrue(!all.out().contains("more site"), all.out());
        assertEquals(2, occurrences(all.out(), "IoTest.writeTwice:41"), all.out());
        assertEquals(2, occurrences(all.out(), "IoTest.writeTwice:42"), all.out());
    }

    /// Each kind's time, operations and bytes in the JSON are what the text and the HTML print.
    @Test
    void htmlAndJsonTotalsAreTheText() throws IOException {
        final Path html = dir.resolve("io.html");
        final MainTest.Run text = MainTest.run("io", recording.toString(), "--html", html.toString());
        assertEquals(0, text.status(), text.err());
        final MainTest.Run json = MainTest.run("io", recording.toString(), "--json", "--top", "1000");
        assertEquals(0, json.status(), json.err());
        final Map<String, Object> doc = JsonParser.object(json.out());
        final String page = Files.readString(html);
        final String flat = text.out().replaceAll("\\s+", " ");
        int kindsWithOperations = 0;
        for (final Object o : (List<?>) doc.get("kinds")) {
            final Map<?, ?> kind = (Map<?, ?>) o;
            final long ops = (Long) kind.get("operations");
            if (ops == 0) {
                continue;
            }
            kindsWithOperations++;
            final String measure = IoReport.measure((Long) kind.get("totalNanos"), ops, (Long) kind.get("bytes"));
            final String label = IoReport.Kind.valueOf((String) kind.get("kind")).label();
            assertTrue(flat.contains(label + " " + measure), label + " " + measure + " not in " + text.out());
            assertTrue(page.contains(label + " " + measure), label + " " + measure + " not in the HTML");
            // Every target is listed under --top 1000, so the kind's figures are exactly its targets' sums.
            long targetNanos = 0;
            long targetOps = 0;
            long targetBytes = 0;
            for (final Object t : (List<?>) kind.get("targets")) {
                final Map<?, ?> target = (Map<?, ?>) t;
                targetNanos += (Long) target.get("totalNanos");
                targetOps += (Long) target.get("operations");
                targetBytes += (Long) target.get("bytes");
            }
            assertEquals(kind.get("totalNanos"), targetNanos, label);
            assertEquals(ops, targetOps, label);
            assertEquals(kind.get("bytes"), targetBytes, label);
        }
        assertTrue(kindsWithOperations >= 1, json.out());
        assertTrue((Long) doc.get("operations") >= 2, json.out());
    }

    /// `--bucket` gives every target listed a series of the width asked whose buckets add up to its `totalNanos`;
    /// text and HTML draw the timeline of the busiest targets.
    @Test
    void eachTargetsSeriesAddsUpToItsTotal() throws IOException {
        final long bucketNanos = 100_000_000L;
        final MainTest.Run json = MainTest.run("io", recording.toString(), "--json", "--top", "1000", "--bucket",
                "100ms");
        assertEquals(0, json.status(), json.err());
        int targets = 0;
        for (final Map<?, ?> target : targets(JsonParser.object(json.out()))) {
            targets++;
            final Map<?, ?> series = (Map<?, ?>) target.get("series");
            assertEquals(bucketNanos, series.get("bucketNanos"), target.toString());
            long sum = 0;
            for (final Object v : (List<?>) series.get("values")) {
                sum += (Long) v;
            }
            assertEquals(target.get("totalNanos"), sum, target.toString());
        }
        assertTrue(targets >= 1, json.out());

        final Path html = dir.resolve("io-bucket.html");
        final MainTest.Run text = MainTest.run("io", recording.toString(), "--bucket", "100ms", "--html",
                html.toString());
        assertEquals(0, text.status(), text.err());
        final String per = "I/O time per " + Durations.format(bucketNanos) + " from the window";
        assertTrue(text.out().contains("\nTIMELINE (" + per), text.out());
        assertTrue(text.out().contains(IoReport.Kind.FILE_WRITE.label() + " "), text.out());
        assertTrue(Files.readString(html).contains("Timeline (" + per), Files.readString(html));
    }

    /// No `--bucket` and `--bucket auto` both give every target the auto width of the window.
    @Test
    void theBucketDefaultsToAuto() {
        for (final List<String> bucket : List.of(List.<String>of(), List.of("--bucket", "auto"))) {
            final List<String> argv = new ArrayList<>(List.of("io", recording.toString(), "--json"));
            argv.addAll(bucket);
            final MainTest.Run json = MainTest.run(argv.toArray(String[]::new));
            assertEquals(0, json.status(), json.err());
            final Map<String, Object> doc = JsonParser.object(json.out());
            final long windowNanos = (Long) ((Map<?, ?>) doc.get("window")).get("durationNanos");
            final List<Map<?, ?>> targets = targets(doc);
            assertTrue(!targets.isEmpty(), json.out());
            for (final Map<?, ?> target : targets) {
                assertEquals(Series.autoNanos(windowNanos), ((Map<?, ?>) target.get("series")).get("bucketNanos"),
                        argv + ": " + target);
            }
        }
    }

    /// Every target listed in an `io --json` document, over every kind.
    private static List<Map<?, ?>> targets(final Map<String, Object> doc) {
        final List<Map<?, ?>> out = new ArrayList<>();
        for (final Object kind : (List<?>) doc.get("kinds")) {
            for (final Object target : (List<?>) ((Map<?, ?>) kind).get("targets")) {
                out.add((Map<?, ?>) target);
            }
        }
        return out;
    }

    private static int occurrences(final String text, final String part) {
        int n = 0;
        for (int at = text.indexOf(part); at >= 0; at = text.indexOf(part, at + part.length())) {
            n++;
        }
        return n;
    }
}
