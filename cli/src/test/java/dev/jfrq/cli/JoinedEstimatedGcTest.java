// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.cli;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.jfrq.core.jfr.Chunks;
import dev.jfrq.core.report.JsonParser;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Estimated pauses in overlapping JVM runs add up in both GC reports.
class JoinedEstimatedGcTest {

    /// The JFR chunk header stores the wall-clock start in nanoseconds at byte 32.
    private static final int CHUNK_START_NANOS_OFFSET = 32;

    @TempDir
    static Path dir;

    private static Path first;
    private static Path second;
    private static Path joined;

    /// Record one explicit collection in each of two JVMs. Shift the second run's wall-clock start
    /// so the collections overlap exactly, keeping their recorded durations and local ticks.
    @BeforeAll
    static void record() throws IOException, InterruptedException {
        final Path child = dir.resolve("RecordCollection.java");
        Files.writeString(child, """
                import java.nio.file.Path;
                import jdk.jfr.Recording;
                public class RecordCollection {
                    public static void main(String[] args) throws Exception {
                        try (Recording recording = new Recording()) {
                            recording.enable("jdk.ActiveSetting");
                            recording.enable("jdk.GarbageCollection");
                            recording.disable("jdk.GCPhasePause");
                            recording.start();
                            System.gc();
                            recording.stop();
                            recording.dump(Path.of(args[0]));
                        }
                    }
                }
                """);
        first = dir.resolve("first.jfr");
        second = dir.resolve("second.jfr");
        recordRun(child, first);
        recordRun(child, second);

        final RecordedEvent firstCollection = collection(first);
        final RecordedEvent secondCollection = collection(second);
        final long shiftNanos = Duration.between(secondCollection.getStartTime(), firstCollection.getStartTime())
                .toNanos();
        final byte[] shifted = Files.readAllBytes(second);
        final ByteBuffer header = ByteBuffer.wrap(shifted);
        final List<Chunks.Header> chunks = Chunks.scan(second).headers();
        assertEquals(1, chunks.size());
        header.putLong(CHUNK_START_NANOS_OFFSET, chunks.getFirst().startNanos() + shiftNanos);
        Files.write(second, shifted);
        assertEquals(firstCollection.getStartTime(), collection(second).getStartTime(), "GC starts must overlap");

        joined = dir.resolve("joined.jfr");
        Files.copy(first, joined);
        Files.write(joined, shifted, StandardOpenOption.APPEND);
    }

    private static void recordRun(final Path source, final Path recording) throws IOException, InterruptedException {
        final Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        final Path log = Path.of(recording + ".log");
        final Process child = new ProcessBuilder(java.toString(), "-XX:+UseSerialGC", "-Xmx128m",
                source.toString(), recording.toString()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(child.waitFor(60, TimeUnit.SECONDS), "The recording JVM did not exit");
            assertEquals(0, child.exitValue(), Files.readString(log));
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
            }
        }
    }

    private static RecordedEvent collection(final Path recording) throws IOException {
        final List<RecordedEvent> events = RecordingFile.readAllEvents(recording);
        assertTrue(events.stream().noneMatch(e -> e.getEventType().getName().equals("jdk.GCPhasePause")));
        final List<RecordedEvent> collections = events.stream()
                .filter(e -> e.getEventType().getName().equals("jdk.GarbageCollection")).toList();
        assertEquals(1, collections.size(), recording.toString());
        final RecordedEvent collection = collections.getFirst();
        assertTrue(collection.getDuration("sumOfPauses").toNanos() > 0, collection.toString());
        return collection;
    }

    /// The two independent estimates both count, even where their pause intervals coincide.
    @Test
    void joinedReportsSumTheSeparateRuns() throws IOException {
        final long firstNanos = healthPauseNanos(first);
        final long secondNanos = healthPauseNanos(second);
        final long expectedNanos = firstNanos + secondNanos;
        assertEquals(collection(first).getDuration("sumOfPauses").toNanos(), firstNanos);
        assertEquals(collection(second).getDuration("sumOfPauses").toNanos(), secondNanos);

        final Map<?, ?> total = (Map<?, ?>) json("timeline", joined).get("gcPauseNanos");
        final List<?> buckets = (List<?>) total.get("values");
        final long bucketSumNanos = buckets.stream().mapToLong(value -> ((Number) value).longValue()).sum();
        assertAll(
                () -> assertEquals(expectedNanos, healthPauseNanos(joined), "health joined pause nanoseconds"),
                () -> assertEquals(expectedNanos, ((Number) total.get("total")).longValue(),
                        "timeline joined pause nanoseconds"),
                () -> assertEquals(expectedNanos, bucketSumNanos, "timeline joined GC buckets"));
    }

    private static long healthPauseNanos(final Path recording) {
        final Map<?, ?> gc = (Map<?, ?>) json("health", recording).get("gc");
        return ((Number) gc.get("pauseNanos")).longValue();
    }

    private static Map<String, Object> json(final String command, final Path recording) {
        final MainTest.Run run = MainTest.run(command, recording.toString(), "--json");
        assertEquals(0, run.status(), run.err());
        return JsonParser.object(run.out());
    }
}
