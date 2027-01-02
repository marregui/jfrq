// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.jfr;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import jdk.jfr.Event;
import jdk.jfr.Name;
import jdk.jfr.Timespan;
import jdk.jfr.consumer.RecordedEvent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.jfrq.core.coll.Nulls;
import dev.jfrq.core.model.Interner;
import dev.jfrq.core.model.Interval;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The rules of `CONTRACT.md` at their edges, and two literal models of it that random input is held against. Chunks
/// are built byte by byte here: a header, a metadata event and a few constant pools, and no other event.
class JfrContractTest {

    private static final String TYPE = "jdk.ExecutionSample";
    private static final String SLEEP = "jdk.ThreadSleep";
    private static final int HEADER = 68;
    private static final int SIZE_AT = 8;
    private static final int POOL_AT = 16;
    private static final int METADATA_AT = 24;
    private static final int DURATION_AT = 40;
    private static final int STATE_AT = 64;
    /// The size of the metadata event [#chunk] writes.
    private static final int METADATA_SIZE = 16;

    @TempDir
    Path dir;

    // ---- chunks

    /// Random files of whole, cut, damaged, unfinished and foreign stretches are read as the model below reads them,
    /// and headers and damage tile the file (R1 to R10).
    @Test
    void scansAgreeWithTheLiteralModel() throws Exception {
        final long seed = seed();
        final Random random = new Random(seed);
        int refused = 0;
        int mixed = 0;
        for (int round = 0; round < 4_000; round++) {
            final byte[] bytes = randomFile(random);
            final String where = "seed " + seed + ", round " + round;
            final Path file = write(bytes);
            final Chunks expected = new ScanModel(bytes).scan();
            if (expected == null) {
                assertThrows(IOException.class, () -> Chunks.scan(file), where);
                refused++;
                continue;
            }
            final Chunks actual = Chunks.scan(file);
            assertEquals(expected, actual, where);
            if (!actual.headers().isEmpty() && !actual.damaged().isEmpty()) {
                mixed++;
            }
        }
        assertTrue(refused > 20 && mixed > 400, "the files cover little: " + refused + " refused, " + mixed + " mixed");
    }

    /// Version 3 refuses the file at its start and behind a whole chunk; inside damage it is passed over (R3).
    @Test
    void anotherVersionRefusesTheFileUnlessItLiesInDamage() throws Exception {
        final byte[] whole = chunk(100, 50, 2, true);
        final byte[] newer = whole.clone();
        newer[5] = 3;
        assertThrows(IOException.class, () -> Chunks.scan(write(newer)));
        final String text = assertThrows(IOException.class, () -> Chunks.scan(write(join(whole, newer)))).getMessage();
        assertTrue(text.contains("version 3.1 in "), text);
        final Chunks chunks = Chunks.scan(write(join(whole, new byte[3], newer, whole)));
        assertEquals(2, chunks.count());
        assertEquals(List.of(new Chunks.Damage(whole.length, 3 + newer.length, Nulls.LONG_NULL, 0)), chunks.damaged());
    }

    /// A state, a size of 0 or a duration of 0 each leaves a chunk unfinished, and nothing behind it is read (R4).
    @Test
    void anUnfinishedChunkEndsTheScan() throws Exception {
        final byte[] whole = chunk(100, 50, 1, true);
        for (final byte[] open : List.of(state(whole, 255), put(whole, SIZE_AT, 0), put(whole, DURATION_AT, 0))) {
            final Chunks chunks = Chunks.scan(write(join(whole, open, new byte[100], whole)));
            assertEquals(2, chunks.count());
            assertEquals(1, chunks.complete());
            assertTrue(chunks.isInProgress());
            assertEquals(List.of(), chunks.damaged());
        }
        assertEquals(255, Chunks.scan(write(state(whole, 255))).headers().getFirst().fileState());
    }

    /// The metadata event starts at 68 or later, is of type 0, and ends at the chunk's end at the latest (R5).
    @Test
    void theMetadataMustLieInsideItsChunk() throws Exception {
        for (final boolean compressed : List.of(true, false)) {
            final byte[] whole = chunk(100, 50, 1, compressed);
            assertTrue(isWhole(whole));
            assertFalse(isWhole(put(whole, METADATA_AT, HEADER - 1)));
            assertFalse(isWhole(put(whole, METADATA_AT, whole.length)));
            assertFalse(isWhole(put(whole, METADATA_AT, Long.MAX_VALUE)));
            assertFalse(isWhole(put(whole, METADATA_AT, -1)));
            // The pool is no metadata, and the metadata is no pool.
            assertFalse(isWhole(put(whole, METADATA_AT, HEADER + METADATA_SIZE)));
            assertFalse(isWhole(put(whole, POOL_AT, HEADER)));
            final int sizeByte = compressed ? HEADER : HEADER + 3;
            final byte[] toTheEnd = whole.clone();
            toTheEnd[sizeByte] = (byte) (whole.length - HEADER);
            assertTrue(isWhole(toTheEnd));
            toTheEnd[sizeByte]++;
            assertFalse(isWhole(toTheEnd));
            toTheEnd[sizeByte] = 0;
            assertFalse(isWhole(toTheEnd));
        }
        final byte[] whole = chunk(100, 50, 1, true);
        assertFalse(isWhole(put(whole, SIZE_AT, whole.length + 1)));
        assertFalse(isWhole(put(whole, SIZE_AT, HEADER - 1)));
        assertFalse(isWhole(put(whole, SIZE_AT, -1)));
    }

    /// A delta that loops, leads before the events, forward, or to no pool breaks the chain; so does a pool that runs
    /// into the next one (R6).
    @Test
    void aBrokenPoolChainIsDamage() throws Exception {
        final byte[] two = chunk(100, 50, 2, false);
        assertTrue(isWhole(two));
        final int last = (int) ByteBuffer.wrap(two).getLong(POOL_AT);
        final int deltaAt = last + 32;
        final long delta = ByteBuffer.wrap(two).getLong(deltaAt);
        assertTrue(delta < 0);
        for (final long wrong : new long[] {delta - 1, delta + 1, -last, 1, -1, Long.MIN_VALUE, Long.MAX_VALUE}) {
            assertFalse(isWhole(put(two, deltaAt, wrong)), "delta " + wrong);
        }
        assertTrue(isWhole(put(two, deltaAt, 0)), "a chain may start anywhere");
        final int first = (int) (last + delta);
        assertTrue(isWhole(put(two, first, last - first)));
        assertFalse(isWhole(put(two, first, last - first + 1)));
        assertTrue(isWhole(put(two, first, 7)));
        assertFalse(isWhole(put(two, first, 6)));
    }

    /// A duration below 0, or an end past the largest `long`, is damage that declares no time, and a read of such a
    /// file is refused as one without a chunk (R5, R10, R21).
    @Test
    void aHeaderWithAnImpossibleSpanIsDamage() throws Exception {
        final byte[] whole = chunk(100, 50, 1, true);
        for (final long duration : new long[] {-1, Long.MIN_VALUE, Long.MAX_VALUE, Long.MAX_VALUE - 99}) {
            final byte[] wrong = put(whole, DURATION_AT, duration);
            final Chunks chunks = Chunks.scan(write(join(whole, wrong, whole)));
            assertEquals(2, chunks.count());
            assertEquals(List.of(new Chunks.Damage(whole.length, whole.length, Nulls.LONG_NULL, 0)), chunks.damaged());
            assertFalse(chunks.damaged().getFirst().hasHeader());
            assertEquals("recording holds no complete chunk: bytes 0 to " + whole.length + " are not a Flight Recorder"
                    + " chunk and were skipped",
                    assertThrows(IOException.class, () -> JfrReader.read(write(wrong))).getMessage());
        }
        assertTrue(isWhole(put(whole, DURATION_AT, Long.MAX_VALUE - 100)));
    }

    /// An unfinished chunk behind damage does not end the scan: it is damage too, up to the next whole chunk (R8).
    @Test
    void anUnfinishedChunkBehindDamageIsPartOfIt() throws Exception {
        final byte[] whole = chunk(100, 50, 1, true);
        final byte[] open = state(whole, 1);
        final Chunks chunks = Chunks.scan(write(join(whole, new byte[9], open, whole)));
        assertEquals(2, chunks.complete());
        assertFalse(chunks.isInProgress());
        assertEquals(List.of(new Chunks.Damage(whole.length, 9 + open.length, Nulls.LONG_NULL, 0)), chunks.damaged());
    }

    /// 67 bytes of a chunk are damage without a header; 68 are a header whose chunk was cut, and keep its time (R9,
    /// R10).
    @Test
    void sixtySevenBytesAreNeverAHeader() throws Exception {
        final byte[] whole = chunk(100, 50, 1, true);
        assertEquals(List.of(new Chunks.Damage(whole.length, 67, Nulls.LONG_NULL, 0)),
                Chunks.scan(write(join(whole, Arrays.copyOf(whole, 67)))).damaged());
        assertEquals(List.of(new Chunks.Damage(whole.length, 68, 100, 50)),
                Chunks.scan(write(join(whole, Arrays.copyOf(whole, 68)))).damaged());
        assertThrows(IOException.class, () -> Chunks.scan(write(Arrays.copyOf(whole, 67))));
    }

    /// A file that lost its end after its length was taken is an `IOException`, wherever the scan stands when it
    /// notices; bytes past the length taken are not looked at (R11).
    @Test
    void aFileThatShrinksUnderTheScanIsAnIoException() throws Exception {
        final byte[] whole = chunk(100, 50, 2, true);
        for (int kept = 0; kept < 2 * whole.length; kept++) {
            final Path file = write(Arrays.copyOf(join(whole, whole), kept));
            try (final FileChannel ch = FileChannel.open(file)) {
                final String text = assertThrows(IOException.class, () -> Chunks.scan(file, ch, 2L * whole.length),
                        "kept " + kept).getMessage();
                assertEquals(file + " became shorter while it was read", text);
            }
        }
        final Path grown = write(join(whole, whole));
        try (final FileChannel ch = FileChannel.open(grown)) {
            assertEquals(1, Chunks.scan(grown, ch, whole.length).count());
        }
    }

    /// Counts, flags, and the span over every header, in any order of time (R12, R13).
    @Test
    void theViewsOfAScan() throws Exception {
        final byte[] late = chunk(500, 50, 1, true);
        final byte[] early = chunk(100, 50, 1, true);
        final Chunks plain = Chunks.scan(write(join(late, early)));
        assertEquals(List.of(100L, 550L), List.of(plain.startNanos(), plain.endNanos()));
        assertTrue(plain.readableInPlace());
        assertFalse(plain.isTruncated());
        final Chunks tail = Chunks.scan(write(join(late, new byte[5])));
        assertTrue(tail.readableInPlace());
        assertTrue(tail.isTruncated());
        final Chunks between = Chunks.scan(write(join(late, new byte[5], state(early, 1))));
        assertEquals(1, between.count(), "the unfinished chunk is part of the damage");
        assertFalse(Chunks.scan(write(join(late, new byte[5], early))).readableInPlace());
        final Chunks open = Chunks.scan(write(join(early, state(late, 1))));
        assertEquals(550, open.endNanos());
        assertEquals(List.of(2, 1), List.of(open.count(), open.complete()));
        final Chunks none = new Chunks(List.of(), List.of(new Chunks.Damage(0, 68, 1, 1)));
        assertEquals(List.of(0L, 0L), List.of(none.startNanos(), none.endNanos()));
        assertTrue(none.readableInPlace());
        assertFalse(none.isInProgress());
    }

    /// The copy is the finished chunks and nothing else, over a longer target; a chunk that is gone is an error (R14).
    @Test
    void aCopyHoldsTheFinishedChunksAlone() throws Exception {
        final byte[] a = chunk(100, 50, 1, true);
        final byte[] b = chunk(150, 50, 3, false);
        final Path file = write(join(a, new byte[7], b, state(a, 2)));
        final Path target = Files.write(dir.resolve("target"), new byte[10_000]);
        final Chunks chunks = Chunks.scan(file);
        chunks.copyComplete(file, target);
        assertArrayEquals(join(a, b), Files.readAllBytes(target));
        Files.write(file, a);
        assertEquals("could not copy the chunk at byte " + (a.length + 7) + " of " + file,
                assertThrows(IOException.class, () -> chunks.copyComplete(file, target)).getMessage());
    }

    // ---- window

    /// What each form takes and keeps, and what none takes (R15, R16).
    @Test
    void theFormsOfABoundAtTheirEdges() {
        assertEquals(new Window.Bound("+1m30s", Window.Kind.FROM_START, 90_000_000_000L, 0, null),
                Window.bound("+1m30s"));
        assertEquals(new Window.Bound("-0", Window.Kind.FROM_END, 0, 0, null), Window.bound("-0"));
        assertEquals(Window.Kind.TIME_OF_DAY, Window.bound("15:15:30.5").kind());
        assertEquals(1_500_000_000L, Window.bound("1970-01-01T00:00:01.5Z").epochNanos());
        assertEquals(Long.MAX_VALUE, Window.bound("2300-01-01T00:00:00Z").epochNanos());
        assertEquals(Long.MIN_VALUE, Window.bound("1600-01-01T00:00:00Z").epochNanos());
        for (final String signed : List.of("+", "-", "+5", "+200000d", "+10000-01-01T00:00:00Z", "+0.0", "+00",
                "+-5s", "+infinity", "-5x", "+15:15")) {
            assertEquals("needs a finite offset with a unit, for example +30s or -2m [value=" + signed + "].",
                    assertThrows(IllegalArgumentException.class, () -> Window.bound(signed)).getMessage());
        }
        for (final String other : List.of("", "5s", "24:00", "T15:15", "2026-09-22", "2026-09-22T15:15:00", "now")) {
            assertEquals("needs an offset such as +30s or -2m, a UTC time such as 15:15, or a UTC timestamp such as"
                    + " 2026-09-22T15:15:00Z [value=" + other + "].",
                    assertThrows(IllegalArgumentException.class, () -> Window.bound(other)).getMessage());
        }
        assertTrue(Window.WHOLE.isWhole());
        assertFalse(new Window(null, Window.bound("-0")).isWhole());
    }

    /// A window that touches the file only at an edge misses it, and the texts name the bounds as given (R17, R18).
    @Test
    void theTextsOfAWindowThatMisses() {
        final Interval file = new Interval(0, 2_000_000_000L);
        final String tail = ", file=f, start=1970-01-01T00:00:00Z, end=1970-01-01T00:00:02Z].";
        final String overlap = "The selected times do not overlap this recording. Use a time within its start and end ";
        assertEquals(overlap + "[from=+2s, to=recording end" + tail, outside("+2s", null, file));
        assertEquals(overlap + "[from=recording start, to=+0" + tail, outside(null, "+0", file));
        assertEquals("Set --from earlier than --to [from=+1s, to=-1s" + tail, outside("+1s", "-1s", file));
        assertEquals("Set --from earlier than --to [from=+9s, to=+8s" + tail, outside("+9s", "+8s", file));
        assertEquals(overlap + "[from=2300-01-01T00:00:00Z, to=+1s" + tail,
                outside("2300-01-01T00:00:00Z", "+1s", file));
        assertEquals(overlap + "[from=+1s, to=1600-01-01T00:00:00Z" + tail,
                outside("+1s", "1600-01-01T00:00:00Z", file));
        assertEquals("This UTC time occurs on more than one day of the recording. Include the date, for example"
                + " 2026-09-22T15:15:00Z [value=00:00, file=f].",
                outside("00:00", null, new Interval(0, 86_400_000_000_001L)));
        assertEquals(new Interval(1_999_999_999L, 2_000_000_000L),
                new Window(Window.bound("-1ns"), null).resolve(file, "f"));
    }

    private static String outside(final String from, final String to, final Interval file) {
        final Window window = new Window(from == null ? null : Window.bound(from),
                to == null ? null : Window.bound(to));
        return assertThrows(Window.Outside.class, () -> window.resolve(file, "f")).getMessage();
    }

    // ---- the read

    /// Two runs and two sinks: `begin`, then per run its number and its events, then `finish`. The sink that wants
    /// everything gets an event before the one that names its type. A run outside the window is not read (R24, R25).
    @Test
    void aSinkSeesItsLifeCycleInOrder() throws Exception {
        final Path first = sleeper("first");
        JfrFixtures.sleep(20);
        final Path second = sleeper("second");
        final Path joined = write(join(Files.readAllBytes(first), Files.readAllBytes(second)));
        final List<String> log = new ArrayList<>();
        final RecordingInfo info = JfrReader.read(joined, new Log("named", Set.of(SLEEP), log),
                new Log("all", Set.of(), log));
        assertEquals(List.of("named begin", "all begin", "named run 0", "all run 0"), log.subList(0, 4));
        assertEquals(List.of("named finish", "all finish"), log.subList(log.size() - 2, log.size()));
        assertTrue(log.indexOf("named run 1") > 4 && log.indexOf("all run 1") == log.indexOf("named run 1") + 1);
        final long sleeps = log.stream().filter("named event"::equals).count();
        assertTrue(sleeps >= 2);
        assertEquals(info.count(SLEEP), sleeps);
        for (int i = 0; i < log.size(); i++) {
            if (log.get(i).equals("named event")) {
                assertEquals("all event", log.get(i - 1));
            }
        }

        final Interval span = JfrReader.read(second).span();
        final Window window = new Window(Window.bound(Instant.ofEpochSecond(0, span.start()).toString()), null);
        log.clear();
        final RecordingInfo part = JfrReader.read(joined, window, new Log("named", Set.of(SLEEP), log));
        assertEquals(List.of("named begin", "named run 1", "named event"), log.subList(0, 3));
        assertEquals(span, part.span());
        assertEquals(info.chunks(), part.chunks());
        assertTrue(part.settingHistory().values().stream().flatMap(List::stream)
                .allMatch(s -> s.value() == null || s.atNanos() >= span.start()), "a setting of the run left out");
        assertTrue(part.threads().stream().noneMatch(t -> t.name().equals("first")), part.threads().toString());

        log.clear();
        assertThrows(Window.Outside.class, () -> JfrReader.read(joined,
                new Window(null, Window.bound("+0")), new Log("named", Set.of(SLEEP), log)));
        assertEquals(List.of(), log);
    }

    /// 100 bytes that are no chunk, behind the last one, are longer than a chunk header, so no header was cut (R29).
    @Test
    void junkBehindTheLastChunkIsNotCalledACutHeader() throws Exception {
        final byte[] whole = Files.readAllBytes(sleeper("junk"));
        final int n = whole.length;
        final RecordingInfo info = JfrReader.read(write(join(whole, "x".repeat(100).getBytes(StandardCharsets.UTF_8))));
        assertEquals(List.of("bytes " + n + " to " + (n + 100) + " are not a Flight Recorder chunk and were skipped; "
                + info.chunks() + " complete chunk(s) were read"), info.warnings());
    }

    /// Two damaged chunks in a row: the first is followed by more damage, the second by a whole chunk (R8, R29).
    @Test
    void damageBehindDamageIsNotCalledAChunk() throws Exception {
        final byte[] whole = Files.readAllBytes(sleeper("whole"));
        // The second chunk is whole but for its size, which reaches into the recording behind it.
        final byte[] reaching = put(chunk(200, 50, 1, true), SIZE_AT, chunk(200, 50, 1, true).length + 200);
        final byte[] cut = Arrays.copyOf(chunk(100, 50, 1, true), 90);
        final Path file = write(join(cut, reaching, whole));
        assertEquals(2, Chunks.scan(file).damaged().size());
        final List<String> warnings = JfrReader.read(file).warnings();
        assertTrue(warnings.get(0).contains("(bytes 0 to 90, then another damaged one): "), warnings.toString());
        assertTrue(warnings.get(1).contains(", then a complete chunk): "), warnings.toString());
    }

    /// A header whose start is centuries off is a valid one. The time to its neighbour does not fit a `long`, and is
    /// called infinite on the right side instead of wrapping to the wrong one (R23, R30).
    @Test
    void chunksCenturiesApartAreNotMisjudged() throws Exception {
        final byte[] now = Files.readAllBytes(sleeper("now"));
        final byte[] old = put(Files.readAllBytes(sleeper("old")), 32, -9_000_000_000_000_000_000L);
        final List<String> after = JfrReader.read(write(join(old, now))).warnings();
        assertEquals(1, after.size(), after.toString());
        assertTrue(after.getFirst().startsWith("chunk 2 of 2 starts infinity after "), after.toString());
        final List<String> before = JfrReader.read(write(join(now, old))).warnings();
        assertEquals(1, before.size(), before.toString());
        assertTrue(before.getFirst().startsWith("chunk 2 of 2 starts infinity before "), before.toString());
    }

    /// A file that grows between the scan and the pass is read as it was scanned; one that lost a chunk by then is an
    /// `IOException` (R11, R31).
    @Test
    void aReadReadsWhatWasScanned() throws Exception {
        final byte[] whole = Files.readAllBytes(sleeper("scanned"));
        final Path file = write(whole);
        final long sleeps = JfrReader.read(file).count(SLEEP);
        assertEquals(sleeps, JfrReader.read(file, new Rewrite(file, join(whole, whole))).count(SLEEP));
        Files.write(file, whole);
        assertThrows(IOException.class, () -> JfrReader.read(file, new Rewrite(file, Arrays.copyOf(whole, 500))));
    }

    /// Replaces the file once the scan is over and the pass has not begun.
    private record Rewrite(Path file, byte[] bytes) implements JfrReader.Sink {
        @Override
        public Set<String> eventTypes() {
            return Set.of(SLEEP);
        }

        @Override
        public void begin(final Interner interner) {
            try {
                Files.write(file, bytes);
            } catch (final IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        @Override
        public void accept(@Transient final RecordedEvent event) {
        }
    }

    /// Writes down what it is called with.
    private record Log(String name, Set<String> eventTypes, List<String> log) implements JfrReader.Sink {
        @Override
        public void begin(final Interner interner) {
            log.add(name + " begin");
        }

        @Override
        public void run(final int run) {
            log.add(name + " run " + run);
        }

        @Override
        public void accept(@Transient final RecordedEvent event) {
            log.add(name + " event");
        }

        @Override
        public void finish(final RecordingInfo info) {
            log.add(name + " finish");
        }
    }

    // ---- settings

    /// Of two values of one setting at one instant the last given counts, and the other never was (R33).
    @Test
    void ofTwoValuesAtOneInstantTheLastCounts() {
        final RecordingInfo info = info(new Interval(0, 100), List.of(
                new RecordingInfo.Setting(50, "enabled", "false"), new RecordingInfo.Setting(50, "enabled", "true"),
                new RecordingInfo.Setting(0, "enabled", "true")), Map.of());
        assertEquals(List.of(new RecordingInfo.Setting(0, "enabled", "true")), info.settingHistory().get(TYPE));
        assertTrue(info.isEnabledThroughout(TYPE));
    }

    /// Random histories are answered as the model below answers them, one nanosecond at a time (R33 to R39).
    @Test
    void settingsAgreeWithTheLiteralModel() {
        final long seed = seed();
        final Random random = new Random(seed);
        final String[] switches = {"true", "false", "true", "false", null};
        final String[] periods = {"2 ns", "5 ns", "9 ns", "14 ns", "endChunk", null};
        for (int round = 0; round < 20_000; round++) {
            final List<RecordingInfo.Setting> history = new ArrayList<>();
            for (int i = random.nextInt(9); i > 0; i--) {
                final boolean on = random.nextInt(5) < 2;
                final String[] values = on ? switches : periods;
                history.add(new RecordingInfo.Setting(random.nextInt(40), on ? "enabled" : "period",
                        values[random.nextInt(values.length)]));
            }
            final Map<String, String> last = new HashMap<>();
            if (random.nextInt(4) == 0) {
                last.put("enabled", switches[random.nextInt(4)]);
            }
            if (random.nextInt(4) == 0) {
                last.put("period", periods[random.nextInt(5)]);
            }
            final int start = random.nextInt(30);
            final Interval span = new Interval(start, start + random.nextInt(31));
            final RecordingInfo info = info(span, history, last);
            final SettingsModel model = new SettingsModel(history, last, span);
            final String where = "seed " + seed + ", round " + round + ", span " + span + ", last " + last + ": "
                    + history;
            for (int t = 0; t < 62; t++) {
                final String on = model.at("enabled", t);
                assertEquals("true".equals(on), info.isEnabledAt(TYPE, t), where);
                assertEquals(on == null && model.has("enabled"), info.isUnknownAt(TYPE, t), where);
            }
            for (final String name : List.of("enabled", "period")) {
                assertEquals(model.over(name), info.settingOver(TYPE, name), where);
                assertEquals(model.unknownAnywhere(name), info.isUnknownAnywhere(TYPE, name), where);
            }
            final List<RecordingInfo.Setting> enabled = model.over("enabled");
            assertEquals(!enabled.isEmpty() && enabled.stream().allMatch(s -> "true".equals(s.value())),
                    info.isEnabledThroughout(TYPE), where);
            assertEquals(enabled.stream().anyMatch(s -> "true".equals(s.value())), info.isEnabledAnywhere(TYPE), where);
            assertEquals(Optional.ofNullable(model.at("enabled", model.end() - 1)), info.setting(TYPE, "enabled"),
                    where);
            final List<RecordingInfo.Setting> period = model.over("period");
            assertEquals(period.isEmpty() ? Optional.empty() : Optional.ofNullable(period.getLast().value()),
                    info.setting(TYPE, "period"), where);
            final int runPeriods = 1 + random.nextInt(3);
            assertEquals(model.largestPeriod(runPeriods), info.largestPeriodNanos(TYPE, runPeriods), where);
        }
    }

    /// Settings in words, and the values that are no duration or no throttle (R36, R37, R42).
    @Test
    void valuesInWords() {
        final List<RecordingInfo.Setting> history = List.of(
                new RecordingInfo.Setting(1_000_000_000L, "period", "20 ms"),
                new RecordingInfo.Setting(2_250_000_000L, "period", null),
                new RecordingInfo.Setting(3_000_000_000L, "period", "endChunk"));
        final Interval file = new Interval(1_000_000_000L, 5_000_000_000L);
        final RecordingInfo info = new RecordingInfo(Path.of("a.jfr"), new Interval(2_000_000_000L, 5_000_000_000L), 1,
                Map.of(), Map.of(), Set.of(), List.of(), file, Map.of(TYPE, history));
        final List<RecordingInfo.Setting> over = info.settingOver(TYPE, "period");
        assertEquals("20.0 ms from +1.000s, unknown from +1.250s, endChunk from +2.000s",
                info.inWords(over, RecordingInfo::asDuration));
        assertEquals("unknown", info.inWords(over.subList(1, 2), RecordingInfo::asDuration));
        assertEquals("", info.inWords(List.of(), RecordingInfo::asDuration));
        assertEquals(Optional.of("endChunk"), info.setting(TYPE, "period"));
        assertEquals(Nulls.LONG_NULL, info.periodNanos(TYPE));
        assertEquals(Optional.empty(), info.period(TYPE));
        assertTrue(RecordingInfo.isThrottle("300/s"));
        for (final String none : Arrays.asList(null, "", "  ", "off", " OFF ")) {
            assertFalse(RecordingInfo.isThrottle(none), "'" + none + "'");
        }
    }

    // ---- time outside the span, and fields

    /// A whole read cuts an event only at the start, and only one that crosses it; a window cuts at both edges (R40).
    @Test
    void anEventIsClippedAtTheEdgesItsReadHas() {
        final Interval span = new Interval(100, 200);
        final RecordingInfo whole = info(span, List.of(), Map.of());
        final RecordingInfo window = new RecordingInfo(Path.of("a.jfr"), span, 1, Map.of(), Map.of(), Set.of(),
                List.of(), span, Map.of(), true);
        final long[][] cases = {
                {90, 99, 90, 99, 100, 100}, {90, 100, 90, 100, 100, 100}, {90, 101, 100, 101, 100, 101},
                {90, 250, 100, 250, 100, 200}, {100, 200, 100, 200, 100, 200}, {150, 201, 150, 201, 150, 200},
                {200, 210, 200, 210, 200, 200}, {300, 310, 300, 310, 200, 200}};
        for (final long[] c : cases) {
            final Interval event = new Interval(c[0], c[1]);
            final Interval uncut = new Interval(c[2], c[3]);
            assertEquals(uncut, whole.clip(event), event.toString());
            if (uncut.equals(event)) {
                assertSame(event, whole.clip(event));
            }
            assertEquals(new Interval(c[4], c[5]), window.clip(event), event.toString());
        }
        assertTrue(window.isWindowed(), "a window of the whole file is a window");
        assertEquals(List.of("the window", "began before the window or outlived it",
                "only the part inside the window is counted"),
                List.of(window.spanName(), window.clippedWhat(), window.clippedRule()));
        assertEquals(List.of("the recording", "began before the recording", "the time before its start is not counted"),
                List.of(whole.spanName(), whole.clippedWhat(), whole.clippedRule()));
    }

    /// A timespan stored without a value, which the JDK hands out as a span of the smallest `long` of seconds, is the
    /// fallback; one too long is held at the largest `long` or its negative (R43).
    @Test
    void aTimespanWithoutAValueIsTheFallback() throws Exception {
        final Path file = JfrFixtures.record(dir, "spans", r -> r.enable(Span.class), () -> {
            for (final long millis : new long[] {Long.MIN_VALUE, Long.MAX_VALUE, -10_000_000_000_000_000L, -5, 5}) {
                final Span e = new Span();
                e.time = millis;
                e.commit();
            }
        });
        final List<Long> read = new ArrayList<>();
        final RecordingInfo info = JfrReader.read(file, new JfrReader.Sink() {
            private Interner interner;

            @Override
            public Set<String> eventTypes() {
                return Set.of(Span.NAME);
            }

            @Override
            public void begin(final Interner i) {
                interner = i;
            }

            @Override
            public void accept(@Transient final RecordedEvent e) {
                read.add(Events.durationNanosOr(e, Fields.TIME, -7, interner));
                assertEquals(-9, Events.durationNanosOr(e, Fields.TIMEOUT, -9, interner));
                assertNull(Events.className(e, Fields.OBJECT_CLASS, interner));
            }
        });
        assertEquals(List.of(), info.warnings());
        assertEquals(List.of(-7L, Long.MAX_VALUE, -Long.MAX_VALUE, -5_000_000L, 5_000_000L), read);
    }

    /// An event with a timespan field under a name the package knows.
    @Name(Span.NAME)
    private static final class Span extends Event {
        static final String NAME = "jfrq.test.Span";
        @Timespan(Timespan.MILLISECONDS)
        long time;
    }

    /// Every field tag has a name and a bit of its own, and exactly six event types describe the recording (R45).
    @Test
    void fieldTagsAreDenseAndNamed() {
        long all = 0;
        for (int field = 0; field < Fields.COUNT; field++) {
            assertNotNull(Fields.nameOf(field));
            assertEquals(0, all & Fields.bit(field));
            all |= Fields.bit(field);
        }
        assertEquals(Fields.COUNT, Long.bitCount(all));
        final List<String> context = new ArrayList<>();
        for (int kind = EventKinds.UNKNOWN; kind < EventKinds.COUNT; kind++) {
            if (EventKinds.isContext(kind)) {
                context.add(EventKinds.nameOf(kind));
            }
        }
        assertEquals(Set.of("jdk.ActiveSetting", "jdk.GCConfiguration", "jdk.GCHeapConfiguration", "jdk.OSInformation",
                "jdk.JVMInformation", "jdk.UnsignedLongFlag"), Set.copyOf(context));
        assertEquals(EventKinds.UNKNOWN, EventKinds.kindOf("jdk.Nobody"));
    }

    // ---- the models

    /// The scan rules over an array, one byte at a time.
    private record ScanModel(byte[] f) {
        /// What a scan finds, or `null` where it refuses the file.
        Chunks scan() {
            final List<Chunks.Header> headers = new ArrayList<>();
            final List<Chunks.Damage> damaged = new ArrayList<>();
            if (f.length < HEADER || !magic(0)) {
                return null;
            }
            int at = 0;
            while (at < f.length) {
                if (f.length - at < HEADER) {
                    damaged.add(new Chunks.Damage(at, f.length - at, Nulls.LONG_NULL, 0));
                    break;
                }
                if (magic(at) && big(at + 4, 2) != 2) {
                    return null;
                }
                if (magic(at) && unfinished(at)) {
                    headers.add(header(at));
                    break;
                }
                int next = at;
                if (magic(at) && intact(at)) {
                    final int end = at + (int) header(at).size();
                    final int inner = next(at + 1);
                    if (end == f.length || magic(end) || inner >= end) {
                        headers.add(header(at));
                        next = end;
                    }
                }
                if (next == at) {
                    next = next(at + 1);
                    final boolean timed = magic(at) && spans(at);
                    damaged.add(new Chunks.Damage(at, next - at, timed ? header(at).startNanos() : Nulls.LONG_NULL,
                            timed ? header(at).durationNanos() : 0));
                }
                at = next;
            }
            return new Chunks(headers, damaged);
        }

        private int next(final int from) {
            for (int at = from; at + HEADER <= f.length; at++) {
                if (magic(at) && big(at + 4, 2) == 2 && !unfinished(at) && intact(at)) {
                    return at;
                }
            }
            return f.length;
        }

        private boolean magic(final int at) {
            return at + 4 <= f.length && f[at] == 'F' && f[at + 1] == 'L' && f[at + 2] == 'R' && f[at + 3] == 0;
        }

        private long big(final int at, final int bytes) {
            long v = 0;
            for (int i = 0; i < bytes; i++) {
                v = v * 256 + (f[at + i] & 0xff);
            }
            return v;
        }

        private Chunks.Header header(final int at) {
            return new Chunks.Header(at, big(at + SIZE_AT, 8), big(at + 32, 8), big(at + DURATION_AT, 8),
                    f[at + STATE_AT] & 0xff);
        }

        private boolean unfinished(final int at) {
            final Chunks.Header h = header(at);
            return h.fileState() != 0 || h.size() == 0 || h.durationNanos() == 0;
        }

        private boolean spans(final int at) {
            final Chunks.Header h = header(at);
            return h.durationNanos() > 0 && h.startNanos() + h.durationNanos() > h.startNanos();
        }

        private boolean intact(final int at) {
            final long size = header(at).size();
            if (size < HEADER || size > f.length - at || !spans(at)) {
                return false;
            }
            final boolean compressed = f[at + 67] % 2 != 0;
            final long metadata = big(at + METADATA_AT, 8);
            if (metadata < HEADER || metadata >= size) {
                return false;
            }
            final long[] event = numbers(at + (int) metadata, at + (int) size, compressed, 4, 8);
            if (event == null || event[1] != 0 || event[0] <= 0 || event[0] > size - metadata) {
                return false;
            }
            long end = size;
            long pool = big(at + POOL_AT, 8);
            while (pool >= HEADER && pool < end) {
                final long[] p = numbers(at + (int) pool, at + (int) end, compressed, 8, 8, 8, 8, 8);
                if (p == null || p[1] != 1 || p[0] < 7 || p[0] > end - pool) {
                    return false;
                }
                if (p[4] == 0) {
                    return true;
                }
                end = pool;
                pool += p[4];
            }
            return false;
        }

        /// The numbers that start at `at`, each of its width or compressed; `null` when one does not end by `limit`.
        private long[] numbers(final int at, final int limit, final boolean compressed, final int... widths) {
            final long[] out = new long[widths.length];
            int p = at;
            for (int n = 0; n < widths.length; n++) {
                int used = widths[n];
                if (compressed) {
                    used = 1;
                    while (used < 9 && p + used <= limit && f[p + used - 1] < 0) {
                        used++;
                    }
                }
                if (p + used > limit) {
                    return null;
                }
                if (compressed) {
                    for (int i = 0; i < used; i++) {
                        out[n] |= (i == 8 ? f[p + i] & 0xffL : f[p + i] & 0x7fL) << (7 * i);
                    }
                } else {
                    out[n] = big(p, used);
                }
                p += used;
            }
            return out;
        }
    }

    /// The settings rules, asked of every nanosecond of the span.
    private record SettingsModel(List<RecordingInfo.Setting> history, Map<String, String> last, Interval span) {
        /// The span's end; an empty span is asked about its start alone.
        int end() {
            return (int) Math.max(span.end(), span.start() + 1);
        }

        boolean has(final String name) {
            return history.stream().anyMatch(s -> s.name().equals(name)) || last.get(name) != null;
        }

        String at(final String name, final int t) {
            if (history.stream().noneMatch(s -> s.name().equals(name))) {
                return last.get(name);
            }
            for (int back = t; back >= 0; back--) {
                final RecordingInfo.Setting s = writtenAt(name, back);
                if (s != null) {
                    return s.value();
                }
            }
            int ahead = t;
            while (writtenAt(name, ahead) == null) {
                ahead++;
            }
            return writtenAt(name, ahead).value();
        }

        private RecordingInfo.Setting writtenAt(final String name, final int t) {
            RecordingInfo.Setting found = null;
            for (final RecordingInfo.Setting s : history) {
                if (s.name().equals(name) && s.atNanos() == t) {
                    found = s;
                }
            }
            return found;
        }

        private boolean knownOff(final int t) {
            return "false".equals(at("enabled", t));
        }

        boolean unknownAnywhere(final String name) {
            for (int t = (int) span.start(); t < end(); t++) {
                if (has(name) && at(name, t) == null) {
                    return true;
                }
            }
            return false;
        }

        List<RecordingInfo.Setting> over(final String name) {
            final List<RecordingInfo.Setting> out = new ArrayList<>();
            for (int t = (int) span.start(); t < end(); t++) {
                if (name.equals("enabled") || !knownOff(t)) {
                    final String value = at(name, t);
                    if (out.isEmpty() || !Objects.equals(out.getLast().value(), value)) {
                        out.add(new RecordingInfo.Setting(t, name, value));
                    }
                }
            }
            return out.stream().allMatch(s -> s.value() == null) ? List.of() : out;
        }

        long largestPeriod(final int runPeriods) {
            final List<RecordingInfo.Setting> listed = over("period");
            long longest = Nulls.LONG_NULL;
            long spaced = Nulls.LONG_NULL;
            final Map<Long, Long> longestTime = new HashMap<>();
            for (int i = 0; i < listed.size(); i++) {
                final String value = listed.get(i).value();
                if (value == null || !value.endsWith(" ns")) {
                    continue;
                }
                final long period = Long.parseLong(value.substring(0, value.length() - 3));
                long time = 0;
                for (long t = listed.get(i).atNanos(); t < (i + 1 < listed.size() ? listed.get(i + 1).atNanos()
                        : span.end()); t++) {
                    time += knownOff((int) t) ? 0 : 1;
                }
                longest = Math.max(longest, period);
                spaced = time >= period ? Math.max(spaced, period) : spaced;
                longestTime.merge(period, time, Math::max);
            }
            if (spaced == Nulls.LONG_NULL) {
                return longest;
            }
            long answer = spaced;
            for (final Map.Entry<Long, Long> e : longestTime.entrySet()) {
                if (e.getValue() >= runPeriods * spaced) {
                    answer = Math.max(answer, e.getKey());
                }
            }
            return answer;
        }
    }

    // ---- fixtures

    /// The seed of a random test, printed; `-Djfrq.seed=<n>` in the test JVM runs it again.
    private static long seed() {
        final long seed = Long.getLong("jfrq.seed", System.nanoTime());
        System.out.println("JfrContractTest seed " + seed);
        return seed;
    }

    private static RecordingInfo info(final Interval span, final List<RecordingInfo.Setting> history,
            final Map<String, String> last) {
        return new RecordingInfo(Path.of("a.jfr"), span, 1, Map.of(), last.isEmpty() ? Map.of() : Map.of(TYPE, last),
                Set.of(), List.of(), span, history.isEmpty() ? Map.of() : Map.of(TYPE, history));
    }

    private Path sleeper(final String thread) throws Exception {
        return JfrFixtures.record(dir, thread, r -> r.enable(SLEEP).withThreshold(Duration.ZERO),
                () -> JfrFixtures.onThread(thread, () -> JfrFixtures.sleep(10)));
    }

    private Path write(final byte[] bytes) throws IOException {
        return Files.write(dir.resolve("made.jfr"), bytes);
    }

    private boolean isWhole(final byte[] chunk) throws IOException {
        final Chunks chunks = Chunks.scan(write(chunk));
        return chunks.complete() == 1 && !chunks.isTruncated();
    }

    private static byte[] join(final byte[]... parts) {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (final byte[] p : parts) {
            out.writeBytes(p);
        }
        return out.toByteArray();
    }

    private static byte[] put(final byte[] chunk, final int at, final long value) {
        final byte[] out = chunk.clone();
        ByteBuffer.wrap(out).putLong(at, value);
        return out;
    }

    private static byte[] state(final byte[] chunk, final int state) {
        final byte[] out = chunk.clone();
        out[STATE_AT] = (byte) state;
        return out;
    }

    /// A finished chunk: its header, its metadata event, and `pools` constant pools that lead back to the first.
    private static byte[] chunk(final long startNanos, final long durationNanos, final int pools,
            final boolean compressed) {
        final ByteArrayOutputStream events = new ByteArrayOutputStream();
        event(events, METADATA_SIZE, compressed, 4, 0);
        final int poolSize = compressed ? 20 : 48;
        for (int i = 0; i < pools; i++) {
            event(events, poolSize, compressed, 8, 1, 7, 0, i == 0 ? 0 : -poolSize);
        }
        final int size = HEADER + events.size();
        final ByteBuffer header = ByteBuffer.allocate(HEADER);
        header.put(new byte[] {'F', 'L', 'R', 0}).putShort((short) 2).putShort((short) 1);
        header.putLong(size).putLong(size - poolSize).putLong(HEADER).putLong(startNanos).putLong(durationNanos);
        header.put(HEADER - 1, (byte) (compressed ? 1 : 0));
        return join(header.array(), events.toByteArray());
    }

    /// An event of `size` bytes: its size, `sizeWidth` wide when it is not compressed, the numbers, and zeros.
    private static void event(final ByteArrayOutputStream out, final int size, final boolean compressed,
            final int sizeWidth, final long... numbers) {
        final int end = out.size() + size;
        number(out, size, compressed, sizeWidth);
        for (final long n : numbers) {
            number(out, n, compressed, 8);
        }
        out.writeBytes(new byte[end - out.size()]);
    }

    private static void number(final ByteArrayOutputStream out, final long value, final boolean compressed,
            final int width) {
        if (!compressed) {
            out.write(ByteBuffer.allocate(8).putLong(value).array(), 8 - width, width);
            return;
        }
        long rest = value;
        for (int i = 0; i < 8 && (rest & ~0x7fL) != 0; i++) {
            out.write((int) (rest & 0x7f) | 0x80);
            rest >>>= 7;
        }
        out.write((int) rest);
    }

    /// One to five stretches: whole chunks, and chunks cut, changed in a header field or any byte, or junk.
    private static byte[] randomFile(final Random random) {
        final long[] values = {0, 1, -1, 67, 68, 69, 84, 104, 132, 300, Long.MAX_VALUE, Long.MIN_VALUE};
        final int[] fields = {SIZE_AT, POOL_AT, METADATA_AT, 32, DURATION_AT};
        byte[] file = new byte[0];
        for (int part = 1 + random.nextInt(5); part > 0; part--) {
            final byte[] chunk = chunk(random.nextInt(1_000), 1 + random.nextInt(100), 1 + random.nextInt(3),
                    random.nextBoolean());
            final byte[] added = switch (random.nextInt(9)) {
                case 0 -> Arrays.copyOf(chunk, random.nextInt(chunk.length));
                case 1 -> put(chunk, fields[random.nextInt(fields.length)], values[random.nextInt(values.length)]);
                case 2 -> {
                    final int at = random.nextInt(chunk.length);
                    chunk[at] = (byte) random.nextInt(256);
                    yield chunk;
                }
                case 3 -> new byte[random.nextInt(90)];
                case 4 -> random.nextInt(3) == 0 ? state(chunk, 1 + random.nextInt(255)) : chunk;
                // A size that reaches into what is joined behind.
                case 5 -> put(chunk, SIZE_AT, chunk.length + random.nextInt(200));
                default -> chunk;
            };
            file = join(file, added);
        }
        return file;
    }
}
