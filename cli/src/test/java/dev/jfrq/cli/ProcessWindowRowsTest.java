// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.cli;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.jfrq.core.report.JsonParser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Tests a process report row against events that straddle the command window and selector.
class ProcessWindowRowsTest {

    private static final Pattern COMMAND_ROW =
            Pattern.compile("(?m)^BY COMMAND\\R\\s*(\\d+)\\s+[^\\r\\n]+/min\\s+(\\S+)");

    @TempDir
    Path dir;

    /// `procs --from --to --thread` counts the selected threads' starts at `--from` and before `--to`, and none
    /// outside the window or from another thread.
    @Test
    void theCommandRowCountsSelectedStartsAtFromAndBeforeTo() throws Exception {
        final Path file = dir.resolve("processes.jfr");
        try (final Recording recording = new Recording()) {
            recording.enable("jdk.ProcessStart").withoutStackTrace();
            recording.start();
            startOn("selected-1", 1);
            startOn("other-1", 1);
            startOn("selected-1", 2);
            startOn("selected-1", 1);
            recording.stop();
            recording.dump(file);
        }

        final List<RecordedEvent> events = RecordingFile.readAllEvents(file).stream()
                .filter(event -> event.getEventType().getName().equals("jdk.ProcessStart"))
                .sorted(Comparator.comparing(RecordedEvent::getStartTime)).toList();
        assertEquals(List.of("selected-1", "other-1", "selected-1", "selected-1", "selected-1"),
                events.stream().map(event -> event.getThread().getJavaName()).toList());
        // A selected start before the window supplies the negative control when the reader ignores from.
        final Instant from = events.get(1).getStartTime();
        final Instant to = events.get(4).getStartTime();
        final MainTest.Run text = MainTest.run("procs", file.toString(), "--from", from.toString(),
                "--to", to.toString(), "--thread", "selected-*");
        assertEquals(0, text.status(), text.err());
        final Matcher row = COMMAND_ROW.matcher(text.out());
        assertTrue(row.find(), text.out());
        assertEquals(2, Integer.parseInt(row.group(1)), text.out());
        assertTrue(row.group(2).equals("java") || row.group(2).equals("java.exe"), text.out());

        // Start on a selected point and shorten the window to exclude the next selected point.
        final MainTest.Run exact = MainTest.run("procs", file.toString(),
                "--from", events.get(2).getStartTime().toString(), "--to", events.get(3).getStartTime().toString(),
                "--thread", "selected-*", "--json");
        assertEquals(0, exact.status(), exact.err());
        assertEquals(1L, ((Number) JsonParser.object(exact.out()).get("processStarts")).longValue(), exact.out());
    }

    private static void startOn(final String name, final int count) throws Exception {
        // HotSpot can pin a thread's recorded name when it first appears, so use a fresh thread per group.
        final boolean[] completed = {false};
        final Thread starter = new Thread(() -> completed[0] = startAll(count), name);
        starter.start();
        // Two children at most, each bounded below by 60 s, as FiltersTest bounds the same command.
        assertTrue(starter.join(Duration.ofSeconds(150)), "timed out waiting for " + name);
        assertTrue(completed[0], "java -version failed on " + name);
    }

    private static boolean startAll(final int count) {
        try {
            for (int i = 0; i < count; i++) {
                final Process child = FiltersTest.javaVersion().start();
                if (!child.waitFor(60, TimeUnit.SECONDS)) {
                    child.destroyForcibly();
                    return false;
                }
                if (child.exitValue() != 0) {
                    return false;
                }
            }
            return true;
        } catch (final IOException problem) {
            throw new UncheckedIOException(problem);
        } catch (final InterruptedException problem) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
