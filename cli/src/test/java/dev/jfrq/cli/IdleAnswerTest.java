// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.cli;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.LockSupport;
import java.util.regex.Pattern;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.jfrq.core.report.JsonParser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Locks and stalls recognise an explicitly named idle method and the common none escape hatch.
class IdleAnswerTest {

    private static final String WORKER = "idle-answer-worker";

    @TempDir
    Path dir;

    /// The same recorded park is retained under none and set aside under a matching method regex.
    @Test
    void aNamedWorkWaitAndNoneProduceDifferentAnswersOnTheSamePark() throws Exception {
        final Path file = dir.resolve("idle.jfr");
        try (final Recording recording = new Recording()) {
            recording.enable("jdk.ThreadPark").withoutThreshold().withStackTrace();
            recording.setDestination(file);
            recording.start();
            final Thread worker = Thread.ofPlatform().name(WORKER).start(IdleAnswerTest::parkForWork);
            assertTrue(worker.join(Duration.ofSeconds(30)), "worker did not finish");
            recording.stop();
        }

        final List<RecordedEvent> events = RecordingFile.readAllEvents(file).stream()
                .filter(event -> event.getEventType().getName().equals("jdk.ThreadPark")
                        && event.getThread() != null && WORKER.equals(event.getThread().getJavaName()))
                .toList();
        assertEquals(1, events.size());
        final long nanos = events.getFirst().getDuration().toNanos();
        assertTrue(nanos >= Duration.ofMillis(1).toNanos());
        final String pattern = Pattern.quote(IdleAnswerTest.class.getName() + ".parkForWork");

        final Map<String, Object> idleLocks = answer("locks", file, pattern, "--min", "1ms");
        final Map<?, ?> workWaits = (Map<?, ?>) idleLocks.get("waitingForWork");
        assertEquals(0L, idleLocks.get("waits"));
        assertEquals(1L, workWaits.get("parks"));
        assertEquals(nanos, workWaits.get("totalNanos"));

        final Map<String, Object> allLocks = answer("locks", file, "none", "--min", "1ms");
        assertEquals(1L, allLocks.get("waits"));
        assertEquals(nanos, allLocks.get("blockedNanos"));
        assertEquals(0L, ((Map<?, ?>) allLocks.get("waitingForWork")).get("parks"));

        final Map<String, Object> idleStalls = answer("stalls", file, pattern, "--gap", "1ms");
        assertEquals(0L, idleStalls.get("stallsFound"));
        final Map<String, Object> allStalls = answer("stalls", file, "none", "--gap", "1ms");
        final List<?> stalls = (List<?>) allStalls.get("stalls");
        assertEquals(1, stalls.size());
        final Map<?, ?> park = (Map<?, ?>) stalls.getFirst();
        assertEquals("PARKED", park.get("verdict"));
        assertEquals(nanos, park.get("durationNanos"));
    }

    private static Map<String, Object> answer(final String command, final Path file, final String idle,
                                              final String option, final String value) {
        final MainTest.Run run = MainTest.run(command, file.toString(), "--thread", WORKER, "--idle", idle,
                option, value, "--json");
        assertEquals(0, run.status(), run.err());
        return JsonParser.object(run.out());
    }

    private static void parkForWork() {
        // A timed park supplies the captured interval without a separate signal or waiter race.
        LockSupport.parkNanos(new Object(), Duration.ofMillis(100).toNanos());
    }
}
