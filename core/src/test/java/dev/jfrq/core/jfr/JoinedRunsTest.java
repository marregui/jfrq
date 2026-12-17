// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.jfr;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import jdk.jfr.EventType;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordingFile;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// A file that joins recordings of two JVM runs: each run's event type ids are its own.
class JoinedRunsTest {

    private static final String SLEEP = "jdk.ThreadSleep";

    @TempDir
    Path dir;

    /// This JVM records `jdk.ThreadSleep` with a 5 ms threshold, another JVM with 90 ms, and the two
    /// files are joined. The runs number the type differently, and the second run's metadata can carry
    /// the first run's id, so a reader that keeps the first run's ids reads the 90 ms under no type,
    /// or another one. The joined file says 90 ms inside the second run, as the second file alone does.
    @Test
    void aJoinedRunsSettingIsReadUnderItsOwnTypeIds() throws Exception {
        final Path child = dir.resolve("Child.java");
        Files.writeString(child, """
                import java.nio.file.Path;
                import java.time.Duration;
                import jdk.jfr.Recording;
                public class Child {
                    public static void main(String[] args) throws Exception {
                        try (Recording r = new Recording()) {
                            r.enable("jdk.ActiveSetting");
                            r.enable("jdk.ThreadSleep").withThreshold(Duration.ofMillis(90));
                            r.start();
                            Thread.sleep(200);
                            r.stop();
                            r.dump(Path.of(args[0]));
                        }
                    }
                }
                """);
        final Path first = dir.resolve("first.jfr");
        final Path second = dir.resolve("second.jfr");
        try (final Recording r = new Recording()) {
            r.enable("jdk.ActiveSetting");
            r.enable(SLEEP).withThreshold(Duration.ofMillis(5));
            r.start();
            JfrFixtures.sleep(100);
            r.stop();
            r.dump(first);
        }
        final Process p = new ProcessBuilder(ProcessHandle.current().info().command().orElseThrow(),
                child.toString(), second.toString()).redirectErrorStream(true)
                .redirectOutput(dir.resolve("child.log").toFile()).start();
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), "the other JVM finished");
        assertEquals(0, p.exitValue(), () -> read(dir.resolve("child.log")));
        assertNotEquals(typeId(first), typeId(second), "the runs number the type differently");

        final Path joined = dir.resolve("joined.jfr");
        Files.write(joined, Files.readAllBytes(first));
        Files.write(joined, Files.readAllBytes(second), StandardOpenOption.APPEND);
        final RecordingInfo alone = JfrReader.read(second);
        final long inSecondNanos = alone.span().start() + 50_000_000L;
        assertEquals(90_000_000L, alone.thresholdNanosAt(SLEEP, inSecondNanos));
        final RecordingInfo info = JfrReader.read(joined);
        assertEquals(90_000_000L, info.thresholdNanosAt(SLEEP, inSecondNanos), info.settingHistory().toString());
        assertEquals(5_000_000L, info.thresholdNanosAt(SLEEP, alone.span().start() - 1),
                info.settingHistory().toString());
    }

    private static long typeId(final Path file) throws Exception {
        try (final RecordingFile rf = new RecordingFile(file)) {
            for (final EventType t : rf.readEventTypes()) {
                if (t.getName().equals(SLEEP)) {
                    return t.getId();
                }
            }
        }
        throw new AssertionError(SLEEP + " not in " + file);
    }

    private static String read(final Path file) {
        try {
            return Files.readString(file);
        } catch (final IOException e) {
            return e.toString();
        }
    }
}
