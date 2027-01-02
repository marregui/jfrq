// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.live;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.lang.management.ManagementFactory;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.lang.reflect.UndeclaredThrowableException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import jdk.jfr.Recording;
import jdk.management.jfr.FlightRecorderMXBean;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.jfrq.cli.Args;
import dev.jfrq.cli.Main;
import dev.jfrq.core.jfr.JfrReader;
import dev.jfrq.core.jfr.RecordingInfo;
import dev.jfrq.core.report.JsonParser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The loop against the JVM the tests run in: the test task sets
 * {@code -Djdk.attach.allowAttachSelf=true}, and everything else is what a user does to
 * another process. The recorder is one per JVM, so the loop test names its recording and
 * addresses it with {@code --recording} in case another test's is running.
 */
class LiveTest {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS'Z'", Locale.ROOT)
            .withZone(ZoneOffset.UTC);
    private static final String PID = Long.toString(ProcessHandle.current().pid());

    @TempDir
    Path dir;

    record Run(int status, String out, String err) {
    }

    static Run run(final String... argv) {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final ByteArrayOutputStream err = new ByteArrayOutputStream();
        final int status = new Live(new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8)).run(argv);
        return new Run(status, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    @Test
    void aSlowAttachIsAnnouncedOnceAndAFastOrFailedOneNever() throws Exception {
        final ByteArrayOutputStream slow = new ByteArrayOutputStream();
        assertEquals("jvm", Jvm.noticeIfSlow(() -> {
            pause(500);
            return "jvm";
        }, 20, new PrintStream(slow, true, StandardCharsets.UTF_8), "attaching\n"));
        assertEquals("attaching\n", slow.toString(StandardCharsets.UTF_8));

        // Settled before the notice was due, and it stays unsaid after: nothing lands among what
        // the caller prints next.
        final ByteArrayOutputStream fast = new ByteArrayOutputStream();
        assertEquals("jvm", Jvm.noticeIfSlow(() -> "jvm", 50, new PrintStream(fast, true, StandardCharsets.UTF_8),
                "attaching\n"));
        final ByteArrayOutputStream failed = new ByteArrayOutputStream();
        assertThrows(IOException.class, () -> Jvm.noticeIfSlow(() -> {
            throw new IOException("no such process");
        }, 50, new PrintStream(failed, true, StandardCharsets.UTF_8), "attaching\n"));
        pause(300);
        assertEquals("", fast.toString(StandardCharsets.UTF_8));
        assertEquals("", failed.toString(StandardCharsets.UTF_8));
    }

    private static void pause(final long millis) {
        try {
            Thread.sleep(millis);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Test
    void helpAndVersion() {
        assertEquals(0, run().status());
        assertTrue(run().out().contains("usage: jfrq-live"));
        assertTrue(run("--help").out().contains("delta"));
        assertTrue(run("-h").out().contains("again"));
        assertTrue(run("help").out().contains("bound"));
        assertTrue(run(PID, "status", "--help").out().contains("usage: jfrq-live"));
        assertEquals("jfrq-live " + Main.VERSION + "\n", run("--version").out());
        assertEquals("jfrq-live " + Main.VERSION + "\n", run(PID, "status", "--version").out());
    }

    @Test
    void usageErrorsExitWithTwoBeforeAttaching() {
        final Run pid = run("not-a-pid", "status");
        assertEquals(2, pid.status());
        assertTrue(pid.err().contains("pid"));
        assertEquals(2, run(PID).status());
        final Run unknown = run(PID, "frobnicate");
        assertEquals(2, unknown.status());
        assertTrue(unknown.err().contains("unknown command 'frobnicate'"));
        // pgrep's two pids, and jcmd's word for it.
        final Run twoPids = run(PID, "150", "status");
        assertEquals(2, twoPids.status());
        assertTrue(twoPids.err().contains("one pid only; got " + PID + " and 150"), twoPids.err());
        final Run refused = run(PID, "dump");
        assertEquals(2, refused.status());
        assertTrue(refused.err().contains("'full' saves everything recorded, 'delta' what came since"), refused.err());
        assertEquals(2, run(PID, "status", "--out", "x.jfr").status());
        assertEquals(2, run(PID, "full", "--max-age", "1m").status());
        assertEquals(2, run(PID, "full", "extra").status());
        assertEquals(2, run(PID, "status", "--", "info").status());
        assertEquals(2, run(PID, "full", "--").status());
        assertEquals(2, run(PID, "bound").status());
        assertEquals(2, run(PID, "start", "--max-size", "lots").status());
        // The separator where the command should be is a missing command, not a JVM refusal.
        final Run noCommand = run(PID, "--", "stalls");
        assertEquals(2, noCommand.status());
        assertTrue(noCommand.err().contains("missing command after the pid"), noCommand.err());
        // JFR keeps max-age in whole seconds: 500ms would go out as "no bound".
        final Run subSecond = run(PID, "start", "--max-age", "500ms");
        assertEquals(2, subSecond.status());
        assertTrue(subSecond.err().contains("whole seconds"), subSecond.err());
        // Rounded up, the last fraction of a second of the longest duration would overflow.
        final Run tooLong = run(PID, "start", "--max-age", "9223372036.5s");
        assertEquals(2, tooLong.status());
        assertTrue(tooLong.err().contains("the JVM keeps at most 9223372036s"), tooLong.err());
        assertEquals(2, run(PID, "full", "-x").status());
        assertEquals(2, run(PID, "full", "--out", "a.jfr", "--out", "b.jfr").status());
        assertEquals(2, run("99999999999999999999", "status").status());
    }

    /// An `--out` that is this JVM's cursor or its lock, by its own name, another spelling, a link or a linked
    /// directory, is a usage error for every command that writes one, whether the cursor exists yet or not: a snapshot
    /// there would be overwritten by the cursor it moves. The refusal leaves no cursor where there was none, the
    /// cursor and the lock as they were, and no snapshot.
    @Test
    void anOutThatNamesTheCursorIsRefused() throws IOException {
        try (final Recording recording = new Recording()) {
            recording.setName("cursor-alias-" + System.nanoTime());
            recording.start();
            final String name = recording.getName();
            final Path state = Files.createDirectory(dir.resolve("state"));
            final Path cursor = Files.writeString(state.resolve(PID + ".properties"), "cursor\n");
            final Path lock = Files.createFile(state.resolve(PID + ".lock"));
            final Path link = Files.createSymbolicLink(dir.resolve("link.jfr"), cursor);
            final List<Path> existing = List.of(cursor, state.resolve("../state/" + PID + ".properties"), link, lock);
            for (final String command : List.of("full", "delta", "again")) {
                for (final Path out : existing) {
                    refused(out, PID, command, "--recording", name, "--state", state.toString(), "--out",
                            out.toString());
                }
            }
            assertEquals("cursor\n", Files.readString(cursor));
            assertEquals(0, Files.size(lock));

            // A fresh state: the cursor the snapshot would write does not exist yet.
            final Path fresh = Files.createDirectory(dir.resolve("fresh"));
            final Path parent = Files.createSymbolicLink(dir.resolve("parent"), fresh);
            final List<Path> future = new ArrayList<>(List.of(fresh.resolve("../fresh/" + PID + ".properties"),
                    parent.resolve(PID + ".properties"), parent.resolve(PID + ".lock")));
            if (foldsCase()) {
                future.add(fresh.resolve(PID + ".PROPERTIES"));
            }
            for (final Path out : future) {
                refused(out, PID, "full", "--recording", name, "--state", fresh.toString(), "--out", out.toString());
                assertEquals(List.of(PID + ".lock"), names(fresh), out.toString());
                assertEquals(0, Files.size(fresh.resolve(PID + ".lock")), out.toString());
            }
            // histo keeps its state where every command does by default, under the user's home: here a temporary one.
            final String home = System.getProperty("user.home");
            try {
                System.setProperty("user.home", dir.resolve("home").toString());
                final Path live = Files.createDirectories(dir.resolve("home/.jfrq/live"));
                final List<Path> outs = List.of(live.resolve(PID + ".properties"),
                        live.resolve("../live/" + PID + ".lock"));
                for (final Path out : outs) {
                    refused(out, PID, "histo", "--out", out.toString());
                    assertEquals(List.of(PID + ".lock"), names(live), out.toString());
                }
            } finally {
                System.setProperty("user.home", home);
            }
        }
    }

    /// A cursor or lock path that is a symbolic link, dangling or not, is a usage error before anything attaches,
    /// whatever `--out` is, and the link is left as it was.
    @Test
    void aLinkedCursorPathIsRefused() throws IOException {
        final Path state = Files.createDirectory(dir.resolve("linked"));
        final Path dangling = Files.createSymbolicLink(state.resolve(PID + ".properties"), dir.resolve("absent"));
        for (final String out : List.of(dangling.toString(), dir.resolve("other.jfr").toString())) {
            final Run r = run(PID, "full", "--state", state.toString(), "--out", out);
            assertEquals(2, r.status(), r.err());
            assertTrue(r.err().contains("the cursor path " + dangling + " is a symbolic link"), r.err());
        }
        assertEquals(dir.resolve("absent"), Files.readSymbolicLink(dangling));
        Files.delete(dangling);
        final Path lock = Files.createSymbolicLink(state.resolve(PID + ".lock"), dir.resolve("absent"));
        final Run r = run(PID, "delta", "--state", state.toString());
        assertEquals(2, r.status(), r.err());
        assertTrue(r.err().contains("the cursor path " + lock + " is a symbolic link"), r.err());
    }

    /// A question that would write a file over the cursor or its lock (`-- info --html <cursor>`) is refused as
    /// `--out` is: before attaching when the cursor exists, for every command that runs a question; and, on a fresh
    /// state, after the snapshot wrote the cursor and before the question runs, which leaves the cursor whole.
    @Test
    void aQuestionThatWritesOverTheCursorIsRefused() throws IOException {
        final Path state = Files.createDirectory(dir.resolve("q-state"));
        final Path cursor = Files.writeString(state.resolve(PID + ".properties"), "cursor\n");
        final Path lock = Files.createFile(state.resolve(PID + ".lock"));
        for (final Path target : List.of(cursor, lock)) {
            for (final String command : List.of("full", "delta", "again")) {
                final Run r = run(PID, command, "--state", state.toString(), "--out", dir.resolve("q.jfr").toString(),
                        "--", "info", "--html", target.toString());
                assertEquals(2, r.status(), command + ": " + r.err());
                assertTrue(r.err().contains("--html " + target + " is where jfrq-live keeps JVM " + PID + "'s cursor"),
                        r.err());
            }
            final Run watch = run(PID, "watch", "--every", "1s", "--for", "1s", "--state", state.toString(), "--out",
                    dir.resolve("q-watch").toString(), "--ask", "info --html '" + target + "'");
            assertEquals(2, watch.status(), watch.err());
            assertTrue(watch.err().contains("--html " + target + " is where jfrq-live keeps JVM " + PID + "'s cursor"),
                    watch.err());
        }
        assertEquals("cursor\n", Files.readString(cursor));
        assertEquals(0, Files.size(lock));
        assertFalse(Files.exists(dir.resolve("q.jfr")));

        try (final Recording recording = new Recording()) {
            recording.setName("question-cursor-" + System.nanoTime());
            recording.start();
            final Path fresh = Files.createDirectory(dir.resolve("q-fresh"));
            final Path future = fresh.resolve(PID + ".properties");
            final Run r = run(PID, "full", "--recording", recording.getName(), "--state", fresh.toString(), "--out",
                    dir.resolve("q-fresh.jfr").toString(), "--", "info", "--html", future.toString());
            assertEquals(2, r.status(), r.err());
            assertTrue(Files.readString(future).contains("jvm="), "the cursor is whole: " + Files.readString(future));
        }
    }

    /// An `--out` that is an existing cursor is a usage error with no JVM to attach to: exit 2, not a failed attach.
    @Test
    void anOutThatNamesAnExistingCursorNeedsNoJvm() throws IOException {
        final String gone = "99999999";
        final Path state = Files.createDirectory(dir.resolve("gone"));
        final Path cursor = Files.writeString(state.resolve(gone + ".properties"), "cursor\n");
        final Run r = run(gone, "full", "--state", state.toString(), "--out", state.resolve("../gone/" + gone
                + ".properties").toString());
        assertEquals(2, r.status(), r.err());
        assertTrue(r.err().contains("is where jfrq-live keeps JVM " + gone + "'s cursor"), r.err());
        assertEquals("cursor\n", Files.readString(cursor));
    }

    /// `histo --out` to a writable place works when the default state directory is read-only: no file can land
    /// on a cursor there, so the histogram needs no lock.
    @Test
    void histoNeedsNoWritableStateDirectory() throws IOException {
        final String home = System.getProperty("user.home");
        final Path live = Files.createDirectories(dir.resolve("ro-home/.jfrq/live"));
        final Path out = dir.resolve("histo.txt");
        try (final Closeable _ = SnapshotCursorFailureTest.readOnly(live)) {
            System.setProperty("user.home", dir.resolve("ro-home").toString());
            final Run r = run(PID, "histo", "--out", out.toString());
            assertEquals(0, r.status(), r.err());
            assertTrue(Files.size(out) > 0);
        } finally {
            System.setProperty("user.home", home);
        }
        assertEquals(List.of(), names(live));
    }

    /// Whether the file system under the test's directory takes two names that differ only in case for one file.
    private boolean foldsCase() throws IOException {
        final Path lower = Files.createFile(dir.resolve("case-probe"));
        final boolean folds = Files.exists(dir.resolve("CASE-PROBE"));
        Files.delete(lower);
        return folds;
    }

    /// The names in `directory`, sorted.
    private static List<String> names(final Path directory) throws IOException {
        try (final Stream<Path> list = Files.list(directory)) {
            return list.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    /// Runs `argv` and asserts it is refused with exit 2 for naming `out`, the cursor, printing nothing on stdout.
    private static void refused(final Path out, final String... argv) {
        final Run r = run(argv);
        assertEquals(2, r.status(), String.join(" ", argv) + ": " + r.err());
        assertTrue(r.err().contains("--out " + out + " is where jfrq-live keeps JVM " + PID + "'s cursor"), r.err());
        assertEquals("", r.out(), String.join(" ", argv));
    }

    @Test
    void theQuestionIsCheckedBeforeTheSnapshot() throws Exception {
        final Path file = dir.resolve("never.jfr");
        final Path state = dir.resolve("state");
        final Run noThread = run(PID, "full", "--out", file.toString(), "--state", state.toString(), "--", "stalls");
        assertEquals(2, noThread.status());
        assertTrue(noThread.err().contains("stalls needs --thread"), noThread.err());
        final Run badGap = run(PID, "delta", "--out", file.toString(), "--state", state.toString(), "--", "stalls",
                "--thread", "x", "--gap", "50");
        assertEquals(2, badGap.status());
        final Run overSnapshot = run(PID, "full", "--out", file.toString(), "--state", state.toString(), "--", "info",
                "--html", file.toString());
        assertEquals(2, overSnapshot.status());
        assertTrue(overSnapshot.err().contains("This path is an input recording"), overSnapshot.err());
        final Run noBaseline = run(PID, "full", "--out", file.toString(), "--state", state.toString(), "--", "alloc",
                "--baseline", dir.resolve("t0.jfr").toString());
        assertEquals(1, noBaseline.status());
        assertTrue(noBaseline.err().contains("no such file or directory: " + dir.resolve("t0.jfr")), noBaseline.err());
        // A snapshot written over its own baseline would replace the file it is compared with.
        final Path t1 = dir.resolve("t1.jfr");
        Files.writeString(t1, "an earlier snapshot");
        final Run overBaseline = run(PID, "delta", "--out", t1.toString(), "--state", state.toString(), "--", "alloc",
                "--baseline", t1.toString());
        assertEquals(2, overBaseline.status());
        assertTrue(overBaseline.err().contains("This path is also an input to the question"), overBaseline.err());
        assertEquals("an earlier snapshot", Files.readString(t1));
        // Nothing was saved and no cursor was written.
        assertFalse(Files.exists(file));
        assertFalse(Files.exists(state));
    }

    @Test
    void theDefaultSnapshotNameIsUniqueToTheMillisecond() {
        final Args none = Args.parse(new String[0], Set.of("out"), Set.of());
        final String name = Live.snapshotFile(none, "4242", "delta").toString();
        assertTrue(name.matches("4242-delta-\\d{6}\\.\\d{3}Z\\.jfr"), name);
        final Args named = Args.parse(new String[] {"--out", "t1.jfr"}, Set.of("out"), Set.of());
        assertEquals(Path.of("t1.jfr"), Live.snapshotFile(named, "4242", "delta"));
    }

    @Test
    void theSpanCheckSaysWhyTheFileStartsLate() {
        final Instant begin = Instant.parse("2026-09-24T10:00:00Z");
        final Instant end = begin.plusSeconds(60);
        final Window window = new Window(begin, null);
        assertEquals(List.of(), Snapshots.span(window, begin, end, begin.minusSeconds(600).toEpochMilli(),
                "max-age 5m00s"));
        // An 'again' of a full snapshot whose first chunks have aged out since.
        final List<String> aged = Snapshots.span(window, begin.plusSeconds(20), end,
                begin.minusSeconds(600).toEpochMilli(), "max-age 5m00s");
        assertEquals(1, aged.size());
        assertTrue(aged.getFirst().contains("20.0 s after the window: the JVM had already discarded that data (max-age 5m00s)"),
                aged.getFirst());
        // A delta whose cursor predates the recording: it was stopped and started again.
        final List<String> restarted = Snapshots.span(window, begin.plusSeconds(20), end,
                begin.plusSeconds(19).toEpochMilli(), "no bound");
        assertEquals(1, restarted.size());
        assertTrue(restarted.getFirst().contains("the recording started at " + TIME.format(begin.plusSeconds(19))),
                restarted.getFirst());
        assertFalse(restarted.getFirst().contains("discarded"), restarted.getFirst());
        assertTrue(Snapshots.span(window, begin.minusSeconds(5), end, 0, "no bound").getFirst()
                .contains("before the window"));
        assertTrue(Snapshots.span(new Window(begin, end.minusSeconds(5)), begin, end, 0, "no bound").getFirst()
                .contains("after the window: the JVM hands over whole chunks"));
    }

    @Test
    void failuresFromTheConnectionAreMessagesNotTraces() {
        assertEquals("the connection to the JVM failed: Connection refused",
                Live.failure(new UndeclaredThrowableException(new IOException("Connection refused"))));
        assertEquals("failed: java.lang.UnsupportedOperationException: no",
                Live.failure(new UnsupportedOperationException("no")));
        // A checked failure is its message, as jfrq describes it, with no prefix for a caller to double.
        assertEquals("the JVM did not answer a sample in 10.0 s",
                Live.failure(new IOException("the JVM did not answer a sample in 10.0 s")));
        // A connection that will not close after a good answer is a warning, not a failure.
        final ByteArrayOutputStream err = new ByteArrayOutputStream();
        final Live live = new Live(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        live.release(() -> {
            throw new IOException("reset by peer");
        }, "4242");
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("warning: the connection to JVM 4242 did not close cleanly: reset by peer"),
                err.toString(StandardCharsets.UTF_8));
    }

    @Test
    void anInterruptedSnapshotLeavesNothingBehind() throws Exception {
        final FlightRecorderMXBean fr = ManagementFactory.getPlatformMXBean(FlightRecorderMXBean.class);
        try (final Recording r = new Recording()) {
            r.setName("live-cleanup-" + System.nanoTime());
            r.enable("jdk.ThreadSleep").withThreshold(Duration.ZERO);
            r.start();
            Thread.sleep(20);
            final long clone = fr.cloneRecording(r.getId(), true);
            try {
                final Snapshot.Cleanup cleanup = new Snapshot.Cleanup(fr, PID, new Jvm.Gate());
                cleanup.cloned(clone);
                final Path part = cleanup.temporary(dir.resolve("d.jfr"));
                assertTrue(Files.exists(part));
                // What the shutdown hook runs on Ctrl-C or SIGTERM; the JVM answers, so it says nothing.
                final ByteArrayOutputStream err = new ByteArrayOutputStream();
                cleanup.abandon(new PrintStream(err, true, StandardCharsets.UTF_8), Duration.ofSeconds(30));
                assertEquals("", err.toString(StandardCharsets.UTF_8));
                assertFalse(Files.exists(part));
                assertTrue(fr.getRecordings().stream().noneMatch(i -> i.getId() == clone), "the clone is still in the JVM");
                // A snapshot that reaches its file after the hook ran does not create one.
                assertThrows(IOException.class, () -> cleanup.temporary(dir.resolve("d.jfr")));
                try (final var files = Files.list(dir)) {
                    assertEquals(0, files.count());
                }
            } finally {
                if (fr.getRecordings().stream().anyMatch(i -> i.getId() == clone)) {
                    fr.closeRecording(clone);
                }
            }
            r.stop();
        }
        // A cleanup step that fails is suppressed into the failure that started the cleanup.
        final IOException primary = new IOException("the snapshot failed");
        final Snapshot.Cleanup unknown = new Snapshot.Cleanup(fr, PID, new Jvm.Gate());
        assertThrows(IOException.class, () -> {
            unknown.close(null);
            unknown.cloned(Long.MAX_VALUE);
        });
        assertEquals(primary, unknown.close(primary));
        assertEquals(1, primary.getSuppressed().length);
        final Snapshot.Cleanup again = new Snapshot.Cleanup(fr, PID, new Jvm.Gate());
        again.cloned(Long.MAX_VALUE);
        assertTrue(again.close(null) instanceof IllegalArgumentException);
        // Closed once, it has nothing left to close.
        assertNull(again.close(null));
    }

    @Test
    void aJvmThatDoesNotAnswerCannotHoldTheProcess() throws Exception {
        // A target stopped with SIGSTOP: the JMX call to close the clone never returns.
        final CountDownLatch never = new CountDownLatch(1);
        final FlightRecorderMXBean wedged = (FlightRecorderMXBean) Proxy.newProxyInstance(
                FlightRecorderMXBean.class.getClassLoader(), new Class<?>[] {FlightRecorderMXBean.class},
                (proxy, method, args) -> {
                    never.await();
                    return null;
                });
        try {
            final Snapshot.Cleanup cleanup = new Snapshot.Cleanup(wedged, "4242", new Jvm.Gate());
            cleanup.cloned(17);
            final Path part = cleanup.temporary(dir.resolve("d.jfr"));
            final ByteArrayOutputStream err = new ByteArrayOutputStream();
            final long start = System.nanoTime();
            cleanup.abandon(new PrintStream(err, true, StandardCharsets.UTF_8), Duration.ofMillis(200));
            final long took = System.nanoTime() - start;
            assertTrue(took < TimeUnit.SECONDS.toNanos(10), "the hook waited " + took + " ns");
            // The partial file goes whatever the JVM does; the clone it keeps is named.
            assertFalse(Files.exists(part));
            assertEquals("jfrq-live: JVM 4242 did not answer in 200 ms; "
                    + "the snapshot's recording clone 17 is still in it:"
                    + " 'jfrq-live 4242 stop --recording 17' closes it\n", err.toString(StandardCharsets.UTF_8));
        } finally {
            never.countDown();
        }
    }

    @Test
    void aStopWhileTheCloneIsBeingMadeWaitsForItAndClosesIt() throws Exception {
        // The signal lands while cloneRecording is in flight: the hook must not return before
        // the JVM answers, or the clone it makes is left with nothing to close it.
        final List<Long> closed = new CopyOnWriteArrayList<>();
        final FlightRecorderMXBean fr = (FlightRecorderMXBean) Proxy.newProxyInstance(
                FlightRecorderMXBean.class.getClassLoader(), new Class<?>[] {FlightRecorderMXBean.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("closeRecording")) {
                        closed.add((Long) args[0]);
                    }
                    return null;
                });
        final Snapshot.Cleanup cleanup = new Snapshot.Cleanup(fr, "4242", new Jvm.Gate());
        cleanup.cloning(3);
        final ByteArrayOutputStream err = new ByteArrayOutputStream();
        final Thread hook = Thread.ofPlatform().start(
                () -> cleanup.abandon(new PrintStream(err, true, StandardCharsets.UTF_8), Duration.ofSeconds(30)));
        Thread.sleep(200);
        assertTrue(hook.isAlive(), "the hook returned while the clone was still being made");
        // The JVM answers: the snapshot's own thread registers the clone, finds the snapshot stopped and closes it.
        final IOException stopped = assertThrows(IOException.class, () -> cleanup.cloned(17));
        cleanup.close(stopped);
        assertTrue(hook.join(Duration.ofSeconds(10)));
        assertEquals(List.of(17L), closed);
        assertEquals("", err.toString(StandardCharsets.UTF_8));
    }

    @Test
    void aCloneRequestTheJvmNeverAnswersIsNamed() throws Exception {
        final Snapshot.Cleanup cleanup = new Snapshot.Cleanup((FlightRecorderMXBean) Proxy.newProxyInstance(
                FlightRecorderMXBean.class.getClassLoader(), new Class<?>[] {FlightRecorderMXBean.class},
                (proxy, method, args) -> null), "4242", new Jvm.Gate());
        cleanup.cloning(3);
        final ByteArrayOutputStream err = new ByteArrayOutputStream();
        cleanup.abandon(new PrintStream(err, true, StandardCharsets.UTF_8), Duration.ofMillis(200));
        assertEquals("jfrq-live: JVM 4242 did not answer the clone request in 200 ms; a clone of recording 3 may be"
                + " left in it: 'jfrq-live 4242 status' lists it and 'jfrq-live 4242 stop --recording ID' closes it\n",
                err.toString(StandardCharsets.UTF_8));
    }

    /// Every stream a snapshot opens is closed, whether the snapshot succeeds, cannot write its file, or loses the JVM
    /// mid-read: the JVM keeps a closed stream's 1 MiB block for 400 minutes regardless (docs/LIVE.md section 7), and
    /// one never closed would also pin its chunks on disk for that long.
    @Test
    void everyStreamASnapshotOpensIsClosed() throws Exception {
        final FlightRecorderMXBean real = ManagementFactory.getPlatformMXBean(FlightRecorderMXBean.class);
        final List<Long> opened = new CopyOnWriteArrayList<>();
        final List<Long> closed = new CopyOnWriteArrayList<>();
        final boolean[] failRead = new boolean[1];
        final FlightRecorderMXBean counting = (FlightRecorderMXBean) Proxy.newProxyInstance(
                FlightRecorderMXBean.class.getClassLoader(), new Class<?>[] {FlightRecorderMXBean.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("readStream") && failRead[0]) {
                        throw new IOException("connection reset");
                    }
                    final Object result;
                    try {
                        result = method.invoke(real, args);
                    } catch (final InvocationTargetException e) {
                        throw e.getCause();
                    }
                    if (method.getName().equals("openStream")) {
                        opened.add((Long) result);
                    } else if (method.getName().equals("closeStream")) {
                        closed.add((Long) args[0]);
                    }
                    return result;
                });
        try (final Recording r = new Recording()) {
            r.setName("streams-" + System.nanoTime());
            r.setToDisk(true);
            r.enable("jdk.ThreadSleep").withThreshold(Duration.ZERO);
            r.start();
            work();
            Snapshot.take(counting, PID, r.getId(), Window.EVERYTHING, dir.resolve("ok.jfr"), true);
            assertThrows(IOException.class, () -> Snapshot.take(counting, PID, r.getId(), Window.EVERYTHING,
                    dir.resolve("missing").resolve("x.jfr"), true));
            failRead[0] = true;
            assertThrows(IOException.class, () -> Snapshot.take(counting, PID, r.getId(), Window.EVERYTHING,
                    dir.resolve("reset.jfr"), true));
            r.stop();
        }
        assertEquals(3, opened.size(), opened.toString());
        assertEquals(Set.copyOf(opened), Set.copyOf(closed));
    }

    /// A window that ends at a stop `T` on a whole millisecond holds the chunk that stop sealed and not the one it
    /// began: the JVM's `openStream` keeps every chunk that starts at or before `endTime`, and the chunk begun by
    /// the stop starts at `T` exactly. The stub recorder hands over two chunks, `A` ending at `T` and `B` starting
    /// at it, by that rule, so no clock decides the outcome.
    @Test
    void aWindowEndingOnAChunkBoundaryLeavesOutTheChunkThatStartsThere() throws Exception {
        final Instant boundary = Instant.parse("2026-12-18T10:00:00.123Z");
        final Instant aStart = boundary.minusMillis(100);
        final Instant bEnd = boundary.plusMillis(100);
        final FlightRecorderMXBean real = ManagementFactory.getPlatformMXBean(FlightRecorderMXBean.class);
        final boolean[] read = new boolean[1];
        final StringBuilder kept = new StringBuilder();
        try (final Recording r = new Recording()) {
            // A stopped recording, so the snapshot can read a stop time; the chunks are the stub's.
            r.setName("boundary-" + System.nanoTime());
            r.start();
            r.stop();
            final FlightRecorderMXBean fr = (FlightRecorderMXBean) Proxy.newProxyInstance(
                    FlightRecorderMXBean.class.getClassLoader(), new Class<?>[] {FlightRecorderMXBean.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "cloneRecording" -> r.getId();
                        case "getRecordings" -> real.getRecordings();
                        case "openStream" -> {
                            @SuppressWarnings("unchecked")
                            final Map<String, String> options = (Map<String, String>) args[1];
                            final Instant begin = Instant.parse(options.get("startTime"));
                            final Instant end = Instant.parse(options.get("endTime"));
                            // PlatformRecording.open: a chunk is kept when it overlaps [begin, end], ends included.
                            if (!aStart.isAfter(end) && !boundary.isBefore(begin)) {
                                kept.append('A');
                            }
                            if (!boundary.isAfter(end) && !bEnd.isBefore(begin)) {
                                kept.append('B');
                            }
                            yield 5L;
                        }
                        case "readStream" -> {
                            if (read[0]) {
                                yield null;
                            }
                            read[0] = true;
                            yield kept.toString().getBytes(StandardCharsets.US_ASCII);
                        }
                        case "closeStream", "closeRecording" -> null;
                        default -> throw new AssertionError(method.getName());
                    });
            final Path file = dir.resolve("again.jfr");
            Snapshot.take(fr, PID, r.getId(), new Window(boundary.minusMillis(50), boundary), file, true);
            assertEquals("A", Files.readString(file, StandardCharsets.US_ASCII));
        }
    }

    @Test
    void aStartTheJvmRefusesKeepsTheRefusalWhenTheRollbackFails() {
        // The profile is refused, and closing the half-made recording fails too: the refusal is the answer.
        final FlightRecorderMXBean fr = (FlightRecorderMXBean) Proxy.newProxyInstance(
                FlightRecorderMXBean.class.getClassLoader(), new Class<?>[] {FlightRecorderMXBean.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "newRecording" -> 7L;
                    case "setPredefinedConfiguration" -> throw new IllegalArgumentException("no-such-profile");
                    case "closeRecording" -> throw new IOException("the connection went away");
                    default -> throw new AssertionError(method.getName());
                });
        final IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> Live.startRecording(fr, "no-such-profile", Map.of(), Map.of()));
        assertEquals("no-such-profile", refused.getMessage());
        assertEquals(1, refused.getSuppressed().length);
        assertEquals("the connection went away", refused.getSuppressed()[0].getMessage());
    }

    @Test
    void aDefaultNamedSnapshotNeverReplacesAnother() throws Exception {
        final FlightRecorderMXBean fr = ManagementFactory.getPlatformMXBean(FlightRecorderMXBean.class);
        try (final Recording r = new Recording()) {
            r.setName("live-replace-" + System.nanoTime());
            r.enable("jdk.ThreadSleep").withThreshold(Duration.ZERO);
            r.start();
            Thread.sleep(20);
            final Path taken = dir.resolve("taken.jfr");
            Files.writeString(taken, "an earlier snapshot");
            final IOException refused = assertThrows(IOException.class,
                    () -> Snapshot.take(fr, PID, r.getId(), Window.EVERYTHING, taken, false));
            assertTrue(refused.getMessage().contains("already exists"), refused.getMessage());
            assertEquals("an earlier snapshot", Files.readString(taken));
            final Snapshot replaced = Snapshot.take(fr, PID, r.getId(), Window.EVERYTHING, taken, true);
            assertTrue(replaced.bytes() > 0);
            try (final var files = Files.list(dir)) {
                assertEquals(1, files.count(), "a partial file was left behind");
            }
            r.stop();
        }
    }

    @Test
    void attachFailureExitsWithOne() {
        // No process has this pid: said at once, without the attach notice.
        final Run r = run("999999999", "status");
        assertEquals(1, r.status());
        assertTrue(r.err().contains("cannot attach to 999999999: no such process"), r.err());
        assertFalse(r.err().contains("attaching to JVM"), r.err());
    }

    @Test
    void parseSize() {
        assertEquals(0, Live.parseSize("0"));
        assertEquals(200_000_000L, Live.parseSize("200MB"));
        assertEquals(200_000_000L, Live.parseSize("200m"));
        assertEquals(1_000_000_000L, Live.parseSize(" 1 GB "));
        assertEquals(512_000L, Live.parseSize("512k"));
        assertEquals(3_000_000_000_000L, Live.parseSize("3T"));
        assertEquals(7, Live.parseSize("7B"));
        assertThrows(Args.UsageException.class, () -> Live.parseSize("lots"));
        assertThrows(Args.UsageException.class, () -> Live.parseSize("1.5GB"));
        assertThrows(Args.UsageException.class, () -> Live.parseSize("99999999999999999999"));
        assertThrows(Args.UsageException.class, () -> Live.parseSize("9999999999T"));
    }

    @Test
    void cursorIsPerJvmIncarnation() throws Exception {
        final Cursor fresh = Cursor.load(dir, "1", 100);
        assertNull(fresh.next());
        assertNull(fresh.lastWindow());
        final Instant stop = Instant.parse("2026-09-21T14:05:12.004Z");
        fresh.advance(new Window(Instant.parse("2026-09-21T14:03:07.121Z"), null), stop);

        final Cursor same = Cursor.load(dir, "1", 100);
        assertEquals(stop.plusMillis(1), same.next());
        assertEquals(new Window(Instant.parse("2026-09-21T14:03:07.121Z"), stop), same.lastWindow());

        final Cursor restarted = Cursor.load(dir, "1", 101);
        assertNull(restarted.next());
        assertNull(restarted.lastWindow());

        fresh.advance(Window.EVERYTHING, stop.plusSeconds(60));
        final Cursor afterFull = Cursor.load(dir, "1", 100);
        assertEquals(new Window(null, stop.plusSeconds(60)), afterFull.lastWindow());

        Files.writeString(dir.resolve("2.properties"), "jvm=100\ncursor=yesterday\n");
        assertThrows(IOException.class, () -> Cursor.load(dir, "2", 100));
        Files.writeString(dir.resolve("3.properties"), "jvm=100\ncursor=\\uZZZZ\n");
        final IOException escape = assertThrows(IOException.class, () -> Cursor.load(dir, "3", 100));
        assertTrue(escape.getMessage().contains("is damaged"), escape.getMessage());
        // A save is a rename: nothing but the cursor files is left in the directory.
        try (final var files = Files.list(dir)) {
            assertEquals(Set.of("1.properties", "2.properties", "3.properties"),
                    files.map(f -> f.getFileName().toString()).collect(Collectors.toSet()));
        }
    }

    /// The lock another process holds is waited for, with a word on standard error, until it is free, the wait's limit
    /// is reached or the caller gives up.
    @Test
    void aSecondProcessWaitsForTheCursorLock() throws Exception {
        final String java = ProcessHandle.current().info().command().orElseThrow();
        final Process holder = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                LockHolder.class.getName(), dir.toString(), "77").redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try {
            final BufferedReader fromHolder = new BufferedReader(new InputStreamReader(holder.getInputStream(),
                    StandardCharsets.UTF_8));
            assertEquals("locked", WatchTest.line(fromHolder, holder));
            // A wait with a limit ends there, and one its caller gives up on ends with its caller free to go on.
            final PrintStream dropped = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
            final String late = assertThrows(IOException.class, () -> Cursor.lock(dir, "77", dropped, 1_000_000,
                    _ -> {
                    })).getMessage();
            assertTrue(late.contains("another jfrq-live still held the cursor lock of JVM 77"), late);
            final CompletableFuture<IOException> gaveUp = CompletableFuture.supplyAsync(() -> assertThrows(
                    IOException.class, () -> Jvm.within(() -> Cursor.lock(dir, "77", dropped),
                            Duration.ofMillis(200), "the lock")));
            assertTrue(gaveUp.get(30, TimeUnit.SECONDS).getMessage().contains("did not answer the lock"));
            final ByteArrayOutputStream err = new ByteArrayOutputStream();
            final CompletableFuture<Closeable> mine = CompletableFuture.supplyAsync(() -> {
                try {
                    return Cursor.lock(dir, "77", new PrintStream(err, true, StandardCharsets.UTF_8));
                } catch (final IOException e) {
                    throw new IllegalStateException(e);
                }
            });
            Thread.sleep(300);
            assertFalse(mine.isDone(), "took a lock another process holds");
            assertTrue(err.toString(StandardCharsets.UTF_8).contains("waiting for another jfrq-live on JVM 77"),
                    err.toString(StandardCharsets.UTF_8));
            holder.getOutputStream().close();
            mine.get(30, TimeUnit.SECONDS).close();
        } finally {
            holder.destroy();
            assertTrue(holder.waitFor(30, TimeUnit.SECONDS));
        }
    }

    /// A target whose management agent exports its stub with an address this host no longer
    /// has (here a documentation address, as after a network change) is still reached: every
    /// connection goes to loopback, where the agent also listens.
    @Test
    void attachReachesATargetWhoseStubNamesAGoneAddress() throws Exception {
        final String java = ProcessHandle.current().info().command().orElseThrow();
        final Process target = new ProcessBuilder(java, "-Djava.rmi.server.hostname=203.0.113.1", "-cp",
                System.getProperty("java.class.path"), LockHolder.class.getName(), dir.toString(), "24")
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try {
            final BufferedReader fromTarget = new BufferedReader(new InputStreamReader(target.getInputStream(),
                    StandardCharsets.UTF_8));
            assertEquals("locked", WatchTest.line(fromTarget, target));
            // Without loopback the connect goes to 203.0.113.1 and waits for the OS's own timeout.
            assertTimeoutPreemptively(Duration.ofSeconds(30), () -> {
                try (final Jvm jvm = Jvm.attach(Long.toString(target.pid()))) {
                    assertTrue(jvm.sample(Duration.ofSeconds(10)).threads() > 0);
                }
            });
        } finally {
            target.getOutputStream().close();
            assertTrue(target.waitFor(30, TimeUnit.SECONDS));
        }
    }

    /// `status --recording` lists that recording alone, by name or by id; one the JVM does not have is a failure that
    /// names it, never the unfiltered list.
    @Test
    void statusListsOnlyTheRecordingAskedFor() throws Exception {
        final String a = "status-a-" + System.nanoTime();
        final String b = "status-b-" + System.nanoTime();
        try (final Recording ra = new Recording(); final Recording rb = new Recording()) {
            ra.setName(a);
            rb.setName(b);
            ra.start();
            rb.start();
            final Run byName = run(PID, "status", "--recording", a, "--state", dir.toString());
            assertEquals(0, byName.status(), byName.err());
            assertTrue(byName.out().contains(" " + a + " "), byName.out());
            assertFalse(byName.out().contains(b), byName.out());
            final Run byId = run(PID, "status", "--recording", Long.toString(rb.getId()), "--state", dir.toString());
            assertEquals(0, byId.status(), byId.err());
            assertTrue(byId.out().contains(" " + b + " "), byId.out());
            assertFalse(byId.out().contains(a), byId.out());
            final Run all = run(PID, "status", "--state", dir.toString());
            assertTrue(all.out().contains(a) && all.out().contains(b), all.out());
            final Run none = run(PID, "status", "--recording", "no-such-" + a, "--state", dir.toString());
            assertEquals(1, none.status(), none.err());
            assertTrue(none.err().contains("has no recording 'no-such-" + a + "'"), none.err());
            assertEquals("", none.out());
        }
    }

    @Test
    void theLoop() throws Exception {
        final String name = "live-test-" + System.nanoTime();
        final String[] pick = {"--recording", name, "--state", dir.toString()};

        final Run status = run(PID, "status", "--state", dir.toString());
        assertEquals(0, status.status(), status.err());
        // The pid, not pid@host: asking the target for its name costs a hostname lookup (Jvm.attach).
        assertTrue(status.out().contains("JVM        " + PID + ","), status.out());
        assertTrue(status.out().contains("Cursor     none"), status.out());

        final Run missing = run(concat(new String[] {PID, "full"}, pick));
        assertEquals(1, missing.status());
        assertTrue(missing.err().contains("has no recording '" + name + "'"), missing.err());

        final Run start = run(PID, "start", "--name", name, "--max-age", "5m");
        assertEquals(0, start.status(), start.err());
        try {
            loop(name, pick, start);
        } finally {
            run(PID, "stop", "--recording", name);
        }
    }

    private void loop(final String name, final String[] pick, final Run start) throws Exception {
        // bound and stop keep no cursor and take no --state: they get the recording alone.
        final String[] recording = {"--recording", name};
        assertTrue(start.out().contains(name + " "), start.out());
        assertTrue(start.out().contains("RUNNING"), start.out());
        assertTrue(start.out().contains("max-age 5m00s"), start.out());
        assertFalse(start.out().contains("WARNING"), start.out());
        // What it configured, at the moment the operator can still act on it.
        assertTrue(start.out().contains("Settings   the JDK's 'profile' settings, then: thresholds "), start.out());
        // One name, one recording: --recording NAME must never be a guess.
        final Run duplicate = run(PID, "start", "--name", name);
        assertEquals(2, duplicate.status());
        assertTrue(duplicate.err().contains("already has a recording named '" + name + "'"), duplicate.err());
        assertTrue(start.out().contains("JavaMonitorEnter 1 ms"), start.out());
        assertTrue(start.out().contains("throttle off for FileRead, FileWrite, SocketRead, SocketWrite"), start.out());
        assertTrue(start.out().contains("ObjectAllocationSample 1000/s"), start.out());
        assertTrue(start.out().contains("sampling ExecutionSample 10 ms, NativeMethodSample 10 ms"), start.out());

        final Run early = run(concat(new String[] {PID, "delta"}, pick));
        assertEquals(2, early.status());
        assertTrue(early.err().contains("run 'full' first"), early.err());
        assertEquals(2, run(concat(new String[] {PID, "again"}, pick)).status());

        work();
        final Path t0 = dir.resolve("t0.jfr");
        final Run full = run(concat(new String[] {PID, "full", "--out", t0.toString()}, pick, "--", "info"));
        assertEquals(0, full.status(), full.err());
        assertTrue(Files.size(t0) > 0);
        assertTrue(full.out().contains("Saved      " + t0), full.out());
        assertTrue(full.out().contains("Window     the start .. now (everything the recording kept)"), full.out());
        assertTrue(full.out().contains("Cursor     next delta from"), full.out());
        assertTrue(full.out().contains("Recording  t0.jfr"), full.out());
        assertFalse(full.out().contains("WARNING"), full.out());

        final long jvmStart = ManagementFactory.getRuntimeMXBean().getStartTime();
        final Cursor cursor = Cursor.load(dir, PID, jvmStart);
        assertNotNull(cursor.next());
        final RecordingInfo i0 = JfrReader.read(t0);
        // The full snapshot's window begins where its file does, so an 'again' of it is span-checked.
        assertEquals(Instant.ofEpochSecond(0, i0.startNanos()), cursor.lastWindow().begin());
        // A leading zero is the same process and the same cursor.
        final Run zero = run("0" + PID, "status", "--state", dir.toString());
        assertEquals(0, zero.status(), zero.err());
        assertTrue(zero.out().contains("JVM        " + PID + ","), zero.out());
        assertTrue(zero.out().contains("Cursor     next delta from"), zero.out());

        work();
        final Path t1 = dir.resolve("t1.jfr");
        final Run delta = run(concat(new String[] {PID, "delta", "--out", t1.toString()}, pick, "--", "info"));
        assertEquals(0, delta.status(), delta.err());
        assertTrue(delta.out().contains("Window     " + TIME.format(cursor.next()) + " .. now "
                + "(since the previous snapshot)"),
                delta.out());
        assertFalse(delta.out().contains("Note"), delta.out());
        assertFalse(delta.out().contains("WARNING"), delta.out());
        final RecordingInfo i1 = JfrReader.read(t1);
        // The delta starts where the previous snapshot stopped: the chunk the full snapshot sealed is not in it.
        assertTrue(i1.startNanos() >= i0.endNanos() - 5_000_000L,
                "delta starts " + i1.startNanos() + ", full ended " + i0.endNanos());
        assertTrue(i1.endNanos() > i0.endNanos());

        final Instant afterDelta = Cursor.load(dir, PID, jvmStart).next();
        final Path t1b = dir.resolve("t1b.jfr");
        final Run again = run(concat(new String[] {PID, "again", "--out", t1b.toString()}, pick));
        assertEquals(0, again.status(), again.err());
        assertTrue(again.out().contains("(the previous window again)"), again.out());
        final RecordingInfo i1b = JfrReader.read(t1b);
        assertEquals(i1.startNanos(), i1b.startNanos());
        assertEquals(i1.endNanos(), i1b.endNanos());
        assertEquals(afterDelta, Cursor.load(dir, PID, jvmStart).next(), "again must not move the cursor");

        // A question that answers in JSON gets standard output to itself: a program reads it whole,
        // so the snapshot's own lines go to standard error.
        final Path t1c = dir.resolve("t1c.jfr");
        final Run json = run(concat(new String[] {PID, "again", "--out", t1c.toString()}, pick, "--", "info", "--json"));
        assertEquals(0, json.status(), json.err());
        assertTrue(json.out().endsWith("}\n"), json.out());
        final Map<String, Object> doc = JsonParser.object(json.out());
        assertEquals("jfrq", doc.get("tool"), json.out());
        assertEquals("info", doc.get("command"), json.out());
        assertTrue(json.err().contains("Saved      " + t1c), json.err());
        assertTrue(json.err().contains("Cursor     next delta from"), json.err());

        // A failed publish must not delete a path the caller already owned. The old direct writer
        // opened this directory, failed, and then deleted it as though it were its partial file.
        final Path existingTarget = dir.resolve("existing-output");
        Files.createDirectory(existingTarget);
        final Run protectedTarget = run(concat(new String[] {PID, "again", "--out", existingTarget.toString()}, pick));
        assertEquals(1, protectedTarget.status());
        assertTrue(Files.isDirectory(existingTarget), "a failed snapshot removed the existing output target");

        final Run rounded = run(concat(new String[] {PID, "bound", "--max-age", "1500ms"}, recording));
        assertEquals(0, rounded.status(), rounded.err());
        // JFR keeps whole seconds: 1.5 s is sent as 2 s, and the line says so.
        assertTrue(rounded.out().contains(", max-age 2"), rounded.out());
        assertTrue(rounded.out().contains("rounded up to"), rounded.out());

        // "infinity" keeps everything: the recorder's own "no bound", not a huge count of seconds.
        final Run forever = run(concat(new String[] {PID, "bound", "--max-age", "infinity"}, recording));
        assertEquals(0, forever.status(), forever.err());
        assertFalse(forever.out().contains("max-age"), forever.out());

        final Run bound = run(concat(new String[] {PID, "bound", "--max-age", "0", "--max-size", "64MB"}, recording));
        assertEquals(0, bound.status(), bound.err());
        assertTrue(bound.out().contains("max-size 64.0 MB"), bound.out());
        assertFalse(bound.out().contains("max-age"), bound.out());

        final Run after = run(PID, "status", "--state", dir.toString());
        assertTrue(after.out().contains("Cursor     next delta from"), after.out());
        assertTrue(after.out().contains(name), after.out());

        final Run stop = run(concat(new String[] {PID, "stop"}, recording));
        assertEquals(0, stop.status(), stop.err());
        assertTrue(stop.out().contains("Stopped"), stop.out());
        final Run gone = run(concat(new String[] {PID, "stop"}, recording));
        assertEquals(1, gone.status());
    }

    @Test
    void stoppingARecordingWithADestinationIsASuccessThatSaysWhereItWent() throws Exception {
        // -XX:StartFlightRecording=filename=... gives the recording a destination, and the JVM
        // closes such a recording itself once it has written it there: a close after the stop
        // found nothing, and a stop that worked was reported as the JVM refusing it.
        final String name = "live-dest-" + System.nanoTime();
        final Path destination = dir.resolve("dest.jfr");
        final Recording r = new Recording();
        try {
            r.setName(name);
            r.setDestination(destination);
            r.start();
            final Run stop = run(PID, "stop", "--recording", name);
            assertEquals(0, stop.status(), stop.err());
            assertTrue(stop.out().contains("Stopped    " + r.getId() + "  " + name + "  and the JVM wrote it to "
                    + destination + " and closed it"), stop.out());
            assertTrue(Files.size(destination) > 0);
            assertEquals(1, run(PID, "stop", "--recording", name).status());
        } finally {
            r.close();
        }
    }

    @Test
    void aNameTwoRecordingsShareIsAmbiguousAndAStoppedOneIsClosed() throws Exception {
        final String name = "live-twin-" + System.nanoTime();
        try (final Recording a = new Recording(); final Recording b = new Recording()) {
            a.setName(name);
            b.setName(name);
            a.start();
            b.start();
            final Run twins = run(PID, "full", "--recording", name, "--state", dir.toString(), "--out",
                    dir.resolve("t.jfr").toString());
            assertEquals(2, twins.status());
            assertTrue(twins.err().contains("names 2 recordings; pick one by id: " + a.getId() + " (RUNNING) " + b.getId()),
                    twins.err());
            // An id always picks exactly one.
            b.stop();
            final Run closed = run(PID, "stop", "--recording", Long.toString(b.getId()));
            assertEquals(0, closed.status(), closed.err());
            assertTrue(closed.out().startsWith("Closed     " + b.getId()), closed.out());
            final Run stopped = run(PID, "stop", "--recording", name);
            assertEquals(0, stopped.status(), stopped.err());
            assertTrue(stopped.out().startsWith("Stopped    " + a.getId()), stopped.out());
        }
    }

    @Test
    void aMissingSettingsFileIsNamed() {
        final Path jfc = dir.resolve("missing.jfc");
        final Run r = run(PID, "start", "--name", "live-nojfc-" + System.nanoTime(), "--settings", jfc.toString());
        assertEquals(1, r.status());
        assertTrue(r.err().contains("no such file or directory: " + jfc), r.err());
    }

    @Test
    void startWithAJfcFileAndAnUnboundedWarning() throws Exception {
        final String name = "live-jfc-" + System.nanoTime();
        final Path jfc = dir.resolve("tiny.jfc");
        Files.writeString(jfc, """
                <?xml version="1.0" encoding="UTF-8"?>
                <configuration version="2.0" label="tiny">
                  <event name="jdk.ThreadSleep">
                    <setting name="enabled">true</setting>
                    <setting name="threshold">0 ms</setting>
                  </event>
                </configuration>
                """);
        final Run start = run(PID, "start", "--name", name, "--settings", jfc.toString());
        assertEquals(0, start.status(), start.err());
        try {
            assertTrue(start.out().contains("WARNING    the recording has no bound"), start.out());
            assertTrue(start.out().contains("no bound"), start.out());

            final Run full = run(PID, "full", "--recording", name, "--state", dir.toString(), "--out",
                    dir.resolve("f.jfr").toString());
            assertEquals(0, full.status(), full.err());
            assertTrue(full.out().contains("WARNING    the recording has no bound"), full.out());

            final Run unknownProfile = run(PID, "start", "--name", name + "-x", "--settings", "no-such-profile");
            assertEquals(1, unknownProfile.status());
            assertTrue(unknownProfile.err().contains("the JVM refused"), unknownProfile.err());
        } finally {
            assertEquals(0, run(PID, "stop", "--recording", name).status());
        }
    }

    @Test
    void startSetsWhatStallsAdvisesAndRefusesWhatTheRecorderWouldIgnore() throws Exception {
        final String name = "live-set-" + System.nanoTime();
        final Run start = run(PID, "start", "--name", name, "--max-age", "1m", "--set",
                "jdk.ExecutionSample#period=1ms,jdk.ThreadSleep#threshold=0 ms");
        assertEquals(0, start.status(), start.err());
        try {
            assertTrue(start.out().contains("sampling ExecutionSample 10 ms, NativeMethodSample 10 ms; then --set "
                    + "jdk.ExecutionSample#period=1ms, jdk.ThreadSleep#threshold=0 ms"), start.out());
            final FlightRecorderMXBean fr = ManagementFactory.getPlatformMXBean(FlightRecorderMXBean.class);
            final jdk.management.jfr.RecordingInfo r = fr.getRecordings().stream().filter(i -> name.equals(i.getName())).findFirst().orElseThrow();
            assertEquals("1ms", fr.getRecordingSettings(r.getId()).get("jdk.ExecutionSample#period"));
            assertEquals("0 ms", fr.getRecordingSettings(r.getId()).get("jdk.ThreadSleep#threshold"));
            // The recommended settings stay under the ones --set does not name.
            assertEquals("1 ms", fr.getRecordingSettings(r.getId()).get("jdk.ThreadPark#threshold"));
        } finally {
            assertEquals(0, run(PID, "stop", "--recording", name).status());
        }

        // On top of a .jfc too, which is otherwise taken as it is.
        final Path jfc = dir.resolve("sleep.jfc");
        Files.writeString(jfc, """
                <?xml version="1.0" encoding="UTF-8"?>
                <configuration version="2.0" label="sleep">
                  <event name="jdk.ThreadSleep">
                    <setting name="enabled">true</setting>
                    <setting name="threshold">20 ms</setting>
                  </event>
                </configuration>
                """);
        final Run fromJfc = run(PID, "start", "--name", name + "-jfc", "--max-age", "1m", "--settings", jfc.toString(),
                "--set", "jdk.ThreadSleep#threshold=0ms");
        assertEquals(0, fromJfc.status(), fromJfc.err());
        try {
            assertTrue(fromJfc.out().contains("taken as it is; then --set jdk.ThreadSleep#threshold=0ms"), fromJfc.out());
        } finally {
            assertEquals(0, run(PID, "stop", "--recording", name + "-jfc").status());
        }

        // The recorder takes all of these without a word; each is a usage error, the first two
        // before any attach.
        for (final String bad : new String[] {"period=1ms", "jdk.ExecutionSample#period=1 msec",
                "jdk.ExecutionSample#period=1ms,jdk.ExecutionSample#period=2ms"}) {
            final Run r = run(PID, "start", "--name", name + "-bad", "--set", bad);
            assertEquals(2, r.status(), bad);
            assertTrue(r.err().contains("--set"), r.err());
            assertFalse(r.err().contains("attaching"), r.err());
        }
        final Run unknown = run(PID, "start", "--name", name + "-bad", "--set", "jdk.NoSuchEvent#period=1ms");
        assertEquals(2, unknown.status());
        assertTrue(unknown.err().contains("--set jdk.NoSuchEvent#period: the recording's settings have no such event "
                + "setting"), unknown.err());
        // Refused after the recording was made: it is closed again, not left behind.
        assertTrue(ManagementFactory.getPlatformMXBean(FlightRecorderMXBean.class).getRecordings().stream()
                .noneMatch(i -> (name + "-bad").equals(i.getName())));
    }

    @Test
    void aStartWhoseBoundIsRemovedWarnsToo() {
        // 0 and infinity are the recorder's "no bound": asked for explicitly, still unbounded.
        for (final String[] bound : new String[][] {{"--max-age", "0"}, {"--max-age", "infinity", "--max-size", "0"}}) {
            final String name = "live-nobound-" + System.nanoTime();
            final Run start = run(concat(new String[] {PID, "start", "--name", name, "--settings", "default"}, bound));
            try {
                assertEquals(0, start.status(), start.err());
                assertTrue(start.out().contains("no bound"), start.out());
                assertTrue(start.out().contains("WARNING    the recording has no bound"), start.out());
            } finally {
                assertEquals(0, run(PID, "stop", "--recording", name).status());
            }
        }
        final String name = "live-bound-" + System.nanoTime();
        final Run bounded = run(PID, "start", "--name", name, "--settings", "default", "--max-size", "0", "--max-age", "1m");
        try {
            assertEquals(0, bounded.status(), bounded.err());
            assertFalse(bounded.out().contains("WARNING"), bounded.out());
        } finally {
            assertEquals(0, run(PID, "stop", "--recording", name).status());
        }
    }

    @Test
    void severalRunningRecordingsNeedAChoice() throws Exception {
        final String a = "live-a-" + System.nanoTime();
        final String b = "live-b-" + System.nanoTime();
        assertEquals(0, run(PID, "start", "--name", a, "--max-size", "1MB").status());
        assertEquals(0, run(PID, "start", "--name", b, "--max-size", "1MB").status());
        try {
            final Run ambiguous = run(PID, "full", "--state", dir.toString(), "--out", dir.resolve("x.jfr").toString());
            assertEquals(1, ambiguous.status());
            assertTrue(ambiguous.err().contains("running recordings; pick one with --recording"), ambiguous.err());
            assertTrue(ambiguous.err().contains(a) && ambiguous.err().contains(b), ambiguous.err());
        } finally {
            run(PID, "stop", "--recording", a);
            run(PID, "stop", "--recording", b);
        }
    }

    @Test
    void inMemoryRecordingsHaveNoChunksToSave() throws Exception {
        final String name = "live-mem-" + System.nanoTime();
        try (final Recording r = new Recording()) {
            r.setName(name);
            r.setToDisk(false);
            r.enable("jdk.ThreadSleep").withThreshold(Duration.ZERO);
            r.start();
            Thread.sleep(50);
            final Run full = run(PID, "full", "--recording", name, "--state", dir.toString(), "--out",
                    dir.resolve("mem.jfr").toString());
            assertEquals(1, full.status(), full.out());
            assertTrue(full.err().contains("holds no data in the window"), full.err());
            assertFalse(Files.exists(dir.resolve("mem.jfr")));
            r.stop();
        }
    }

    private static void work() throws InterruptedException {
        final byte[][] keep = new byte[16][];
        for (int i = 0; i < 400; i++) {
            keep[i % keep.length] = new byte[64 * 1024];
        }
        if (keep[0].length == 0) {
            throw new IllegalStateException();
        }
        Thread.sleep(250);
    }

    private static String[] concat(final String[] a, final String[] b, final String... c) {
        final String[] r = new String[a.length + b.length + c.length];
        System.arraycopy(a, 0, r, 0, a.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        System.arraycopy(c, 0, r, a.length + b.length, c.length);
        return r;
    }
}
