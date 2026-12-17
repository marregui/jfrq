// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.cli;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.LockSupport;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.jfrq.core.report.JsonParser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// A real park measures the blocker class and time through the launcher and the JFR reader.
class ParkAnswerTest {

    private static final String THREAD = "park-answer-worker";

    @TempDir
    Path dir;

    /// A pretty array name selects its park and leaves the other blocker class out.
    @Test
    void aPrettyArrayClassSelectsOnlyItsParks() throws Exception {
        final Path file = dir.resolve("parks.jfr");
        try (final Recording recording = new Recording()) {
            recording.enable("jdk.ThreadPark").withThreshold(Duration.ZERO);
            recording.setDestination(file);
            recording.start();
            final Thread thread = Thread.ofPlatform().name(THREAD).start(() -> {
                final long parkNanos = Duration.ofMillis(20).toNanos();
                LockSupport.parkNanos(new byte[1], parkNanos);
                LockSupport.parkNanos(new long[1], parkNanos);
            });
            assertTrue(thread.join(Duration.ofSeconds(30)), "park worker did not finish");
            recording.stop();
        }

        final List<RecordedEvent> events = RecordingFile.readAllEvents(file).stream()
                .filter(e -> e.getEventType().getName().equals("jdk.ThreadPark") && e.getThread() != null
                        && THREAD.equals(e.getThread().getJavaName()) && e.getClass("parkedClass") != null)
                .toList();
        final List<RecordedEvent> bytes = events.stream()
                .filter(e -> e.getClass("parkedClass").getName().equals("[B")).toList();
        assertEquals(2, events.size());
        assertEquals(1, bytes.size());
        final long nanos = bytes.getFirst().getDuration().toNanos();
        assertTrue(nanos > 0);

        final MainTest.Run run = MainTest.run("waits", file.toString(), "--thread", THREAD,
                "--class", "byte[]", "--json");
        assertEquals(0, run.status(), run.err());
        final Map<String, Object> answer = JsonParser.object(run.out());
        assertEquals(1L, answer.get("waits"), run.out());
        assertEquals(nanos, answer.get("totalNanos"), run.out());
        final List<?> classes = (List<?>) answer.get("classes");
        assertEquals(1, classes.size(), run.out());
        final Map<?, ?> row = (Map<?, ?>) classes.getFirst();
        assertEquals("PARK", row.get("kind"), run.out());
        assertEquals(bytes.getFirst().getClass("parkedClass").getName(), row.get("class"), run.out());
        assertEquals(nanos, row.get("totalNanos"), run.out());
    }
}
