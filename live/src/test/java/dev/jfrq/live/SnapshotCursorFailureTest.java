// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.live;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.management.ManagementFactory;
import java.lang.management.RuntimeMXBean;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Stream;
import javax.management.MBeanServerConnection;
import javax.management.remote.JMXConnector;
import jdk.jfr.Recording;
import jdk.management.jfr.FlightRecorderMXBean;
import jdk.management.jfr.RecordingInfo;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.jfrq.core.jfr.Chunks;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// A snapshot that fails, or delivers less than its window, moves the cursor only past what it delivered, and never
/// replaces an earlier file with a refused one. The snapshots are of this JVM's own recorder, through a stand-in for
/// the connection that cuts or holds the stream.
class SnapshotCursorFailureTest {

    // The JFR 2.0 chunk header alone has no readable events.
    private static final int HEADER_BYTES = 68;
    private static final String PID = Long.toString(ProcessHandle.current().pid());
    /// This JVM's start, which with the pid names its cursor.
    static final long START_MILLIS = ManagementFactory.getRuntimeMXBean().getStartTime();
    /// The whole stream, as the JVM sent it.
    static final Cut WHOLE = whole -> whole;
    /// The first chunk header only: a snapshot with no complete chunk.
    static final Cut HEADER_ONLY = whole -> Arrays.copyOf(whole, HEADER_BYTES);

    @TempDir
    Path dir;

    /// What the stand-in's `readStream` hands over, given the whole stream the JVM sent.
    @FunctionalInterface
    interface Cut {
        byte[] apply(byte[] whole) throws IOException;
    }

    /// The platform recorder, whose streams go through `cut` (read whole, then handed over in one block), and which
    /// adds each snapshot's requested start, or `-` for none, to `starts`.
    static FlightRecorderMXBean recorder(final AtomicReference<Cut> cut, final List<String> starts) {
        final FlightRecorderMXBean recorder = ManagementFactory.getPlatformMXBean(FlightRecorderMXBean.class);
        final Set<Long> read = ConcurrentHashMap.newKeySet();
        return (FlightRecorderMXBean) Proxy.newProxyInstance(FlightRecorderMXBean.class.getClassLoader(),
                new Class<?>[] {FlightRecorderMXBean.class}, (_, method, args) -> {
                    if (method.getName().equals("openStream")) {
                        final String start = ((Map<?, ?>) args[1]).get("startTime") instanceof final String s ? s : "-";
                        starts.add(start);
                    }
                    if (method.getName().equals("readStream")) {
                        final long id = (long) args[0];
                        if (!read.add(id)) {
                            return null;
                        }
                        final ByteArrayOutputStream whole = new ByteArrayOutputStream();
                        byte[] block;
                        while ((block = recorder.readStream(id)) != null) {
                            whole.write(block);
                        }
                        return cut.get().apply(whole.toByteArray());
                    }
                    try {
                        return method.invoke(recorder, args);
                    } catch (final InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    /// A connection to this JVM that goes through `recorder` for the flight recorder and closes nothing.
    static Jvm inProcess(final FlightRecorderMXBean recorder) throws ReflectiveOperationException {
        final JMXConnector connector = (JMXConnector) Proxy.newProxyInstance(JMXConnector.class.getClassLoader(),
                new Class<?>[] {JMXConnector.class}, (_, _, _) -> null);
        final Constructor<Jvm> constructor = Jvm.class.getDeclaredConstructor(String.class, JMXConnector.class,
                MBeanServerConnection.class, FlightRecorderMXBean.class, RuntimeMXBean.class);
        constructor.setAccessible(true);
        return constructor.newInstance(PID, connector, ManagementFactory.getPlatformMBeanServer(), recorder,
                ManagementFactory.getRuntimeMXBean());
    }

    private static RecordingInfo info(final Recording recording) {
        return ManagementFactory.getPlatformMXBean(FlightRecorderMXBean.class).getRecordings().stream()
                .filter(r -> r.getId() == recording.getId()).findFirst().orElseThrow();
    }

    /// A delta with no complete chunk is refused before the cursor moves, and the next one asks for the same window.
    @Test
    void aSnapshotWithNoCompleteChunkLeavesItsWindowToTheNext() throws Exception {
        final AtomicReference<Cut> cut = new AtomicReference<>(HEADER_ONLY);
        final List<String> starts = Collections.synchronizedList(new ArrayList<>());
        final Path state = Files.createDirectory(dir.resolve("state"));
        final Instant previousStop = Instant.now().minusSeconds(10);
        Cursor.load(state, PID, START_MILLIS).advance(Window.EVERYTHING, previousStop);
        final Path file = dir.resolve("failed.jfr");
        try (final Jvm jvm = inProcess(recorder(cut, starts));
             final Recording recording = new Recording();
             final PrintStream err = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8)) {
            recording.start();
            final RecordingInfo info = info(recording);
            assertThrows(IOException.class, () -> Snapshots.take(jvm, "delta", info, state, file, false, err));
            assertFalse(Files.exists(file));
            assertEquals(previousStop.plusMillis(1), Cursor.load(state, PID, START_MILLIS).next());
            cut.set(WHOLE);
            final Snapshots.Taken retry = Snapshots.take(jvm, "delta", info, state, file, false, err);
            assertEquals(previousStop.plusMillis(1), retry.window().begin());
            assertTrue(retry.chunks().complete() > 0);
        }
        assertEquals(List.of(previousStop.plusMillis(1).toString(), previousStop.plusMillis(1).toString()), starts);
    }

    /// A refused snapshot to a name that holds an earlier good snapshot, as `--out` does, leaves that file as it was.
    @Test
    void aRefusedSnapshotLeavesTheEarlierFileAtItsName() throws Exception {
        final AtomicReference<Cut> cut = new AtomicReference<>(WHOLE);
        final Path state = Files.createDirectory(dir.resolve("state"));
        final Path file = dir.resolve("keep.jfr");
        try (final Jvm jvm = inProcess(recorder(cut, Collections.synchronizedList(new ArrayList<>())));
             final Recording recording = new Recording();
             final PrintStream err = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8)) {
            recording.start();
            final RecordingInfo info = info(recording);
            Snapshots.take(jvm, "full", info, state, file, true, err);
            final byte[] good = Files.readAllBytes(file);
            final Instant next = Cursor.load(state, PID, START_MILLIS).next();
            cut.set(HEADER_ONLY);
            assertThrows(IOException.class, () -> Snapshots.take(jvm, "delta", info, state, file, true, err));
            assertArrayEquals(good, Files.readAllBytes(file));
            assertEquals(next, Cursor.load(state, PID, START_MILLIS).next());
        }
    }

    /// A `full` with no complete chunk leaves the JVM without a cursor, and an `again` leaves the window it repeats.
    @Test
    void aRefusedFullOrAgainMovesNothing() throws Exception {
        final AtomicReference<Cut> cut = new AtomicReference<>(HEADER_ONLY);
        final Path state = Files.createDirectory(dir.resolve("state"));
        try (final Jvm jvm = inProcess(recorder(cut, Collections.synchronizedList(new ArrayList<>())));
             final Recording recording = new Recording();
             final PrintStream err = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8)) {
            recording.start();
            final RecordingInfo info = info(recording);
            assertThrows(IOException.class, () -> Snapshots.take(jvm, "full", info, state, dir.resolve("f.jfr"), false,
                    err));
            assertNull(Cursor.load(state, PID, START_MILLIS).next());
            assertFalse(Files.exists(dir.resolve("f.jfr")));
            final Instant previousStop = Instant.now().minusSeconds(10);
            Cursor.load(state, PID, START_MILLIS).advance(Window.EVERYTHING, previousStop);
            assertThrows(IOException.class, () -> Snapshots.take(jvm, "again", info, state, dir.resolve("a.jfr"), false,
                    err));
            final Cursor after = Cursor.load(state, PID, START_MILLIS);
            assertEquals(new Window(null, previousStop), after.lastWindow());
            assertEquals(previousStop.plusMillis(1), after.next());
            assertFalse(Files.exists(dir.resolve("a.jfr")));
        }
    }

    /// A stream cut inside its second chunk moves the cursor to the end of the first, so the next delta asks for the
    /// chunks it lost.
    @Test
    void aSnapshotCutShortMovesTheCursorOnlyPastItsCompleteChunks() throws Exception {
        final AtomicReference<Cut> cut = new AtomicReference<>(whole -> {
            final List<Chunks.Header> headers = Chunks.scan(Files.write(dir.resolve("whole.jfr"), whole)).headers();
            assertTrue(headers.size() >= 2, headers.toString());
            final Chunks.Header second = headers.get(1);
            return Arrays.copyOf(whole, (int) (second.offset() + second.size() / 2));
        });
        final Path state = Files.createDirectory(dir.resolve("state"));
        Cursor.load(state, PID, START_MILLIS).advance(Window.EVERYTHING, Instant.now().minusSeconds(10));
        try (final Jvm jvm = inProcess(recorder(cut, Collections.synchronizedList(new ArrayList<>())));
             final Recording recording = new Recording();
             final PrintStream err = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8)) {
            recording.start();
            // A recording that starts or stops while another runs ends the chunk being written.
            try (final Recording rotate = new Recording()) {
                rotate.start();
                rotate.stop();
            }
            final Snapshots.Taken taken = Snapshots.take(jvm, "delta", info(recording), state, dir.resolve("cut.jfr"),
                    false, err);
            assertTrue(taken.chunks().isTruncated());
            assertEquals(1, taken.chunks().complete());
            final Instant firstEnd = Instant.ofEpochSecond(0, taken.chunks().headers().getFirst().endNanos());
            final Instant next = Cursor.load(state, PID, START_MILLIS).next();
            assertEquals(firstEnd.plusMillis(1), next);
            assertNotEquals(taken.snapshot().stop().plusMillis(1), next);
        }
    }

    /// A snapshot whose caller gave up on it (its connection swallowed the interrupt and answered late) does not move
    /// the cursor when it ends, and leaves no file.
    @Test
    void aSnapshotItsCallerGaveUpOnMovesNothing() throws Exception {
        final CountDownLatch reached = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicReference<Cut> cut = new AtomicReference<>(whole -> {
            reached.countDown();
            final long deadlineNanos = System.nanoTime() + TimeUnit.MINUTES.toNanos(1);
            boolean released = false;
            while (!released && deadlineNanos - System.nanoTime() > 0) {
                try {
                    released = release.await(deadlineNanos - System.nanoTime(), TimeUnit.NANOSECONDS);
                } catch (final InterruptedException _) {
                    // Dropped on purpose: a remote call that does not stop on an interrupt, which is what the
                    // bound cannot rely on.
                }
            }
            return whole;
        });
        final Path state = Files.createDirectory(dir.resolve("state"));
        final Instant previousStop = Instant.now().minusSeconds(10);
        Cursor.load(state, PID, START_MILLIS).advance(Window.EVERYTHING, previousStop);
        final Path file = dir.resolve("late.jfr");
        try (final Jvm jvm = inProcess(recorder(cut, Collections.synchronizedList(new ArrayList<>())));
             final Recording recording = new Recording();
             final PrintStream err = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8)) {
            recording.start();
            final RecordingInfo info = info(recording);
            final Jvm.Gate gate = new Jvm.Gate();
            final AtomicReference<Throwable> thrown = new AtomicReference<>();
            final Thread caller = Thread.ofVirtual().name("test caller of the window's snapshot").start(() -> {
                try {
                    Jvm.within(() -> Snapshots.take(jvm, "delta", info, state, file, false, err, Cursor.NO_LIMIT_NANOS,
                            gate),
                            Duration.ofMinutes(1), "the window's snapshot", gate);
                } catch (final IOException | RuntimeException e) {
                    thrown.set(e);
                }
            });
            assertTrue(reached.await(1, TimeUnit.MINUTES));
            // The snapshot is inside readStream, short of its gate: its caller gives up on it there.
            caller.interrupt();
            assertTrue(caller.join(Duration.ofMinutes(1)));
            assertInstanceOf(IOException.class, thrown.get());
            release.countDown();
            awaitUnlocked(state, err);
        }
        assertEquals(previousStop.plusMillis(1), Cursor.load(state, PID, START_MILLIS).next());
        assertFalse(Files.exists(file));
    }

    /// A snapshot whose bound expires after it passed its gate is still the window's answer: the caller gets it, and
    /// the cursor has moved past it, as when it answers in time.
    @Test
    void aSnapshotWhoseBoundExpiresPastItsGateIsTheAnswer() throws Exception {
        final AtomicReference<Cut> cut = new AtomicReference<>(WHOLE);
        final Path state = Files.createDirectory(dir.resolve("state"));
        final Instant previousStop = Instant.now().minusSeconds(10);
        Cursor.load(state, PID, START_MILLIS).advance(Window.EVERYTHING, previousStop);
        final Path file = dir.resolve("committed.jfr");
        try (final Jvm jvm = inProcess(recorder(cut, Collections.synchronizedList(new ArrayList<>())));
             final Recording recording = new Recording();
             final PrintStream err = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8)) {
            recording.start();
            final RecordingInfo info = info(recording);
            final Jvm.Gate gate = new Jvm.Gate();
            // Committed before the bound can expire, so the expiry lands after the commit whatever the timing; the
            // snapshot and its cursor save then run while the caller waits for them.
            assertTrue(gate.commit());
            final Thread caller = Thread.currentThread();
            final Snapshots.Taken taken = Jvm.within(() -> {
                awaitUntimedWait(caller);
                return Snapshots.take(jvm, "delta", info, state, file, false, err, Cursor.NO_LIMIT_NANOS,
                            gate);
            }, Duration.ofMillis(1), "the window's snapshot", gate);
            assertEquals(previousStop.plusMillis(1), taken.window().begin());
            assertEquals(taken.snapshot().stop().plusMillis(1), Cursor.load(state, PID, START_MILLIS).next());
            assertTrue(Files.exists(file));
            // The lock was free: the time its files took is not put down to another process.
            assertEquals(0, gate.lockWaitNanos());
        }
    }

    /// A stream damaged inside its second chunk, with whole chunks after the damage, moves the cursor to the end of the
    /// first: the damaged chunk's time is asked for again.
    @Test
    void aSnapshotDamagedMidFileMovesTheCursorOnlyPastTheChunksAheadOfTheDamage() throws Exception {
        final AtomicReference<Cut> cut = new AtomicReference<>(whole -> {
            final List<Chunks.Header> headers = chunks(whole);
            return join(Arrays.copyOf(whole, lastConstantPool(whole, headers.get(1))),
                    Arrays.copyOfRange(whole, (int) headers.get(2).offset(), whole.length));
        });
        final Path state = Files.createDirectory(dir.resolve("state"));
        Cursor.load(state, PID, START_MILLIS).advance(Window.EVERYTHING, Instant.now().minusSeconds(10));
        try (final Jvm jvm = inProcess(recorder(cut, Collections.synchronizedList(new ArrayList<>())));
             final Recording recording = new Recording();
             final PrintStream err = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8)) {
            recording.start();
            endChunk();
            endChunk();
            final Snapshots.Taken taken = Snapshots.take(jvm, "delta", info(recording), state,
                    dir.resolve("damaged.jfr"), false, err);
            final Chunks chunks = taken.chunks();
            assertEquals(1, chunks.damaged().size());
            assertTrue(chunks.complete() >= 2, chunks.toString());
            assertTrue(chunks.headers().getLast().offset() > chunks.damaged().getFirst().offset());
            final Instant firstEnd = Instant.ofEpochSecond(0, chunks.headers().getFirst().endNanos());
            assertEquals(firstEnd.plusMillis(1), Cursor.load(state, PID, START_MILLIS).next());
        }
    }

    /// A stream damaged inside its first chunk holds no complete chunk ahead of the damage, though whole ones follow
    /// it: it is refused before it is written and before the cursor moves.
    @Test
    void aSnapshotDamagedInItsFirstChunkIsRefused() throws Exception {
        final AtomicReference<Cut> cut = new AtomicReference<>(whole -> {
            final List<Chunks.Header> headers = chunks(whole);
            return join(Arrays.copyOf(whole, lastConstantPool(whole, headers.getFirst())),
                    Arrays.copyOfRange(whole, (int) headers.get(1).offset(), whole.length));
        });
        final Path state = Files.createDirectory(dir.resolve("state"));
        final Instant previousStop = Instant.now().minusSeconds(10);
        Cursor.load(state, PID, START_MILLIS).advance(Window.EVERYTHING, previousStop);
        final Path file = dir.resolve("refused.jfr");
        try (final Jvm jvm = inProcess(recorder(cut, Collections.synchronizedList(new ArrayList<>())));
             final Recording recording = new Recording();
             final PrintStream err = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8)) {
            recording.start();
            endChunk();
            endChunk();
            final RecordingInfo info = info(recording);
            assertThrows(IOException.class, () -> Snapshots.take(jvm, "delta", info, state, file, false, err));
        }
        assertFalse(Files.exists(file));
        assertEquals(previousStop.plusMillis(1), Cursor.load(state, PID, START_MILLIS).next());
    }

    /// A snapshot whose clone does not close leaves an earlier file at its name as it was, and the cursor where it was.
    @Test
    void aSnapshotWhoseCloneDoesNotCloseLeavesTheEarlierFile() throws Exception {
        final AtomicBoolean failClose = new AtomicBoolean();
        final Path state = Files.createDirectory(dir.resolve("state"));
        final Path file = dir.resolve("keep.jfr");
        final FlightRecorderMXBean recorder = recorder(new AtomicReference<>(WHOLE),
                Collections.synchronizedList(new ArrayList<>()));
        try (final Jvm jvm = inProcess(failingClose(recorder, failClose));
             final Recording recording = new Recording();
             final PrintStream err = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8)) {
            recording.start();
            final RecordingInfo info = info(recording);
            Snapshots.take(jvm, "full", info, state, file, true, err);
            final byte[] good = Files.readAllBytes(file);
            final Instant next = Cursor.load(state, PID, START_MILLIS).next();
            failClose.set(true);
            assertThrows(IOException.class, () -> Snapshots.take(jvm, "delta", info, state, file, true, err));
            assertArrayEquals(good, Files.readAllBytes(file));
            assertEquals(next, Cursor.load(state, PID, START_MILLIS).next());
        }
    }

    /// A `delta --out` over an earlier snapshot whose cursor cannot be saved, the state directory not writable, exits 1
    /// naming the cursor save, and leaves the earlier file and the cursor as they were, with nothing beside them.
    @Test
    void aCursorThatCannotBeSavedLeavesTheEarlierOutFile() throws Exception {
        final Path state = Files.createDirectory(dir.resolve("state"));
        final Path file = dir.resolve("previous.jfr");
        try (final Recording recording = new Recording()) {
            recording.setName("cursor-save-" + System.nanoTime());
            recording.start();
            final LiveTest.Run full = LiveTest.run(saving("full", recording, state, file));
            assertEquals(0, full.status(), full.err());
            final byte[] earlier = Files.readAllBytes(file);
            final Path cursor = Cursor.load(state, PID, START_MILLIS).file();
            final byte[] saved = Files.readAllBytes(cursor);
            final LiveTest.Run delta;
            try (final Closeable _ = readOnly(state)) {
                delta = LiveTest.run(saving("delta", recording, state, file));
            }
            assertEquals(1, delta.status(), delta.err());
            // The line the user reads says what failed; it is the output under test, not a branch on a message.
            assertTrue(delta.err().contains("the cursor could not be saved to " + cursor), delta.err());
            assertArrayEquals(earlier, Files.readAllBytes(file));
            assertArrayEquals(saved, Files.readAllBytes(cursor));
        }
        assertEquals(List.of("previous.jfr", "state"), names(dir));
    }

    /// A snapshot that continues is a `full` with no cursor and a `delta` with one. When its cursor cannot be saved,
    /// the earlier file and the cursor stay as they were, and the next one is a `delta` of the same start.
    @Test
    void aContinuingSnapshotThatDoesNotCountIsTakenAgainFromTheSameStart() throws Exception {
        final Path state = Files.createDirectory(dir.resolve("state"));
        final Path file = dir.resolve("window.jfr");
        final List<String> starts = Collections.synchronizedList(new ArrayList<>());
        try (final Jvm jvm = inProcess(recorder(new AtomicReference<>(WHOLE), starts));
             final Recording recording = new Recording();
             final PrintStream err = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8)) {
            recording.start();
            final RecordingInfo info = info(recording);
            final Snapshots.Taken first = Snapshots.take(jvm, Snapshots.CONTINUE, info, state, file, true, err);
            assertEquals("full", first.command());
            assertEquals(Window.EVERYTHING, first.window());
            final Instant next = first.snapshot().stop().plusMillis(1);
            final byte[] earlier = Files.readAllBytes(file);
            final byte[] saved = Files.readAllBytes(first.cursor().file());
            try (final Closeable _ = readOnly(state)) {
                assertThrows(IOException.class,
                        () -> Snapshots.take(jvm, Snapshots.CONTINUE, info, state, file, true, err));
            }
            assertArrayEquals(earlier, Files.readAllBytes(file));
            assertArrayEquals(saved, Files.readAllBytes(first.cursor().file()));
            final Snapshots.Taken retry = Snapshots.take(jvm, Snapshots.CONTINUE, info, state, file, true, err);
            assertEquals("delta", retry.command());
            assertEquals(new Window(next, null), retry.window());
            assertEquals(List.of("-", next.toString(), next.toString()), starts);
            assertEquals(retry.snapshot().stop().plusMillis(1), Cursor.load(state, PID, START_MILLIS).next());
            // An explicit full is still everything, whatever the cursor says.
            assertEquals(Window.EVERYTHING, Snapshots.take(jvm, "full", info, state, file, true, err).window());
            assertEquals("-", starts.getLast());
        }
        assertEquals(List.of("state", "window.jfr"), names(dir));
    }

    /// The same failure with no earlier file at `--out` leaves no file there.
    @Test
    void aCursorThatCannotBeSavedLeavesNoNewFile() throws Exception {
        final Path state = Files.createDirectory(dir.resolve("state"));
        final Path first = dir.resolve("first.jfr");
        final Path second = dir.resolve("second.jfr");
        try (final Recording recording = new Recording()) {
            recording.setName("cursor-save-" + System.nanoTime());
            recording.start();
            final LiveTest.Run full = LiveTest.run(saving("full", recording, state, first));
            assertEquals(0, full.status(), full.err());
            final LiveTest.Run delta;
            try (final Closeable _ = readOnly(state)) {
                delta = LiveTest.run(saving("delta", recording, state, second));
            }
            assertEquals(1, delta.status(), delta.err());
            assertTrue(delta.err().contains("the cursor could not be saved to "), delta.err());
        }
        assertFalse(Files.exists(second));
        assertEquals(List.of("first.jfr", "state"), names(dir));
    }

    /// The same failure with a link at `--out` whose target does not exist leaves the link as it was: the earlier
    /// entry is the link itself, not what it points to.
    @Test
    void aCursorThatCannotBeSavedLeavesADanglingOutLink() throws Exception {
        final Path state = Files.createDirectory(dir.resolve("state"));
        final Path first = dir.resolve("first.jfr");
        final Path absent = dir.resolve("absent.jfr");
        final Path link = Files.createSymbolicLink(dir.resolve("link.jfr"), absent);
        try (final Recording recording = new Recording()) {
            recording.setName("cursor-save-" + System.nanoTime());
            recording.start();
            final LiveTest.Run full = LiveTest.run(saving("full", recording, state, first));
            assertEquals(0, full.status(), full.err());
            final LiveTest.Run delta;
            try (final Closeable _ = readOnly(state)) {
                delta = LiveTest.run(saving("delta", recording, state, link));
            }
            assertEquals(1, delta.status(), delta.err());
            assertTrue(delta.err().contains("the cursor could not be saved to "), delta.err());
        }
        assertEquals(absent, Files.readSymbolicLink(link));
        assertEquals(List.of("first.jfr", "link.jfr", "state"), names(dir));
    }

    /// A snapshot that counts replaces the earlier file at its name, and no kept copy of that file is left beside it.
    @Test
    void aSnapshotThatCountsReplacesTheEarlierFileAndKeepsNoCopy() throws Exception {
        final Path state = Files.createDirectory(dir.resolve("state"));
        final Path file = Files.writeString(dir.resolve("previous.jfr"), "an earlier snapshot");
        try (final Jvm jvm = inProcess(recorder(new AtomicReference<>(WHOLE),
                     Collections.synchronizedList(new ArrayList<>())));
             final Recording recording = new Recording();
             final PrintStream err = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8)) {
            recording.start();
            final Snapshots.Taken taken = Snapshots.take(jvm, "full", info(recording), state, file, true, err);
            assertEquals(taken.snapshot().bytes(), Files.size(file));
            assertTrue(Chunks.scan(file).complete() > 0);
            assertEquals(taken.snapshot().stop().plusMillis(1), Cursor.load(state, PID, START_MILLIS).next());
        }
        assertEquals(List.of("previous.jfr", "state"), names(dir));
    }

    /// When the earlier file cannot be put back (its directory turned read-only after the move), the failure names
    /// both its name and the sibling it is kept under, and it is kept there whole.
    @Test
    void anEarlierFileThatCannotBePutBackIsNamedWhereItIsKept() throws Exception {
        final Path out = Files.createDirectory(dir.resolve("out"));
        final Path file = Files.writeString(out.resolve("previous.jfr"), "an earlier snapshot");
        final FlightRecorderMXBean fr = ManagementFactory.getPlatformMXBean(FlightRecorderMXBean.class);
        final AtomicReference<Closeable> writable = new AtomicReference<>();
        final IOException failed;
        try (final Recording recording = new Recording();
             final PrintStream err = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8)) {
            recording.start();
            try {
                failed = assertThrows(IOException.class, () -> Snapshot.take(fr, PID, recording.getId(),
                        Window.EVERYTHING, file, true, _ -> {
                        }, new Jvm.Gate(), _ -> {
                            writable.set(readOnly(out));
                            throw new IOException("the cursor was not saved");
                        }, err));
            } finally {
                if (writable.get() != null) {
                    writable.get().close();
                }
            }
        }
        final List<String> names = names(out);
        assertEquals(2, names.size(), names.toString());
        assertTrue(names.get(0).startsWith(".previous.jfr.") && names.get(0).endsWith(".keep"), names.toString());
        final Path kept = out.resolve(names.get(0));
        assertEquals("an earlier snapshot", Files.readString(kept, StandardCharsets.UTF_8));
        assertTrue(Chunks.scan(file).complete() > 0);
        // What the user reads must say where the earlier file is, to put it back by hand: in its own words, as the
        // filesystem's error may name both paths or neither.
        final String said = Live.failure(failed);
        assertTrue(said.contains("could not be put back at " + file + "; it is kept at " + kept), said);
    }

    /// A directory at the target is refused and kept as it was, whether the snapshot may replace an earlier file or
    /// not: it is never renamed away to make room.
    @Test
    void aDirectoryAtTheTargetIsRefusedAndKept() throws Exception {
        final Path target = Files.createDirectory(dir.resolve("existing-output"));
        Files.writeString(target.resolve("inside.txt"), "kept");
        for (final boolean replace : new boolean[] {true, false}) {
            final Snapshot.Cleanup cleanup = new Snapshot.Cleanup(answersNothing(), "4242", new Jvm.Gate());
            final Path part = Files.writeString(cleanup.temporary(target), "a new snapshot");
            final IOException refused = assertThrows(IOException.class, () -> cleanup.place(part, target, replace));
            // The line the user reads names the directory in plain words, not a rename between two hidden names.
            final String said = Live.failure(refused);
            assertTrue(said.contains(target + " is a directory: name a file"), said);
            assertEquals("kept", Files.readString(target.resolve("inside.txt"), StandardCharsets.UTF_8));
            Files.delete(part);
        }
        assertEquals(List.of("existing-output"), names(dir));
        assertEquals(List.of("inside.txt"), names(target));
    }

    /// Stopped after the snapshot is in place and before it commits to its count, the shutdown hook puts the earlier
    /// file back, or, with none, removes the new one.
    @Test
    void aStopBeforeTheSnapshotCountsPutsTheEarlierFileBack() throws Exception {
        final Path file = Files.writeString(dir.resolve("previous.jfr"), "an earlier snapshot");
        final Snapshot.Cleanup cleanup = new Snapshot.Cleanup(answersNothing(), "4242", new Jvm.Gate());
        cleanup.place(Files.writeString(cleanup.temporary(file), "a new snapshot"), file, true);
        assertEquals("a new snapshot", Files.readString(file, StandardCharsets.UTF_8));
        final ByteArrayOutputStream err = new ByteArrayOutputStream();
        cleanup.abandon(new PrintStream(err, true, StandardCharsets.UTF_8), Duration.ofSeconds(30));
        assertEquals("", err.toString(StandardCharsets.UTF_8));
        assertEquals("an earlier snapshot", Files.readString(file, StandardCharsets.UTF_8));

        final Path fresh = dir.resolve("fresh.jfr");
        final Snapshot.Cleanup first = new Snapshot.Cleanup(answersNothing(), "4242", new Jvm.Gate());
        first.place(Files.writeString(first.temporary(fresh), "a new snapshot"), fresh, true);
        first.abandon(new PrintStream(err, true, StandardCharsets.UTF_8), Duration.ofSeconds(30));
        assertEquals("", err.toString(StandardCharsets.UTF_8));
        assertEquals(List.of("previous.jfr"), names(dir));
    }

    /// Stopped after the snapshot committed to its count, the shutdown hook leaves the snapshot to it and waits: a
    /// count that finishes in time leaves the new snapshot and nothing to say.
    @Test
    void aStopAfterTheSnapshotCommittedWaitsForItsCount() throws Exception {
        final Path file = Files.writeString(dir.resolve("previous.jfr"), "an earlier snapshot");
        final Jvm.Gate gate = new Jvm.Gate();
        final Snapshot.Cleanup cleanup = new Snapshot.Cleanup(answersNothing(), "4242", gate);
        cleanup.place(Files.writeString(cleanup.temporary(file), "a new snapshot"), file, true);
        assertTrue(gate.commit());
        final ByteArrayOutputStream err = new ByteArrayOutputStream();
        final PrintStream to = new PrintStream(err, true, StandardCharsets.UTF_8);
        final Thread hook = Thread.ofPlatform().name("test shutdown hook").start(
                () -> cleanup.abandon(to, Duration.ofMinutes(1)));
        awaitTimedWaitOrEnd(hook);
        cleanup.counted(to);
        assertTrue(hook.join(Duration.ofMinutes(1)));
        assertEquals("", err.toString(StandardCharsets.UTF_8));
        assertEquals("a new snapshot", Files.readString(file, StandardCharsets.UTF_8));
        assertEquals(List.of("previous.jfr"), names(dir));
    }

    /// A count that does not finish before the hook's time is up gets the earlier file named where it is kept.
    @Test
    void aStopAfterTheSnapshotCommittedNamesTheKeptFileWhenItsCountIsLate() throws Exception {
        final Path file = Files.writeString(dir.resolve("previous.jfr"), "an earlier snapshot");
        final Jvm.Gate gate = new Jvm.Gate();
        final Snapshot.Cleanup cleanup = new Snapshot.Cleanup(answersNothing(), "4242", gate);
        cleanup.place(Files.writeString(cleanup.temporary(file), "a new snapshot"), file, true);
        assertTrue(gate.commit());
        final ByteArrayOutputStream err = new ByteArrayOutputStream();
        cleanup.abandon(new PrintStream(err, true, StandardCharsets.UTF_8), Duration.ofMillis(200));
        final List<String> names = names(dir);
        assertEquals(2, names.size(), names.toString());
        assertEquals("jfrq-live: the snapshot " + file + " was still moving its cursor after 200 ms; "
                + "the earlier file is"
                + " kept at " + dir.resolve(names.get(0)) + "\n", err.toString(StandardCharsets.UTF_8));
        assertEquals("an earlier snapshot", Files.readString(dir.resolve(names.get(0)), StandardCharsets.UTF_8));
    }

    /// The arguments of `jfrq-live <pid> <command>` saving `recording` to `file`, with its cursor in `state`.
    private static String[] saving(final String command, final Recording recording, final Path state, final Path file) {
        return new String[] {PID, command, "--recording", recording.getName(), "--state", state.toString(), "--out",
            file.toString()};
    }

    /// Whether this platform has the POSIX permissions; Windows has not, and its read-only attribute does not stop a
    /// directory taking new files, so `readOnly` uses an access control list there.
    private static boolean posixPermissions() {
        return !System.getProperty("os.name", "").startsWith("Windows");
    }

    /// Makes `directory` readable and not writable, as a state directory on a read-only volume is, until the returned
    /// handle is closed. Where there are no POSIX permissions, a deny entry for the owner is put first in the access
    /// control list: it refuses new files (`ADD_FILE`, which is `WRITE_DATA` on a directory) and new subdirectories
    /// (`ADD_SUBDIRECTORY`, which is `APPEND_DATA`) and removals through the directory (`DELETE_CHILD`), as `r-x` does,
    /// and is first because the first entry that matches decides.
    /// Files already in the directory keep their own entries, so an existing lock file can still be opened.
    static Closeable readOnly(final Path directory) throws IOException {
        if (posixPermissions()) {
            final Set<PosixFilePermission> was = Files.getPosixFilePermissions(directory);
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("r-xr-xr-x"));
            return () -> Files.setPosixFilePermissions(directory, was);
        }
        final AclFileAttributeView view = Files.getFileAttributeView(directory, AclFileAttributeView.class);
        final List<AclEntry> was = view.getAcl();
        final List<AclEntry> denying = new ArrayList<>(was.size() + 1);
        denying.add(AclEntry.newBuilder()
                .setType(AclEntryType.DENY)
                .setPrincipal(view.getOwner())
                .setPermissions(AclEntryPermission.ADD_FILE, AclEntryPermission.ADD_SUBDIRECTORY,
                        AclEntryPermission.DELETE_CHILD)
                .build());
        denying.addAll(was);
        view.setAcl(denying);
        return () -> view.setAcl(was);
    }

    /// The names in `directory`, hidden ones included, sorted.
    private static List<String> names(final Path directory) throws IOException {
        try (final Stream<Path> list = Files.list(directory)) {
            return list.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    /// A recorder whose every call returns nothing: the shutdown hook's own JMX calls have nothing to close.
    private static FlightRecorderMXBean answersNothing() {
        return (FlightRecorderMXBean) Proxy.newProxyInstance(FlightRecorderMXBean.class.getClassLoader(),
                new Class<?>[] {FlightRecorderMXBean.class}, (_, _, _) -> null);
    }

    /// Waits, with backoff and up to a minute, until `thread` waits with a timeout or has ended.
    private static void awaitTimedWaitOrEnd(final Thread thread) {
        final long deadlineNanos = System.nanoTime() + TimeUnit.MINUTES.toNanos(1);
        long pauseNanos = TimeUnit.MILLISECONDS.toNanos(1);
        while (thread.getState() != Thread.State.TIMED_WAITING && thread.isAlive()
                && deadlineNanos - System.nanoTime() > 0) {
            LockSupport.parkNanos(pauseNanos);
            pauseNanos = Math.min(2 * pauseNanos, TimeUnit.MILLISECONDS.toNanos(100));
        }
    }

    /// `recorder`, whose `closeRecording` closes the clone and then, while `fail` is set, fails.
    static FlightRecorderMXBean failingClose(final FlightRecorderMXBean recorder, final AtomicBoolean fail) {
        return (FlightRecorderMXBean) Proxy.newProxyInstance(FlightRecorderMXBean.class.getClassLoader(),
                new Class<?>[] {FlightRecorderMXBean.class}, (_, method, args) -> {
                    final Object result;
                    try {
                        result = method.invoke(recorder, args);
                    } catch (final InvocationTargetException e) {
                        throw e.getCause();
                    }
                    if (method.getName().equals("closeRecording") && fail.get()) {
                        throw new IOException("the JVM did not answer the close of recording " + args[0]);
                    }
                    return result;
                });
    }

    /// The chunk headers of the stream `whole`, which must have at least three whole chunks.
    private List<Chunks.Header> chunks(final byte[] whole) throws IOException {
        final Chunks chunks = Chunks.scan(Files.write(Files.createTempFile(dir, "whole", ".jfr"), whole));
        assertTrue(chunks.complete() >= 3 && !chunks.isTruncated(), chunks.toString());
        return chunks.headers();
    }

    /// Where chunk `h` of the stream `whole` keeps its last constant pool, counted from the start of the stream: the
    /// place to cut `h` short. The scan looks for that pool where `h`'s header says it is, and finds there the header
    /// of the chunk joined after the cut, which no chunk layout reads as a pool. A cut anywhere else leaves the joined
    /// chunk's event bytes there, and those pass for a pool at some cuts (54 of 6001 around the middle of one chunk,
    /// measured), which makes the scan take the half chunk for a whole one.
    private static int lastConstantPool(final byte[] whole, final Chunks.Header h) {
        // At byte 16 of the header, after the magic, the version and the size, relative to the chunk's start.
        return (int) (h.offset() + ByteBuffer.wrap(whole).getLong((int) h.offset() + 16));
    }

    /// Ends the chunk the recorder is writing: a recording that starts or stops while another runs does that.
    private static void endChunk() {
        try (final Recording rotate = new Recording()) {
            rotate.start();
            rotate.stop();
        }
    }

    /// `first` followed by `second`.
    private static byte[] join(final byte[] first, final byte[] second) {
        final byte[] joined = Arrays.copyOf(first, first.length + second.length);
        System.arraycopy(second, 0, joined, first.length, second.length);
        return joined;
    }

    /// Waits, with backoff and up to a minute, until `thread` waits with no timeout: a caller past its bound.
    private static void awaitUntimedWait(final Thread thread) {
        final long deadlineNanos = System.nanoTime() + TimeUnit.MINUTES.toNanos(1);
        long pauseNanos = TimeUnit.MILLISECONDS.toNanos(1);
        while (thread.getState() != Thread.State.WAITING && deadlineNanos - System.nanoTime() > 0) {
            LockSupport.parkNanos(pauseNanos);
            pauseNanos = Math.min(2 * pauseNanos, TimeUnit.MILLISECONDS.toNanos(100));
        }
    }

    /// Polls, up to a minute, until no snapshot in this JVM holds the cursor lock: the abandoned snapshot has ended.
    private static void awaitUnlocked(final Path state, final PrintStream err) throws IOException {
        final long deadlineNanos = System.nanoTime() + TimeUnit.MINUTES.toNanos(1);
        while (true) {
            try (final Closeable _ = Cursor.lock(state, PID, err)) {
                return;
            } catch (final OverlappingFileLockException e) {
                if (System.nanoTime() - deadlineNanos > 0) {
                    throw new AssertionError("the abandoned snapshot still holds the cursor lock after a minute", e);
                }
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
            }
        }
    }
}
