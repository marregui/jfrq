// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.cli;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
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
import dev.jfrq.core.jfr.OutsideSpan;
import dev.jfrq.core.report.JsonParser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
    /// Recordings tried before the fixture gives up on one holding any park of `edge-worker`: a run takes about a
    /// second, and a recording with none has not been seen at all, so three bound the cost without hiding a cause.
    private static final int ATTEMPTS = 3;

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

    /// Records the run, again only when the recording holds no park of `edge-worker` at all (at most [#ATTEMPTS]
    /// times), then moves the start into the monitor wait and the end into the worker's longest park.
    @BeforeAll
    static void record() throws Exception {
        final Path written = dir.resolve("written.bin");
        List<RecordedEvent> before = List.of();
        Path original = null;
        for (int attempt = 1; attempt <= ATTEMPTS && holdParks(before).isEmpty(); attempt++) {
            original = dir.resolve("original-" + attempt + ".jfr");
            recordRun(original, written);
            before = ours(RecordingFile.readAllEvents(original));
        }
        final List<RecordedEvent> enters = before.stream()
                .filter(e -> e.getEventType().getName().equals("jdk.JavaMonitorEnter")
                        && e.getThread().getJavaName().equals("edge-worker"))
                .toList();
        assertEquals(1, enters.size(), "jdk.JavaMonitorEnter on edge-worker: " + enters);
        recording = dir.resolve("edges.jfr");
        Files.copy(original, recording);
        moveEdges(recording, middle(enters.getFirst()), middle(holdPark(before)));
        events = ours(RecordingFile.readAllEvents(recording));
        final List<Chunks.Header> headers = Chunks.scan(recording).headers();
        startNanos = headers.getFirst().startNanos();
        endNanos = headers.getLast().endNanos();
    }

    /// Records one run of [#run] into `original`.
    private static void recordRun(final Path original, final Path written) throws Exception {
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

    /// Parks on `marker` for at least `time`, by the clock `System.nanoTime` reads: a park can return early, and
    /// each return is its own event.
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

    private static List<RecordedEvent> workerParks(final List<RecordedEvent> all) {
        return all.stream().filter(e -> e.getEventType().getName().equals("jdk.ThreadPark")
                && e.getThread().getJavaName().equals("edge-worker")).toList();
    }

    /// `edge-worker`'s parks between the end of its monitor wait and the start of its second write: the long hold,
    /// whole or in pieces. Empty when the recording lacks the wait, the writes or such a park.
    private static List<RecordedEvent> holdParks(final List<RecordedEvent> all) {
        final List<RecordedEvent> enters = all.stream().filter(e -> e.getEventType().getName()
                .equals("jdk.JavaMonitorEnter") && e.getThread().getJavaName().equals("edge-worker")).toList();
        final List<RecordedEvent> writes = all.stream().filter(e -> e.getEventType().getName().equals("jdk.FileWrite"))
                .sorted(Comparator.comparing(RecordedEvent::getStartTime)).toList();
        if (enters.size() != 1 || writes.size() < 2) {
            return List.of();
        }
        final long fromNanos = nanos(enters.getFirst().getEndTime());
        final long toNanos = nanos(writes.get(1).getStartTime());
        return workerParks(all).stream()
                .filter(p -> nanos(p.getStartTime()) >= fromNanos && nanos(p.getEndTime()) <= toNanos).toList();
    }

    /// The longest of the [#holdParks], the one the span's end is moved into: the long hold, or its longest piece.
    /// No park is required to last `HOLD`, since a park that returns early leaves the hold in pieces and the
    /// duration JFR writes is its own clock's, which can read less than the time the park waited.
    private static RecordedEvent holdPark(final List<RecordedEvent> all) {
        final List<RecordedEvent> parks = holdParks(all);
        assertFalse(parks.isEmpty(), "no jdk.ThreadPark on edge-worker between its monitor wait and its second write"
                + " [attempts=" + ATTEMPTS + "]; " + workerParksListed(all));
        return parks.stream().max(Comparator.comparing(RecordedEvent::getDuration)).orElseThrow();
    }

    /// Every park of `edge-worker` in the file, start and duration, for the messages of the checks that rest on
    /// which park the end was moved into.
    private static String workerParksListed(final List<RecordedEvent> all) {
        final StringBuilder listed = new StringBuilder("edge-worker parks:");
        for (final RecordedEvent p : workerParks(all)) {
            listed.append(" [start=").append(p.getStartTime()).append(", duration=").append(p.getDuration())
                    .append(']');
        }
        return listed.toString();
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
                        + whollyAfter + " after; " + workerParksListed(events));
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
        final RecordedEvent acrossEnd = holdPark(events);
        assertTrue(nanos(acrossEnd.getEndTime()) > endNanos,
                "the hold park ends after the span; " + workerParksListed(events));
        assertEquals(acrossEnd.getDuration().toNanos(), countedNanos(acrossEnd), workerParksListed(events));
    }

    /// A park crossing the complete chunk's stated end still counts when the next chunk ends early.
    @Test
    void waitsKeepsAReadableStraddleBeforeAnIncompleteChunk() throws IOException {
        final Path damaged = dir.resolve("edges-with-cut-tail.jfr");
        Files.copy(recording, damaged);
        final long cutOffset = Files.size(damaged);
        // A JFR 2.x chunk header is 68 bytes. Keep the second header and cut its entire body.
        final int headerBytes = 68;
        try (final InputStream in = Files.newInputStream(recording);
             final OutputStream out = Files.newOutputStream(damaged, StandardOpenOption.APPEND)) {
            final byte[] header = in.readNBytes(headerBytes);
            assertEquals(headerBytes, header.length);
            out.write(header);
        }

        final RecordedEvent park = holdPark(events);
        assertTrue(nanos(park.getStartTime()) < endNanos && nanos(park.getEndTime()) > endNanos,
                workerParksListed(events));

        final Map<String, Object> doc = json("waits", damaged.toString(), "--thread", "edge-worker", "--json");
        final List<RecordedEvent> parks = workerParks(events);
        assertEquals((long) parks.size(), doc.get("waits"), doc.toString());
        assertEquals(countedNanos(parks), doc.get("totalNanos"), doc.toString());
        final Map<?, ?> outside = (Map<?, ?>) doc.get("outsideSpan");
        assertEquals(parks.stream().mapToLong(p -> Math.max(0,
                nanos(p.getEndTime()) - Math.max(endNanos, nanos(p.getStartTime())))).sum(),
                outside.get("pastEndNanos"), outside.toString());

        final Map<?, ?> span = (Map<?, ?>) doc.get("recording");
        assertEquals(Instant.ofEpochSecond(0, startNanos).toString(), span.get("start"), span.toString());
        assertEquals(Instant.ofEpochSecond(0, endNanos).toString(), span.get("end"), span.toString());
        final List<?> warnings = (List<?>) span.get("warnings");
        assertTrue(warnings.stream().anyMatch(w -> w.toString().startsWith(
                "the file is truncated: it ends inside the chunk at byte " + cutOffset + ",")),
                warnings.toString());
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

    /// The four reads of the outside-span tests: both bounds at the span's edges, one of them, none.
    private static final List<List<String>> READS = List.of(
            List.of("--from", "+0s", "--to", "-0s"),
            List.of("--from", "+0s"),
            List.of("--to", "-0s"),
            List.of());

    /// The events each command reports, by type.
    private static List<RecordedEvent> reported(final String command) {
        final List<RecordedEvent> out = new ArrayList<>();
        final List<String> types = switch (command) {
            case "io" -> IoReport.TYPES;
            case "waits" -> List.of("jdk.ThreadPark", "jdk.JavaMonitorWait");
            case "locks" -> List.of("jdk.JavaMonitorEnter", "jdk.ThreadPark");
            default -> throw new IllegalArgumentException(command);
        };
        for (final String type : types) {
            out.addAll(of(type));
        }
        return out;
    }

    /// What a whole read counts outside the span, as `[before, beforeNanos, after, afterNanos]`: an event wholly
    /// before the start lies all of its time before it; one that crosses the start is cut there, so none of it does;
    /// one that ends past the end extends its time past it, all of it when it starts there.
    private static long[] expectedOutside(final List<RecordedEvent> list) {
        final long[] out = new long[4];
        for (final RecordedEvent e : list) {
            final long to = nanos(e.getEndTime());
            final long start = nanos(e.getStartTime());
            final long from = to <= startNanos ? start : Math.max(start, startNanos);
            if (from < startNanos) {
                out[0]++;
                out[1] += Math.min(to, startNanos) - from;
            }
            if (to > endNanos) {
                out[2]++;
                out[3] += to - Math.max(from, endNanos);
            }
        }
        return out;
    }

    /// What the stalls a whole read reports hold outside the span, from the stalls themselves, as `expectedOutside`.
    private static long[] stallsOutside(final Map<String, Object> doc) {
        final Map<?, ?> window = (Map<?, ?>) doc.get("window");
        final long start = (Long) window.get("startOffsetNanos");
        final long end = (Long) window.get("endOffsetNanos");
        final long[] out = new long[4];
        for (final Map<?, ?> s : maps(doc.get("stalls"))) {
            final long from = (Long) s.get("offsetNanos");
            final long to = from + (Long) s.get("durationNanos");
            if (from < start) {
                out[0]++;
                out[1] += Math.min(to, start) - from;
            }
            if (to > end) {
                out[2]++;
                out[3] += to - Math.max(from, end);
            }
        }
        return out;
    }

    private static List<String> argv(final String command, final List<String> read, final boolean asJson) {
        final List<String> argv = new ArrayList<>(List.of(command, recording.toString()));
        if (command.equals("stalls")) {
            argv.addAll(List.of("--thread", "edge-worker", "--gap", "1ms", "--bucket", "15ms", "--top", "1000"));
        } else {
            argv.addAll(List.of("--thread", "edge-*"));
        }
        argv.addAll(read);
        if (asJson) {
            argv.add("--json");
        }
        return argv;
    }

    private static long[] outsideSpan(final Map<String, Object> doc) {
        final Map<?, ?> o = (Map<?, ?>) doc.get("outsideSpan");
        assertTrue(o != null, "no outsideSpan in " + doc);
        return new long[] {(Long) o.get("beforeStart"), (Long) o.get("beforeStartNanos"), (Long) o.get("pastEnd"),
                (Long) o.get("pastEndNanos")};
    }

    /// Each of `io`, `waits`, `locks` and `stalls` over the four reads: only the read with neither `--from` nor `--to`
    /// counts events outside the span, says so in one note with their count and time at each edge, and puts the same
    /// numbers in `outsideSpan` and the HTML page; a read with either bound, even one equal to the span, is a window,
    /// cuts every event to it, prints no note and has zeros there. Every command reports some event past the end, and
    /// all but `stalls` one before the start.
    @Test
    void theOutsideNoteIsOnlyOnTheWholeRead() throws IOException {
        final Map<String, String> nouns = Map.of("io", "operation", "waits", "wait", "locks", "wait",
                "stalls", "stall");
        for (final String command : List.of("io", "waits", "locks", "stalls")) {
            for (final List<String> read : READS) {
                final String what = command + " " + read;
                final Map<String, Object> doc = json(argv(command, read, true).toArray(String[]::new));
                final MainTest.Run text = MainTest.run(argv(command, read, false).toArray(String[]::new));
                assertEquals(0, text.status(), text.err());
                final String flat = text.out().replaceAll("\\s+", " ");
                final long[] got = outsideSpan(doc);
                if (!read.isEmpty()) {
                    assertEquals(List.of(0L, 0L, 0L, 0L), List.of(got[0], got[1], got[2], got[3]), what);
                    assertTrue(!flat.contains("the file states; that time is counted"), what + ": " + text.out());
                    continue;
                }
                final long[] want = command.equals("stalls") ? stallsOutside(doc) : expectedOutside(reported(command));
                assertEquals(List.of(want[0], want[1], want[2], want[3]), List.of(got[0], got[1], got[2], got[3]),
                        what);
                assertTrue(want[2] >= 1 && (command.equals("stalls") || want[0] >= 1), what + ": " + doc);
                final String note = new OutsideSpan(got[0], got[1], got[2], got[3]).note(nouns.get(command));
                assertTrue(flat.contains(note), what + ": no '" + note + "' in\n" + text.out());
                final Path html = dir.resolve(command + ".html");
                final List<String> withHtml = argv(command, read, false);
                withHtml.addAll(List.of("--html", html.toString()));
                assertEquals(0, MainTest.run(withHtml.toArray(String[]::new)).status(), what);
                assertTrue(Files.readString(html).replaceAll("\\s+", " ").contains(note), what + ": no note in HTML");
            }
        }
    }

    /// `--from +0s --to -0s` resolves to the span the headers state, and is still a window: `waits` leaves out the
    /// parks wholly outside it and cuts the one across the end at the end, where the whole read counts them.
    @Test
    void aWindowAsLongAsTheSpanClipsAtBothEdges() {
        final List<RecordedEvent> parks = of("jdk.ThreadPark");
        long inside = 0;
        long insideNanos = 0;
        for (final RecordedEvent e : parks) {
            final long from = Math.max(nanos(e.getStartTime()), startNanos);
            final long to = Math.min(nanos(e.getEndTime()), endNanos);
            if (to > from) {
                inside++;
                insideNanos += to - from;
            }
        }
        assertTrue(inside < parks.size(), "every park lies inside the span");
        final Map<String, Object> doc = json("waits", recording.toString(), "--thread", "edge-*", "--from", "+0s",
                "--to", "-0s", "--json");
        assertEquals(inside, doc.get("waits"), doc.toString());
        assertEquals(insideNanos, doc.get("totalNanos"), doc.toString());
    }
}
