// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.jfr;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import jdk.jfr.Event;
import jdk.jfr.Name;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.jfrq.core.model.Interval;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// `--from`/`--to` as the reader applies them, against an oracle that reads the same file with
/// `RecordingFile` and applies the contract by itself: `[from, to)`, a duration event in when it
/// overlaps, a point event in at `from` and out at `to`, and the recording's settings read
/// whatever the window.
class WindowTest {

    @TempDir
    static Path dir;
    static Path recording;

    /// A point event: committed without begin and end, so it has no duration.
    @Name("jfrq.test.Mark")
    static final class Mark extends Event {
    }

    /// Twelve marks, each followed by a 40 ms sleep, on one thread.
    @BeforeAll
    static void record() throws Exception {
        recording = JfrFixtures.record(dir, "window", r -> {
            r.enable("jdk.ThreadSleep").withThreshold(Duration.ZERO);
            r.enable("jfrq.test.Mark");
        }, () -> JfrFixtures.onThread("sleeper", () -> {
            // Sleeps of 40 ms with a mark between each: the window's edges fall inside sleeps
            // and on marks, so both kinds meet both edges.
            for (int i = 0; i < 12; i++) {
                new Mark().commit();
                JfrFixtures.sleep(40);
            }
        }));
    }

    /// The events of `type` in the file, by the reader's rule written out independently.
    static List<Long> oracle(final String type, final long fromNanos, final long toNanos) throws Exception {
        final List<Long> starts = new ArrayList<>();
        for (final RecordedEvent e : RecordingFile.readAllEvents(recording)) {
            if (!e.getEventType().getName().equals(type)) {
                continue;
            }
            final long startNanos = Events.startNanos(e);
            final long endNanos = Events.endNanos(e);
            final boolean point = startNanos == endNanos;
            if (point ? startNanos >= fromNanos && startNanos < toNanos
                    : startNanos < toNanos && endNanos > fromNanos) {
                starts.add(startNanos);
            }
        }
        starts.sort(null);
        return starts;
    }

    /// The start times of every event of `type` the reader delivers for `window`.
    static List<Long> delivered(final Window window, final String type) throws Exception {
        final List<Long> starts = new ArrayList<>();
        JfrReader.read(recording, window, new JfrReader.Sink() {
            @Override
            public Set<String> eventTypes() {
                return Set.of(type);
            }

            @Override
            public void accept(final RecordedEvent event) {
                starts.add(Events.startNanos(event));
            }
        });
        starts.sort(null);
        return starts;
    }

    /// Every event of `type` the sleeper thread recorded, in start order: other threads of the
    /// test JVM sleep too, and their sleeps would shift the indexes the tests pick edges by.
    static List<RecordedEvent> all(final String type) throws Exception {
        final List<RecordedEvent> events = new ArrayList<>();
        for (final RecordedEvent e : RecordingFile.readAllEvents(recording)) {
            if (e.getEventType().getName().equals(type) && e.getThread() != null
                    && "sleeper".equals(e.getThread().getJavaName())) {
                events.add(e);
            }
        }
        events.sort((a, b) -> a.getStartTime().compareTo(b.getStartTime()));
        return events;
    }

    /// Edges inside a sleep at each end: the two straddling sleeps are in, the reader delivers
    /// what the oracle selects, and the sleeper's sleeps past either edge are out.
    @Test
    void anEventThatStraddlesAnEdgeIsInAndNothingOutsideIs() throws Exception {
        final List<RecordedEvent> sleeps = all("jdk.ThreadSleep");
        assertTrue(sleeps.size() >= 10, "sleeps recorded: " + sleeps.size());
        final long fromNanos = midpoint(sleeps.get(3));
        final long toNanos = midpoint(sleeps.get(8));
        final Window w = new Window(Window.bound(Instant.ofEpochSecond(0, fromNanos).toString()),
                Window.bound(Instant.ofEpochSecond(0, toNanos).toString()));
        final List<Long> expected = oracle("jdk.ThreadSleep", fromNanos, toNanos);
        for (int i = 0; i < sleeps.size(); i++) {
            final long startNanos = Events.startNanos(sleeps.get(i));
            assertEquals(i >= 3 && i <= 8, expected.contains(startNanos), "sleep " + i);
        }
        assertEquals(expected, delivered(w, "jdk.ThreadSleep"));
        assertEquals(oracle("jfrq.test.Mark", fromNanos, toNanos), delivered(w, "jfrq.test.Mark"));
    }

    /// Edges on marks: the mark at `from` is in, the one at `to` is out.
    @Test
    void aPointEventIsInAtFromAndOutAtTo() throws Exception {
        final List<RecordedEvent> marks = all("jfrq.test.Mark");
        final long fromNanos = Events.startNanos(marks.get(2));
        final long toNanos = Events.startNanos(marks.get(7));
        final Window w = new Window(Window.bound(Instant.ofEpochSecond(0, fromNanos).toString()),
                Window.bound(Instant.ofEpochSecond(0, toNanos).toString()));
        final List<Long> got = delivered(w, "jfrq.test.Mark");
        assertEquals(oracle("jfrq.test.Mark", fromNanos, toNanos), got);
        assertEquals(fromNanos, got.getFirst());
        assertFalse(got.contains(toNanos));
        assertEquals(5, got.size());
    }

    /// The analyses' span is the window, the file's span is kept, and the settings the chunk
    /// carries at its start are read although the window starts after it. The window starts
    /// after the sleeper's third sleep ends, wherever a slow machine put it, so it holds fewer
    /// sleeps than the file.
    @Test
    void theSpanIsTheWindowAndTheSettingsAreStillRead() throws Exception {
        final RecordingInfo whole = JfrReader.read(recording);
        final long fromMillis = Math.ceilDiv(Events.endNanos(all("jdk.ThreadSleep").get(2)) - whole.startNanos(),
                1_000_000L) + 1;
        final Window w = new Window(Window.bound("+" + fromMillis + "ms"), Window.bound("-100ms"));
        final RecordingInfo part = JfrReader.read(recording, w);
        assertEquals(whole.span(), part.fileSpan());
        assertEquals(new Interval(whole.startNanos() + fromMillis * 1_000_000L, whole.endNanos() - 100_000_000L),
                part.span());
        assertTrue(part.isWindowed());
        assertFalse(whole.isWindowed());
        assertTrue(part.hasSettings(), "jdk.ActiveSetting is read whatever the window");
        assertEquals(whole.threshold("jdk.ThreadSleep"), part.threshold("jdk.ThreadSleep"));
        assertTrue(part.count("jdk.ThreadSleep") < whole.count("jdk.ThreadSleep"));
    }

    /// Each form of a bound, and the windows no file can take.
    @Test
    void boundsParseInEveryFormAndBadOnesSayWhy() {
        final Interval file = new Interval(Events.nanos(Instant.parse("2026-09-22T15:14:38Z")),
                Events.nanos(Instant.parse("2026-09-22T15:17:00Z")));
        final long fileStartNanos = file.start();
        assertEquals(new Interval(fileStartNanos + 30_000_000_000L, file.end() - 60_000_000_000L),
                new Window(Window.bound("+30s"), Window.bound("-1m")).resolve(file, "f"));
        assertEquals(new Interval(Events.nanos(Instant.parse("2026-09-22T15:15:00Z")), file.end()),
                new Window(Window.bound("15:15"), null).resolve(file, "f"));
        assertEquals(new Interval(fileStartNanos, Events.nanos(Instant.parse("2026-09-22T15:16:00.5Z"))),
                new Window(null, Window.bound("2026-09-22T15:16:00.500Z")).resolve(file, "f"));
        // A window wider than the file is clipped to it.
        assertEquals(file, new Window(Window.bound("15:00"), Window.bound("16:00")).resolve(file, "f"));
        assertThrows(IllegalArgumentException.class, () -> Window.bound("+30"));
        assertThrows(IllegalArgumentException.class, () -> Window.bound("+infinity"));
        assertThrows(IllegalArgumentException.class, () -> Window.bound("yesterday"));
        assertThrows(Window.Outside.class,
                () -> new Window(Window.bound("+2m"), Window.bound("+1m")).resolve(file, "f"));
        assertThrows(Window.Outside.class, () -> new Window(Window.bound("16:00"), null).resolve(file, "f"));
        assertThrows(Window.Outside.class, () -> new Window(null, Window.bound("15:00")).resolve(file, "f"));
    }

    /// A window that holds nothing of any file is known before any file: two offsets from one end
    /// out of order, two instants out of order, a `--to` at the start or a `--from` at the end, an
    /// instant past the nanosecond range on the far side; a mixed pair, two times of day and other
    /// lone bounds are known only on a file.
    @Test
    void aWindowThatMissesEveryFileIsKnownWithoutOne() {
        assertTrue(new Window(Window.bound("+2s"), Window.bound("+1s")).missesEveryFile());
        assertTrue(new Window(Window.bound("-1s"), Window.bound("-2s")).missesEveryFile());
        assertTrue(new Window(Window.bound("2026-09-22T15:16:00Z"), Window.bound("2026-09-22T15:15:00Z"))
                .missesEveryFile());
        assertTrue(new Window(null, Window.bound("+0s")).missesEveryFile());
        assertTrue(new Window(Window.bound("-0s"), null).missesEveryFile());
        assertTrue(new Window(null, Window.bound("1600-01-01T00:00:00Z")).missesEveryFile());
        assertTrue(new Window(Window.bound("2300-01-01T00:00:00Z"), Window.bound("2400-01-01T00:00:00Z"))
                .missesEveryFile());
        assertFalse(new Window(Window.bound("+1s"), Window.bound("+2s")).missesEveryFile());
        assertFalse(new Window(Window.bound("-2s"), Window.bound("-1s")).missesEveryFile());
        assertFalse(new Window(Window.bound("+2s"), Window.bound("-1s")).missesEveryFile());
        assertFalse(new Window(Window.bound("23:55"), Window.bound("00:05")).missesEveryFile());
        assertFalse(new Window(Window.bound("+2s"), null).missesEveryFile());
        assertFalse(new Window(Window.bound("+0s"), null).missesEveryFile());
        assertFalse(new Window(null, Window.bound("-0s")).missesEveryFile());
        assertFalse(new Window(Window.bound("1600-01-01T00:00:00Z"), null).missesEveryFile());
        assertFalse(new Window(null, Window.bound("2400-01-01T00:00:00Z")).missesEveryFile());
    }

    /// A bound past what a `long` of nanoseconds holds (before 1677, after 2262, or an offset of
    /// centuries) clips or misses the file as the instant it names would, instead of wrapping
    /// around into its opposite.
    @Test
    void aBoundPastTheNanosecondRangeClipsOrMissesAsItsInstantWould() {
        final Interval file = new Interval(Events.nanos(Instant.parse("2026-09-22T15:14:38Z")),
                Events.nanos(Instant.parse("2026-09-22T15:17:00Z")));
        assertThrows(Window.Outside.class,
                () -> new Window(Window.bound("2300-01-01T00:00:00Z"), null).resolve(file, "f"));
        assertThrows(Window.Outside.class,
                () -> new Window(null, Window.bound("1600-01-01T00:00:00Z")).resolve(file, "f"));
        assertThrows(Window.Outside.class, () -> new Window(Window.bound("+100000d"), null).resolve(file, "f"));
        assertEquals(file, new Window(null, Window.bound("+100000d")).resolve(file, "f"));
        assertEquals(file, new Window(Window.bound("1600-01-01T00:00:00Z"), null).resolve(file, "f"));
        assertEquals(file, new Window(Window.bound("-100000d"), null).resolve(file, "f"));
        // Two bounds held at the same limit miss the file; they are not out of order.
        assertThrows(Window.Outside.class, () -> new Window(Window.bound("2300-01-01T00:00:00Z"),
                Window.bound("2400-01-01T00:00:00Z")).resolve(file, "f"));
    }

    /// A time of day is taken on the UTC day of the file it falls inside, so a recording that
    /// crosses midnight takes an early time on its second day; one that falls on two days of a
    /// long recording is refused rather than guessed.
    @Test
    void aTimeOfDayFallsOnTheDayOfTheFileItIsInside() {
        final Interval crossing = new Interval(Events.nanos(Instant.parse("2026-09-22T23:50:00Z")),
                Events.nanos(Instant.parse("2026-09-23T00:20:00Z")));
        assertEquals(new Interval(Events.nanos(Instant.parse("2026-09-23T00:05:00Z")), crossing.end()),
                new Window(Window.bound("00:05"), null).resolve(crossing, "f"));
        assertEquals(new Interval(Events.nanos(Instant.parse("2026-09-22T23:55:00Z")),
                        Events.nanos(Instant.parse("2026-09-23T00:10:00Z"))),
                new Window(Window.bound("23:55"), Window.bound("00:10")).resolve(crossing, "f"));
        final Interval long30h = new Interval(Events.nanos(Instant.parse("2026-09-22T06:00:00Z")),
                Events.nanos(Instant.parse("2026-09-23T12:00:00Z")));
        assertThrows(Window.Outside.class, () -> new Window(Window.bound("08:00"), null).resolve(long30h, "f"));
        assertEquals(Events.nanos(Instant.parse("2026-09-22T20:00:00Z")),
                new Window(Window.bound("20:00"), null).resolve(long30h, "f").start());
        // Just after the end of a crossing recording: after the file, not on its first day.
        assertThrows(Window.Outside.class, () -> new Window(Window.bound("00:30"), null).resolve(crossing, "f"));
        assertEquals(crossing, new Window(null, Window.bound("00:30")).resolve(crossing, "f"));
        assertEquals(crossing, new Window(null, Window.bound("00:20")).resolve(crossing, "f"));
        // A recording of exactly a day takes its start time on its first day: the end is not in it.
        final Interval day = new Interval(Events.nanos(Instant.parse("2026-09-22T06:00:00Z")),
                Events.nanos(Instant.parse("2026-09-23T06:00:00Z")));
        assertEquals(day, new Window(Window.bound("06:00"), null).resolve(day, "f"));
    }

    /// Halfway through `e`: an edge there makes it straddle.
    static long midpoint(final RecordedEvent e) {
        return (Events.startNanos(e) + Events.endNanos(e)) / 2;
    }
}
