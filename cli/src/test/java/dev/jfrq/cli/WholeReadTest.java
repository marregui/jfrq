// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.cli;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.jfrq.core.io.IoReport;
import dev.jfrq.core.jfr.Chunks;
import dev.jfrq.core.report.JsonParser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// A whole-file read loses no event the file holds. An event's time counts from its chunk's start in ticks, while
/// the header's end is a wall-clock reading, so an event can lie outside the span the chunk headers give (on Windows
/// by milliseconds, the wall clock's resolution). The recording here has its first header's start moved into the
/// middle of the run and its last header's end moved back, the ticks moved with the start so no event's time
/// changes: a write and a park lie wholly before the start, a monitor wait and a park cross it, a park crosses the
/// end and a write and a park lie wholly after it. Every command that counts them counts them all: those that
/// cross the start for their part after it, as one that began before the recording is, and every other one whole,
/// since no event truly ends after the chunk that holds it. Each row's timeline adds up to the row's total.
class WholeReadTest {

    private static final Duration HOLD = Duration.ofMillis(400);
    private static final Duration SHORT = Duration.ofMillis(30);

    @TempDir
    static Path dir;
    static Path recording;
    static List<RecordedEvent> events;
    /// The span the moved headers give.
    static long startNanos;
    static long endNanos;

    /// What the tests' threads park on, so the parks are theirs.
    static final class Marker {
    }

    @BeforeAll
    static void record() throws Exception {
        final Path original = dir.resolve("original.jfr");
        final Path written = dir.resolve("written.bin");
        try (final Recording r = new Recording()) {
            r.enable("jdk.ActiveSetting");
            for (final String type : IoReport.TYPES) {
                r.enable(type).withThreshold(Duration.ZERO).withStackTrace();
            }
            r.enable("jdk.ThreadPark").withThreshold(Duration.ZERO).withStackTrace();
            r.enable("jdk.JavaMonitorEnter").withThreshold(Duration.ZERO).withStackTrace();
            r.setDestination(original);
            r.start();
            final Thread worker = Thread.ofPlatform().name("edge-worker").start(() -> run(written));
            assertTrue(worker.join(Duration.ofSeconds(60)), "the worker never finished");
            r.stop();
        }
        recording = dir.resolve("edges.jfr");
        Files.copy(original, recording);
        final List<RecordedEvent> before = ours(RecordingFile.readAllEvents(original));
        final RecordedEvent enter = only(before, "jdk.JavaMonitorEnter", "edge-worker", 0);
        final RecordedEvent lastHold = only(before, "jdk.ThreadPark", "edge-worker", HOLD.toNanos());
        moveEdges(recording, middle(enter), middle(lastHold));
        events = ours(RecordingFile.readAllEvents(recording));
        final List<Chunks.Header> headers = Chunks.scan(recording).headers();
        startNanos = headers.getFirst().startNanos();
        endNanos = headers.getLast().endNanos();
    }

    /// Writes, parks, waits for a monitor another thread holds, parks long, writes, parks: in that order in time.
    private static void run(final Path written) {
        final Object lock = new Object();
        final Marker marker = new Marker();
        try (final OutputStream out = new FileOutputStream(written.toFile())) {
            out.write(new byte[64]);
            LockSupport.parkNanos(marker, SHORT.toNanos());
            final CountDownLatch held = new CountDownLatch(1);
            final Thread holder = Thread.ofPlatform().name("edge-holder").start(() -> {
                synchronized (lock) {
                    held.countDown();
                    parkFor(marker, HOLD);
                }
            });
            assertTrue(held.await(60, TimeUnit.SECONDS), "the holder never took the lock");
            synchronized (lock) {
                // Waited for the holder: that wait is the monitor-enter event.
            }
            assertTrue(holder.join(Duration.ofSeconds(60)), "the holder never finished");
            parkFor(marker, HOLD);
            out.write(new byte[32]);
            LockSupport.parkNanos(marker, SHORT.toNanos());
        } catch (final IOException e) {
            throw new IllegalStateException(e);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /// Parks on `marker` for at least `time`: a park can return early, and each return is its own event.
    private static void parkFor(final Marker marker, final Duration time) {
        final long deadline = System.nanoTime() + time.toNanos();
        long left = time.toNanos();
        while (left > 0) {
            LockSupport.parkNanos(marker, left);
            left = deadline - System.nanoTime();
        }
    }

    /// Moves the first chunk's start to `startNanos`, its start ticks with it, and the last chunk's end to `endNanos`.
    private static void moveEdges(final Path file, final long startNanos, final long endNanos) throws IOException {
        final List<Chunks.Header> headers = Chunks.scan(file).headers();
        final Chunks.Header first = headers.getFirst();
        try (final FileChannel ch = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            // The header layout: start nanos at 32, duration at 40, start ticks at 48, ticks a second at 56.
            final ByteBuffer header = ByteBuffer.allocate(64);
            ch.read(header, first.offset());
            final long ticksPerSecond = header.getLong(56);
            final long movedNanos = startNanos - first.startNanos();
            final long movedTicks = Math.round(movedNanos * (ticksPerSecond / 1e9));
            header.putLong(32, startNanos);
            header.putLong(40, first.durationNanos() - movedNanos);
            header.putLong(48, header.getLong(48) + movedTicks);
            ch.write(header.rewind(), first.offset());
            final Chunks.Header last = headers.getLast();
            final long lastStart = last == first ? startNanos : last.startNanos();
            final ByteBuffer duration = ByteBuffer.allocate(8).putLong(0, endNanos - lastStart);
            ch.write(duration, last.offset() + 40);
        }
    }

    private static List<RecordedEvent> ours(final List<RecordedEvent> all) {
        return all.stream().filter(e -> e.getThread() != null && e.getThread().getJavaName() != null
                && e.getThread().getJavaName().startsWith("edge-")).toList();
    }

    /// The one event of `type` on `thread` that lasted at least `minNanos`.
    private static RecordedEvent only(final List<RecordedEvent> all, final String type, final String thread,
            final long minNanos) {
        final List<RecordedEvent> found = all.stream().filter(e -> e.getEventType().getName().equals(type)
                && e.getThread().getJavaName().equals(thread) && e.getDuration().toNanos() >= minNanos).toList();
        assertEquals(1, found.size(), type + " on " + thread + ": " + found);
        return found.getFirst();
    }

    private static long middle(final RecordedEvent e) {
        return nanos(e.getStartTime()) + e.getDuration().toNanos() / 2;
    }

    private static long nanos(final Instant t) {
        return TimeUnit.SECONDS.toNanos(t.getEpochSecond()) + t.getNano();
    }

    private static List<RecordedEvent> of(final String type) {
        return events.stream().filter(e -> e.getEventType().getName().equals(type)).toList();
    }

    /// The time of `e` a whole read counts: its part after the span's start when it crosses the start, else all of it.
    private static long countedNanos(final RecordedEvent e) {
        final long from = nanos(e.getStartTime());
        final long to = nanos(e.getEndTime());
        if (to <= startNanos) {
            return to - from;
        }
        return to - Math.max(from, startNanos);
    }

    private static long countedNanos(final List<RecordedEvent> list) {
        return list.stream().mapToLong(WholeReadTest::countedNanos).sum();
    }

    /// How many of `list` cross the span's start, so are counted for less than their time.
    private static long crossing(final List<RecordedEvent> list) {
        return list.stream().filter(e -> countedNanos(e) < e.getDuration().toNanos()).count();
    }

    private static Map<String, Object> json(final String... argv) {
        final MainTest.Run r = MainTest.run(argv);
        assertEquals(0, r.status(), r.err());
        return JsonParser.object(r.out());
    }

    /// The file is what the tests need: events wholly before the header start and across it, across the header end
    /// and wholly after it.
    @Test
    void eventsLieOutsideTheHeaders() {
        final long start = startNanos;
        final long end = endNanos;
        int whollyBefore = 0;
        int acrossStart = 0;
        int acrossEnd = 0;
        int whollyAfter = 0;
        for (final RecordedEvent e : events) {
            final long from = nanos(e.getStartTime());
            final long to = nanos(e.getEndTime());
            whollyBefore += to <= start ? 1 : 0;
            acrossStart += from < start && to > start ? 1 : 0;
            acrossEnd += from < end && to > end ? 1 : 0;
            whollyAfter += from >= end ? 1 : 0;
        }
        assertTrue(whollyBefore >= 2 && acrossStart >= 2 && acrossEnd >= 1 && whollyAfter >= 2,
                whollyBefore + " before, " + acrossStart + " across the start, " + acrossEnd + " across the end, "
                        + whollyAfter + " after");
    }

    /// `io` counts both writes, the one before the start and the one after the end, with their bytes and time.
    @Test
    void ioCountsEveryWrite() {
        final List<RecordedEvent> writes = of("jdk.FileWrite");
        assertEquals(2, writes.size(), writes.toString());
        final Map<String, Object> doc = json("io", recording.toString(), "--thread", "edge-*", "--json");
        for (final Object o : (List<?>) doc.get("kinds")) {
            final Map<?, ?> kind = (Map<?, ?>) o;
            if (kind.get("kind").equals(IoReport.Kind.FILE_WRITE.name())) {
                assertEquals(2L, kind.get("operations"), kind.toString());
                assertEquals(96L, kind.get("bytes"), kind.toString());
                assertEquals(countedNanos(writes), kind.get("totalNanos"), kind.toString());
                return;
            }
        }
        throw new AssertionError("no FILE_WRITE in " + doc);
    }

    /// `waits` counts every park: before the start, across it, across the end (whole) and after it.
    @Test
    void waitsCountsEveryPark() {
        final List<RecordedEvent> parks = of("jdk.ThreadPark");
        final Map<String, Object> doc = json("waits", recording.toString(), "--thread", "edge-*", "--json");
        assertEquals((long) parks.size(), doc.get("waits"), doc.toString());
        assertEquals(crossing(parks), doc.get("clippedWaits"), doc.toString());
        assertEquals(countedNanos(parks), doc.get("totalNanos"), doc.toString());
        final RecordedEvent acrossEnd = only(parks, "jdk.ThreadPark", "edge-worker", HOLD.toNanos());
        assertTrue(nanos(acrossEnd.getEndTime()) > endNanos, "the long park ends after the span");
        assertEquals(acrossEnd.getDuration().toNanos(), countedNanos(acrossEnd));
    }

    /// The timeline of every row of `io`, `waits` and `locks` adds up to the row's total, the time outside the span
    /// included: it sits in the bucket at that end.
    @Test
    void timelinesAddUpToTheTotals() {
        final Map<String, Object> io = json("io", recording.toString(), "--thread", "edge-*", "--json");
        final List<Map<?, ?>> rows = new ArrayList<>();
        for (final Object kind : (List<?>) io.get("kinds")) {
            rows.addAll(maps(((Map<?, ?>) kind).get("targets")));
        }
        final Map<String, Object> waits = json("waits", recording.toString(), "--thread", "edge-*", "--json");
        rows.addAll(maps(waits.get("classes")));
        final Map<String, Object> locks = json("locks", recording.toString(), "--thread", "edge-*", "--json");
        rows.addAll(maps(locks.get("locks")));
        assertTrue(rows.size() >= 3, rows.toString());
        for (final Map<?, ?> row : rows) {
            final Map<?, ?> series = (Map<?, ?>) row.get("series");
            long sum = 0;
            for (final Object v : (List<?>) series.get("values")) {
                sum += (Long) v;
            }
            assertEquals(row.get("totalNanos"), sum, row.toString());
        }
    }

    /// The `stalls` series of a thread adds up to its `stalledNanos`, the stall past the span's end included: the long
    /// park that crosses the end is a stall counted whole, and its time after the end sits in the last bucket.
    @Test
    void stallsTimelineAddsUpToTheStalledTime() {
        final Map<String, Object> doc = json("stalls", recording.toString(), "--thread", "edge-worker", "--gap", "1ms",
                "--bucket", "15ms", "--json");
        final long windowEnd = (Long) ((Map<?, ?>) doc.get("window")).get("endOffsetNanos");
        assertTrue(maps(doc.get("stalls")).stream()
                        .anyMatch(s -> (Long) s.get("offsetNanos") + (Long) s.get("durationNanos") > windowEnd),
                "no stall runs past the span's end: " + doc);
        final List<Map<?, ?>> threads = maps(doc.get("threads"));
        assertEquals(1, threads.size(), threads.toString());
        final Map<?, ?> thread = threads.getFirst();
        long sum = 0;
        for (final Object v : (List<?>) ((Map<?, ?>) thread.get("series")).get("values")) {
            sum += (Long) v;
        }
        assertEquals(thread.get("stalledNanos"), sum, thread.toString());
    }

    private static List<Map<?, ?>> maps(final Object list) {
        return ((List<?>) list).stream().<Map<?, ?>>map(o -> (Map<?, ?>) o).toList();
    }

    /// `locks` counts the monitor wait, which crosses the start, and every park.
    @Test
    void locksCountsEveryWait() {
        final List<RecordedEvent> waits = new ArrayList<>(of("jdk.JavaMonitorEnter"));
        waits.addAll(of("jdk.ThreadPark"));
        final Map<String, Object> doc = json("locks", recording.toString(), "--thread", "edge-*", "--json");
        assertEquals((long) waits.size(), doc.get("waits"), doc.toString());
        assertEquals(crossing(waits), doc.get("clippedWaits"), doc.toString());
        assertEquals(countedNanos(waits), doc.get("blockedNanos"), doc.toString());
    }
}
