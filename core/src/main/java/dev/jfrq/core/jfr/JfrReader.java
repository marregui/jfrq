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

/**
 * One streaming pass over a recording that feeds every event to the sinks interested in
 * its type and collects the {@link RecordingInfo} on the way.
 *
 * <p>The pass goes through {@link EventStream} rather than {@code RecordingFile} because
 * the stream parser <em>skips</em> event types nobody subscribed to at the byte level,
 * instead of materialising them. A profile recording is dominated by events no analysis
 * reads ({@code jdk.GCPhaseParallel} alone can be most of the file), so for a filtered
 * read this is the difference between parsing the file and parsing a tenth of it.
 * Event objects are reused between callbacks ({@code setReuse(true)}), so sinks copy what
 * they keep, and delivery is in file order rather than time order
 * ({@code setOrdered(false)}); every sink sorts what it keeps at the end.
 *
 * <p>Per event, the reader resolves the {@link EventType} object once (by identity; the
 * parser hands out one instance per type per chunk) to the type's name, its
 * {@link EventKinds} tag, its counter and the sinks that want it, so the per-event path
 * hashes no strings (G-2.2).
 *
 * <p>Before the pass, the chunk headers are read directly ({@link Chunks}). They give the
 * recording's data span independently of which events are subscribed, and they reveal a
 * truncated, damaged or still-being-written file, which the JDK parser would otherwise
 * turn into a silently empty answer. Complete chunks behind a damaged one are read from a
 * temporary copy without it, because the parser reads nothing after the damage, and a file
 * that joins recordings is read one recording at a time from such a copy, so each is read
 * with its own event type ids. Consequences for {@link RecordingInfo}: event counts and
 * threads cover the event types that were read; the span is the file's own, taken from
 * the headers alone, so every command reports the same span for the same file (an event
 * that sticks out of it, such as a safepoint the final chunk rotation ends, is clipped by
 * the analyses like one that began before the recording). A read with an "everything"
 * sink (as {@code jfrq info} does) sees the whole file.
 *
 * <p>Sinks fail apart on an event. An exception from one sink's {@code accept} ends that event for that
 * sink only: the sinks after it still get the event, it keeps getting the later ones, and its
 * {@code finish} still runs. What it had added to its own state before it threw stays, so its
 * figures may hold part of the event; {@link RecordingInfo#warnings} names each sink that
 * failed, with how many events and the first failure. {@link RecordingInfo#eventCounts} counts
 * the events handed to the sinks, those a sink failed on included. An event the reader itself
 * cannot read is in no count and reaches no sink, with a warning of its own. An {@link Error},
 * or an exception from any other method of a sink, ends the read: a sink that cannot start or
 * finish has no figures to give.
 */
public final class JfrReader {

    private static final String ACTIVE_SETTING = EventKinds.nameOf(EventKinds.ACTIVE_SETTING);
    private static final Target[] NO_TARGETS = new Target[0];
    /** Consecutive chunks of one recording abut exactly; this only absorbs clock rounding. */
    private static final long JOIN_TOLERANCE_NANOS = 1_000_000L;

    /**
     * A consumer of events of the types it names. An empty set means every event. The
     * event object is the parser's flyweight, recycled after the call: a sink copies what
     * it keeps and never retains the event.
     */
    public interface Sink {
        Set<String> eventTypes();

        void accept(@Transient RecordedEvent event);

        /**
         * {@link #accept(RecordedEvent)} with the event type's {@link EventKinds} tag,
         * resolved once per type rather than per event; sinks that dispatch on the type
         * override this one and switch on the tag.
         */
        default void accept(@Transient final RecordedEvent event, final int kind) {
            accept(event);
        }

        /** Called before the first event with the interner to build stacks through. */
        default void begin(final Interner interner) {
        }

        /**
         * Called before the events of each run of the file, numbered from 0 in file order: a file
         * that joins recordings of different JVMs is read one run at a time, so every event between
         * two calls is the first call's run. A run the window does not reach is not announced.
         */
        default void run(final int run) {
        }

        /** Called once after the last event, with the recording facts now known. */
        default void finish(final RecordingInfo info) {
        }
    }

    private JfrReader() {
    }

    /**
     * How long the last {@link #read} spent in the sinks' {@code finish()}, which is where
     * every analysis happens; the rest of the read is parsing. Set per call, read by
     * {@code --timing} right after it, so a program that reads two recordings concurrently
     * gets one of the two numbers.
     */
    public static long analyseNanos() {
        return analyseNanos;
    }

    private static volatile long analyseNanos;

    /**
     * @throws IOException when the file is missing, is not a recording, holds no complete
     *                     chunk, or ends in a chunk that is still being written. The last
     *                     case is refused outright because the JDK parser does not fail on
     *                     it: it waits for the chunk to finish, forever.
     */
    public static RecordingInfo read(final Path file, final Sink... sinks) throws IOException {
        return read(file, Window.WHOLE, sinks);
    }

    /**
     * {@link #read(Path, Sink...)} of the part of the file {@code window} chooses, {@code [from, to)}:
     * an event that overlaps it is delivered (the sinks clip it to {@link RecordingInfo#span}), a
     * point event at {@code from} is in and one at {@code to} is out, and the events that describe
     * the recording ({@link EventKinds#isContext}) are delivered wherever they lie. The selection is
     * the reader's own: {@code EventStream.setEndTime} drops an event that starts inside the window
     * and ends after it, and {@code setStartTime} drops the settings a chunk carries at its start.
     *
     * @throws Window.Outside when the window does not overlap the file
     */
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
        final long length = Files.size(file);
        if (chunks.complete() == 0) {
            throw new IOException("recording holds no complete chunk: " + damage(chunks.damaged().getFirst(), length));
        }
        for (final Chunks.Damage d : chunks.damaged()) {
            warnings.add(damage(d, length) + "; " + chunks.complete() + " complete chunk(s) were read");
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
        final Path source = runs.size() == 1 && chunks.readableInPlace() ? file : Files.createTempFile("jfrq-", ".jfr");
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

    /**
     * What a damaged stretch of the file is and what it costs, in the terms a reader can
     * check: byte offsets, and the time span its header declares when it has one.
     */
    private static String damage(final Chunks.Damage d, final long length) {
        final boolean tail = d.end() == length;
        if (!d.hasHeader()) {
            return tail ? "the file is truncated: it ends " + d.length() + " bytes into a chunk header at byte "
                    + d.offset() + ", after the last complete chunk"
                    : "bytes " + d.offset() + " to " + d.end() + " are not a Flight Recorder chunk and were skipped";
        }
        final String chunk = "the chunk at byte " + d.offset() + ", recorded from "
                + Instant.ofEpochSecond(0, d.startNanos()) + " for " + Durations.format(d.durationNanos());
        return tail ? "the file is truncated: it ends inside " + chunk + ", whose events are missing"
                : chunk + ", is cut off or damaged (bytes " + d.offset() + " to " + d.end()
                        + ", then a complete chunk): its events are missing";
    }

    /** Starts run {@code run}: its threads are new to the interner, and every sink is told. */
    private static void announceRun(final Sink[] sinks, final Interner interner, final int run) {
        interner.run(run);
        for (final Sink s : sinks) {
            s.run(run);
        }
    }

    /** The pass itself, over a file the parser can read from end to end. */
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

    /**
     * The JVM starts each chunk of a recording where the previous one ended, so a chunk
     * that starts elsewhere joins files from different recordings, runs or JVMs (JFR files
     * concatenate): a hole with no data, or a chunk from before the previous one. Rates
     * over the span and silences across the join are then not facts about one run. A
     * damaged chunk in between counts as the previous one when its header declares a span
     * (a stretch with no header says nothing about time, and the pair is not judged), and
     * the time it covers is warned about on its own: the span includes it, no event does.
     */
    private static void joins(final Chunks chunks, final List<String> warnings) {
        final List<Chunks.Header> headers = chunks.headers();
        for (int i = 1, n = headers.size(); i < n; i++) {
            final Chunks.Header before = headers.get(i - 1);
            final Chunks.Header after = headers.get(i);
            final long start = after.startNanos();
            // A damaged chunk between two read ones is time the span covers and no event does.
            final long missing = start - before.endNanos();
            if (damagedBetween(chunks, before, after) && missing > JOIN_TOLERANCE_NANOS) {
                warnings.add("chunk " + (i + 1) + " of " + n + " follows " + Durations.format(missing)
                        + " of damaged chunks whose events are missing, so rates over the span are diluted and a "
                        + "silence across the hole is not a stall");
            }
            final long previousEnd = previousEnd(chunks, before, after);
            if (previousEnd == Nulls.LONG_NULL) {
                continue;
            }
            if (start < previousEnd - JOIN_TOLERANCE_NANOS) {
                warnings.add("chunk " + (i + 1) + " of " + n + " starts " + Durations.format(previousEnd - start)
                        + " before the previous one ends: the file joins recordings from different runs, so rates "
                        + "over the span and silences across the join describe no single run");
            } else if (start > previousEnd + JOIN_TOLERANCE_NANOS) {
                warnings.add("chunk " + (i + 1) + " of " + n + " starts " + Durations.format(start - previousEnd)
                        + " after the previous one ends: nothing was recorded in between (a restarted recording, "
                        + "or files from different runs joined), so rates over the span are diluted and a silence "
                        + "across the hole is not a stall");
            }
        }
    }

    /**
     * The complete chunks cut into runs: a run ends where the next chunk does not start where it
     * ends ({@link #joins}), so a file that joins recordings is read one recording at a time. The
     * parser reads the type ids of a chunk's metadata only when its metadata id changes, and two
     * JVMs can write the same metadata id over different type ids: read in one stream, the second
     * run's {@code jdk.ActiveSetting} would name its types by the first run's ids. Two runs whose
     * chunks abut within {@link #JOIN_TOLERANCE_NANOS} stay one run.
     */
    private static List<Chunks> runs(final Chunks chunks) {
        final List<Chunks> runs = new ArrayList<>(1);
        final List<Chunks.Header> headers = chunks.headers();
        int from = 0;
        for (int i = 1, n = headers.size(); i <= n; i++) {
            if (i == n
                    || Math.abs(headers.get(i).startNanos() - headers.get(i - 1).endNanos()) > JOIN_TOLERANCE_NANOS) {
                runs.add(new Chunks(headers.subList(from, i), List.of()));
                from = i;
            }
        }
        return runs;
    }

    /**
     * The chunk headers' start times when each starts at or after the one before it, as one
     * recording's chunks do; {@code null} for a file joined out of time order.
     */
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

    /**
     * Where the chunk before {@code after} ends: {@code before}, or the last damaged chunk
     * between the two; {@link Nulls#LONG_NULL} when the last stretch between them has no header.
     */
    private static long previousEnd(final Chunks chunks, final Chunks.Header before, final Chunks.Header after) {
        long end = before.endNanos();
        for (final Chunks.Damage d : chunks.damaged()) {
            if (d.offset() > before.offset() && d.offset() < after.offset()) {
                end = d.hasHeader() ? d.startNanos() + d.durationNanos() : Nulls.LONG_NULL;
            }
        }
        return end;
    }

    /**
     * One event type's settings as read, stamped where each starts to apply. A chunk writes every
     * setting a moment after it starts (14 ms into a JDK 25 recording, longer on a loaded machine), and
     * those describe it from its start, so the earliest settings of the type read from a chunk (also
     * where the type was registered partway through it) are stamped with the chunk's start; a change
     * written later in the chunk keeps its own time. A setting is unknown before the start of the first
     * chunk that wrote it: where that is after {@code fileStartNanos} (a run that wrote none of the
     * type's settings joined in front), a setting of value {@code null} at the file's start says so, and
     * no later run's value is read back over that part; any other run that wrote none has its own
     * ({@link Pass#unknownWhereUnwritten}).
     *
     * @param runChunkStarts         per run, its chunks' start times, ascending
     * @param chunkFirstSettingNanos per run and chunk, the earliest time a setting of the type was read from it
     */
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

    /** The start of the chunk a setting written at {@code atNanos} opened, else {@code atNanos}. */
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

    /** The chunk {@code atNanos} falls in: the last that starts at or before it, the first before them all. */
    private static int chunkAt(final long[] chunkStarts, final long atNanos) {
        final int i = Arrays.binarySearch(chunkStarts, atNanos);
        return i >= 0 ? i : Math.max(-i - 2, 0);
    }

    /** A sink of the read, and the events it failed on: a damaged constant pool can hand a sink nulls. */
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

    /** What the reader knows about one event type name: its tag, its count and its sinks. */
    private static final class Dispatch {
        final String name;
        final int kind;
        final Target[] targets;
        /** Delivered wherever it lies in time: it describes the recording ({@link EventKinds#isContext}). */
        final boolean context;
        long count;

        Dispatch(final String name, final int kind, final Target[] targets) {
            this.name = name;
            this.kind = kind;
            this.targets = targets;
            this.context = EventKinds.isContext(kind);
        }
    }

    /** The state of one read: everything the per-event callback touches, allocated once. */
    private static final class Pass implements Consumer<RecordedEvent> {
        final Interner interner = new Interner();
        /** Sinks that want every event. */
        final Target[] all;
        /** Event type names at least one sink asked for, in subscription order. */
        final ObjList<String> subscribed = new ObjList<>();
        /** Event type id (per the metadata event) to name, for {@code jdk.ActiveSetting}; one run's at a time. */
        final LongObjHashMap<String> typeNames = new LongObjHashMap<>(512);

        private final ObjObjHashMap<String, ObjList<Target>> sinksByName = new ObjObjHashMap<>(64);
        private final ObjObjHashMap<String, Dispatch> byName = new ObjObjHashMap<>(256);
        /** Bounded like the interner's identity caches: event types are per chunk. */
        private final IdentityObjObjHashMap<EventType, Dispatch> byType = new IdentityObjObjHashMap<>(256);
        private final ObjObjHashMap<String, ObjObjHashMap<String, String>> settings = new ObjObjHashMap<>(256);
        /**
         * Every setting by event type, with when it was written; cut to its changes as chunks pass
         * ({@link #setting}).
         */
        private final ObjObjHashMap<String, ObjList<RecordingInfo.Setting>> settingHistory = new ObjObjHashMap<>(64);
        private final ObjHashSet<ThreadRef> threads = new ObjHashSet<>(256);
        /**
         * {@code --from}/{@code --to} as nanoseconds; with {@code windowed} false the whole file is
         * read, with no time test.
         */
        private final boolean windowed;
        /**
         * The chunks' start times when every chunk starts at or after the one before it, else
         * {@code null}: where {@link #setting} may cut the history behind it.
         */
        private final long[] chunkStartsOrNull;
        /** The first chunk in {@link #chunkStartsOrNull} no setting has been read from yet. */
        private int nextChunk = 1;
        /** Per run ({@link JfrReader#runs}), its chunks' start times, which ascend: the chunks of a run abut. */
        private final long[][] runChunkStarts;
        /**
         * Per run, whether its chunks overlap {@code --from}/{@code --to}. A run outside the window is not
         * read: it has no event there, and its settings and flags, which every chunk carries whatever the
         * window, describe that run only.
         */
        private final boolean[] reached;
        /**
         * Per event type, then per run and chunk, the earliest time a setting of the type was written at,
         * {@link Long#MAX_VALUE} before any: the settings a chunk writes as it starts, or as the type is
         * registered partway through it, which describe it from its start.
         */
        private final ObjObjHashMap<String, long[][]> firstSettingNanos = new ObjObjHashMap<>(64);
        /** The run being read, an index into {@link #runChunkStarts}; set before each run's pass. */
        int run;
        private final long fromNanos;
        private final long toNanos;
        /** Every sink of the read, in the order given. */
        private final Target[] targets;
        /** Events that failed before they were handed to any sink, and the first failure. */
        private long unread;
        private Throwable firstUnread;

        void unread(final Throwable t) {
            if (unread++ == 0) {
                firstUnread = t;
            }
        }

        /** Adds to {@code warnings} what the failures of this pass leave out, and of whose figures. */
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

        /**
         * Whether {@code e} overlaps {@code [from, to)}: it starts before {@code to} and either ends
         * after {@code from} or, a point event, is at or after it. Two {@code Instant}s per event, on
         * a windowed read only.
         */
        private boolean inWindow(@Transient final RecordedEvent e) {
            final long startNanos = Events.startNanos(e);
            if (startNanos >= toNanos) {
                return false;
            }
            return startNanos >= fromNanos || Events.endNanos(e) > fromNanos;
        }

        /**
         * Settings can change between chunks; the last chunk's values are kept by name, and every
         * value is also kept with its time. Every chunk writes every setting again (752 per chunk in
         * a JDK 25 recording), so when a chunk's first setting arrives, the history before that
         * chunk's start is cut to its changes ({@link RecordingInfo#changesOnly}): in a file whose
         * chunks start in time order nothing later can fall before it. Inside a chunk the settings
         * arrive out of time order, and a file joined out of order has no such point, so there
         * nothing is cut. Each chunk's earliest setting time is kept for {@link JfrReader#stampedAtChunkStarts}.
         */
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

        /** Whether run {@code run} ({@link JfrReader#runs}) overlaps the window, and so is read. */
        boolean reaches(final int run) {
            return reached[run];
        }

        /** A {@link #firstSettingNanos} entry for a type first seen: no setting read in any chunk. */
        private long[][] noSettingYet() {
            final long[][] out = new long[runChunkStarts.length][];
            for (int r = 0; r < out.length; r++) {
                out[r] = new long[runChunkStarts[r].length];
                Arrays.fill(out[r], Long.MAX_VALUE);
            }
            return out;
        }

        /**
         * {@code history} of {@code type} with every setting unknown from the start of each run whose first
         * chunk did not write it: a run is read as it reads alone, so no value of another run, read before or
         * after it in the file, earlier or later in time, is read over it.
         */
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

        /** Cuts every type's history before {@code boundaryNanos} to its changes; the rest is kept as read. */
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

        /** First sight of an {@link EventType} object: one string hash, then identity. */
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

        /** Every setting by event type, stamped where it starts to apply ({@link JfrReader#stampedAtChunkStarts}). */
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
