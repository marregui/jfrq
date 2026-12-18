// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.jfr;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import jdk.jfr.Event;
import jdk.jfr.EventType;
import jdk.jfr.Name;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordingFile;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.jfrq.core.coll.Nulls;
import dev.jfrq.core.model.Interval;
import dev.jfrq.core.model.ThreadRef;
import dev.jfrq.core.report.RecordingSummary;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// A file that joins recordings of two JVM runs: each run's event type ids are its own.
class JoinedRunsTest {

    private static final String SLEEP = "jdk.ThreadSleep";
    private static final long MS = 1_000_000L;
    private static final long SECOND_NANOS = 1_000 * MS;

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

    /// Two JVM runs of one program start the same named threads under the same ids: joined, either
    /// way round, they are each run's threads, twice as many as one run has, not one thread per id
    /// and name.
    @Test
    void threadsOfDifferentRunsWithOneIdAndNameAreDifferentThreads() throws Exception {
        final Path child = dir.resolve("Workers.java");
        Files.writeString(child, """
                import java.nio.file.Path;
                import java.time.Duration;
                import jdk.jfr.Recording;
                public class Workers {
                    public static void main(String[] args) throws Exception {
                        // Unstarted threads take the ids below 200: both runs give the workers the same ids.
                        while (Thread.ofPlatform().unstarted(() -> { }).threadId() < 199) {
                            Thread.onSpinWait();
                        }
                        try (Recording r = new Recording()) {
                            r.enable("jdk.ThreadSleep").withThreshold(Duration.ZERO);
                            r.start();
                            for (int i = 0; i < 3; i++) {
                                Thread.ofPlatform().name("joined-worker-" + i).start(() -> {
                                    try {
                                        Thread.sleep(2);
                                    } catch (InterruptedException e) {
                                        Thread.currentThread().interrupt();
                                    }
                                }).join();
                            }
                            r.stop();
                            r.dump(Path.of(args[0]));
                        }
                    }
                }
                """);
        final Path first = dir.resolve("workers-1.jfr");
        final Path second = dir.resolve("workers-2.jfr");
        for (final Path out : new Path[] {first, second}) {
            final Process p = new ProcessBuilder(ProcessHandle.current().info().command().orElseThrow(),
                    child.toString(), out.toString()).redirectErrorStream(true)
                    .redirectOutput(dir.resolve("workers.log").toFile()).start();
            assertTrue(p.waitFor(60, TimeUnit.SECONDS), "the other JVM finished");
            assertEquals(0, p.exitValue(), () -> read(dir.resolve("workers.log")));
        }
        final Set<ThreadRef> firstWorkers = workers(JfrReader.read(first));
        final Set<ThreadRef> secondWorkers = workers(JfrReader.read(second));
        assertEquals(3, firstWorkers.size(), firstWorkers.toString());
        assertEquals(firstWorkers, secondWorkers, "the runs share every worker's id and name");

        for (final boolean secondFirst : new boolean[] {false, true}) {
            final Path joined = dir.resolve("workers-joined-" + secondFirst + ".jfr");
            Files.write(joined, Files.readAllBytes(secondFirst ? second : first));
            Files.write(joined, Files.readAllBytes(secondFirst ? first : second), StandardOpenOption.APPEND);
            final Set<ThreadRef> joinedWorkers = workers(JfrReader.read(joined));
            assertEquals(6, joinedWorkers.size(), "secondFirst=" + secondFirst + " " + joinedWorkers);
        }
    }

    private static Set<ThreadRef> workers(final RecordingInfo info) {
        final Set<ThreadRef> out = new HashSet<>();
        for (final ThreadRef t : info.threads()) {
            if (t.name().startsWith("joined-worker-")) {
                out.add(t);
            }
        }
        return out;
    }

    /// A run recorded without `jdk.ActiveSetting` joined in front of one recorded with it: the first
    /// run's settings are unknown, and the second run's are not read back over it. The type was
    /// recorded in the first run, so it is not "off" there either.
    @Test
    void aRunWithoutSettingsJoinedInFrontHasThemUnknown() throws Exception {
        final Path first = dir.resolve("first.jfr");
        final Path second = dir.resolve("second.jfr");
        try (final Recording r = new Recording()) {
            r.enable(SLEEP).withThreshold(Duration.ZERO);
            r.start();
            JfrFixtures.sleep(100);
            r.stop();
            r.dump(first);
        }
        JfrFixtures.sleep(50);
        try (final Recording r = new Recording()) {
            r.enable("jdk.ActiveSetting");
            r.enable(SLEEP).withThreshold(Duration.ofMillis(90));
            r.start();
            JfrFixtures.sleep(100);
            r.stop();
            r.dump(second);
        }
        final Path joined = dir.resolve("joined.jfr");
        Files.write(joined, Files.readAllBytes(first));
        Files.write(joined, Files.readAllBytes(second), StandardOpenOption.APPEND);
        final RecordingInfo alone = JfrReader.read(first);
        assertTrue(alone.settingHistory().isEmpty(), "the first run states no settings");
        final long inFirstNanos = alone.span().start() + alone.span().duration() / 2;
        final long secondStartNanos = JfrReader.read(second).span().start();

        final RecordingInfo info = JfrReader.read(joined);
        final String history = info.settingHistory().toString();
        assertTrue(info.has(SLEEP), history);
        assertFalse(info.isEnabledAt(SLEEP, inFirstNanos), history);
        assertEquals(Nulls.LONG_NULL, info.thresholdNanosAt(SLEEP, inFirstNanos), history);
        assertFalse(info.isEnabledThroughout(SLEEP), history);
        assertTrue(info.isEnabledAnywhere(SLEEP), history);
        assertTrue(info.isUnknownAnywhere(SLEEP, "enabled"), history);
        assertTrue(info.isEnabledAt(SLEEP, secondStartNanos), history);
        assertEquals(90_000_000L, info.thresholdNanosAt(SLEEP, secondStartNanos), history);
        assertTrue(RecordingSummary.settingCell(info, SLEEP, "enabled").startsWith("unknown from +0.000s, yes from +"),
                RecordingSummary.settingCell(info, SLEEP, "enabled"));
    }

    /// A run whose settings are written 200 ms after its chunk starts, as on a loaded machine: they
    /// describe the chunk from its start, so a read in those 200 ms is the run's own 90 ms, not the
    /// 5 ms of the run before it. A change written later in the chunk keeps its own time.
    @Test
    void aRunsLateSettingsDescribeItsChunkFromItsStart() {
        final long secondNanos = SECOND_NANOS;
        final List<RecordingInfo.Setting> history = JfrReader.stampedAtChunkStarts(List.of(
                        new RecordingInfo.Setting(14 * MS, "threshold", "5 ms"),
                        new RecordingInfo.Setting(secondNanos + 200 * MS, "threshold", "90 ms"),
                        new RecordingInfo.Setting(secondNanos + 500 * MS, "threshold", "20 ms")),
                new long[][] {{0}, {secondNanos}}, new long[][] {{14 * MS}, {secondNanos + 200 * MS}}, 0);
        final RecordingInfo info = info(history, 2 * secondNanos, 2 * secondNanos);

        assertEquals(5 * MS, info.thresholdNanosAt(SLEEP, 10 * MS), history.toString());
        assertEquals(90 * MS, info.thresholdNanosAt(SLEEP, secondNanos + 50 * MS), history.toString());
        assertEquals(90 * MS, info.thresholdNanosAt(SLEEP, secondNanos + 300 * MS), history.toString());
        assertEquals(20 * MS, info.thresholdNanosAt(SLEEP, secondNanos + 600 * MS), history.toString());
    }

    /// Settings first written one second into a file: before that they are unknown, so the type is
    /// neither known on nor off there, its threshold is none, and `info` says unknown for that part.
    @Test
    void settingsFirstWrittenLaterAreUnknownBefore() {
        final List<RecordingInfo.Setting> history = JfrReader.stampedAtChunkStarts(List.of(
                        new RecordingInfo.Setting(SECOND_NANOS + 14 * MS, "enabled", "true"),
                        new RecordingInfo.Setting(SECOND_NANOS + 14 * MS, "threshold", "90 ms")),
                new long[][] {{0}, {SECOND_NANOS}}, new long[][] {{Long.MAX_VALUE}, {SECOND_NANOS + 14 * MS}}, 0);
        final RecordingInfo info = info(history, 2 * SECOND_NANOS, 2 * SECOND_NANOS);

        assertFalse(info.isEnabledAt(SLEEP, 500 * MS), history.toString());
        assertEquals(Nulls.LONG_NULL, info.thresholdNanosAt(SLEEP, 500 * MS), history.toString());
        assertTrue(info.isEnabledAt(SLEEP, SECOND_NANOS), history.toString());
        assertEquals(90 * MS, info.thresholdNanosAt(SLEEP, SECOND_NANOS), history.toString());
        assertFalse(info.isEnabledThroughout(SLEEP));
        assertTrue(info.isEnabledAnywhere(SLEEP));
        assertTrue(info.isUnknownAnywhere(SLEEP, "threshold"));
        assertEquals(Optional.of(Duration.ofMillis(90)), info.threshold(SLEEP));
        assertEquals("unknown from +0.000s, yes from +1.000s", RecordingSummary.settingCell(info, SLEEP, "enabled"));
        final RecordingInfo before = info(history, SECOND_NANOS / 2, 2 * SECOND_NANOS);
        assertEquals("unknown", RecordingSummary.settingCell(before, SLEEP, "enabled"));
        assertEquals("unknown", RecordingSummary.settingCell(before, SLEEP, "threshold"));
        assertFalse(before.isEnabledAnywhere(SLEEP), "unknown is not on");
        assertTrue(before.isUnknownAnywhere(SLEEP, "enabled"));
        assertEquals(Optional.empty(), before.threshold(SLEEP));
    }

    /// A run that wrote settings, with `jdk.ThreadSleep` off, followed by one recorded without
    /// `jdk.ActiveSetting` that records it with no threshold: the second run's settings are unknown, not
    /// the first run's off read on, so the type is neither on nor off there.
    @Test
    void aRunWithoutSettingsJoinedBehindHasThemUnknown() throws Exception {
        final Path first = dir.resolve("first.jfr");
        final Path second = dir.resolve("second.jfr");
        try (final Recording r = new Recording()) {
            r.enable("jdk.ActiveSetting");
            r.disable(SLEEP);
            r.start();
            JfrFixtures.sleep(100);
            r.stop();
            r.dump(first);
        }
        JfrFixtures.sleep(50);
        try (final Recording r = new Recording()) {
            r.enable(SLEEP).withThreshold(Duration.ZERO);
            r.start();
            JfrFixtures.sleep(100);
            r.stop();
            r.dump(second);
        }
        final Path joined = dir.resolve("joined.jfr");
        Files.write(joined, Files.readAllBytes(first));
        Files.write(joined, Files.readAllBytes(second), StandardOpenOption.APPEND);
        final RecordingInfo alone = JfrReader.read(second);
        assertTrue(alone.settingHistory().isEmpty(), "the second run states no settings");
        final long inSecondNanos = alone.span().start() + alone.span().duration() / 2;

        final RecordingInfo info = JfrReader.read(joined);
        final String history = info.settingHistory().toString();
        assertFalse(info.isEnabledAt(SLEEP, inSecondNanos), history);
        assertEquals(Nulls.LONG_NULL, info.thresholdNanosAt(SLEEP, inSecondNanos), history);
        assertTrue(info.isUnknownAnywhere(SLEEP, "enabled"), history);
        assertTrue(info.isUnknownAnywhere(SLEEP, "threshold"), history);
        final String enabled = RecordingSummary.settingCell(info, SLEEP, "enabled");
        assertTrue(enabled.startsWith("no from +0.000s, unknown from +"), enabled);
    }

    /// A type first registered a second into a recording writes its settings then, and they describe
    /// its chunk from the chunk's start: the type is known on from the start, not unknown before.
    @Test
    void aTypeRegisteredPartwayIsKnownFromItsChunksStart() throws Exception {
        final Path file = dir.resolve("late.jfr");
        try (final Recording r = new Recording()) {
            r.enable("jdk.ActiveSetting");
            r.enable(SLEEP).withThreshold(Duration.ZERO);
            r.enable(LateRegistered.NAME);
            r.start();
            JfrFixtures.sleep(1_000);
            final LateRegistered late = new LateRegistered();
            late.commit();
            JfrFixtures.sleep(50);
            r.stop();
            r.dump(file);
        }
        final RecordingInfo info = JfrReader.read(file);
        final String history = info.settingHistory().toString();
        assertTrue(info.isEnabledAt(LateRegistered.NAME, info.span().start() + 10 * MS), history);
        assertFalse(info.isUnknownAnywhere(LateRegistered.NAME, "enabled"), history);
        assertEquals("yes", RecordingSummary.settingCell(info, LateRegistered.NAME, "enabled"), history);
    }

    /// A sampler at 200 ms while `enabled` is unknown, then at 20 ms once known on: the unknown part may
    /// have been on, so its 150 ms at 200 ms can leave a 150 ms silence, and the period that stands is 200 ms.
    @Test
    void aPeriodWhereEnabledIsUnknownCountsAsOn() {
        final List<RecordingInfo.Setting> history = List.of(
                new RecordingInfo.Setting(0, "period", "200 ms"),
                new RecordingInfo.Setting(0, "enabled", null),
                new RecordingInfo.Setting(150 * MS, "period", "20 ms"),
                new RecordingInfo.Setting(150 * MS, "enabled", "true"));
        final RecordingInfo info = info(history, 2 * SECOND_NANOS, 2 * SECOND_NANOS);

        assertEquals(200 * MS, info.largestPeriodNanos(SLEEP, 3), history.toString());
    }

    /// A threshold set while `enabled` is unknown applies from where it was set, not from where the type
    /// is first known on.
    @Test
    void aThresholdWhereEnabledIsUnknownAppliesThere() {
        final List<RecordingInfo.Setting> history = List.of(
                new RecordingInfo.Setting(0, "threshold", "5 ms"),
                new RecordingInfo.Setting(0, "enabled", null),
                new RecordingInfo.Setting(SECOND_NANOS, "enabled", "true"));
        final RecordingInfo info = info(history, 2 * SECOND_NANOS, 2 * SECOND_NANOS);

        assertEquals(List.of(new RecordingInfo.Setting(0, "threshold", "5 ms")), info.settingOver(SLEEP, "threshold"));
    }

    /// A period unknown for the first second, then 20 ms: only the known period counts, so 20 ms. A history
    /// without the unknown part reads the 20 ms back to the start and gives the same answer.
    @Test
    void anUnknownPeriodIsNoPeriod() {
        final List<RecordingInfo.Setting> history = List.of(
                new RecordingInfo.Setting(0, "enabled", "true"),
                new RecordingInfo.Setting(0, "period", null),
                new RecordingInfo.Setting(SECOND_NANOS, "period", "20 ms"));
        final RecordingInfo info = info(history, 2 * SECOND_NANOS, 2 * SECOND_NANOS);

        assertEquals(20 * MS, info.largestPeriodNanos(SLEEP, 3), history.toString());
        final List<RecordingInfo.Setting> allKnown = List.of(history.get(0), history.get(2));
        assertEquals(20 * MS, info(allKnown, 2 * SECOND_NANOS, 2 * SECOND_NANOS).largestPeriodNanos(SLEEP, 3));
    }

    /// A run with the sampler off, then one recorded without `jdk.ActiveSetting` that samples, joined in
    /// time order: the second run reads as it does alone, both in the whole file and in a window over it.
    @Test
    void aSamplingRunWithoutSettingsJoinedBehindAnOffRunReadsAsAlone() throws Exception {
        samplingRunReadsAsAlone(false);
    }

    /// The same two runs joined the other way round, the later run first in the file: the off run's
    /// settings, read after the run without settings, do not reach back over it.
    @Test
    void aSamplingRunWithoutSettingsJoinedInFrontOfAnOffRunReadsAsAlone() throws Exception {
        samplingRunReadsAsAlone(true);
    }

    /// Records a run with `jdk.ExecutionSample` off and settings written, then a run without
    /// `jdk.ActiveSetting` that samples a busy thread, joins them in file order `unknownFirst` or not,
    /// and checks the sampling run's part of the join against the run alone: in the whole file its
    /// sampler is unknown, not off; and a window over it has the settings the run alone has, none.
    private void samplingRunReadsAsAlone(final boolean unknownFirst) throws Exception {
        final String sampler = "jdk.ExecutionSample";
        final Path off = dir.resolve("off.jfr");
        final Path unknown = dir.resolve("unknown.jfr");
        try (final Recording r = new Recording()) {
            r.enable("jdk.ActiveSetting");
            r.disable(sampler);
            r.start();
            spin(150);
            r.stop();
            r.dump(off);
        }
        JfrFixtures.sleep(50);
        try (final Recording r = new Recording()) {
            r.enable(sampler).withPeriod(Duration.ofMillis(10));
            r.start();
            spin(400);
            r.stop();
            r.dump(unknown);
        }
        final Path joined = dir.resolve("joined.jfr");
        Files.write(joined, Files.readAllBytes(unknownFirst ? unknown : off));
        Files.write(joined, Files.readAllBytes(unknownFirst ? off : unknown), StandardOpenOption.APPEND);
        final RecordingInfo unknownAlone = JfrReader.read(unknown);
        final Interval unknownSpan = unknownAlone.span();
        final long inUnknownNanos = unknownSpan.start() + unknownSpan.duration() / 2;
        final Interval offSpan = JfrReader.read(off).span();
        final long inOffNanos = offSpan.start() + offSpan.duration() / 2;
        final Window window = new Window(Window.bound(Instant.ofEpochSecond(0, unknownSpan.start()).toString()),
                Window.bound(Instant.ofEpochSecond(0, unknownSpan.end()).toString()));

        final RecordingInfo whole = JfrReader.read(joined);
        final String history = whole.settingHistory().toString();
        assertTrue(whole.isUnknownAt(sampler, inUnknownNanos), history);
        assertFalse(whole.isEnabledAt(sampler, inUnknownNanos), history);
        assertFalse(whole.isUnknownAt(sampler, inOffNanos), history);
        assertFalse(whole.isEnabledAt(sampler, inOffNanos), history);
        final RecordingInfo windowed = JfrReader.read(joined, window);
        assertEquals(unknownAlone.settings(), windowed.settings());
        assertEquals(unknownAlone.settingHistory(), windowed.settingHistory());
        assertTrue(windowed.setting(sampler, "enabled").isEmpty(), windowed.settingHistory().toString());
    }

    /// Keeps this thread on CPU for `millis`, so the sampler sees it.
    private static void spin(final long millis) {
        final long endNanos = System.nanoTime() + millis * MS;
        long x = 0;
        while (System.nanoTime() - endNanos < 0) {
            x += x * 31 + 7;
        }
        if (x == 42) {
            throw new AssertionError("unreachable: keeps the loop from being removed");
        }
    }

    /// An event type this JVM registers only when it is first used, a second into the recording.
    @Name(LateRegistered.NAME)
    static final class LateRegistered extends Event {
        static final String NAME = "jfrq.test.LateRegistered";
    }

    /// A recording of `jdk.ThreadSleep` over `[0, endNanos)` of a file over `[0, fileEndNanos)`.
    private static RecordingInfo info(final List<RecordingInfo.Setting> history, final long endNanos,
            final long fileEndNanos) {
        final Map<String, String> last = new HashMap<>();
        for (final RecordingInfo.Setting s : history) {
            if (s.value() != null) {
                last.put(s.name(), s.value());
            }
        }
        return new RecordingInfo(Path.of("joined.jfr"), new Interval(0, endNanos), 2, Map.of(SLEEP, 1L),
                Map.of(SLEEP, last), Set.of(), List.of(), new Interval(0, fileEndNanos), Map.of(SLEEP, history));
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
