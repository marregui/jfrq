// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.jfr;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;
import jdk.jfr.EventType;
import jdk.jfr.consumer.EventStream;
import jdk.jfr.consumer.RecordedEvent;

import dev.jfrq.core.coll.IdentityObjObjHashMap;
import dev.jfrq.core.coll.LongObjHashMap;
import dev.jfrq.core.coll.Nulls;
import dev.jfrq.core.coll.ObjHashSet;
import dev.jfrq.core.coll.ObjList;
import dev.jfrq.core.coll.ObjObjHashMap;
import dev.jfrq.core.model.Interner;
import dev.jfrq.core.model.Interval;
import dev.jfrq.core.model.ThreadRef;
import dev.jfrq.core.util.Durations;

/// Reads a recording once and hands each event to the sinks that want it; the facts about the recording come back as a
/// [RecordingInfo]. `CONTRACT.md` has the rules.
///
/// It reads through [EventStream], not `RecordingFile`, because the stream skips the types nobody asked for without
/// building their events (P1). The stream hands out one event object again and again, in file order.
public final class JfrReader {

    private static final String ACTIVE_SETTING = EventKinds.nameOf(EventKinds.ACTIVE_SETTING);
    private static final Target[] NO_TARGETS = new Target[0];
    /// Chunks of one recording abut exactly; this absorbs the rounding of clocks (R23, R30).
    private static final long JOIN_TOLERANCE_NANOS = 1_000_000L;

    /// Takes the events of the types it names, or every event when it names none (R24, R25). The event is the parser's
    /// own object: a sink copies what it keeps.
    public interface Sink {
        Set<String> eventTypes();

        void accept(@Transient RecordedEvent event);

        /// What the reader calls, with the type's [EventKinds] tag.
        default void accept(@Transient final RecordedEvent event, final int kind) {
            accept(event);
        }

        /// Called once, before the first event.
        default void begin(final Interner interner) {
        }

        /// Called before the events of each JVM run that is read, with its number in the file (R23, R24).
        default void run(final int run) {
        }

        /// Called once, after the last event.
        default void finish(final RecordingInfo info) {
        }
    }

    private JfrReader() {
    }

    /// How long the last [#read] spent in `finish()`; the rest is parsing. Two concurrent reads overwrite it (P6).
    public static long analyseNanos() {
        return analyseNanos;
    }

    private static volatile long analyseNanos;

    /// Reads the whole file.
    ///
    /// @throws IOException when it is no recording, holds no complete chunk, or is still being written (R2, R3, R21)
    public static RecordingInfo read(final Path file, final Sink... sinks) throws IOException {
        return read(file, Window.WHOLE, sinks);
    }

    /// Reads the part of the file that `window` chooses. The choice is made here (R26): `EventStream.setEndTime` drops
    /// an event that crosses the end, and `setStartTime` the settings at a chunk's start.
    ///
    /// @throws Window.Outside when the window misses the file
    public static RecordingInfo read(final Path file, final Window window, final Sink... sinks) throws IOException {
        final Chunks chunks = Chunks.scan(file);
        final List<String> warnings = new ArrayList<>();
        if (chunks.isInProgress()) {
            final Chunks.Header last = chunks.headers().getLast();
            final String advice = "Save the recording from the JVM (jcmd <pid> JFR.dump, or jfrq-live)";
            if (chunks.complete() == 0) {
                throw new IOException("recording is still being written: its only chunk is not finished. " + advice
                        + " and read the snapshot");
            }
            throw new IOException("recording is still being written: its last chunk (at byte " + last.offset()
                    + ") is not finished. " + advice + " or, to read the " + chunks.complete()
                    + " complete chunk(s), truncate the file to " + last.offset() + " bytes");
        }
        final long length = scannedLength(chunks);
        if (chunks.complete() == 0) {
            throw new IOException("recording holds no complete chunk: "
                    + damage(chunks, chunks.damaged().getFirst(), length));
        }
        for (final Chunks.Damage d : chunks.damaged()) {
            warnings.add(damage(chunks, d, length) + "; " + chunks.complete() + " complete chunk(s) were read");
        }
        joins(chunks, warnings);
        final Interval fileSpan = new Interval(chunks.startNanos(), chunks.endNanos());
        final Interval span = window.isWhole() ? fileSpan : window.resolve(fileSpan, file.toString());
        // Any --from or --to cuts at both edges, even where its bounds resolve to the whole file:
        // the file can hold events outside the span its headers state, and a window leaves them out.
        final boolean windowed = !window.isWhole();

        // The parser reads nothing after the first damage, so complete chunks behind one are
        // handed to it in a copy without the damage; a file that joins runs is read one run at a time.
        final List<Chunks> runs = runs(chunks);
        final Pass pass = new Pass(sinks, span, windowed, startsInTimeOrder(chunks), runs);
        for (final Sink s : sinks) {
            s.begin(pass.interner);
        }
        // A file whose length changed since the scan is copied too, so that the pass reads what was scanned (R31).
        final boolean inPlace = runs.size() == 1 && chunks.readableInPlace() && Files.size(file) == length;
        final Path source = inPlace ? file : Files.createTempFile("jfrq-", ".jfr");
        if (source != file) {
            // A copy can be as large as the recording: gone even if the process is stopped mid-read.
            source.toFile().deleteOnExit();
        }
        try {
            if (source == file) {
                announceRun(sinks, pass.interner, 0);
                stream(source, pass);
            } else {
                for (int r = 0, n = runs.size(); r < n; r++) {
                    if (!pass.reaches(r)) {
                        continue;
                    }
                    runs.get(r).copyComplete(file, source);
                    // Type ids are the run's own: the next run's metadata is read afresh.
                    pass.typeNames.clear();
                    pass.run = r;
                    announceRun(sinks, pass.interner, r);
                    stream(source, pass);
                }
            }
            pass.failures(warnings);
        } finally {
            if (source != file) {
                Files.deleteIfExists(source);
            }
        }

        // The chunk headers alone bound the span. Widening it to the last event read made the
        // span depend on which event types a command subscribed to.
        final RecordingInfo info = new RecordingInfo(file, span, chunks.count(), pass.eventCounts(), pass.settings(),
                pass.threads(), warnings, fileSpan, pass.settingHistory(fileSpan.start()), windowed);
        final long parsed = System.nanoTime();
        for (final Sink s : sinks) {
            s.finish(info);
        }
        // The analysis runs in finish(), so without this the two are one number and
        // "where did the time go" cannot be answered from the outside.
        analyseNanos = System.nanoTime() - parsed;
        return info;
    }

    /// The length the file had when it was scanned, which chunks and damage cover (R1); it may have grown since (R11).
    private static long scannedLength(final Chunks chunks) {
        long length = 0;
        for (final Chunks.Header h : chunks.headers()) {
            length = Math.max(length, h.offset() + h.size());
        }
        for (final Chunks.Damage d : chunks.damaged()) {
            length = Math.max(length, d.end());
        }
        return length;
    }

    /// A damaged stretch in words (R29).
    private static String damage(final Chunks chunks, final Chunks.Damage d, final long length) {
        final boolean tail = d.end() == length;
        if (!d.hasHeader()) {
            return tail && d.length() < Chunks.HEADER_SIZE ? "the file is truncated: it ends " + d.length()
                    + " bytes into a chunk header at byte " + d.offset() + ", after the last complete chunk"
                    : "bytes " + d.offset() + " to " + d.end() + " are not a Flight Recorder chunk and were skipped";
        }
        final String chunk = "the chunk at byte " + d.offset() + ", recorded from "
                + Instant.ofEpochSecond(0, d.startNanos()) + " for " + Durations.format(d.durationNanos());
        if (tail) {
            return "the file is truncated: it ends inside " + chunk + ", whose events are missing";
        }
        boolean moreDamage = false;
        for (final Chunks.Damage other : chunks.damaged()) {
            moreDamage |= other.offset() == d.end();
        }
        return chunk + ", is cut off or damaged (bytes " + d.offset() + " to " + d.end() + ", then "
                + (moreDamage ? "another damaged one" : "a complete chunk") + "): its events are missing";
    }

    /// Starts a run: its threads are new to the interner, and every sink is told.
    private static void announceRun(final Sink[] sinks, final Interner interner, final int run) {
        interner.run(run);
        for (final Sink s : sinks) {
            s.run(run);
        }
    }

    /// Passes over a file that the parser can read from end to end.
    private static void stream(final Path file, final Pass pass) throws IOException {
        try (final EventStream stream = EventStream.openFile(file)) {
            stream.setReuse(true);
            stream.setOrdered(false);
            // Without a handler of its own the stream prints the stack trace of an exception and
            // drops that event without a word. A sink's own exception does not get this far.
            stream.onError(pass::unread);
            stream.onMetadata(m -> {
                for (final EventType t : m.getEventTypes()) {
                    pass.typeNames.put(t.getId(), t.getName());
                }
            });
            // No sinks at all means "tell me about the file": read everything.
            if (pass.all.length > 0 || pass.subscribed.isEmpty()) {
                stream.onEvent(pass);
            } else {
                // Read on every pass so a filtered read still learns the thresholds and periods.
                pass.subscribe(ACTIVE_SETTING);
                for (int i = 0, n = pass.subscribed.size(); i < n; i++) {
                    stream.onEvent(pass.subscribed.getQuick(i), pass);
                }
            }
            stream.start();
        }
    }

    /// Warns of chunks that do not follow one another (R30).
    private static void joins(final Chunks chunks, final List<String> warnings) {
        final List<Chunks.Header> headers = chunks.headers();
        for (int i = 1, n = headers.size(); i < n; i++) {
            final Chunks.Header before = headers.get(i - 1);
            final Chunks.Header after = headers.get(i);
            final long start = after.startNanos();
            // A damaged chunk between two read ones is time the span covers and no event does.
            final long missing = nanosFrom(before.endNanos(), start);
            if (damagedBetween(chunks, before, after) && missing > JOIN_TOLERANCE_NANOS) {
                warnings.add("chunk " + (i + 1) + " of " + n + " follows " + Durations.format(missing)
                        + " of damaged chunks whose events are missing, so rates over the span are diluted and a "
                        + "silence across the hole is not a stall");
            }
            final long previousEnd = previousEnd(chunks, before, after);
            if (previousEnd == Nulls.LONG_NULL) {
                continue;
            }
            final long gapNanos = nanosFrom(previousEnd, start);
            if (gapNanos < -JOIN_TOLERANCE_NANOS) {
                warnings.add("chunk " + (i + 1) + " of " + n + " starts " + Durations.format(-gapNanos)
                        + " before the previous one ends: the file joins recordings from different runs, so rates "
                        + "over the span and silences across the join describe no single run");
            } else if (gapNanos > JOIN_TOLERANCE_NANOS) {
                warnings.add("chunk " + (i + 1) + " of " + n + " starts " + Durations.format(gapNanos)
                        + " after the previous one ends: nothing was recorded in between (a restarted recording, "
                        + "or files from different runs joined), so rates over the span are diluted and a silence "
                        + "across the hole is not a stall");
            }
        }
    }

    /// The time from `a` to `b`, negative when `b` is earlier, held at the largest `long` either way: a damaged header
    /// can put two chunks centuries apart (R23).
    private static long nanosFrom(final long a, final long b) {
        try {
            return Math.max(Math.subtractExact(b, a), -Long.MAX_VALUE);
        } catch (final ArithmeticException _) {
            return b > a ? Long.MAX_VALUE : -Long.MAX_VALUE;
        }
    }

    /// The complete chunks cut into runs (R23). The parser reads a chunk's type ids only when its metadata id changes,
    /// and two JVMs can write one id over different types, so they are not read in one stream.
    private static List<Chunks> runs(final Chunks chunks) {
        final List<Chunks> runs = new ArrayList<>(1);
        final List<Chunks.Header> headers = chunks.headers();
        int from = 0;
        for (int i = 1, n = headers.size(); i <= n; i++) {
            if (i == n || Math.abs(nanosFrom(headers.get(i - 1).endNanos(), headers.get(i).startNanos()))
                    > JOIN_TOLERANCE_NANOS) {
                runs.add(new Chunks(headers.subList(from, i), List.of()));
                from = i;
            }
        }
        return runs;
    }

    /// The chunks' starts, or `null` when they do not ascend.
    private static long[] startsInTimeOrder(final Chunks chunks) {
        final List<Chunks.Header> headers = chunks.headers();
        final long[] starts = new long[headers.size()];
        for (int i = 0, n = headers.size(); i < n; i++) {
            starts[i] = headers.get(i).startNanos();
            if (i > 0 && starts[i] < starts[i - 1]) {
                return null;
            }
        }
        return starts;
    }

    private static boolean damagedBetween(final Chunks chunks, final Chunks.Header before, final Chunks.Header after) {
        for (final Chunks.Damage d : chunks.damaged()) {
            if (d.hasHeader() && d.offset() > before.offset() && d.offset() < after.offset()) {
                return true;
            }
        }
        return false;
    }

    /// The end of what lies before `after` in the file (R30), or [Nulls#LONG_NULL] when that is damage without a time.
    private static long previousEnd(final Chunks chunks, final Chunks.Header before, final Chunks.Header after) {
        long end = before.endNanos();
        for (final Chunks.Damage d : chunks.damaged()) {
            if (d.offset() > before.offset() && d.offset() < after.offset()) {
                end = d.hasHeader() ? d.startNanos() + d.durationNanos() : Nulls.LONG_NULL;
            }
        }
        return end;
    }

    /// Dates each chunk's opening settings to its start, and marks a setting unknown from the file's start to its
    /// first value (R32).
    ///
    /// @param runChunkStarts per run, its chunks' starts, ascending
    /// @param chunkFirstSettingNanos per run and chunk, the earliest time of a setting of the type read from it
    static List<RecordingInfo.Setting> stampedAtChunkStarts(
            final List<RecordingInfo.Setting> history,
            final long[][] runChunkStarts,
            final long[][] chunkFirstSettingNanos,
            final long fileStartNanos
    ) {
        final List<RecordingInfo.Setting> out = new ArrayList<>(history.size() + 4);
        final Map<String, Long> firstByName = new TreeMap<>();
        for (final RecordingInfo.Setting s : history) {
            final long atNanos = chunkStartIfOpening(s.atNanos(), runChunkStarts, chunkFirstSettingNanos);
            out.add(atNanos == s.atNanos() ? s : new RecordingInfo.Setting(atNanos, s.name(), s.value()));
            firstByName.merge(s.name(), atNanos, Math::min);
        }
        firstByName.forEach((name, firstNanos) -> {
            if (firstNanos > fileStartNanos) {
                out.add(new RecordingInfo.Setting(fileStartNanos, name, null));
            }
        });
        return out;
    }

    /// The start of the chunk that a setting written at `atNanos` opened, else `atNanos`.
    private static long chunkStartIfOpening(
            final long atNanos,
            final long[][] runChunkStarts,
            final long[][] chunkFirstSettingNanos
    ) {
        for (int r = 0; r < runChunkStarts.length; r++) {
            final int chunk = chunkAt(runChunkStarts[r], atNanos);
            if (chunkFirstSettingNanos[r][chunk] == atNanos) {
                return runChunkStarts[r][chunk];
            }
        }
        return atNanos;
    }

    /// The last chunk that starts at or before `atNanos`, or the first.
    private static int chunkAt(final long[] chunkStarts, final long atNanos) {
        final int i = Arrays.binarySearch(chunkStarts, atNanos);
        return i >= 0 ? i : Math.max(-i - 2, 0);
    }

    /// A sink, and the events it failed on: a damaged constant pool can hand it nulls (R27).
    private static final class Target {
        final Sink sink;
        long failures;
        Exception firstFailure;

        Target(final Sink sink) {
            this.sink = sink;
        }

        void failed(final Exception e) {
            if (failures++ == 0) {
                firstFailure = e;
            }
        }
    }

    /// What is known of one event type.
    private static final class Dispatch {
        final String name;
        final int kind;
        final Target[] targets;
        /// Delivered wherever it lies in time (R26).
        final boolean context;
        long count;

        Dispatch(final String name, final int kind, final Target[] targets) {
            this.name = name;
            this.kind = kind;
            this.targets = targets;
            this.context = EventKinds.isContext(kind);
        }
    }

    /// The state of one read.
    private static final class Pass implements Consumer<RecordedEvent> {
        final Interner interner = new Interner();
        /// The sinks that want every event.
        final Target[] all;
        /// The type names the sinks ask for.
        final ObjList<String> subscribed = new ObjList<>();
        /// Names by event type id, of the run being read.
        final LongObjHashMap<String> typeNames = new LongObjHashMap<>(512);

        private final ObjObjHashMap<String, ObjList<Target>> sinksByName = new ObjObjHashMap<>(64);
        private final ObjObjHashMap<String, Dispatch> byName = new ObjObjHashMap<>(256);
        /// Bounded, as event types are new objects in each chunk.
        private final IdentityObjObjHashMap<EventType, Dispatch> byType = new IdentityObjObjHashMap<>(256);
        private final ObjObjHashMap<String, ObjObjHashMap<String, String>> settings = new ObjObjHashMap<>(256);
        /// Every setting by event type, cut to its changes as chunks pass (P5).
        private final ObjObjHashMap<String, ObjList<RecordingInfo.Setting>> settingHistory = new ObjObjHashMap<>(64);
        private final ObjHashSet<ThreadRef> threads = new ObjHashSet<>(256);
        /// Whether `--from` or `--to` was given; without them no event's time is tested (R26).
        private final boolean windowed;
        /// The chunks' starts when they ascend, else `null`: the places behind which history can be cut.
        private final long[] chunkStartsOrNull;
        /// The first of those chunks that no setting was read from yet.
        private int nextChunk = 1;
        /// Per run, its chunks' starts.
        private final long[][] runChunkStarts;
        /// Per run, whether it overlaps the window (R24).
        private final boolean[] reached;
        /// Per event type, run and chunk, the earliest time of a setting; `Long.MAX_VALUE` before any (R32).
        private final ObjObjHashMap<String, long[][]> firstSettingNanos = new ObjObjHashMap<>(64);
        /// The run being read.
        int run;
        private final long fromNanos;
        private final long toNanos;
        /// Every sink, in the order given.
        private final Target[] targets;
        /// The events that reached no sink (R28).
        private long unread;
        private Throwable firstUnread;

        void unread(final Throwable t) {
            if (unread++ == 0) {
                firstUnread = t;
            }
        }

        /// Adds the warnings of R28 and R27.
        void failures(final List<String> warnings) {
            if (unread > 0) {
                warnings.add(unread + " event(s) could not be read and are missing from every count and figure;"
                        + " the first failure: " + firstUnread);
            }
            for (final Target t : targets) {
                if (t.failures > 0) {
                    final String name = t.sink.getClass().getName();
                    warnings.add(name.substring(name.lastIndexOf('.') + 1) + " failed on " + t.failures
                            + " event(s): its figures may miss all or part of each, and the event counts include"
                            + " them" + (targets.length == 1 ? "" : "; the other collectors are not affected")
                            + "; the first failure: " + t.firstFailure);
                }
            }
        }

        Pass(
                final Sink[] sinks,
                final Interval span,
                final boolean windowed,
                final long[] chunkStartsOrNull,
                final List<Chunks> runs
        ) {
            this.windowed = windowed;
            this.chunkStartsOrNull = chunkStartsOrNull;
            runChunkStarts = new long[runs.size()][];
            reached = new boolean[runs.size()];
            for (int r = 0, n = runs.size(); r < n; r++) {
                final Chunks run = runs.get(r);
                reached[r] = run.startNanos() < span.end() && run.endNanos() > span.start();
                final List<Chunks.Header> headers = run.headers();
                runChunkStarts[r] = new long[headers.size()];
                for (int i = 0, m = headers.size(); i < m; i++) {
                    runChunkStarts[r][i] = headers.get(i).startNanos();
                }
            }
            fromNanos = span.start();
            toNanos = span.end();
            targets = new Target[sinks.length];
            final ObjList<Target> everything = new ObjList<>();
            for (int i = 0; i < sinks.length; i++) {
                final Target target = new Target(sinks[i]);
                targets[i] = target;
                if (sinks[i].eventTypes().isEmpty()) {
                    everything.add(target);
                } else {
                    for (final String t : sinks[i].eventTypes()) {
                        final int index = sinksByName.keyIndex(t);
                        (index < 0 ? sinksByName.valueAtQuick(index) : subscribe(t, index)).add(target);
                    }
                }
            }
            all = everything.isEmpty() ? NO_TARGETS : everything.toList().toArray(NO_TARGETS);
        }

        void subscribe(final String type) {
            final int index = sinksByName.keyIndex(type);
            if (index >= 0) {
                subscribe(type, index);
            }
        }

        private ObjList<Target> subscribe(final String type, final int index) {
            subscribed.add(type);
            return sinksByName.putAt(index, type, new ObjList<>(2));
        }

        @Override
        public void accept(@Transient final RecordedEvent e) {
            final EventType type = e.getEventType();
            final int index = byType.keyIndex(type);
            final Dispatch dispatch = index < 0 ? byType.valueAtQuick(index) : resolve(type, index);
            if (windowed && !dispatch.context && !inWindow(e)) {
                return;
            }
            final ThreadRef thread = interner.thread(e);
            if (dispatch.kind == EventKinds.ACTIVE_SETTING) {
                setting(e);
            }
            // Its thread and the event are counted once nothing of the reader's own can fail on it any more.
            if (thread != null) {
                final int t = threads.keyIndex(thread);
                if (t >= 0) {
                    threads.addAt(t, thread);
                }
            }
            dispatch.count++;
            final Target[] targets = dispatch.targets;
            for (int i = 0; i < targets.length; i++) {
                try {
                    targets[i].sink.accept(e, dispatch.kind);
                } catch (final Exception x) {
                    // Exception, not RuntimeException: a sink can throw a checked one undeclared, and the
                    // stream's handler would then keep the event from the sinks after it. An Error goes through.
                    targets[i].failed(x);
                }
            }
        }

        /// Whether the event overlaps the window (R26).
        private boolean inWindow(@Transient final RecordedEvent e) {
            final long startNanos = Events.startNanos(e);
            if (startNanos >= toNanos) {
                return false;
            }
            return startNanos >= fromNanos || Events.endNanos(e) > fromNanos;
        }

        /// Keeps a setting with its time. When a chunk's first one arrives, the history before that chunk is cut to
        /// its changes (P5): inside a chunk settings arrive out of time order, and a file joined out of order has no
        /// such point.
        private void setting(@Transient final RecordedEvent e) {
            final String owner = typeNames.get(e.getLong("id"));
            if (owner == null) {
                return;
            }
            final int index = settings.keyIndex(owner);
            final ObjObjHashMap<String, String> values = index < 0 ? settings.valueAtQuick(index)
                    : settings.putAt(index, owner, new ObjObjHashMap<>(16));
            final String name = e.getString("name");
            final String value = e.getString("value");
            values.put(name, value);
            final long atNanos = Events.startNanos(e);
            final int first = firstSettingNanos.keyIndex(owner);
            final long[] firstNanos = (first < 0 ? firstSettingNanos.valueAtQuick(first)
                    : firstSettingNanos.putAt(first, owner, noSettingYet()))[run];
            final int chunk = chunkAt(runChunkStarts[run], atNanos);
            firstNanos[chunk] = Math.min(firstNanos[chunk], atNanos);
            if (chunkStartsOrNull != null && nextChunk < chunkStartsOrNull.length
                    && atNanos >= chunkStartsOrNull[nextChunk]) {
                while (nextChunk < chunkStartsOrNull.length && atNanos >= chunkStartsOrNull[nextChunk]) {
                    nextChunk++;
                }
                compactBefore(chunkStartsOrNull[nextChunk - 1]);
            }
            final int at = settingHistory.keyIndex(owner);
            (at < 0 ? settingHistory.valueAtQuick(at) : settingHistory.putAt(at, owner, new ObjList<>(8)))
                    .add(new RecordingInfo.Setting(atNanos, name, value));
        }

        /// Whether the run is read (R24).
        boolean reaches(final int run) {
            return reached[run];
        }

        /// No setting read from any chunk.
        private long[][] noSettingYet() {
            final long[][] out = new long[runChunkStarts.length][];
            for (int r = 0; r < out.length; r++) {
                out[r] = new long[runChunkStarts[r].length];
                Arrays.fill(out[r], Long.MAX_VALUE);
            }
            return out;
        }

        /// `history` with each setting unknown from the start of a run whose first chunk wrote none (R32), so that no
        /// other run's value is read over it.
        private List<RecordingInfo.Setting> unknownWhereUnwritten(final String type,
                final List<RecordingInfo.Setting> history) {
            final long[][] firstNanos = firstSettingNanos.get(type);
            final ObjObjHashMap<String, String> names = settings.get(type);
            final List<RecordingInfo.Setting> out = new ArrayList<>(history);
            for (int run = 0; run < runChunkStarts.length; run++) {
                if (!reached[run] || firstNanos[run][0] != Long.MAX_VALUE) {
                    continue;
                }
                for (int v = 0, m = names.slots(); v < m; v++) {
                    if (names.hasKeyAtSlot(v)) {
                        out.add(new RecordingInfo.Setting(runChunkStarts[run][0], names.keyAtSlot(v), null));
                    }
                }
            }
            return out;
        }

        /// Cuts every history before `boundaryNanos` to its changes.
        private void compactBefore(final long boundaryNanos) {
            for (int slot = 0, n = settingHistory.slots(); slot < n; slot++) {
                if (!settingHistory.hasKeyAtSlot(slot)) {
                    continue;
                }
                final ObjList<RecordingInfo.Setting> history = settingHistory.valueAtSlot(slot);
                final List<RecordingInfo.Setting> before = new ArrayList<>();
                final List<RecordingInfo.Setting> after = new ArrayList<>();
                for (int i = 0, m = history.size(); i < m; i++) {
                    final RecordingInfo.Setting s = history.getQuick(i);
                    (s.atNanos() < boundaryNanos ? before : after).add(s);
                }
                history.clear();
                for (final RecordingInfo.Setting s : RecordingInfo.changesOnly(before)) {
                    history.add(s);
                }
                for (final RecordingInfo.Setting s : after) {
                    history.add(s);
                }
            }
        }

        /// The first sight of an [EventType] object: one hash of its name, then identity (P2).
        private Dispatch resolve(final EventType type, int index) {
            final String name = type.getName();
            final int byNameIndex = byName.keyIndex(name);
            Dispatch dispatch;
            if (byNameIndex < 0) {
                dispatch = byName.valueAtQuick(byNameIndex);
            } else {
                final ObjList<Target> targets = new ObjList<>(all.length + 2);
                for (final Target t : all) {
                    targets.add(t);
                }
                final ObjList<Target> named = sinksByName.get(name);
                if (named != null) {
                    targets.addAll(named);
                }
                dispatch = byName.putAt(byNameIndex, name, new Dispatch(name, EventKinds.kindOf(name),
                        targets.isEmpty() ? NO_TARGETS : targets.toList().toArray(NO_TARGETS)));
            }
            if (byType.size() >= Interner.IDENTITY_LIMIT) {
                byType.clear();
                index = byType.keyIndex(type);
            }
            return byType.putAt(index, type, dispatch);
        }

        Map<String, Long> eventCounts() {
            final Map<String, Long> counts = new HashMap<>(byName.size() * 2);
            for (int s = 0, n = byName.slots(); s < n; s++) {
                if (byName.hasKeyAtSlot(s)) {
                    final Dispatch d = byName.valueAtSlot(s);
                    counts.put(d.name, d.count);
                }
            }
            return counts;
        }

        Map<String, Map<String, String>> settings() {
            final Map<String, Map<String, String>> out = new HashMap<>(settings.size() * 2);
            for (int s = 0, n = settings.slots(); s < n; s++) {
                if (settings.hasKeyAtSlot(s)) {
                    final ObjObjHashMap<String, String> values = settings.valueAtSlot(s);
                    final Map<String, String> copy = new HashMap<>(values.size() * 2);
                    for (int v = 0, m = values.slots(); v < m; v++) {
                        if (values.hasKeyAtSlot(v)) {
                            copy.put(values.keyAtSlot(v), values.valueAtSlot(v));
                        }
                    }
                    out.put(settings.keyAtSlot(s), copy);
                }
            }
            return out;
        }

        /// Every setting, dated to where it starts to apply (R32).
        Map<String, List<RecordingInfo.Setting>> settingHistory(final long fileStartNanos) {
            final Map<String, List<RecordingInfo.Setting>> out = new HashMap<>(settingHistory.size() * 2);
            for (int s = 0, n = settingHistory.slots(); s < n; s++) {
                if (settingHistory.hasKeyAtSlot(s)) {
                    final String type = settingHistory.keyAtSlot(s);
                    final List<RecordingInfo.Setting> read = settingHistory.valueAtSlot(s).toList();
                    out.put(type, stampedAtChunkStarts(unknownWhereUnwritten(type, read), runChunkStarts,
                            firstSettingNanos.get(type), fileStartNanos));
                }
            }
            return out;
        }

        Set<ThreadRef> threads() {
            final Set<ThreadRef> out = new HashSet<>(threads.size() * 2);
            for (int s = 0, n = threads.slots(); s < n; s++) {
                if (threads.hasKeyAtSlot(s)) {
                    out.add(threads.keyAtSlot(s));
                }
            }
            return out;
        }
    }
}
