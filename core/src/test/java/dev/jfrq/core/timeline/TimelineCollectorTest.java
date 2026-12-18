// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.timeline;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.ToLongFunction;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedThread;
import jdk.jfr.consumer.RecordingFile;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.jfrq.core.coll.LongList;
import dev.jfrq.core.coll.Nulls;
import dev.jfrq.core.health.HealthCollector;
import dev.jfrq.core.jfr.JfrFixtures;
import dev.jfrq.core.jfr.JfrReader;
import dev.jfrq.core.jfr.Window;
import dev.jfrq.core.model.Interval;
import dev.jfrq.core.report.Json;
import dev.jfrq.core.report.JsonParser;
import dev.jfrq.core.util.Glob;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// `timeline` on a recording made here, every bucket checked against the recording's own events read
/// with `jdk.jfr.consumer` alone: samples by their time, lock waits and GC phase pauses split at the
/// bucket edges, allocation by sample weight.
class TimelineCollectorTest {

    private static final long MILLI = 1_000_000L;
    private static final long BUCKET = 20 * MILLI;
    private static final Glob THREADS = Glob.of("tl-*");

    @TempDir
    static Path dir;

    private static Path recording;
    private static List<RecordedEvent> events;

    /// One recording for every test: CPU on a worker, a contended monitor held about 80 ms, a full GC
    /// and some allocation, every lock enter and GC phase pause kept however short.
    @BeforeAll
    static void record() throws Exception {
        recording = JfrFixtures.record(dir, "timeline", TimelineCollectorTest::settings, () -> {
            JfrFixtures.onThread("tl-worker", () -> JfrFixtures.burn(150));
            JfrFixtures.contend(new Object(), "tl-holder", "tl-waiter", 80);
            System.gc();
            JfrFixtures.onThread("tl-allocator", () -> {
                long sum = 0;
                for (int i = 0; i < 2_000; i++) {
                    sum += new byte[64 * 1024].length;
                }
                assertTrue(sum > 0);
            });
            JfrFixtures.onThread("tl-worker-2", () -> JfrFixtures.burn(100));
        });
        events = RecordingFile.readAllEvents(recording);
    }

    private static void settings(final Recording r) {
        r.enable("jdk.ExecutionSample").withPeriod(Duration.ofMillis(10));
        r.enable("jdk.JavaMonitorEnter").withThreshold(Duration.ZERO).withStackTrace();
        r.disable("jdk.ThreadPark");
        r.enable("jdk.GarbageCollection");
        r.enable("jdk.GCPhasePause").withThreshold(Duration.ZERO);
        r.enable("jdk.ObjectAllocationSample").with("throttle", "10000/s").withStackTrace();
        r.enable("jdk.ThreadStart");
    }

    /// A bucket edge in the middle of the longest lock wait splits it between the two buckets, and
    /// every other bucket matches the events too.
    @Test
    void aLockWaitAcrossABucketEdgeIsSplitBetweenTheTwo() throws Exception {
        final RecordedEvent wait = longest("jdk.JavaMonitorEnter", true);
        final long edge = mid(wait);
        final TimelineReport r = read(edge - 2 * BUCKET);
        assertMatchesEvents(r);
        final TimelineReport.Bucket before = r.buckets().get(1);
        final TimelineReport.Bucket after = r.buckets().get(2);
        assertEquals(edge, after.startNanos());
        assertTrue(before.row().lockWaitNanos().value() > 0 && after.row().lockWaitNanos().value() > 0,
                "the wait counts on both sides of the edge: " + before + " " + after);
    }

    /// A bucket edge inside the longest GC phase pause splits the pause, JVM-wide.
    @Test
    void aGcPauseAcrossABucketEdgeIsSplitBetweenTheTwo() throws Exception {
        final RecordedEvent pause = longest("jdk.GCPhasePause", false);
        final long edge = mid(pause);
        final TimelineReport r = read(edge - 2 * BUCKET);
        assertMatchesEvents(r);
        assertTrue(r.buckets().get(1).row().gcPauseNanos().value() > 0, r.buckets().get(1).toString());
        assertTrue(r.buckets().get(2).row().gcPauseNanos().value() > 0, r.buckets().get(2).toString());
    }

    /// A sample at a bucket's start belongs to that bucket, not the one before.
    @Test
    void aSampleOnABucketEdgeCountsInTheBucketItStarts() throws Exception {
        final RecordedEvent sample = first("jdk.ExecutionSample");
        final long edge = nanos(sample.getStartTime());
        final TimelineReport r = read(edge - BUCKET);
        assertMatchesEvents(r);
        assertEquals(edge, r.buckets().get(1).startNanos());
        assertTrue(r.buckets().get(1).row().cpuSamples().value() >= 1);
    }

    /// The totals are the buckets summed, and the last bucket is cut by the recording's end. The window
    /// opens before the allocator starts, so its allocation is in it.
    @Test
    void theTotalsAreTheBucketsSummedAndTheLastBucketIsPartial() throws Exception {
        final TimelineReport r = read(mid(longest("jdk.JavaMonitorEnter", true)) - 2 * BUCKET);
        long samples = 0;
        long bytes = 0;
        long locked = 0;
        for (final TimelineReport.Bucket b : r.buckets()) {
            samples += b.row().cpuSamples().value();
            bytes += b.row().allocationBytes().value();
            locked += b.row().lockWaitNanos().value();
        }
        assertEquals(r.totals().cpuSamples().value(), samples);
        assertEquals(r.totals().allocationBytes().value(), bytes);
        assertEquals(r.totals().lockWaitNanos().value(), locked);
        assertTrue(r.totals().allocationBytes().value() > 0);
        final TimelineReport.Bucket last = r.buckets().getLast();
        assertEquals(r.info().span().end(), last.startNanos() + last.durationNanos());
        assertEquals(last.durationNanos() < BUCKET, r.lastPartial());
    }

    /// The thread selector narrows samples, allocation and lock waits; the GC pause stays JVM-wide.
    @Test
    void threadSelectsSamplesAllocationAndLocksButNotGc() throws Exception {
        final long from = mid(longest("jdk.JavaMonitorEnter", true)) - 2 * BUCKET;
        final TimelineReport all = read(from, Glob.any());
        final TimelineReport worker = read(from, Glob.of("tl-worker"));
        assertTrue(worker.totals().cpuSamples().value() < all.totals().cpuSamples().value());
        assertTrue(worker.totals().allocationBytes().value() < all.totals().allocationBytes().value());
        assertTrue(worker.totals().lockWaitNanos().value() < all.totals().lockWaitNanos().value());
        assertTrue(all.totals().gcPauseNanos().value() > 0);
        assertEquals(all.totals().gcPauseNanos(), worker.totals().gcPauseNanos());
        for (int i = 0; i < all.buckets().size(); i++) {
            assertEquals(all.buckets().get(i).row().gcPauseNanos(), worker.buckets().get(i).row().gcPauseNanos());
        }
    }

    /// An event type the recording turned off gives no figure at all, not a zero; one turned off
    /// partway marks the bucket where it changed.
    @Test
    void aDisabledTypeIsOffAndOneTurnedOffPartwayIsPartial() throws Exception {
        final Path file = JfrFixtures.recordTwoChunks(dir, "timeline-off", TimelineCollectorTest::settings,
                () -> JfrFixtures.onThread("tl-worker", () -> JfrFixtures.burn(150)),
                r -> r.disable("jdk.ExecutionSample"),
                () -> JfrFixtures.onThread("tl-worker", () -> JfrFixtures.burn(150)));
        final TimelineCollector c = new TimelineCollector(THREADS, BUCKET);
        JfrReader.read(file, c);
        final TimelineReport r = c.report();
        final TimelineReport.Cell head = r.buckets().getFirst().row().cpuSamples();
        final TimelineReport.Cell tail = r.buckets().getLast().row().cpuSamples();
        assertEquals(TimelineReport.Coverage.FULL, head.coverage());
        assertEquals(TimelineReport.Coverage.OFF, tail.coverage());
        assertTrue(tail.isOff());
        assertEquals(0, tail.value());
        assertTrue(r.buckets().stream().anyMatch(b -> b.row().cpuSamples().isPartial()),
                "the bucket where sampling stopped is marked partial");
        assertTrue(r.totals().cpuSamples().isPartial());
        assertFalse(r.totals().lockWaitNanos().isOff());
    }

    /// With `jdk.GCPhasePause` off, a G1 concurrent cycle lasts far longer than its pauses and has
    /// only their sum: whatever the bucket width, the column adds up to `health`'s pause, never more,
    /// each bucket holds at most its own length, and the buckets it lands in are marked and named.
    @Test
    void aGcPauseWithNoPhasesAddsUpToHealthAtEveryWidth() throws Exception {
        final Path file = dir.resolve("gc-no-phases.jfr");
        final Process p = new ProcessBuilder(ProcessHandle.current().info().command().orElseThrow(),
                "-XX:+UseG1GC", "-XX:+ExplicitGCInvokesConcurrent", "-Xlog:disable", "-Xlog:all=error:stderr",
                "-cp", System.getProperty("java.class.path"), ConcurrentCycles.class.getName(), file.toString())
                .redirectErrorStream(true).redirectOutput(dir.resolve("gc-no-phases.log").toFile()).start();
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), "the recording JVM finished");
        assertEquals(0, p.exitValue(), () -> read(dir.resolve("gc-no-phases.log")));
        final HealthCollector health = new HealthCollector();
        JfrReader.read(file, health);
        final long healthNanos = health.report().gc().pauseNanos();
        assertTrue(healthNanos > 0);
        for (final long width : new long[] {100 * MILLI, 10 * MILLI, MILLI}) {
            final TimelineCollector c = new TimelineCollector(Glob.any(), width);
            JfrReader.read(file, c);
            final TimelineReport r = c.report();
            long sum = 0;
            for (final TimelineReport.Bucket b : r.buckets()) {
                sum += b.row().gcPauseNanos().value();
                assertTrue(b.row().gcPauseNanos().value() <= b.durationNanos(), b.toString());
            }
            assertEquals(healthNanos, sum, "per " + width / MILLI + " ms");
            assertEquals(healthNanos, r.totals().gcPauseNanos().value());
            assertTrue(r.totals().gcPauseNanos().isPartial());
            assertTrue(r.notes().stream().anyMatch(n -> n.startsWith("GC pause: ")
                    && n.contains("jdk.GCPhasePause")), r.notes().toString());
        }
    }

    /// A full collection inside the concurrent cycle that encloses it, no phases recorded: the full
    /// collection, first in the file, takes its own span, and the cycle the time its span leaves
    /// free, earliest first. At 1 ms, 100 us and 1 ns, on the cycle's window and on one ending 1 ns
    /// after the full collection, no bucket holds more than its length and the buckets add up to
    /// `health`'s figure for the window. Listed the other way round, the cycle takes its time first
    /// and the full collection only the free room the cycle leaves in its span.
    @Test
    void nestedCollectionsWithoutPhasesFitEveryBucketAtEveryWidth() {
        // Full collection [29, 30.467375) ms, id 10, then the enclosing cycle [20, 32) ms, id 11.
        final LongList pauses = longs(29 * MILLI, 30_467_375L, 1_467_375L, 1_467_375L, 10,
                20 * MILLI, 32 * MILLI, 10_135_042L, 10_135_042L, 11);
        assertPlacedAtEveryWidth(pauses, new LongList(0), new Interval(20 * MILLI, 32 * MILLI + 1), 11_602_417L);
        assertPlacedAtEveryWidth(pauses, new LongList(0), new Interval(29 * MILLI, 30_467_376L), 1_467_376L);
        // The cycle first in the file: the full collection gets only what the cycle leaves free.
        final LongList cycleFirst = longs(20 * MILLI, 32 * MILLI, 10_135_042L, 10_135_042L, 11,
                29 * MILLI, 30_467_375L, 1_467_375L, 1_467_375L, 10);
        assertPlacedAtEveryWidth(cycleFirst, new LongList(0), new Interval(20 * MILLI, 32 * MILLI + 1), 10_467_375L);
    }

    /// A collection whose phase pause was recorded keeps it where it was; one without phases, over the
    /// whole window, takes its 4 ms from the time left free, earliest first: 3 ms before the phase,
    /// 1 ms after it. Every bucket an estimate's span covers is marked, whether or not part of it
    /// landed there, and no other.
    @Test
    void anEstimateTakesTheTimeAPhasePauseLeavesFree() {
        // [2, 6) ms, id 1, paused [3, 5) ms by its phase; [0, 10) ms paused 4 ms, no GC id.
        final LongList pauses = longs(2 * MILLI, 6 * MILLI, 2 * MILLI, 2 * MILLI, 1,
                0, 10 * MILLI, 4 * MILLI, 4 * MILLI, Nulls.LONG_NULL);
        final LongList phases = longs(3 * MILLI, 5 * MILLI, 1);
        final long quarter = 2_500_000L;
        final long[] ends = {quarter, 2 * quarter, 3 * quarter, 4 * quarter};
        final boolean[] estimated = new boolean[4];
        assertArrayEquals(new long[] {quarter, quarter, MILLI, 0}, HealthCollector.pausedPerBucket(pauses, phases,
                new LongList(1), new Interval(0, 10 * MILLI), _ -> true, ends, estimated));
        assertArrayEquals(new boolean[] {true, true, true, true}, estimated);
        // [0, 6) ms paused 1 ms, no GC id: all of it lands in the first bucket, its span reaches the third.
        final boolean[] spanned = new boolean[4];
        assertArrayEquals(new long[] {MILLI, 0, 0, 0}, HealthCollector.pausedPerBucket(
                longs(0, 6 * MILLI, MILLI, MILLI, Nulls.LONG_NULL), new LongList(0), new LongList(1),
                new Interval(0, 10 * MILLI), _ -> true, ends, spanned));
        assertArrayEquals(new boolean[] {true, true, true, false}, spanned);
    }

    /// Cuts `window` into buckets of 1 ms, 100 us and 1 ns, the last one shorter, and checks each
    /// bucket against its length and their sum against `expectedNanos`.
    private static void assertPlacedAtEveryWidth(final LongList pauses, final LongList phases, final Interval window,
            final long expectedNanos) {
        for (final long width : new long[] {MILLI, 100_000L, 1}) {
            final int n = (int) ((window.duration() + width - 1) / width);
            final long[] ends = new long[n];
            for (int b = 0; b < n; b++) {
                ends[b] = Math.min(window.start() + (b + 1) * width, window.end());
            }
            final long[] paused = HealthCollector.pausedPerBucket(pauses, phases, new LongList(1), window, _ -> false,
                    ends, new boolean[n]);
            long sum = 0;
            int over = -1;
            long from = window.start();
            for (int b = 0; b < n; b++) {
                if (over < 0 && paused[b] > ends[b] - from) {
                    over = b;
                }
                sum += paused[b];
                from = ends[b];
            }
            assertEquals(-1, over, "bucket over its length, per " + width + " ns");
            assertEquals(expectedNanos, sum, "per " + width + " ns");
        }
    }

    private static LongList longs(final long... values) {
        final LongList out = new LongList(values.length);
        for (final long v : values) {
            out.add(v);
        }
        return out;
    }

    /// A column counted from two event types, one of them off, is marked partial and names the one
    /// that is missing: lock wait without `jdk.JavaMonitorEnter`, allocation from TLAB events without
    /// `jdk.ObjectAllocationOutsideTLAB`. The JSON document carries the same notes.
    @Test
    void aColumnMissingOneOfItsTypesIsPartialAndNamesIt() throws Exception {
        final Path file = JfrFixtures.record(dir, "timeline-half", r -> {
            r.enable("jdk.ExecutionSample").withPeriod(Duration.ofMillis(10));
            r.disable("jdk.JavaMonitorEnter");
            r.enable("jdk.ThreadPark").withThreshold(Duration.ZERO);
            r.disable("jdk.ObjectAllocationSample");
            r.enable("jdk.ObjectAllocationInNewTLAB");
            r.disable("jdk.ObjectAllocationOutsideTLAB");
        }, () -> JfrFixtures.onThread("tl-allocator", () -> {
            long sum = 0;
            for (int i = 0; i < 2_000; i++) {
                sum += new byte[64 * 1024].length;
            }
            assertTrue(sum > 0);
        }));
        final TimelineCollector c = new TimelineCollector(Glob.any(), BUCKET);
        JfrReader.read(file, c);
        final TimelineReport r = c.report();
        for (final TimelineReport.Bucket b : r.buckets()) {
            assertTrue(b.row().lockWaitNanos().isPartial(), b.toString());
            assertTrue(b.row().allocationBytes().isPartial(), b.toString());
        }
        assertTrue(r.totals().lockWaitNanos().isPartial());
        assertTrue(r.totals().allocationBytes().isPartial());
        assertTrue(r.notes().contains("Lock wait: jdk.JavaMonitorEnter not recorded where marked ~, so those "
                + "buckets leave out what it counts"), r.notes().toString());
        assertTrue(r.notes().stream().anyMatch(n -> n.startsWith("Allocation: jdk.ObjectAllocationOutsideTLAB ")),
                r.notes().toString());
        // JSON carries the notes text and HTML print.
        assertEquals(r.notes(), JsonParser.object(Json.timeline(r, "test")).get("notes"));
    }

    /// The report is there only once a recording was read.
    @Test
    void theReportNeedsARecording() {
        assertThrows(IllegalStateException.class, () -> new TimelineCollector(THREADS, BUCKET).report());
    }

    // ------------------------------------------------------------------------------ helpers

    private static TimelineReport read(final long fromNanos) throws Exception {
        return read(fromNanos, THREADS);
    }

    private static TimelineReport read(final long fromNanos, final Glob threads) throws Exception {
        final TimelineCollector c = new TimelineCollector(threads, BUCKET);
        final Window window = new Window(Window.bound(Instant.ofEpochSecond(0, fromNanos).toString()), null);
        JfrReader.read(recording, window, c);
        final TimelineReport r = c.report();
        assertEquals(fromNanos, r.buckets().getFirst().startNanos(), "buckets start at the window's start");
        return r;
    }

    /// Every bucket against the events: samples and allocation by time, waits and pauses by overlap.
    /// Allocation leaves out what `alloc` leaves out: a thread's earliest sample in the window when
    /// the thread did not start inside it, since that sample's weight is history from before.
    private static void assertMatchesEvents(final TimelineReport r) {
        final long windowStart = r.info().span().start();
        final List<RecordedEvent> history = new ArrayList<>();
        for (final RecordedEvent first : earliestPerThread("jdk.ObjectAllocationSample", windowStart)) {
            if (!startedBetween(threadName(first), windowStart, nanos(first.getStartTime()))) {
                history.add(first);
            }
        }
        for (final TimelineReport.Bucket b : r.buckets()) {
            final long from = b.startNanos();
            final long to = from + b.durationNanos();
            final String at = "bucket at +" + (from - r.buckets().getFirst().startNanos()) / MILLI + " ms";
            assertEquals(count("jdk.ExecutionSample", from, to, _ -> 1), b.row().cpuSamples().value(), at);
            assertEquals(count("jdk.ObjectAllocationSample", from, to,
                    e -> history.contains(e) ? 0 : e.getLong("weight")), b.row().allocationBytes().value(), at);
            assertEquals(overlap("jdk.JavaMonitorEnter", true, from, to), b.row().lockWaitNanos().value(), at);
            assertEquals(overlap("jdk.GCPhasePause", false, from, to), b.row().gcPauseNanos().value(), at);
        }
    }

    private static List<RecordedEvent> earliestPerThread(final String type, final long fromNanos) {
        final Map<String, RecordedEvent> earliest = new HashMap<>();
        for (final RecordedEvent e : of(type, true)) {
            if (nanos(e.getStartTime()) >= fromNanos) {
                earliest.merge(threadName(e), e, (a, b) -> a.getStartTime().isAfter(b.getStartTime()) ? b : a);
            }
        }
        return List.copyOf(earliest.values());
    }

    private static boolean startedBetween(final String thread, final long fromNanos, final long toNanos) {
        for (final RecordedEvent e : events) {
            if (e.getEventType().getName().equals("jdk.ThreadStart") && e.getThread("thread") != null
                    && thread.equals(e.getThread("thread").getJavaName())) {
                final long t = nanos(e.getStartTime());
                if (t >= fromNanos && t <= toNanos) {
                    return true;
                }
            }
        }
        return false;
    }

    private static long count(final String type, final long from, final long to,
            final ToLongFunction<RecordedEvent> amount) {
        long sum = 0;
        for (final RecordedEvent e : of(type, true)) {
            final long t = nanos(e.getStartTime());
            if (t >= from && t < to) {
                sum += amount.applyAsLong(e);
            }
        }
        return sum;
    }

    private static long overlap(final String type, final boolean selected, final long from, final long to) {
        long sum = 0;
        for (final RecordedEvent e : of(type, selected)) {
            sum += Math.max(0, Math.min(nanos(e.getEndTime()), to) - Math.max(nanos(e.getStartTime()), from));
        }
        return sum;
    }

    private static List<RecordedEvent> of(final String type, final boolean selected) {
        final List<RecordedEvent> out = new ArrayList<>();
        for (final RecordedEvent e : events) {
            if (e.getEventType().getName().equals(type) && (!selected || THREADS.test(threadName(e)))) {
                out.add(e);
            }
        }
        return out;
    }

    private static String threadName(final RecordedEvent e) {
        final RecordedThread t = e.hasField("sampledThread") ? e.getThread("sampledThread") : e.getThread();
        return t == null || t.getJavaName() == null ? "" : t.getJavaName();
    }

    private static RecordedEvent longest(final String type, final boolean selected) {
        RecordedEvent out = null;
        for (final RecordedEvent e : of(type, selected)) {
            if (out == null || e.getDuration().compareTo(out.getDuration()) > 0) {
                out = e;
            }
        }
        assertTrue(out != null && out.getDuration().toNanos() > 1_000, "a long " + type + " in the recording");
        return out;
    }

    /// The first event of the last worker, which runs well after the recording's start.
    private static RecordedEvent first(final String type) {
        RecordedEvent out = null;
        for (final RecordedEvent e : of(type, true)) {
            if (threadName(e).equals("tl-worker-2")
                    && (out == null || e.getStartTime().isBefore(out.getStartTime()))) {
                out = e;
            }
        }
        assertTrue(out != null, "a " + type + " in the recording");
        return out;
    }

    private static long mid(final RecordedEvent e) {
        return (nanos(e.getStartTime()) + nanos(e.getEndTime())) / 2;
    }

    private static long nanos(final Instant t) {
        return t.getEpochSecond() * 1_000_000_000L + t.getNano();
    }

    private static String read(final Path file) {
        try {
            return Files.readString(file);
        } catch (final IOException e) {
            return e.toString();
        }
    }

    /// Run in a JVM of its own with `-XX:+ExplicitGCInvokesConcurrent`: four G1 concurrent cycles,
    /// each followed by 150 ms of allocation, recorded to the file named by the first argument with
    /// `jdk.GCPhasePause` off.
    static final class ConcurrentCycles {
        private static volatile Object sink;

        public static void main(final String[] args) throws Exception {
            try (final Recording r = new Recording()) {
                r.enable("jdk.ActiveSetting");
                r.enable("jdk.GarbageCollection");
                r.disable("jdk.GCPhasePause");
                r.setDestination(Path.of(args[0]));
                r.start();
                final List<byte[]> live = new ArrayList<>();
                for (int round = 0; round < 4; round++) {
                    for (int i = 0; i < 20_000; i++) {
                        live.add(new byte[1024]);
                    }
                    System.gc();
                    final long until = System.nanoTime() + 150 * MILLI;
                    while (System.nanoTime() - until < 0) {
                        sink = new byte[4096];
                    }
                }
                sink = live;
                r.stop();
            }
        }
    }
}
