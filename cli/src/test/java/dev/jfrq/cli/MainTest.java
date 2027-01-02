// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.cli;

import java.io.ByteArrayOutputStream;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.Serial;
import java.lang.reflect.Modifier;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedMethod;
import jdk.jfr.consumer.RecordingFile;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.jfrq.core.jfr.Events;
import dev.jfrq.core.jfr.JfrReader;
import dev.jfrq.core.jfr.RecordingInfo;
import dev.jfrq.core.jfr.Transient;
import dev.jfrq.core.jfr.Window;
import dev.jfrq.core.model.Interner;
import dev.jfrq.core.model.Interval;
import dev.jfrq.core.model.Stack;
import dev.jfrq.core.model.ThreadRef;
import dev.jfrq.core.report.Html;
import dev.jfrq.core.report.Json;
import dev.jfrq.core.report.JsonParser;
import dev.jfrq.core.report.Series;
import dev.jfrq.core.stalls.Meanwhile;
import dev.jfrq.core.stalls.Stall;
import dev.jfrq.core.stalls.StallReport;
import dev.jfrq.core.util.Listing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Runs every command against one small recording made once for the class: a named loop
/// thread that idles, sleeps, burns CPU and blocks on a monitor, plus an allocating thread,
/// and a thread that waits on a monitor and starts one process.
class MainTest {

    /** An offset from the recording's start as jfrq prints it, {@code +3.412s}. */
    private static final Pattern OFFSET = Pattern.compile("\\+[0-9.]+s");

    @TempDir
    static Path dir;
    static Path recording;

    /** A loop idle in a Java method so the sampler sees its idle point. */
    static final class Loop {
        static void idle() {
            final long deadline = System.nanoTime() + 300 * 1_000_000L;
            while (System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
        }
    }

    /** Two places to spin in, so {@code waits-cli} has two sites for {@code hot --sites}. */
    static final class Burn {
        // Each spins in its own body: a shared helper would be the one innermost frame of both.
        static void first() {
            final long deadline = System.nanoTime() + 150 * 1_000_000L;
            while (System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
        }

        static void second() {
            final long deadline = System.nanoTime() + 150 * 1_000_000L;
            while (System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
        }
    }

    /** The second allocation site of {@code alloc-cli}. */
    static final class Longs {
        static long[] make() {
            return new long[4 * 1024];
        }
    }

    /** The class of the monitor {@code waits-cli} waits on, so a {@code --monitor} glob can name it. */
    static final class Flusher {
    }

    /**
     * Spins in two methods, waits on a {@link Flusher} until it times out, then starts {@code java -version}
     * and waits for it.
     */
    static void waitAndStart(final Queue<String> stuck) {
        Burn.first();
        Burn.second();
        final Flusher flusher = new Flusher();
        try {
            synchronized (flusher) {
                flusher.wait(30);
            }
            final Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-version").redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            if (!p.waitFor(60, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                stuck.add("java -version never finished");
            }
        } catch (final IOException e) {
            stuck.add("cannot start java -version: " + e);
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    @BeforeAll
    static void record() throws Exception {
        recording = dir.resolve("cli.jfr");
        final Object lock = new Object();
        // A wait that times out inside the fixture's threads is recorded here and failed on below:
        // an assertion thrown on another thread would only end that thread.
        final Queue<String> stuck = new ConcurrentLinkedQueue<>();
        try (final Recording r = new Recording()) {
            r.enable("jdk.ActiveSetting");
            r.enable("jdk.ExecutionSample").withPeriod(Duration.ofMillis(10));
            r.enable("jdk.NativeMethodSample").withPeriod(Duration.ofMillis(10));
            r.enable("jdk.ThreadSleep").withThreshold(Duration.ZERO).withStackTrace();
            r.enable("jdk.JavaMonitorEnter").withThreshold(Duration.ZERO).withStackTrace();
            r.enable("jdk.ThreadPark").withThreshold(Duration.ZERO).withStackTrace();
            r.enable("jdk.JavaMonitorWait").withThreshold(Duration.ZERO).withStackTrace();
            r.enable("jdk.ProcessStart").withStackTrace();
            r.enable("jdk.ObjectAllocationSample").with("throttle", "2000/s").withStackTrace();
            // The JVM's own counters, read at the chunk's two ends: a window inside the chunk holds neither.
            r.enable("jdk.ThreadAllocationStatistics").with("period", "everyChunk");
            // For health.
            r.enable("jdk.GarbageCollection");
            r.enable("jdk.GCConfiguration");
            r.enable("jdk.ExceptionStatistics").withPeriod(Duration.ofMillis(100));
            r.enable("jdk.JavaExceptionThrow").withStackTrace();
            r.setDestination(recording);
            r.start();

            final Thread allocator = new Thread(() -> {
                final byte[][] keep = new byte[32][];
                for (int i = 0; i < 3_000; i++) {
                    keep[i % keep.length] = new byte[32 * 1024];
                }
                // A second site of the fixture's own: what else the JVM allocates while recording depends on
                // what ran before in this JVM, and alloc's tests need more sites than --sites 1 lists.
                final long[][] more = new long[32][];
                for (int i = 0; i < 1_000; i++) {
                    more[i % more.length] = Longs.make();
                }
                if (keep[0].length == 0 || more[0].length == 0) {
                    throw new IllegalStateException();
                }
            }, "alloc-cli");
            allocator.start();

            final Thread loop = new Thread(() -> {
                try {
                    Loop.idle();
                    Thread.sleep(150);
                    Loop.idle();
                    final CountDownLatch held = new CountDownLatch(1);
                    final Thread me = Thread.currentThread();
                    final Thread holder = new Thread(() -> {
                        synchronized (lock) {
                            held.countDown();
                            // Hold on until the loop is blocked on the lock, then a gap's worth more: a
                            // fixed head start lost the race on a Windows runner, where a 20 ms sleep took
                            // 126 ms and the loop found the lock free.
                            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                            while (me.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                                Thread.onSpinWait();
                            }
                            sleep();
                        }
                        sleep();
                    }, "holder-cli");
                    holder.start();
                    if (!held.await(30, TimeUnit.SECONDS)) {
                        stuck.add("holder-cli never took the lock");
                    }
                    synchronized (lock) {
                        lock.notifyAll();
                    }
                    holder.join(Duration.ofSeconds(30));
                    if (holder.isAlive()) {
                        stuck.add("holder-cli never finished");
                    }
                    Loop.idle();
                } catch (final InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            }, "loop-cli");
            loop.start();
            loop.join(Duration.ofSeconds(60));
            assertFalse(loop.isAlive(), "loop-cli never finished");
            allocator.join(Duration.ofSeconds(60));
            assertFalse(allocator.isAlive(), "alloc-cli never finished");
            // For waits and procs, after the loop so its stalls are what they were.
            final Thread waiter = new Thread(() -> waitAndStart(stuck), "waits-cli");
            waiter.start();
            waiter.join(Duration.ofSeconds(90));
            assertFalse(waiter.isAlive(), "waits-cli never finished");
            assertTrue(stuck.isEmpty(), stuck.toString());
            // For health, once the threads the other commands judge are done: a collection a
            // heap this size would not otherwise need, and one throwable made at a known site.
            System.gc();
            assertNotNull(new IllegalStateException("made for health"));
            Thread.sleep(150);
            r.stop();
        }
    }

    static void sleep() {
        try {
            Thread.sleep(150);
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    record Run(int status, String out, String err) {
    }

    /** Standard output that is gone: a closed descriptor, a full disk, a reader that quit. */
    static final class Broken extends OutputStream {
        @Override
        public void write(final int b) throws IOException {
            throw new IOException("Broken pipe");
        }
    }

    /** An error no reader should swallow or rename. */
    static final class Boom extends Error {
        @Serial
        private static final long serialVersionUID = 1L;
    }

    static Run run(final String... argv) {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final ByteArrayOutputStream err = new ByteArrayOutputStream();
        final int status = new Main(new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8)).run(argv);
        return new Run(status, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    /// The CLI configures its standard streams for machine-readable UTF-8 output on every platform.
    @Test
    void theStandardStreamsAreUtf8OnEveryPlatform() {
        // Windows' default is a code page: JSON piped to a file must be UTF-8 all the same.
        assertEquals(StandardCharsets.UTF_8, Main.utf8(FileDescriptor.out).charset());
    }

    /// Help and version can be requested without a recording.
    @Test
    void helpAndVersion() {
        assertEquals(0, run().status());
        assertTrue(run().out().contains("usage: jfrq"));
        // A first argument that starts with "--" asks for a command, except these.
        for (final String top : new String[] {"--help", "-h", "help", "--version"}) {
            final Run r = run(top);
            assertEquals(0, r.status(), top + ": " + r.err());
            assertTrue(r.out().startsWith("jfrq " + Main.VERSION), top + ": " + r.out());
        }
        assertTrue(run("--help").out().contains("stalls"));
        assertTrue(run("-h").out().contains("locks"));
        assertTrue(run("help").out().contains("alloc"));
        assertTrue(run("info", "--help").out().contains("usage: jfrq"));
        // -h after the command is help too, not a recording named "-h".
        final Run h = run("info", "-h");
        assertEquals(0, h.status(), h.err());
        assertTrue(h.out().contains("usage: jfrq"), h.out());
        assertEquals(0, run("stalls", recording.toString(), "-h").status());
        assertEquals("jfrq " + Main.VERSION + "\n", run("--version").out());
        assertEquals("jfrq " + Main.VERSION + "\n", run("info", recording.toString(), "--version").out());
    }

    /// Failures chain one way in both launchers: a later failure is suppressed into the first,
    /// except an `Error` after an exception, which becomes the failure and carries the first.
    @Test
    void anErrorAfterAnExceptionBecomesTheFailure() {
        final IOException first = new IOException("a.jfr: damaged");
        final AssertionError error = new AssertionError("b.jfr");
        assertSame(error, Main.chain(first, error));
        assertSame(first, error.getSuppressed()[0]);
        final IOException second = new IOException("c.jfr: damaged");
        assertSame(error, Main.chain(error, second));
        assertSame(second, error.getSuppressed()[1]);
        assertSame(second, Main.chain(null, second));
    }

    /// A failure is one line however its exception wrote it: RMI puts its nested cause on a
    /// new, tab-indented line.
    @Test
    void aFailureIsDescribedOnOneLine() {
        assertEquals("Exception creating connection to: 192.168.1.72; nested exception is: java.net.SocketException: "
                + "Host is down", Main.describe(new IOException("Exception creating connection to: 192.168.1.72; "
                + "nested exception is: \n\tjava.net.SocketException: Host is down")));
    }

    /// `health --sites` takes a positive count and `--throwable` at least one pattern; with both valid the
    /// creating paths get a section of their own, and without `--throwable` there is none. Each refusal is
    /// the option's own check, not an unknown option, and a comparison refuses both options.
    @Test
    void healthSitesAndThrowableAreCheckedAndListThePaths() throws IOException {
        final Run zero = run("health", recording.toString(), "--sites", "0");
        assertEquals(2, zero.status());
        assertTrue(zero.err().contains("--sites must be positive"), zero.err());
        final Run word = run("health", recording.toString(), "--sites", "two");
        assertEquals(2, word.status());
        assertTrue(word.err().contains("--sites needs a whole number from 1 to 2147483647 [value=two]"), word.err());
        final Run empty = run("health", recording.toString(), "--throwable", " ,");
        assertEquals(2, empty.status());
        assertTrue(empty.err().contains("--throwable needs at least one pattern, for example "
                + "'*TimeoutException'."), empty.err());
        final Path other = Files.copy(recording, dir.resolve("compared-copy.jfr"));
        for (final String[] option : List.of(new String[] {"--throwable", "java.*"}, new String[] {"--sites", "2"})) {
            final Run compared = run("health", recording.toString(), other.toString(), option[0], option[1]);
            assertEquals(2, compared.status(), compared.err());
            assertTrue(compared.err().contains("Use " + option[0] + " with one recording."),
                    compared.err());
        }
        final Run paths = run("health", recording.toString(), "--throwable", "java.*", "--sites", "2");
        assertEquals(0, paths.status(), paths.err());
        assertTrue(paths.out().contains("CREATING PATHS (java.*"), paths.out());
        assertTrue(paths.out().contains("VM OPERATIONS"), paths.out());
        assertFalse(run("health", recording.toString()).out().contains("CREATING PATHS"));
    }

    /// Invalid commands, arguments and option values report usage errors with exit 2.
    @Test
    void usageErrorsExitWithTwo() {
        final Run unknown = run("frobnicate", "x.jfr");
        assertEquals(2, unknown.status());
        assertTrue(unknown.err().contains("unknown command 'frobnicate'"));
        assertEquals(2, run("info").status());
        assertEquals(2, run("info", recording.toString(), "--bogus").status());
        assertEquals(2, run("stalls", recording.toString()).status());
        assertEquals(2, run("stalls", recording.toString(), "--thread", " ").status());
        assertEquals(2, run("stalls", recording.toString(), "--thread", "x", "--gap", "never").status());
        assertEquals(2, run("stalls", recording.toString(), "--thread", "x", "--idle", "(").status());
        assertEquals(2, run("alloc", recording.toString(), "--top", "-1").status());
        assertEquals(2, run("locks", recording.toString(), "--min", "abc").status());
        assertEquals(2, run("locks", recording.toString(), "--thread", "").status());
        assertEquals(2, run("alloc", recording.toString(), "--app", " ,").status());
        // Each command's grouping option belongs to it alone.
        assertEquals(2, run("health", recording.toString(), "--by-site").status());
        assertEquals(2, run("alloc", recording.toString(), "--by-site").status());
        assertEquals(2, run("locks", recording.toString(), "--app", " ,").status());
        // Options belong to their command, and durations need a unit.
        final Run misplaced = run("locks", recording.toString(), "--gap", "1s");
        assertEquals(2, misplaced.status());
        assertTrue(misplaced.err().contains("locks does not accept --gap."), misplaced.err());
        assertEquals(0, run("info", recording.toString(), "--top", "3").status());
        assertEquals(2, run("stalls", recording.toString(), "--thread", "x", "--baseline", "y").status());
        final Run bare = run("stalls", recording.toString(), "--thread", "x", "--gap", "50");
        assertEquals(2, bare.status());
        assertTrue(bare.err().contains("needs a unit"), bare.err());
        assertEquals(2, run("info", recording.toString(), "extra.jfr").status());
        final Run directory = run("info", dir.toString());
        assertEquals(2, directory.status());
        assertTrue(directory.err().contains("is a directory"), directory.err());

        // A quoted "50 " is a slip, not 50 of anything.
        final Run spaced = run("stalls", recording.toString(), "--thread", "x", "--gap", "50ms ");
        assertEquals(2, spaced.status());
        assertTrue(spaced.err().contains("Remove spaces around --gap [value=50ms ]"), spaced.err());
        // A single-dash token is a mistyped option, not a recording that does not exist.
        final Run dash = run("info", "-x", recording.toString());
        assertEquals(2, dash.status());
        assertTrue(dash.err().contains("unknown option -x"), dash.err());
        // Which of two values was meant is a guess.
        final Run twice = run("alloc", recording.toString(), "--top", "3", "--top", "4");
        assertEquals(2, twice.status());
        assertTrue(twice.err().contains("--top given twice"), twice.err());
        // An empty --html is found before the analysis, not after the report is printed.
        final Run emptyHtml = run("stalls", recording.toString(), "--thread", "loop-*", "--html=");
        assertEquals(2, emptyHtml.status());
        assertTrue(emptyHtml.err().contains("--html needs a value"), emptyHtml.err());
        assertEquals("", emptyHtml.out());
    }

    /// An HTML report cannot replace either input recording, including through a file alias.
    @Test
    void theReportNeverReplacesARecordingBeingRead() throws Exception {
        final Path copy = dir.resolve("copy.jfr");
        Files.copy(recording, copy);
        final long size = Files.size(copy);
        final Run self = run("info", copy.toString(), "--html", copy.toString());
        assertEquals(2, self.status());
        assertTrue(self.err().contains("Choose a different HTML output file. This path is an input recording"),
                self.err());
        assertEquals(size, Files.size(copy));
        // The same file by another name is the same file.
        final Run dotted = run("locks", copy.toString(), "--html", dir.resolve(".").resolve("copy.jfr").toString());
        assertEquals(2, dotted.status());
        final Run baseline = run("alloc", recording.toString(), "--baseline", copy.toString(), "--html",
                copy.toString());
        assertEquals(2, baseline.status());
        assertEquals(size, Files.size(copy));
        assertEquals("", baseline.out());
    }

    /// A failed write to stdout makes an otherwise successful answer fail.
    @Test
    void aStandardOutputThatCannotBeWrittenIsAFailure() {
        final ByteArrayOutputStream err = new ByteArrayOutputStream();
        final int status = new Main(new PrintStream(new Broken(), true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8)).run(new String[] {"info", recording.toString()});
        assertEquals(1, status);
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("cannot write the report to standard output"),
                err.toString(StandardCharsets.UTF_8));
    }

    /// Live callers can validate a question before a recording exists.
    @Test
    void aQuestionIsCheckedWithoutItsRecording() throws Exception {
        final Path later = dir.resolve("not-yet.jfr");
        Main.check(new String[] {"stalls", "--thread", "x", "--gap", "10ms"}, later);
        Main.check(new String[] {"info"}, later);
        assertThrows(Args.UsageException.class, () -> Main.check(new String[] {"stalls"}, later));
        assertThrows(Args.UsageException.class,
                () -> Main.check(new String[] {"stalls", "--thread", "x", "--gap", "50"}, later));
        assertThrows(Args.UsageException.class, () -> Main.check(new String[] {"frobnicate"}, later));
        // A window is checked before the snapshot: a bound that is not a time, and a pair known to be inverted.
        assertThrows(Args.UsageException.class, () -> Main.check(new String[] {"locks", "--from", "noon"}, later));
        assertThrows(Args.UsageException.class,
                () -> Main.check(new String[] {"locks", "--from", "+2s", "--to", "+1s"}, later));
        Main.check(new String[] {"locks", "--from", "+1s", "--to", "-1s"}, later);
        // A window empty on every recording is refused before the snapshot too, and names the file.
        for (final String[] empty : List.of(new String[] {"locks", "--to", "+0s"},
                new String[] {"locks", "--from", "-0s"})) {
            final Args.UsageException refused = assertThrows(Args.UsageException.class, () -> Main.check(empty, later));
            assertTrue(refused.getMessage().contains("file=" + later + "]"), refused.getMessage());
        }
        assertThrows(Args.UsageException.class, () -> Main.check(new String[] {"info", "extra"}, later));
        assertThrows(Args.UsageException.class,
                () -> Main.check(new String[] {"locks", "--html", later.toString()}, later));
        assertThrows(NoSuchFileException.class, () -> Main.check(new String[] {"alloc", "--baseline",
                dir.resolve("gone.jfr").toString()}, later));
        // The file about to be written cannot be the baseline: the snapshot would replace it before it is read.
        final Path t1 = dir.resolve("t1.jfr");
        Files.writeString(t1, "an earlier snapshot");
        final Args.UsageException overBaseline = assertThrows(Args.UsageException.class,
                () -> Main.check(new String[] {"alloc", "--baseline", t1.toString()}, t1));
        assertTrue(overBaseline.getMessage().contains("Choose a different snapshot output file. "
                + "This path is also an input to the question [file=" + t1),
                overBaseline.getMessage());
        assertThrows(Args.UsageException.class, () -> Main.check(new String[] {"alloc", "--baseline",
                dir.resolve(".").resolve("t1.jfr").toString()}, t1));
        Main.check(new String[] {"alloc", "--baseline", t1.toString()}, later);
    }

    /// A failed allocation comparison identifies each unreadable input.
    @Test
    void aFailedDiffNamesTheFileAndKeepsBothFailures() throws Exception {
        final Path a = dir.resolve("junk-a.jfr");
        final Path b = dir.resolve("junk-b.jfr");
        Files.writeString(a, "definitely not a recording, but long enough to have a header");
        Files.writeString(b, "not a recording either, and also long enough to have a header");
        final IOException both = assertThrows(IOException.class, () -> Main.readBoth(Window.WHOLE, a, new Nothing(), b,
                new Nothing()));
        assertTrue(both.getMessage().startsWith(a + ": "), both.getMessage());
        assertEquals(1, both.getSuppressed().length);
        assertTrue(both.getSuppressed()[0].getMessage().startsWith(b + ": "), both.getSuppressed()[0].getMessage());
        // An Error is not a damaged file: it leaves as itself.
        assertThrows(Boom.class, () -> Main.readBoth(Window.WHOLE, recording, new Exploding(), recording,
                new Nothing()));

        final Run cli = run("alloc", recording.toString(), "--baseline", b.toString());
        assertEquals(1, cli.status());
        assertTrue(cli.err().contains(b.toString()), cli.err());
    }

    /** A sink that wants nothing: the read is all that is being tested. */
    static class Nothing implements JfrReader.Sink {
        @Override
        public Set<String> eventTypes() {
            return Set.of("jdk.ThreadSleep");
        }

        @Override
        public void accept(@Transient final RecordedEvent event) {
        }
    }

    static final class Exploding extends Nothing {
        @Override
        public void begin(final Interner interner) {
            throw new Boom();
        }
    }

    /// An unreadable recording reports the reason with exit 1.
    @Test
    void damagedRecordingsExitWithOneAndSayWhy() throws Exception {
        final byte[] bytes = Files.readAllBytes(recording);
        final Path cut = dir.resolve("cut.jfr");
        Files.write(cut, Arrays.copyOf(bytes, bytes.length / 2));
        final Run r = run("stalls", cut.toString(), "--thread", "loop-*");
        assertEquals(1, r.status(), r.out());
        assertTrue(r.err().contains("truncated"), r.err());
        assertFalse(r.out().contains("No thread matched"), r.out());

        final Path junk = dir.resolve("junk.jfr");
        Files.writeString(junk, "definitely not a recording, but long enough to have a header");
        final Run j = run("info", junk.toString());
        assertEquals(1, j.status());
        assertTrue(j.err().contains("not a Flight Recorder file"), j.err());

        ByteBuffer.wrap(bytes).putLong(8, 0);
        final Path live = dir.resolve("live.jfr");
        Files.write(live, bytes);
        final Run l = run("alloc", live.toString());
        assertEquals(1, l.status());
        assertTrue(l.err().contains("still being written"), l.err());
    }

    /// A report write failure identifies the target as the source of the error.
    @Test
    void unwritableHtmlTargetIsReportedAsSuch() throws Exception {
        final Run r = run("info", recording.toString());
        assertEquals(0, r.status());
        // Found before the analysis: nothing on standard output.
        final Run bad = run("locks", recording.toString(), "--html",
                dir.resolve("no-such-dir").resolve("x.html").toString());
        assertEquals(2, bad.status());
        assertTrue(bad.err().contains("Create the HTML output directory"), bad.err());
        assertEquals("", bad.out());
        assertEquals(2, run("locks", recording.toString(), "--html", dir.toString()).status());
        // A file that refuses the write fails at the write, and says it was the report.
        final Path readOnly = dir.resolve("read-only.html");
        Files.writeString(readOnly, "");
        assertTrue(readOnly.toFile().setWritable(false));
        try {
            final Run refused = run("info", recording.toString(), "--html", readOnly.toString());
            assertEquals(1, refused.status());
            assertTrue(refused.err().contains("cannot write HTML report " + readOnly + ": permission denied"),
                    refused.err());
            assertFalse(refused.err().contains("cannot read recording"), refused.err());
        } finally {
            assertTrue(readOnly.toFile().setWritable(true));
        }
    }

    /// A missing input file is a read error.
    @Test
    void missingRecordingExitsWithOne() {
        final Run r = run("info", dir.resolve("missing.jfr").toString());
        assertEquals(1, r.status());
        assertTrue(r.err().contains("no such file or directory: " + dir.resolve("missing.jfr")), r.err());
        assertEquals(1, run("alloc", recording.toString(), "--baseline", "nope.jfr").status());
    }

    /// Timing stays on stderr, leaving stdout available for the answer.
    @Test
    void timingGoesToStderr() {
        final Run r = run("stalls", recording.toString(), "--thread", "*", "--timing");
        assertEquals(0, r.status(), r.err());
        // Parsing and analysing are separate numbers: the analysis runs inside the read,
        // in the sink's finish(), and one number could not say which of the two was slow.
        assertTrue(r.err().contains("timing: parse"), r.err());
        assertTrue(r.err().contains("timing: analyse"), r.err());
        assertTrue(r.err().contains("timing: render"), r.err());
        assertFalse(r.out().contains("timing:"));
    }

    /// The recording summary describes the file and its recorded thread and event evidence.
    @Test
    void info() throws Exception {
        final Path html = dir.resolve("info.html");
        final Run withHtml = run("info", recording.toString(), "--html", html.toString());
        assertEquals(0, withHtml.status(), withHtml.err());
        assertTrue(Files.readString(html).contains("<title>jfrq info"));
        assertTrue(Files.readString(html).contains("jdk.ThreadSleep"));
        final Run r = run("info", recording.toString());
        assertEquals(0, r.status(), r.err());
        assertTrue(r.out().startsWith("Recording  cli.jfr"));
        assertTrue(r.out().contains("Chunks     1"), r.out());
        assertTrue(r.out().contains("Sampling   ExecutionSample 10.0 ms"));
        assertTrue(r.out().contains("jdk.ThreadSleep"));
        assertTrue(r.out().contains("Event type"));
    }

    /// The JSON and text renderers report the same evidence for each command.
    @Test
    void everyCommandAnswersInJsonWithTheNumbersTheTextHas() throws Exception {
        final Map<String, Object> info = JsonParser.object(json("info", recording.toString()));
        assertEquals("info", info.get("command"));
        assertEquals("cli.jfr", map(info, "recording").get("file"));

        final Run stallsText = run("stalls", recording.toString(), "--thread", "loop-*");
        final Map<String, Object> stalls = JsonParser.object(json("stalls", recording.toString(), "--thread",
                "loop-*"));
        assertTrue(stallsText.out().contains("STALLS >= 50.0 ms: " + stalls.get("stallsFound") + " found"),
                stallsText.out() + stalls);
        assertEquals(1L, stalls.get("threadsMatched"));

        final Map<String, Object> locks = JsonParser.object(json("locks", recording.toString()));
        final String locksText = run("locks", recording.toString()).out();
        assertTrue(locksText.contains("across " + locks.get("waits") + " wait"), locksText + locks);
        JsonParser.object(json("locks", recording.toString(), "--by-site"));

        final Map<String, Object> alloc = JsonParser.object(json("alloc", recording.toString(), "--sites", "2"));
        assertEquals("alloc", alloc.get("command"));
        assertTrue(alloc.containsKey("sites"));
        final Map<String, Object> diff = JsonParser.object(json("alloc", recording.toString(), "--baseline",
                recording.toString()));
        assertEquals(0L, map(diff, "change").get("bytesPerSecondChange"));

        final Map<String, Object> hot = JsonParser.object(json("hot", recording.toString(), "--app", "dev.jfrq"));
        final String hotText = run("hot", recording.toString(), "--app", "dev.jfrq").out();
        assertTrue(hotText.contains("Samples    " + hot.get("samples") + " of threads"), hotText + hot);
        assertTrue((Long) hot.get("samples") > 0, hot.toString());

        final Map<String, Object> health = JsonParser.object(json("health", recording.toString()));
        final String healthText = run("health", recording.toString()).out();
        assertTrue(healthText.contains("Collections  " + map(health, "gc").get("collections") + " ("),
                healthText + health);
    }

    /// The health report includes the JVM evidence recorded by the fixture.
    @Test
    void health() throws Exception {
        final Path html = dir.resolve("health.html");
        final Run r = run("health", recording.toString(), "--top", "2", "--html", html.toString());
        assertEquals(0, r.status(), r.err());
        for (final String section : List.of("FINDINGS", "GC", "TRENDS", "THROWABLES CREATED")) {
            assertTrue(r.out().contains("\n" + section), section + " in " + r.out());
        }
        assertTrue(r.out().contains("caused by System.gc()"), r.out());
        assertTrue(r.out().contains("java.lang.IllegalStateException"), r.out());
        assertTrue(Files.readString(html).contains("<title>jfrq health"));
        assertEquals(2, run("health", recording.toString(), "--sites").status());
        // The native memory rows are --top categories and the total: + 1 must not overflow.
        final String max = String.valueOf(Integer.MAX_VALUE);
        assertEquals(0, run("health", recording.toString(), "--top", max).status());
        assertEquals(0, run("health", recording.toString(), "--top", max, "--json").status());
        assertEquals(0, run("health", recording.toString(), "--top", max, "--html", html.toString()).status());
    }

    /** The command's standard output with --json appended, which must be the JSON document alone. */
    private String json(final String... argv) {
        final String[] withJson = Arrays.copyOf(argv, argv.length + 1);
        withJson[argv.length] = "--json";
        final Run r = run(withJson);
        assertEquals(0, r.status(), r.err());
        return r.out();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(final Map<String, Object> doc, final String name) {
        return (Map<String, Object>) doc.get(name);
    }

    @SuppressWarnings("unchecked")
    private static List<Object> list(final Map<String, Object> doc, final String name) {
        return (List<Object>) doc.get(name);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(final Object o) {
        return (Map<String, Object>) o;
    }

    /// Allocation reports attribute the fixture’s allocation evidence to the allocating code.
    @Test
    void alloc() throws Exception {
        final Path html = dir.resolve("alloc.html");
        final Run r = run("alloc", recording.toString(), "--top", "3", "--sites", "1", "--html", html.toString());
        assertEquals(0, r.status(), r.err());
        assertTrue(r.out().contains("BY THREAD"));
        assertTrue(r.out().contains("alloc-cli"));
        assertTrue(r.out().contains("BY CLASS"));
        assertTrue(r.out().contains("byte[]"));
        assertTrue(r.out().contains("BY SITE"));
        assertTrue(r.err().contains("HTML report written"));
        assertTrue(Files.readString(html).contains("<title>jfrq alloc"));

        // The site table is always shown; --sites says how many rows, and the rest are counted,
        // in the HTML report as in the text. The input first: more sites than --sites 1 lists.
        assertTrue((Long) JsonParser.object(json("alloc", recording.toString())).get("sitesFound") > 1);
        assertTrue(Files.readString(html).contains(" more site"), "the HTML report counts the sites it left out");
        assertTrue(JsonParser.object(json("alloc", recording.toString())).containsKey("sites"));
        final Run plain = run("alloc", recording.toString());
        assertTrue(plain.out().contains("BY SITE"), plain.out());
        assertTrue(r.out().contains(" more site"), r.out());
        // 0.2.1's flag spelling is refused with what the option now takes.
        final Run flag = run("alloc", recording.toString(), "--sites");
        assertEquals(2, flag.status());
        assertTrue(flag.err().contains("--sites needs a value. Give a site limit"),
                flag.err());

        // --app attributes each stack to the test's own frames instead of to the JDK method
        // that allocated, so the rows are named after this file rather than after the JDK.
        final Run app = run("alloc", recording.toString(), "--app", "dev.jfrq");
        assertEquals(0, app.status(), app.err());
        assertTrue(app.out().contains("dev.jfrq."), app.out());
    }

    /// `hot` prints its three sections, names the loop's site under `--app`, and rejects a zero bucket
    /// and a foreign option.
    @Test
    void hot() throws Exception {
        final Path html = dir.resolve("hot.html");
        final Run r = run("hot", recording.toString(), "--app", "dev.jfrq", "--bucket", "1s", "--html",
                html.toString());
        assertEquals(0, r.status(), r.err());
        for (final String section : List.of("BY THREAD FAMILY", "LEAF METHODS",
                "TIMELINE (samples per 1.00 s from the window's start, UTC)")) {
            assertTrue(r.out().contains("\n" + section), section + " in " + r.out());
        }
        // The fixture's loop spins in Loop.idle: the family and its site, named under --app.
        assertTrue(r.out().contains("loop-cli"), r.out());
        assertTrue(r.out().contains("dev.jfrq.cli.MainTest$Loop.idle"), r.out());
        assertTrue(Files.readString(html).contains("<title>jfrq hot"));
        assertEquals(2, run("hot", recording.toString(), "--bucket", "0s").status());
        assertEquals(2, run("hot", recording.toString(), "--bucket", "infinity").status());
        assertEquals(2, run("hot", recording.toString(), "--sites").status());
        assertEquals(2, run("hot", recording.toString(), "--sites", "0").status());
        assertEquals(2, run("hot", recording.toString(), "--sites", "x").status());
    }

    /// `hot --sites N` lists at most N sites per family, and the line that sums the rest names the option.
    @Test
    void hotSitesListsThatManySitesPerFamily() {
        final String file = recording.toString();
        // The input first: the family with the most sites, which JSON lists whole under a --top that large.
        Map<String, Object> widest = Map.of("sitesFound", 0L);
        for (final Object f : list(JsonParser.object(json("hot", file, "--top", "1000")), "families")) {
            if (count(object(f), "sitesFound") > count(widest, "sitesFound")) {
                widest = object(f);
            }
        }
        final long found = count(widest, "sitesFound");
        assertTrue(found > 1, "no family has more sites than --sites 1 lists: " + widest);
        long rest = 0;
        for (final Object site : list(widest, "sites").subList(1, (int) found)) {
            rest += count(object(site), "samples");
        }
        final long threads = count(widest, "threads");
        final String row = widest.get("family") + (threads == 1 ? "" : " (" + threads + " threads)");

        final Run one = run("hot", file, "--top", "1000", "--sites", "1");
        assertEquals(0, one.status(), one.err());
        final List<String> block = familyBlock(one.out(), row);
        assertEquals(1, block.stream().filter(l -> l.matches(" {11,16}\\d+  [^(].*")).count(), one.out());
        assertTrue(block.contains(String.format(Locale.ROOT, "%17d  (%s)", rest,
                Listing.more((int) found - 1, "sites", "--sites"))), one.out());

        final Run all = run("hot", file, "--top", "1000", "--sites", "1000");
        assertEquals(0, all.status(), all.err());
        assertFalse(familyTable(all.out()).contains("--sites to list them"), all.out());
    }

    /// Without `--native`, `hot` counts Java samples and its header says so in the words it always
    /// used; `--native` is hot's alone.
    @Test
    void hotWithoutNativeReadsJavaSamples() {
        final Run text = run("hot", recording.toString());
        assertEquals(0, text.status(), text.err());
        final Map<String, Object> doc = JsonParser.object(json("hot", recording.toString()));
        assertEquals("jdk.ExecutionSample", doc.get("event"));
        final String families = doc.get("familiesFound") + (count(doc, "familiesFound") == 1 ? " family" : " families");
        assertTrue(text.out().contains("\nSamples    " + doc.get("samples") + " of threads running Java code, in "
                + families + "\n"), text.out());
        assertTrue(text.out().contains("\nSampling   ExecutionSample "), text.out());
        assertFalse(text.out().contains("NativeMethodSample"), text.out());
        final Run waits = run("waits", recording.toString(), "--native");
        assertEquals(2, waits.status());
        assertTrue(waits.err().startsWith("jfrq: waits does not accept --native."), waits.err());
    }

    /// `hot --native` on a thread blocked in a socket read counts exactly the recording's
    /// `jdk.NativeMethodSample` events of that thread, read back with `RecordingFile`, and each
    /// sample's leaf is the native method the read sat in; with the event off it names the setting.
    @Test
    void hotNativeCountsNativeSamplesWithTheNativeMethodAsLeaf() throws Exception {
        final Path file = dir.resolve("native.jfr");
        try (final Recording r = new Recording();
             final ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             final Socket client = new Socket(InetAddress.getLoopbackAddress(), server.getLocalPort());
             final Socket peer = server.accept()) {
            r.enable("jdk.ActiveSetting");
            r.enable("jdk.ExecutionSample").withPeriod(Duration.ofMillis(10));
            r.enable("jdk.NativeMethodSample").withPeriod(Duration.ofMillis(10));
            r.setDestination(file);
            r.start();
            // The peer writes nothing: the read blocks in native code until the peer shuts its output.
            final Thread reader = new Thread(() -> {
                try {
                    client.getInputStream().read();
                } catch (final IOException e) {
                    throw new IllegalStateException("the read failed instead of seeing the peer's end", e);
                }
            }, "native-reader");
            reader.start();
            final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(600);
            while (System.nanoTime() - deadline < 0) {
                Thread.onSpinWait();
            }
            r.stop();
            peer.shutdownOutput();
            reader.join(Duration.ofSeconds(30));
            assertFalse(reader.isAlive(), "native-reader never finished");
            assertFalse(server.isClosed());
        }
        // The oracle: the reader's native samples and their top frames, straight from the file.
        final Map<String, Long> leaves = new HashMap<>();
        long samples = 0;
        for (final RecordedEvent e : RecordingFile.readAllEvents(file)) {
            if (!e.getEventType().getName().equals("jdk.NativeMethodSample")
                    || !"native-reader".equals(e.getThread("sampledThread").getJavaName())) {
                continue;
            }
            samples++;
            final RecordedMethod leaf = e.getStackTrace().getFrames().getFirst().getMethod();
            assertTrue(Modifier.isNative(leaf.getModifiers()), leaf.getType().getName() + "." + leaf.getName());
            leaves.merge(leaf.getType().getName() + "." + leaf.getName(), 1L, Long::sum);
        }
        assertTrue(samples > 0, "no native sample of the reader: the fixture did not block in native code");

        final Map<String, Object> doc = JsonParser.object(json("hot", file.toString(), "--native", "--thread",
                "native-reader", "--top", "1000"));
        assertEquals("jdk.NativeMethodSample", doc.get("event"));
        assertEquals(samples, count(doc, "samples"));
        final Map<String, Long> reported = new HashMap<>();
        for (final Object leaf : list(doc, "leaves")) {
            reported.put((String) object(leaf).get("frame"), count(object(leaf), "samples"));
        }
        assertEquals(leaves, reported);

        final Run text = run("hot", file.toString(), "--native", "--thread", "native-reader");
        assertEquals(0, text.status(), text.err());
        assertTrue(text.out().contains("\nSamples    " + samples + " native samples (where threads sat in native "
                + "code; not CPU), in 1 family\n"), text.out());
        assertTrue(text.out().contains("\nSampling   NativeMethodSample 10.0 ms"), text.out());
        final Path html = dir.resolve("native.html");
        assertEquals(0, run("hot", file.toString(), "--native", "--html", html.toString()).status());
        assertTrue(Files.readString(html).contains("native samples (where threads sat in native code; not CPU)"));
        // The sampler was on, but no thread matches: the answer says so instead of asking to enable it.
        final Run empty = run("hot", file.toString(), "--native", "--thread", "no-such-thread");
        assertEquals(0, empty.status(), empty.err());
        assertTrue(empty.out().contains("\nNo native samples: jdk.NativeMethodSample was on, and no sample matched "
                + "the query"), empty.out());

        // A recording with the event off: no sample is native, so the answer names the setting.
        final Path off = dir.resolve("native-off.jfr");
        try (final Recording r = new Recording()) {
            r.enable("jdk.ActiveSetting");
            r.enable("jdk.ExecutionSample").withPeriod(Duration.ofMillis(10));
            r.disable("jdk.NativeMethodSample");
            r.setDestination(off);
            r.start();
            Burn.first();
            r.stop();
        }
        final Run none = run("hot", off.toString(), "--native");
        assertEquals(0, none.status(), none.err());
        assertTrue(none.out().contains("\nNo native samples. Record with jdk.NativeMethodSample#enabled=true,"
                + "jdk.NativeMethodSample#period=20ms"), none.out());
        final Map<String, Object> noneDoc = JsonParser.object(json("hot", off.toString(), "--native"));
        assertEquals(0L, noneDoc.get("samples"));
    }

    private static long count(final Map<String, Object> doc, final String name) {
        return ((Number) doc.get(name)).longValue();
    }

    /** The family table of {@code hot}'s text. */
    private static String familyTable(final String text) {
        return text.substring(text.indexOf("BY THREAD FAMILY"), text.indexOf("LEAF METHODS"));
    }

    /**
     * The lines under the family {@code row} of {@code hot}'s family table, up to the next family's row: a
     * family's row is a count, a share, the name.
     */
    private static List<String> familyBlock(final String text, final String row) {
        final List<String> block = new ArrayList<>();
        boolean in = false;
        for (final String line : familyTable(text).lines().toList()) {
            if (line.matches(" {0,7}\\d+ +\\d+\\.\\d%  .*")) {
                in = line.substring(line.indexOf("%  ") + 3).equals(row);
            } else if (in) {
                block.add(line);
            }
        }
        assertFalse(block.isEmpty(), row + " in " + text);
        return block;
    }

    /// `procs` counts the fixture's process start by command and by the family of the thread that made it, in
    /// text, JSON and HTML, and takes `--app` but not a foreign option.
    @Test
    void procs() throws Exception {
        final Path html = dir.resolve("procs.html");
        final Run r = run("procs", recording.toString(), "--app", "dev.jfrq", "--html", html.toString());
        assertEquals(0, r.status(), r.err());
        for (final String section : List.of("BY COMMAND", "BY THREAD FAMILY")) {
            assertTrue(r.out().contains("\n" + section), section + " in " + r.out());
        }
        assertTrue(r.out().contains("waits-cli"), r.out());
        assertTrue(r.out().contains("dev.jfrq.cli.MainTest.waitAndStart"), r.out());
        assertTrue(Files.readString(html).contains("<title>jfrq procs"));

        final Map<String, Object> doc = JsonParser.object(json("procs", recording.toString()));
        assertEquals("procs", doc.get("command"));
        assertTrue((Long) doc.get("processStarts") >= 1, doc.toString());
        assertTrue(r.out().contains("Processes  " + doc.get("processStarts") + " started"), r.out() + doc);
        final Map<String, Object> first = object(list(doc, "commands").getFirst());
        assertTrue(((String) first.get("example")).endsWith(" -version"), first.toString());
        assertTrue(list(doc, "families").stream().anyMatch(f -> "waits-cli".equals(object(f).get("family"))),
                doc.toString());
        // procs takes --thread now; --class is still another command's.
        assertEquals(2, run("procs", recording.toString(), "--class", "x").status());
    }

    /// `waits` names the fixture's `Object.wait` by its monitor's class, under its site, with the thresholds;
    /// `--thread` and `--class` narrow it, 0.2.1's `--monitor` names `--class`, and a foreign option is a usage error.
    @Test
    void waits() throws Exception {
        final Path html = dir.resolve("waits.html");
        final Run r = run("waits", recording.toString(), "--thread", "waits-*", "--class", "*MainTest$Flusher",
                "--app", "dev.jfrq", "--html", html.toString());
        assertEquals(0, r.status(), r.err());
        assertTrue(r.out().contains("Thresholds JavaMonitorWait 0 ns"), r.out());
        assertTrue(r.out().contains("  wait  dev.jfrq.cli.MainTest$Flusher  "), r.out());
        assertTrue(r.out().contains("dev.jfrq.cli.MainTest.waitAndStart"), r.out());
        assertTrue(Files.readString(html).contains("<title>jfrq waits"));

        final Map<String, Object> doc = JsonParser.object(json("waits", recording.toString(), "--thread", "waits-*",
                "--class", "*Flusher"));
        assertEquals(1L, doc.get("classesFound"), doc.toString());
        final Map<String, Object> flusher = object(list(doc, "classes").getFirst());
        assertEquals("WAIT", flusher.get("kind"));
        assertFalse(flusher.containsKey("event"), flusher.toString());
        assertEquals("dev.jfrq.cli.MainTest$Flusher", flusher.get("class"));
        assertEquals(1L, flusher.get("waits"));
        assertTrue((Long) flusher.get("totalNanos") > 0, flusher.toString());
        assertEquals(0L, map(doc, "thresholdNanos").get("jdk.JavaMonitorWait"));

        final Run none = run("waits", recording.toString(), "--thread", "nobody");
        assertEquals(0, none.status(), none.err());
        assertTrue(none.out().contains("No waits match."), none.out());
        assertEquals(2, run("waits", recording.toString(), "--class", ",").status());
        // A filter that matches nothing points at the options that exist.
        final Run nothing = run("waits", recording.toString(), "--class", "no.such.Class");
        assertEquals(0, nothing.status(), nothing.err());
        assertTrue(nothing.out().contains("check --thread and --class"), nothing.out());
        assertTrue(run("locks", recording.toString(), "--class", "no.such.Class").out().contains("--class"));
        assertEquals(2, run("waits", recording.toString(), "--class", "--json").status());
        final Run moved = run("waits", recording.toString(), "--monitor", "*Flusher");
        assertEquals(2, moved.status());
        assertTrue(moved.err().contains("Use --class GLOB in place of --monitor."), moved.err());
        assertTrue(run("locks", recording.toString(), "--lock", "x").err()
                .contains("Use --class GLOB in place of --lock."));
        assertEquals(2, run("waits", recording.toString(), "--sites", "0").status());
        assertEquals(0, run("waits", recording.toString(), "--bucket", "1s").status());
    }

    /// Every `--bucket` command gives each ranked row a series whose buckets add up to the row's total; text and
    /// HTML print the same timeline.
    @Test
    void aRowsSeriesAddsUpToItsTotal() throws Exception {
        final String file = recording.toString();
        final Map<String, Object> hot = JsonParser.object(json("hot", file, "--top", "1000", "--bucket", "1s"));
        assertFalse(list(hot, "families").isEmpty(), hot.toString());
        for (final Object f : list(hot, "families")) {
            assertEquals(count(object(f), "samples"), seriesSum(object(f)), f.toString());
        }
        final Map<String, Object> waits = JsonParser.object(json("waits", file, "--top", "1000", "--bucket", "1s"));
        assertFalse(list(waits, "classes").isEmpty(), waits.toString());
        for (final Object c : list(waits, "classes")) {
            assertEquals(count(object(c), "totalNanos"), seriesSum(object(c)), c.toString());
        }
        final Map<String, Object> locks = JsonParser.object(json("locks", file, "--top", "1000", "--bucket", "1s"));
        assertFalse(list(locks, "locks").isEmpty(), locks.toString());
        for (final Object l : list(locks, "locks")) {
            assertEquals(count(object(l), "totalNanos"), seriesSum(object(l)), l.toString());
        }
        final Map<String, Object> sites = JsonParser.object(json("locks", file, "--top", "1000", "--by-site"));
        assertFalse(list(sites, "sites").isEmpty(), sites.toString());
        for (final Object s : list(sites, "sites")) {
            assertEquals(count(object(s), "totalNanos"), seriesSum(object(s)), s.toString());
        }
        final Map<String, Object> stalls = JsonParser.object(json("stalls", file, "--thread", "loop-*", "--top", "1000",
                "--bucket", "500ms"));
        assertFalse(list(stalls, "threads").isEmpty(), stalls.toString());
        for (final Object t : list(stalls, "threads")) {
            assertEquals(count(object(t), "stalledNanos"), seriesSum(object(t)), t.toString());
            assertEquals(500_000_000L, count(map(object(t), "series"), "bucketNanos"), t.toString());
        }

        final RecordedEvent monitorWait = RecordingFile.readAllEvents(recording).stream()
                .filter(e -> e.getEventType().getName().equals("jdk.JavaMonitorWait"))
                .filter(e -> Flusher.class.getName().equals(e.getClass("monitorClass").getName()))
                .findFirst().orElseThrow();
        final Duration clipped = Duration.ofMillis(8);
        assertTrue(monitorWait.getDuration().compareTo(clipped) >= 0);
        final Path html = dir.resolve("waits-bucket.html");
        final Run text = run("waits", file, "--thread", "waits-cli", "--class", "*Flusher", "--bucket", "5ms",
                "--from", monitorWait.getStartTime().toString(),
                "--to", monitorWait.getStartTime().plus(clipped).toString(), "--html", html.toString());
        assertEquals(0, text.status(), text.err());
        final String heading = "wait time per 5.00 ms from the window's start, UTC";
        final String textHeading = "\nTIMELINE (" + heading + ")\n";
        final int textAt = text.out().indexOf(textHeading);
        assertTrue(textAt >= 0, text.out());
        final List<String> rows = text.out().substring(textAt + textHeading.length()).lines()
                .map(String::strip).filter(s -> s.startsWith("+")).toList();
        assertEquals(2, rows.size(), text.out());
        assertTrue(rows.getFirst().endsWith("  5.00 ms"), rows.toString());
        assertTrue(rows.getLast().matches(".*\\(partial\\) +3\\.00 ms"), rows.toString());

        final String page = Files.readString(html);
        final int htmlAt = page.indexOf("<h2>Timeline (" + heading + ")</h2>");
        assertTrue(htmlAt >= 0, page);
        final int tableEnd = page.indexOf("</table>", htmlAt);
        assertTrue(tableEnd > htmlAt, page);
        final Matcher cells = Pattern.compile("<td class=\"n\">([^<]+)</td>")
                .matcher(page.substring(htmlAt, tableEnd));
        assertEquals(List.of("5.00 ms", "3.00 ms"), cells.results().map(c -> c.group(1)).toList());
        assertTrue(page.substring(htmlAt, tableEnd).contains("(partial)</td>"), page);
    }

    /// `--bucket` takes a positive duration with a unit, or `auto`, on every command that draws a timeline; the
    /// rest is exit 2 naming the option.
    @Test
    void bucketTakesAPositiveDurationOrAuto() {
        final String file = recording.toString();
        for (final List<String> command : List.of(List.of("hot"), List.of("waits"), List.of("locks"),
                List.of("stalls", "--thread", "loop-*"))) {
            for (final String bad : List.of("0", "-1s", "5")) {
                final List<String> argv = new ArrayList<>(command);
                argv.add(1, file);
                argv.add("--bucket");
                argv.add(bad);
                final Run r = run(argv.toArray(String[]::new));
                assertEquals(2, r.status(), argv + ": " + r.err());
                assertTrue(r.err().contains("--bucket"), argv + ": " + r.err());
            }
            final List<String> auto = new ArrayList<>(command);
            auto.add(1, file);
            auto.add("--bucket");
            auto.add("auto");
            final Run r = run(auto.toArray(String[]::new));
            assertEquals(0, r.status(), auto + ": " + r.err());
        }
        // No --bucket and --bucket auto both give the auto width of the window, not a fixed default.
        for (final Map<String, Object> doc : List.of(JsonParser.object(json("hot", file)),
                JsonParser.object(json("hot", file, "--bucket", "auto")))) {
            final long windowNanos = count(map(doc, "window"), "durationNanos");
            assertEquals(Series.autoNanos(windowNanos), count(doc, "bucketNanos"), doc.toString());
            assertNotEquals(300_000_000_000L, count(doc, "bucketNanos"), doc.toString());
        }
    }

    /// The `--bucket` every command shares: absent and `auto` are `Series.AUTO`, a duration is its width.
    @Test
    void anAbsentBucketIsAuto() {
        final Set<String> valued = Set.of("bucket");
        assertEquals(Series.AUTO, Main.bucket(Args.parse(new String[] {"r.jfr"}, valued, Set.of())));
        assertEquals(Series.AUTO, Main.bucket(Args.parse(new String[] {"r.jfr", "--bucket", "auto"}, valued,
                Set.of())));
        assertEquals(2_000_000_000L, Main.bucket(Args.parse(new String[] {"r.jfr", "--bucket", "2s"}, valued,
                Set.of())));
    }

    /// `--from` moves the buckets with it: the first starts at the window's start, not the file's.
    @Test
    void fromMovesTheBucketsToTheWindowsStart() {
        final String file = recording.toString();
        final Map<String, Object> whole = JsonParser.object(json("hot", file, "--top", "1"));
        final Map<String, Object> wholeSeries = map(object(list(whole, "families").getFirst()), "series");
        assertEquals(count(map(whole, "window"), "startOffsetNanos"), count(wholeSeries, "startOffsetNanos"));

        final Map<String, Object> doc = JsonParser.object(json("hot", file, "--from", "+0.25s", "--top", "1",
                "--bucket", "100ms"));
        final long windowStart = count(map(doc, "window"), "startOffsetNanos");
        assertEquals(250_000_000L, windowStart, doc.toString());
        for (final Object f : list(doc, "families")) {
            final Map<String, Object> series = map(object(f), "series");
            assertEquals(windowStart, count(series, "startOffsetNanos"), f.toString());
            assertEquals(100_000_000L, count(series, "bucketNanos"), f.toString());
        }
        final Map<String, Object> waits = JsonParser.object(json("waits", file, "--from", "+0.25s"));
        for (final Object c : list(waits, "classes")) {
            assertEquals(windowStart, count(map(object(c), "series"), "startOffsetNanos"), c.toString());
        }
    }

    /// A row's series values added up.
    private static long seriesSum(final Map<String, Object> row) {
        long sum = 0;
        for (final Object v : list(map(row, "series"), "values")) {
            sum += ((Number) v).longValue();
        }
        return sum;
    }

    /// `timeline`'s totals are what each quantity's own command answers over the same window: `hot`'s
    /// samples, `locks`' blocked time, `alloc`'s estimate and `health`'s GC pause; and each column's
    /// buckets add up to its total, one value per bucket.
    @Test
    void timelineTotalsAreWhatEachCommandAnswers() {
        final String file = recording.toString();
        for (final List<String> window : List.of(List.<String>of(), List.of("--from", "+0.1s", "--to", "-0.05s"))) {
            for (final List<String> threads : List.of(List.<String>of(), List.of("--thread", "loop-*"))) {
                final List<String> options = new ArrayList<>(window);
                options.addAll(threads);
                final Map<String, Object> timeline = JsonParser.object(json(argv("timeline", file, options)));
                final String what = options.toString();
                assertEquals(count(JsonParser.object(json(argv("hot", file, options))), "samples"),
                        total(timeline, "cpuSamples"), what);
                assertEquals(count(JsonParser.object(json(argv("locks", file, options))), "blockedNanos"),
                        total(timeline, "lockWaitNanos"), what);
                assertEquals(count(JsonParser.object(json(argv("alloc", file, options))), "estimatedBytes"),
                        total(timeline, "allocationBytes"), what);
                if (threads.isEmpty()) {
                    assertEquals(count(map(JsonParser.object(json(argv("health", file, options))), "gc"),
                            "pauseNanos"), total(timeline, "gcPauseNanos"), what);
                }
                for (final String quantity : List.of("cpuSamples", "gcPauseNanos", "allocationBytes",
                        "lockWaitNanos")) {
                    final Map<String, Object> column = map(timeline, quantity);
                    final int buckets = list(timeline, "buckets").size();
                    assertEquals(buckets, list(column, "values").size(), what + " " + quantity);
                    assertEquals(buckets, list(column, "partial").size(), what + " " + quantity);
                    long sum = 0;
                    for (final Object v : list(column, "values")) {
                        sum += ((Number) v).longValue();
                    }
                    assertEquals(total(timeline, quantity), sum, what + " " + quantity);
                }
            }
        }
    }

    /// A `timeline` column's total, which is a number where the quantity was recorded.
    private static long total(final Map<String, Object> timeline, final String quantity) {
        return count(map(timeline, quantity), "total");
    }

    private static String[] argv(final String command, final String file, final List<String> options) {
        final List<String> argv = new ArrayList<>(List.of(command, file));
        argv.addAll(options);
        return argv.toArray(String[]::new);
    }

    /// `timeline --thread` narrows the samples, allocation and lock waits to the threads it names; the GC
    /// pause stops every thread, stays the same and says so.
    @Test
    void timelineThreadNarrowsEverythingButTheGcPause() {
        final String file = recording.toString();
        final Map<String, Object> all = JsonParser.object(json("timeline", file));
        final Map<String, Object> loop = JsonParser.object(json("timeline", file, "--thread", "loop-cli"));
        assertTrue(total(loop, "cpuSamples") < total(all, "cpuSamples"), loop + " " + all);
        assertTrue(total(loop, "allocationBytes") < total(all, "allocationBytes"), loop + " " + all);
        assertTrue(total(loop, "lockWaitNanos") > 0, loop.toString());
        assertTrue(total(all, "gcPauseNanos") > 0, all.toString());
        assertEquals(map(all, "gcPauseNanos"), map(loop, "gcPauseNanos"));
        final Run text = run("timeline", file, "--thread", "loop-cli", "--bucket", "100ms");
        assertEquals(0, text.status(), text.err());
        assertTrue(text.out().contains("GC pause   JVM-wide"), text.out());
        assertTrue(text.out().contains("TIMELINE (per 100 ms from the window's start, UTC)"), text.out());
        assertTrue(text.out().contains("\n  Total "), text.out());
    }

    /// An event type the recording did not enable is `null` in every bucket and the total, and `off` in the
    /// text, never 0; the quantities that were recorded are numbers. Every value of a column has one type:
    /// a number or `null`, and every `partial` a boolean.
    @Test
    void timelineGivesNullForADisabledType() throws Exception {
        final Path file = dir.resolve("timeline-off.jfr");
        try (final Recording r = new Recording()) {
            r.enable("jdk.ActiveSetting");
            r.enable("jdk.JavaMonitorEnter").withThreshold(Duration.ZERO);
            r.enable("jdk.GarbageCollection");
            r.enable("jdk.ObjectAllocationSample");
            r.setDestination(file);
            r.start();
            Loop.idle();
            r.stop();
        }
        final Map<String, Object> doc = JsonParser.object(json("timeline", file.toString()));
        assertFalse(list(doc, "buckets").isEmpty());
        final Map<String, Object> cpu = map(doc, "cpuSamples");
        final Map<String, Object> locks = map(doc, "lockWaitNanos");
        assertEquals(list(doc, "buckets").size(), list(cpu, "values").size(), doc.toString());
        for (final Object v : list(cpu, "values")) {
            assertNull(v, doc.toString());
        }
        for (final Object v : list(locks, "values")) {
            assertTrue(v instanceof Number, doc.toString());
        }
        for (final Object p : list(cpu, "partial")) {
            assertEquals(Boolean.FALSE, p, doc.toString());
        }
        assertTrue(cpu.containsKey("total") && cpu.get("total") == null, doc.toString());
        assertTrue(locks.get("total") instanceof Number, doc.toString());
        final Run text = run("timeline", file.toString());
        assertTrue(text.out().contains("\n  Total ") && text.out().contains(" off "), text.out());
    }

    /// `timeline` takes only its own options: one that belongs to another command is a usage error, and
    /// so is `--top`, since every bucket is listed.
    @Test
    void timelineRefusesAnotherCommandsOption() {
        for (final String option : List.of("--class", "--min", "--by-site", "--app")) {
            final Run r = run("timeline", recording.toString(), option, "x");
            assertEquals(2, r.status(), option + ": " + r.err());
            assertTrue(r.err().contains(option), r.err());
        }
        final Run top = run("timeline", recording.toString(), "--top", "3");
        assertEquals(2, top.status(), top.err());
        assertTrue(top.err().startsWith("jfrq: timeline does not accept --top."), top.err());
        final Path html = dir.resolve("timeline.html");
        assertEquals(0, run("timeline", recording.toString(), "--html", html.toString()).status());
    }

    /// A bucket wider than the window, from an epoch start where start plus width passes `Long.MAX_VALUE`,
    /// is one bucket as long as the window, cut short, and a `--thread` that matches nothing still keeps
    /// the JVM-wide GC pause.
    @Test
    void timelineTakesABucketWiderThanTheWindow() {
        final String file = recording.toString();
        final Map<String, Object> doc = JsonParser.object(json("timeline", file, "--bucket", "8000000000s",
                "--thread", "no-such-thread"));
        final List<Object> buckets = list(doc, "buckets");
        assertEquals(1, buckets.size(), doc.toString());
        assertEquals(Boolean.TRUE, doc.get("lastPartial"), doc.toString());
        assertEquals(count(map(doc, "window"), "durationNanos"), count(object(buckets.getFirst()), "durationNanos"),
                doc.toString());
        final long gcNanos = count(map(JsonParser.object(json("health", file)), "gc"), "pauseNanos");
        assertTrue(gcNanos > 0, doc.toString());
        assertEquals(gcNanos, total(doc, "gcPauseNanos"), doc.toString());
        assertEquals(0, total(doc, "cpuSamples"), doc.toString());
    }

    /// The allocation column splits the window's own estimate across the buckets, a thread's first sample
    /// left out by what the whole window knows of its start: its buckets add up to `alloc` on that window.
    /// The window starts after the recording's first millisecond bucket that allocated, so it cuts into the
    /// burst wherever it landed: a fixed `+0.05s` found the burst over on a loaded machine.
    @Test
    void timelineAllocationAddsUpToAllocOnTheWindow() {
        final String file = recording.toString();
        final Map<String, Object> whole = JsonParser.object(json("timeline", file, "--bucket", "1ms"));
        final List<Object> wholeBytes = list(map(whole, "allocationBytes"), "values");
        int first = -1;
        int allocating = 0;
        for (int i = 0; i < wholeBytes.size(); i++) {
            if (((Number) wholeBytes.get(i)).longValue() > 0) {
                allocating++;
                if (first < 0) {
                    first = i;
                }
            }
        }
        // Two allocating buckets stay in the window, so one left-out first sample cannot empty it.
        assertTrue(allocating > 2, whole.toString());
        final String from = (String) object(list(whole, "buckets").get(first + 1)).get("start");
        final List<String> options = List.of("--from", from, "--bucket", "100ms");
        final Map<String, Object> timeline = JsonParser.object(json(argv("timeline", file, options)));
        final List<Object> values = list(map(timeline, "allocationBytes"), "values");
        assertTrue(values.size() > 1, timeline.toString());
        long sum = 0;
        for (final Object v : values) {
            sum += ((Number) v).longValue();
        }
        final long alloc = count(JsonParser.object(json("alloc", file, "--from", from)), "estimatedBytes");
        assertTrue(alloc > 0, timeline.toString());
        assertEquals(alloc, sum, timeline.toString());
    }

    /// `waits` takes `--sites` as `hot` does: one listed site per class, the rest summed on a line naming the option.
    @Test
    void waitsTakesSites() {
        final Run all = run("waits", recording.toString(), "--sites", "1000");
        assertEquals(0, all.status(), all.err());
        assertFalse(all.out().contains(" more sites"), all.out());
        final Run one = run("waits", recording.toString(), "--sites", "1");
        assertEquals(0, one.status(), one.err());
        assertFalse(one.out().contains("--top to list them)"), one.out());
    }

    /// The lock report can group contention by acquisition site.
    @Test
    void locksBySite() {
        final Run r = run("locks", recording.toString(), "--by-site");
        assertEquals(0, r.status(), r.err());
        // The fixture's loop thread waited on holder-cli's monitor, so there is a site to rank.
        assertTrue(r.out().contains("\nLOCK SITES BY TOTAL WAIT ("), r.out());
        assertTrue(r.out().contains("loop-cli"), r.out());
        assertFalse(r.out().contains("\nLOCKS BY TOTAL WAIT\n"), r.out());
    }

    /// The allocation comparison uses the named baseline and reports changes by site.
    @Test
    void allocDiff() throws Exception {
        final Path html = dir.resolve("diff.html");
        final Run r = run("alloc", recording.toString(), "--baseline", recording.toString(), "--html",
                html.toString());
        assertEquals(0, r.status(), r.err());
        assertTrue(r.out().contains("Baseline   cli.jfr"));
        // A recording against itself: every site is unchanged, and both sides carry the same
        // samples, which is what says the row is a real comparison and not one side only.
        assertTrue(r.out().contains("BY SITE ("), r.out());
        // --app groups the diff the same way it groups a single report.
        final Run byApp = run("alloc", recording.toString(), "--baseline", recording.toString(), "--app", "dev.jfrq");
        assertEquals(0, byApp.status(), byApp.err());
        assertTrue(byApp.out().contains("dev.jfrq."), byApp.out());
        assertFalse(r.out().contains("WARNING"), r.out());

        // A damaged baseline is said so on the diff, text and HTML.
        final byte[] bytes = Files.readAllBytes(recording);
        final Path cut = dir.resolve("cut-baseline.jfr");
        Files.write(cut, Arrays.copyOf(bytes, bytes.length + 20));
        final Path cutHtml = dir.resolve("cut-diff.html");
        final Run damaged = run("alloc", recording.toString(), "--baseline", cut.toString(), "--html",
                cutHtml.toString());
        assertEquals(0, damaged.status(), damaged.err());
        assertTrue(damaged.out().contains("WARNING    baseline: the file is truncated"), damaged.out());
        assertTrue(Files.readString(cutHtml).contains("baseline: the file is truncated"));
        assertTrue(r.out().contains("Change     0 B/s (+0%)"), r.out());
        assertTrue(r.out().contains("BY SITE"));
        assertTrue(Files.readString(html).contains("<title>jfrq alloc diff"));
    }

    /// The contention report includes the recorded wait and its acquiring thread.
    @Test
    void locks() throws Exception {
        final Path html = dir.resolve("locks.html");
        final Run r = run("locks", recording.toString(), "--top", "5", "--html", html.toString());
        assertEquals(0, r.status(), r.err());
        assertTrue(r.out().contains("LOCKS BY TOTAL WAIT"), r.out());
        assertTrue(r.out().contains("java.lang.Object@"), r.out());
        assertTrue(r.out().contains("loop-cli"), r.out());
        assertTrue(r.out().contains("held by holder-cli"), r.out());
        assertTrue(r.out().contains("LONGEST WAITS"));
        assertTrue(Files.readString(html).contains("Locks by total wait"));

        final Run filtered = run("locks", recording.toString(), "--thread", "nobody-*", "--min", "1ms");
        assertEquals(0, filtered.status());
        assertTrue(filtered.out().contains("No contended monitor enters or parks"));
        // The documented default is accepted explicitly.
        final Run zero = run("locks", recording.toString(), "--min", "0");
        assertEquals(0, zero.status(), zero.err());
        assertTrue(zero.out().contains("held by holder-cli"), zero.out());
    }

    /// `--from`/`--to`: the answer says which part of the recording it covers, its offsets are
    /// the whole recording's, so one printed pastes back into `--from` and is printed the same,
    /// and JSON keeps `recording` the file's and adds `window`. A window that misses the file, on
    /// one recording or on a baseline, is exit 2, as is a bound that is not a time.
    @Test
    void fromAndTo() throws Exception {
        final Run whole = run("locks", recording.toString());
        final String longest = whole.out().substring(whole.out().indexOf("LONGEST WAITS"));
        final Matcher at = OFFSET.matcher(longest);
        assertTrue(at.find(), longest);
        final String offset = at.group();
        final Path html = dir.resolve("windowed.html");
        final Run windowed = run("locks", recording.toString(), "--from", offset, "--html", html.toString());
        assertEquals(0, windowed.status(), windowed.err());
        assertTrue(windowed.out().contains("\nWindow     " + offset + " "), windowed.out());
        assertTrue(windowed.out().substring(windowed.out().indexOf("LONGEST WAITS")).contains("  " + offset + " "),
                windowed.out());
        assertTrue(Files.readString(html).contains("<dt>Window</dt><dd>" + offset + " "), Files.readString(html));

        final Map<String, Object> doc = JsonParser.object(run("locks", recording.toString(), "--from", offset,
                "--to", "-1ms", "--top", "100", "--json").out());
        final Map<String, Object> file = JsonParser.object(run("locks", recording.toString(), "--top", "100",
                "--json").out());
        final Map<String, Object> window = map(doc, "window");
        assertEquals(file.get("recording"), doc.get("recording"));
        assertTrue(((Number) window.get("startOffsetNanos")).longValue() > 0, window.toString());
        assertTrue(((Number) window.get("durationNanos")).longValue()
                < ((Number) map(doc, "recording").get("durationNanos")).longValue(), window.toString());
        // A wait inside the window has the offset it has in the whole recording's answer.
        final Map<Object, Object> wholeOffsets = new HashMap<>();
        for (final Object w : list(file, "longest")) {
            wholeOffsets.put(object(w).get("start"), object(w).get("offsetNanos"));
        }
        int matched = 0;
        for (final Object w : list(doc, "longest")) {
            final Object wholeOffset = wholeOffsets.get(object(w).get("start"));
            if (wholeOffset != null) {
                assertEquals(wholeOffset, object(w).get("offsetNanos"), w.toString());
                matched++;
            }
        }
        assertTrue(matched > 0, doc.toString());

        // Two recordings under one window: each says so beside its findings.
        final Path copy = Files.copy(recording, dir.resolve("windowed-copy.jfr"));
        final Run both = run("health", recording.toString(), copy.toString(), "--from", "+1ms");
        assertEquals(0, both.status(), both.err());
        assertEquals(2, both.out().split("\n  Window   \\+0\\.001s ", -1).length - 1, both.out());

        // A stall's printed start, pasted back, selects a window that still holds that stall.
        final String[] stallArgs = {"stalls", recording.toString(), "--thread", "loop-*", "--gap", "50ms"};
        final Run stalls = run(stallArgs);
        final Matcher stallAt = OFFSET.matcher(stalls.out().substring(stalls.out().indexOf("STALLS >=")));
        assertTrue(stallAt.find(), stalls.out());
        final String[] pasted = Arrays.copyOf(stallArgs, stallArgs.length + 2);
        pasted[stallArgs.length] = "--from";
        pasted[stallArgs.length + 1] = stallAt.group();
        final Run again = run(pasted);
        assertEquals(0, again.status(), again.err());
        assertTrue(again.out().substring(again.out().indexOf("STALLS >=")).contains(" " + stallAt.group() + " "),
                again.out());
        // The timeline's axis starts at the window, read as an offset from the recording's start.
        final Path stallsHtml = dir.resolve("windowed-stalls.html");
        assertEquals(0, run("stalls", recording.toString(), "--thread", "loop-*", "--gap", "50ms",
                "--from", "+0.5s", "--html", stallsHtml.toString()).status());
        assertTrue(Files.readString(stallsHtml).contains("class=\"axis\">+0.500s</text>"),
                Files.readString(stallsHtml));

        // A window between the counters' readings at the chunk's two ends holds none of them: said, not
        // left out. The edges come from the readings, which a slow runner stamps well inside the file.
        final long[] readings = counterReadingsAroundTheMiddle();
        final Run alloc = run("alloc", recording.toString(), "--from", "+" + readings[0] + "ms", "--to",
                "+" + readings[1] + "ms");
        assertTrue(alloc.out().contains("Counted    none in the window"), alloc.out());
        // A recording that never wrote the counters is not told they fell outside the window.
        final Run uncounted = run("alloc", spawnRecording().toString(), "--from", "+1ms");
        assertFalse(uncounted.out().contains("Counted"), uncounted.out());
        // An absence under a window is said of the window.
        final Run noneHere = run("locks", recording.toString(), "--thread", "nobody-*", "--from", "+1ms");
        assertTrue(noneHere.out().contains(" in the window."), noneHere.out());

        final Run outside = run("locks", recording.toString(), "--from", "+1h");
        assertEquals(2, outside.status());
        assertTrue(outside.err().contains("The selected times do not overlap this recording"), outside.err());
        final Run baseline = run("alloc", recording.toString(), "--baseline", recording.toString(), "--to", "-1h");
        assertEquals(2, baseline.status(), baseline.err());
        final Run inverted = run("info", recording.toString(), "--from", "+2s", "--to", "+1s");
        assertEquals(2, inverted.status());
        assertTrue(inverted.err().contains("file=" + recording + "]"), inverted.err());
        final Run noon = run("locks", recording.toString(), "--to", "noon");
        assertEquals(2, noon.status());
        assertTrue(noon.err().startsWith("jfrq: --to "), noon.err());
    }

    /// `{from, to}` in whole milliseconds from the recording's start: from just after the last
    /// allocation-counter reading of the file's first half, to just before the first of its second half.
    static long[] counterReadingsAroundTheMiddle() throws IOException {
        final long[] stamps = {Long.MIN_VALUE, Long.MAX_VALUE};
        final RecordingInfo file = JfrReader.read(recording);
        final long middleNanos = file.startNanos() + file.span().duration() / 2;
        JfrReader.read(recording, new JfrReader.Sink() {
            @Override
            public Set<String> eventTypes() {
                return Set.of("jdk.ThreadAllocationStatistics");
            }

            @Override
            public void accept(final RecordedEvent event) {
                final long atNanos = Events.startNanos(event);
                if (atNanos < middleNanos) {
                    stamps[0] = Math.max(stamps[0], atNanos);
                } else {
                    stamps[1] = Math.min(stamps[1], atNanos);
                }
            }
        });
        assertTrue(stamps[0] != Long.MIN_VALUE && stamps[1] != Long.MAX_VALUE, "counter readings at both ends");
        final long fromMillis = Math.floorDiv(stamps[0] - file.startNanos(), 1_000_000L) + 1;
        final long toMillis = Math.floorDiv(stamps[1] - file.startNanos(), 1_000_000L);
        assertTrue(fromMillis < toMillis, "readings " + Arrays.toString(stamps));
        return new long[] {fromMillis, toMillis};
    }

    /// The stall report explains delays on the selected fixture thread.
    @Test
    void stalls() throws Exception {
        final Path html = dir.resolve("stalls.html");
        final Run r = run("stalls", recording.toString(), "--thread", "loop-*", "--gap", "50ms",
                "--idle", ".*MainTest\\$Loop\\.idle", "--top", "10", "--html", html.toString());
        assertEquals(0, r.status(), r.err());
        assertTrue(r.out().contains("Threads    1 matched"), r.out());
        // The names, samples and cadence are the PER THREAD table's job, not a header line's.
        assertTrue(r.out().contains("PER THREAD (most stalled first; cadence"), r.out());
        // Summary first: the totals and who stalled come before the evidence.
        assertTrue(r.out().indexOf("BY VERDICT") < r.out().indexOf("PER THREAD"), r.out());
        assertTrue(r.out().indexOf("PER THREAD") < r.out().indexOf("STALLS >="), r.out());
        assertTrue(r.out().contains("Native cadence"), r.out());
        assertTrue(r.out().contains("loop-cli"), r.out());
        assertTrue(r.out().contains("SLEEP"), r.out());
        assertTrue(r.out().contains("BLOCKED_MONITOR"), r.out());
        // Event-based stalls carry no evidence tag; the less exact kinds do.
        assertFalse(r.out().contains("Thread.sleep ["), r.out());
        final ThreadRef t = new ThreadRef(1, "t");
        final Interval i = new Interval(0, 1);
        assertEquals("", Text.evidence(new Stall(t, i, Stall.Verdict.SLEEP, "",
                Stack.EMPTY, Stall.Evidence.EVENT, 0)));
        assertEquals(" [samples]", Text.evidence(new Stall(t, i, Stall.Verdict.BUSY,
                "", Stack.EMPTY, Stall.Evidence.SAMPLES, 3)));
        assertEquals(" [silence]", Text.evidence(new Stall(t, i,
                Stall.Verdict.UNEXPLAINED, "", Stack.EMPTY,
                Stall.Evidence.SILENCE, 0)));
        assertTrue(r.out().contains("held by holder-cli"), r.out());
        assertTrue(r.out().contains("BY VERDICT"));
        assertTrue(r.out().contains("PER THREAD"));
        assertTrue(Files.readString(html).contains("<svg"));

        final Run none = run("stalls", recording.toString(), "--thread", "nobody");
        assertEquals(0, none.status());
        assertTrue(none.out().contains("No thread matched"));

        final Run defaults = run("stalls", recording.toString(), "--thread", "loop-cli");
        assertEquals(0, defaults.status());
        assertTrue(defaults.out().contains("Gap        50.0 ms"));
    }

    /// A stall on a lock nobody is recorded holding prints the threads seen meanwhile under its
    /// row, labelled a correlation, in text, JSON and HTML alike.
    @Test
    void stallsNameWhoRanMeanwhileAsACorrelation() {
        final RecordingInfo info = new RecordingInfo(Path.of("m.jfr"), new Interval(0, 10_000_000_000L), 1, Map.of(),
                Map.of(), Set.of(), List.of());
        final Meanwhile seen = new Meanwhile(new ThreadRef(2, "AppKit Thread"), 0, 7,
                "sun.java2d.metal.MTLLayer.blitTexture", 7, null);
        final Stall park = new Stall(new ThreadRef(1, "AWT-EventQueue-0"), new Interval(1_000_000_000L, 2_010_000_000L),
                Stall.Verdict.PARKED, "parked on java.util.concurrent.locks.ReentrantLock$NonfairSync@1", Stack.EMPTY,
                Stall.Evidence.EVENT, 0, List.of(seen), Stall.LockHolder.UNRECORDED);
        final StallReport r = new StallReport(info, 50_000_000L, List.of(), List.of(park), List.of(), List.of());
        final String line = "AppKit Thread: 7 native samples, all in sun.java2d.metal.MTLLayer.blitTexture";

        final String text = Text.stalls(r, 10);
        final String block = "ReentrantLock$NonfairSync@1\n        " + Meanwhile.LABEL + ":\n          " + line + "\n";
        assertTrue(text.contains(block), text);

        final Map<String, Object> json = JsonParser.object(Json.stalls(r, 10, "test"));
        final Map<?, ?> stall = (Map<?, ?>) ((List<?>) json.get("stalls")).getFirst();
        assertEquals("UNRECORDED", stall.get("holder"));
        final Map<?, ?> meanwhile = (Map<?, ?>) ((List<?>) stall.get("meanwhile")).getFirst();
        assertEquals("AppKit Thread", meanwhile.get("thread"));
        assertEquals(0L, meanwhile.get("javaSamples"));
        assertEquals(7L, meanwhile.get("nativeSamples"));
        assertEquals("sun.java2d.metal.MTLLayer.blitTexture", meanwhile.get("frame"));
        assertEquals(7L, meanwhile.get("frameSamples"));
        assertTrue(meanwhile.containsKey("site") && meanwhile.get("site") == null, meanwhile.toString());

        final String html = Html.stalls(r, 10);
        assertTrue(html.contains(Meanwhile.LABEL + ":\n  " + line), html);

        // A stall with nobody seen meanwhile has no line and an empty list.
        final StallReport plain = new StallReport(info, 50_000_000L, List.of(),
                List.of(park.withMeanwhile(List.of())), List.of(), List.of());
        assertFalse(Text.stalls(plain, 10).contains(Meanwhile.LABEL));
        assertFalse(Html.stalls(plain, 10).contains(Meanwhile.LABEL));
        final Map<?, ?> none = (Map<?, ?>) ((List<?>) JsonParser.object(Json.stalls(plain, 10, "test")).get("stalls"))
                .getFirst();
        assertEquals(List.of(), none.get("meanwhile"));
    }

    /** A recording of three threads one spawner starts, with their starts and CPU readings. */
    static Path spawnRecording() throws Exception {
        final Path file = dir.resolve("spawn.jfr");
        if (Files.exists(file)) {
            return file;
        }
        try (final Recording r = new Recording()) {
            r.enable("jdk.ActiveSetting");
            r.enable("jdk.ThreadStart").withStackTrace();
            r.enable("jdk.ThreadEnd");
            r.enable("jdk.ThreadCPULoad").withPeriod(Duration.ofMillis(50));
            r.setDestination(file);
            r.start();
            final Thread spawner = new Thread(() -> {
                for (int i = 0; i < 3; i++) {
                    final Thread t = new Thread(() -> {
                        final long end = System.nanoTime() + 150 * 1_000_000L;
                        while (System.nanoTime() < end) {
                            Thread.onSpinWait();
                        }
                    }, "spawned-" + i);
                    t.start();
                    try {
                        t.join(Duration.ofSeconds(30));
                    } catch (final InterruptedException _) {
                        Thread.currentThread().interrupt();
                    }
                }
            }, "spawner");
            spawner.start();
            spawner.join(Duration.ofSeconds(60));
            assertFalse(spawner.isAlive(), "spawner never finished");
            r.stop();
        }
        return file;
    }

    /// A thread selection includes recorded start evidence and the starting thread.
    @Test
    void infoThreadSaysHowTheMatchingThreadsWereStartedAndByWhom() throws Exception {
        final Path file = spawnRecording();
        final Path html = dir.resolve("spawn.html");
        final Run r = run("info", file.toString(), "--thread", "spawned-*", "--top", "1", "--html", html.toString());
        assertEquals(0, r.status(), r.err());
        assertTrue(r.out().contains("\nSTARTS OF spawned-*\n"), r.out());
        assertTrue(r.out().contains("Starts   3 starts of 3 threads, from +"), r.out());
        assertTrue(r.out().contains("Busiest  "), r.out());
        assertTrue(r.out().contains("CREATED BY ("), r.out());
        assertTrue(r.out().contains("started from spawner"), r.out());
        assertTrue(r.out().contains("MainTest.lambda$spawnRecording"), r.out());
        // The families table has the threads' CPU, and says what the column leaves out.
        assertTrue(r.out().contains("  CPU: the share of the JVM's CPUs"), r.out());
        final String page = Files.readString(html);
        assertTrue(page.contains("Starts of spawned-*"), page);
        assertTrue(page.contains("started it"), page);

        final Map<String, Object> doc = JsonParser.object(json("info", file.toString(), "--thread", "spawned-*"));
        final Map<String, Object> starts = map(doc, "starts");
        assertEquals(3L, starts.get("starts"));
        assertEquals(0L, starts.get("attached"));
        final List<Object> creators = list(starts, "creators");
        assertEquals(1, creators.size());
        assertEquals(List.of("spawner"), object(creators.getFirst()).get("parents"));
        assertEquals(2, list(starts, "peaks").size());
        assertTrue(map(doc, "threadCpu").containsKey("share"));
        // Without --thread the field is there, and null.
        assertTrue(JsonParser.object(json("info", file.toString())).containsKey("starts"));
        assertEquals(null, JsonParser.object(json("info", file.toString())).get("starts"));

        final Run none = run("info", file.toString(), "--thread", "nobody");
        assertEquals(0, none.status());
        assertTrue(none.out().contains("no jdk.ThreadStart of a thread matching nobody in the recording"), none.out());
        assertEquals(2, run("info", file.toString(), "--thread", " ").status());
        // --top bounds info's own tables too: the event types, cut with a line that counts the rest.
        final Run topAlone = run("info", file.toString(), "--top", "3");
        assertEquals(0, topAlone.status(), topAlone.err());
        assertTrue(topAlone.out().contains(" more event type"), topAlone.out());
    }

    /// A multi-recording health report compares files in argument order.
    @Test
    void healthOfSeveralRecordingsIsOneTableInTheOrderGiven() throws Exception {
        final Path other = spawnRecording();
        final Path html = dir.resolve("compared.html");
        final Run r = run("health", recording.toString(), other.toString(), "--html", html.toString());
        assertEquals(0, r.status(), r.err());
        assertTrue(r.out().startsWith("HEALTH OF 2 RECORDINGS ("), r.out());
        assertTrue(r.out().indexOf("  cli.jfr ") < r.out().indexOf("  spawn.jfr "), r.out());
        for (final String column : List.of("Recording", "Heap after GC, floors", "Java threads CPU", "Throwables/s")) {
            assertTrue(r.out().contains(column), column + " in " + r.out());
        }
        // Each recording's findings under its name: the fixture's System.gc() is one.
        assertTrue(r.out().contains("\ncli.jfr\n"), r.out());
        assertTrue(r.out().contains("caused by System.gc()"), r.out());
        assertTrue(r.out().contains("\nspawn.jfr\n  no findings\n"), r.out());
        assertTrue(Files.readString(html).contains("<title>jfrq health of 2 recordings"));

        final Map<String, Object> doc = JsonParser.object(json("health", recording.toString(), other.toString(),
                "--top", "1"));
        assertEquals("health", doc.get("command"));
        final List<Object> reports = list(doc, "reports");
        assertEquals(2, reports.size());
        assertEquals("cli.jfr", map(object(reports.get(0)), "recording").get("file"));
        assertEquals("spawn.jfr", map(object(reports.get(1)), "recording").get("file"));
        assertTrue(object(reports.get(0)).containsKey("findings"));

        // The second recording is checked like the first, and protected like it.
        assertEquals(1, run("health", recording.toString(), dir.resolve("gone.jfr").toString()).status());
        final Run over = run("health", recording.toString(), other.toString(), "--html", other.toString());
        assertEquals(2, over.status());
        assertTrue(over.err().contains("Choose a different HTML output file. This path is an input recording"),
                over.err());
        assertEquals(2, run("locks", recording.toString(), other.toString()).status());
        final Run twice = run("health", recording.toString(), dir.resolve(".").resolve("cli.jfr").toString());
        assertEquals(2, twice.status());
        assertTrue(twice.err().contains("refers to the same recording as"), twice.err());
        // Twice among the others, not only the first again.
        final Run twiceAfter = run("health", recording.toString(), other.toString(), other.toString());
        assertEquals(2, twiceAfter.status());
        assertTrue(twiceAfter.err().contains("'" + other + "' refers to the same recording as '" + other + "'"),
                twiceAfter.err());
        // Under jfrq-live, a recording that is the snapshot's own target is that, whether or not it exists yet.
        final Path t2 = dir.resolve("t2.jfr");
        Files.writeString(t2, "an earlier snapshot");
        final Path t3 = dir.resolve("t3-not-yet.jfr");
        for (final Path target : List.of(t2, t3)) {
            final Args.UsageException refused = assertThrows(Args.UsageException.class,
                    () -> Main.check(new String[] {"health", target.toString()}, target));
            assertTrue(refused.getMessage().contains("Choose a different snapshot output file"), refused.getMessage());
        }
        Main.check(new String[] {"health", recording.toString()}, t2);
    }

    /// A directory of chunks gets an actionable assembly hint.
    @Test
    void aDirectoryOfChunksIsPointedAtJfrAssemble() throws Exception {
        final Path repository = Files.createDirectories(dir.resolve("2026_10_01_12_00_00_4242"));
        Files.copy(recording, repository.resolve("2026_10_01_12_00_00.jfr"));
        final Run r = run("health", repository.toString());
        assertEquals(2, r.status());
        // One chunk: the one the JVM was writing, which nothing can read.
        assertTrue(r.err().contains("its final chunk is unfinished. The directory holds no other chunk."), r.err());
        Files.copy(recording, repository.resolve("2026_10_01_12_05_00.jfr"));
        final Run two = run("health", repository.toString());
        assertTrue(two.err().contains("Join the 2 chunks with jfr assemble " + repository + " out.jfr"), two.err());
        // The repository a recording was told to use holds one such directory per JVM.
        final Path configured = Files.createDirectories(dir.resolve("repo"));
        final Path older = Files.createDirectories(configured.resolve("2026_10_01_11_00_00_4241"));
        Files.copy(recording, older.resolve("2026_10_01_11_00_00.jfr"));
        Files.createDirectories(configured.resolve("2026_10_01_12_00_00_4242"));
        Files.copy(recording, configured.resolve("2026_10_01_12_00_00_4242").resolve("2026_10_01_12_00_00.jfr"));
        final Run nested = run("info", configured.toString());
        assertEquals(2, nested.status());
        assertTrue(nested.err().contains("The directory holds no other chunk. "
                + "(it holds 2 JVMs' directories; that is the last by "
                + "name)"), nested.err());
        Files.copy(recording, older.resolve("2026_10_01_11_05_00.jfr"));
        final Run olderOne = run("info", older.toString());
        assertTrue(olderOne.err().contains("jfr assemble " + older + " out.jfr"), olderOne.err());
        // A directory of finished recordings, or of run directories, is not one recording's chunks.
        final Path runs = Files.createDirectories(dir.resolve("runs").resolve("135510"));
        Files.copy(recording, runs.resolve("n2.jfr"));
        for (final Path notChunks : List.of(runs, runs.getParent())) {
            final Run r2 = run("health", notChunks.toString());
            assertEquals(2, r2.status());
            assertFalse(r2.err().contains("jfr assemble"), r2.err());
        }
        final Path empty = Files.createDirectories(dir.resolve("empty-dir"));
        final Run plain = run("info", empty.toString());
        assertEquals(2, plain.status());
        assertFalse(plain.err().contains("jfr assemble"), plain.err());
        // A file named like a JVM's directory is not one.
        final Path named = Files.createDirectories(dir.resolve("named"));
        Files.writeString(named.resolve("2026_10_01_12_00_00_4242"), "not a directory");
        assertFalse(run("health", named.toString()).err().contains("jfr assemble"));
    }

    /// The error names an unreadable directory without assuming it contains chunks.
    @Test
    void anUnreadableDirectoryGetsThePlainMessage() throws Exception {
        final Path locked = Files.createDirectories(dir.resolve("locked").resolve("2026_10_01_13_00_00_4243"));
        Files.copy(recording, locked.resolve("2026_10_01_13_00_00.jfr"));
        final Path parent = Files.createDirectories(dir.resolve("locked-parent"));
        Assumptions.assumeTrue(locked.toFile().setReadable(false) && parent.toFile().setReadable(false),
                "the file system cannot take read permission away");
        try {
            Assumptions.assumeFalse(Files.isReadable(locked), "running with permission to read everything");
            for (final Path p : List.of(locked, parent)) {
                final Run r = run("info", p.toString());
                assertEquals(2, r.status());
                assertTrue(r.err().contains(p + " is a directory, not a recording\n"), r.err());
            }
        } finally {
            locked.toFile().setReadable(true);
            parent.toFile().setReadable(true);
        }
    }

    /// A failed multi-file read identifies all inputs that failed.
    @Test
    void readingSeveralRecordingsNamesEveryFileThatFailed() throws Exception {
        final Path a = dir.resolve("junk-c.jfr");
        Files.writeString(a, "definitely not a recording, but long enough to have a header");
        final IOException failed = assertThrows(IOException.class, () -> Main.readAll(List.of(recording, a, a),
                Window.WHOLE, List.of(new Nothing(), new Nothing(), new Nothing())));
        assertTrue(failed.getMessage().startsWith(a + ": "), failed.getMessage());
        assertEquals(1, failed.getSuppressed().length);
    }
}
