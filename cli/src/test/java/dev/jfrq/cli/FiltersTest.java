// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.cli;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedThread;
import jdk.jfr.consumer.RecordingFile;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.jfrq.core.alloc.AllocationReport;
import dev.jfrq.core.report.JsonParser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The filters and the line numbers of `hot`, `procs`, `waits` and `alloc`, on one recording shared by the
/// class: two threads of one family and a single thread spin, the single thread allocates two classes and
/// starts a process, a starter thread starts three from three methods, and a waiter waits short and long.
class FiltersTest {

    private static final String WAITER = "waiter-cli";
    private static final String SINGLE = "single-7";
    private static final String PROBES = "probe-*-thread-*";
    /// A wait at least this long is long; the waiter's short waits are far below it, its long ones above.
    private static final Duration LONG_WAIT = Duration.ofMillis(20);
    /// The threads whose samples the tests count, each of which spins 300 ms.
    private static final Set<String> SAMPLED = Set.of("probe-1-thread-1", "probe-2-thread-1", SINGLE);
    /// The JVM promises no sample to a thread, and on a machine at twice its load one of these had none. Each
    /// recording takes about half a second: ten in a row without all three threads is a defect, not load.
    private static final int MAX_RECORDINGS = 10;

    @TempDir
    static Path dir;
    static Path recording;

    /// Where the sampled threads spin, so their site is one known method.
    static final class Spin {
        static void run() {
            final long deadline = System.nanoTime() + 300 * 1_000_000L;
            while (System.nanoTime() - deadline < 0) {
                Thread.onSpinWait();
            }
        }
    }

    /// Where the single thread allocates: byte arrays and long arrays, so `--class` has a class to leave out.
    static final class Alloc {
        /// Each array escapes here: one whose only use is its length the JIT can leave unallocated, and then
        /// no sample names its class (a run gave 247 samples of `byte[]` and none of `long[]`). Written by the
        /// `SINGLE` thread alone and read by no thread: `volatile` only so the JIT keeps every store.
        static volatile Object escaped;

        static long fill() {
            long kept = 0;
            for (int i = 0; i < 2_000; i++) {
                final byte[] bytes = new byte[32 * 1024];
                escaped = bytes;
                final long[] longs = new long[4 * 1024];
                escaped = longs;
                kept += bytes.length + longs.length;
            }
            return kept;
        }
    }

    /// Three sites that start a process each, so `procs --sites` has more sites than it lists.
    static final class Starts {
        // Each starts the process in its own body: a shared helper would be the one site of all three.
        static Process a() throws IOException {
            return javaVersion().start();
        }

        static Process b() throws IOException {
            return javaVersion().start();
        }

        static Process c() throws IOException {
            return javaVersion().start();
        }
    }

    /// A process start that can fail.
    @FunctionalInterface
    interface Start {
        Process start() throws IOException;
    }

    /// The monitor the waiter waits on.
    static final class Gate {
    }

    /// Records until each of the [#SAMPLED] threads has a sample, so the tests count samples on a busy machine too.
    @BeforeAll
    static void recordUntilEveryThreadIsSampled() throws Exception {
        Set<String> sampled = Set.of();
        for (int i = 1; i <= MAX_RECORDINGS; i++) {
            recording = dir.resolve("filters-" + i + ".jfr");
            record();
            sampled = sampledThreads();
            if (sampled.containsAll(SAMPLED)) {
                return;
            }
        }
        throw new AssertionError("no recording sampled every thread [recordings=" + MAX_RECORDINGS + ", last="
                + sampled + "]");
    }

    /// The names of the threads with an execution sample in the recording.
    private static Set<String> sampledThreads() throws IOException {
        final Set<String> names = new HashSet<>();
        for (final RecordedEvent e : RecordingFile.readAllEvents(recording)) {
            if (e.getEventType().getName().equals("jdk.ExecutionSample")) {
                final RecordedThread thread = e.getThread("sampledThread");
                if (thread != null && thread.getJavaName() != null) {
                    names.add(thread.getJavaName());
                }
            }
        }
        return names;
    }

    private static void record() throws Exception {
        // A wait that times out inside the fixture's threads is recorded here and failed on below.
        final Queue<String> stuck = new ConcurrentLinkedQueue<>();
        try (final Recording r = new Recording()) {
            r.enable("jdk.ExecutionSample").withPeriod(Duration.ofMillis(10));
            r.enable("jdk.JavaMonitorWait").withThreshold(Duration.ZERO).withStackTrace();
            r.enable("jdk.ThreadPark").withThreshold(Duration.ZERO).withStackTrace();
            r.enable("jdk.ProcessStart").withStackTrace();
            r.enable("jdk.ObjectAllocationSample").with("throttle", "2000/s").withStackTrace();
            r.enable("jdk.ThreadAllocationStatistics").with("period", "everyChunk");
            // With its start recorded and alive at the chunk's end, SINGLE's counter has a stretch.
            r.enable("jdk.ThreadStart");
            r.setDestination(recording);
            r.start();
            final CountDownLatch allocated = new CountDownLatch(1);
            final CountDownLatch stopped = new CountDownLatch(1);
            final List<Thread> threads = List.of(
                    new Thread(Spin::run, "probe-1-thread-1"),
                    new Thread(Spin::run, "probe-2-thread-1"),
                    new Thread(() -> {
                        Spin.run();
                        if (Alloc.fill() == 0) {
                            stuck.add("nothing allocated");
                        }
                        started(Starts::a, stuck);
                        allocated.countDown();
                        // Alive until the recording stops, so the chunk's closing counters include it.
                        try {
                            if (!stopped.await(90, TimeUnit.SECONDS)) {
                                stuck.add("the recording never stopped");
                            }
                        } catch (final InterruptedException _) {
                            Thread.currentThread().interrupt();
                        }
                    }, SINGLE),
                    new Thread(() -> {
                        started(Starts::a, stuck);
                        started(Starts::b, stuck);
                        started(Starts::c, stuck);
                    }, "starter-cli"),
                    new Thread(() -> waits(stuck), WAITER));
            for (final Thread t : threads) {
                t.start();
            }
            for (final Thread t : threads) {
                if (!t.getName().equals(SINGLE)) {
                    t.join(Duration.ofSeconds(90));
                    assertFalse(t.isAlive(), t.getName() + " never finished");
                }
            }
            assertTrue(allocated.await(90, TimeUnit.SECONDS), SINGLE + " never finished allocating");
            r.stop();
            stopped.countDown();
            for (final Thread t : threads) {
                t.join(Duration.ofSeconds(90));
                assertFalse(t.isAlive(), t.getName() + " never finished");
            }
            assertTrue(stuck.isEmpty(), stuck.toString());
        }
    }

    static ProcessBuilder javaVersion() {
        return new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-version")
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD);
    }

    /// Starts a process and waits for it.
    static void started(final Start start, final Queue<String> stuck) {
        try {
            final Process p = start.start();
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

    /// Three waits of 1 ms and two of 50 ms on a [Gate], each timing out.
    static void waits(final Queue<String> stuck) {
        final Gate gate = new Gate();
        try {
            synchronized (gate) {
                for (final long millis : new long[] {1, 1, 1, 50, 50}) {
                    gate.wait(millis);
                }
            }
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
            stuck.add("the waiter was interrupted");
        }
    }

    private static MainTest.Run run(final String... argv) {
        final String[] withFile = new String[argv.length + 1];
        withFile[0] = argv[0];
        withFile[1] = recording.toString();
        System.arraycopy(argv, 1, withFile, 2, argv.length - 1);
        return MainTest.run(withFile);
    }

    /// The command's JSON document, which must answer with exit status 0.
    private static Map<String, Object> json(final String... argv) {
        final String[] withJson = Arrays.copyOf(argv, argv.length + 1);
        withJson[argv.length] = "--json";
        final MainTest.Run r = run(withJson);
        assertEquals(0, r.status(), r.err());
        return JsonParser.object(r.out());
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(final Map<String, Object> doc, final String name) {
        return (List<Map<String, Object>>) doc.get(name);
    }

    private static long count(final Map<String, Object> doc, final String name) {
        return ((Number) doc.get(name)).longValue();
    }

    /// The entry of `rows` whose `field` is `value`.
    private static Map<String, Object> row(final List<Map<String, Object>> rows, final String field,
            final String value) {
        for (final Map<String, Object> r : rows) {
            if (value.equals(r.get(field))) {
                return r;
            }
        }
        throw new AssertionError(value + " not in " + rows);
    }

    private static String text(final String... argv) {
        final MainTest.Run r = run(argv);
        assertEquals(0, r.status(), r.err());
        return r.out();
    }

    /// `hot` names a family of several threads by the glob that selects it and a family of one by its name,
    /// and `--thread` with either name as printed counts the samples of that row.
    @Test
    void aFamilyIsNamedByItsSelectorAndThatNameSelectsTheSameSamples() {
        final String text = text("hot", "--top", "1000");
        assertTrue(text.contains("  " + PROBES + " (2 threads)\n"), text);
        assertTrue(text.contains("  " + SINGLE + "\n"), text);
        assertFalse(text.contains("single-*"), text);
        final List<Map<String, Object>> families = list(json("hot", "--top", "1000"), "families");
        for (final String name : List.of(PROBES, SINGLE)) {
            final long samples = count(row(families, "family", name), "samples");
            assertTrue(samples > 0, name);
            assertEquals(samples, count(json("hot", "--thread", name), "samples"), name);
        }
    }

    /// `hot --thread` counts the samples of the matching threads alone: each probe thread's samples add up to
    /// their family's, and a glob nothing matches answers with no samples.
    @Test
    void hotThreadLeavesTheOtherThreadsOut() {
        final long all = count(json("hot"), "samples");
        final long family = count(json("hot", "--thread", PROBES), "samples");
        final long first = count(json("hot", "--thread", "probe-1-thread-1"), "samples");
        final long second = count(json("hot", "--thread", "probe-2-thread-1"), "samples");
        assertTrue(first > 0 && second > 0, first + " " + second);
        assertEquals(family, first + second);
        assertTrue(all > family, all + " " + family);
        assertEquals(0, count(json("hot", "--thread", "nope-*"), "samples"));
        assertTrue(text("hot", "--thread", "nope-*").contains("No execution samples"));
    }

    /// `procs --thread` counts the starts of the matching threads alone, and `--sites` cuts the sites listed
    /// per command, saying how many more there are.
    @Test
    void procsThreadAndSites() {
        assertEquals(4, count(json("procs", "--thread", "starter-*," + SINGLE), "processStarts"));
        final Map<String, Object> starter = json("procs", "--thread", "starter-*");
        assertEquals(3, count(starter, "processStarts"));
        assertEquals(3, count(list(starter, "commands").getFirst(), "sitesFound"));
        assertEquals(List.of("starter-cli"), list(starter, "families").stream().map(f -> f.get("family")).toList());
        assertEquals(0, count(json("procs", "--thread", "nope-*"), "processStarts"));

        final String one = text("procs", "--thread", "starter-*", "--sites", "1");
        assertTrue(one.contains("FiltersTest$Starts.a 1, 2 more 2\n")
                || one.contains("FiltersTest$Starts.b 1, 2 more 2\n")
                || one.contains("FiltersTest$Starts.c 1, 2 more 2\n"), one);
        assertFalse(text("procs", "--thread", "starter-*", "--sites", "3").contains(" more "));
    }

    /// `waits --min` leaves out the waits shorter than it, by the recording's own count of the waiter's waits,
    /// and says the threshold.
    @Test
    void waitsMinLeavesShortWaitsOut() throws IOException {
        long all = 0;
        long longWaits = 0;
        for (final RecordedEvent e : RecordingFile.readAllEvents(recording)) {
            final String type = e.getEventType().getName();
            if (!type.equals("jdk.JavaMonitorWait") && !type.equals("jdk.ThreadPark")) {
                continue;
            }
            final RecordedThread t = e.getThread();
            if (t != null && WAITER.equals(t.getJavaName())) {
                all++;
                longWaits += e.getDuration().compareTo(LONG_WAIT) >= 0 ? 1 : 0;
            }
        }
        // The input first: the waiter has waits on both sides of the threshold.
        assertTrue(longWaits > 0 && all > longWaits, all + " " + longWaits);
        assertEquals(all, count(json("waits", "--thread", WAITER), "waits"));
        final Map<String, Object> min = json("waits", "--thread", WAITER, "--min", "20ms");
        assertEquals(longWaits, count(min, "waits"));
        assertEquals(LONG_WAIT.toNanos(), count(min, "minNanos"));
        assertTrue(text("waits", "--thread", WAITER, "--min", "20ms").contains("each at least 20.0 ms"));
    }

    /// `alloc --class` keeps the objects of that class alone, named as printed or as the JVM names it, and
    /// shows no counters, which cover every class.
    @Test
    void allocClassKeepsThatClassAlone() {
        final List<Map<String, Object>> classes = list(json("alloc", "--top", "1000"), "classes");
        // JSON names a class as the JVM does.
        final long bytes = count(row(classes, "class", "[B"), "bytes");
        assertTrue(count(row(classes, "class", "[J"), "bytes") > 0);
        for (final String glob : List.of("byte[]", "[B")) {
            final Map<String, Object> only = json("alloc", "--class", glob, "--top", "1000");
            assertEquals(bytes, count(only, "estimatedBytes"), glob);
            assertEquals(List.of("[B"), list(only, "classes").stream().map(c -> c.get("class")).toList());
            assertEquals(false, only.get("counted"));
            assertEquals(AllocationReport.NOT_BY_CLASS, only.get("countedNote"));
        }
        final String text = text("alloc", "--class", "byte[]");
        assertTrue(text.contains(AllocationReport.NOT_BY_CLASS), text);
        assertFalse(text.contains("long[]"), text);
    }

    /// `alloc --thread` keeps the allocation of the matching threads alone, in the estimate and the counters.
    @Test
    void allocThreadKeepsThoseThreadsAlone() {
        final List<Map<String, Object>> threads = list(json("alloc", "--top", "1000"), "threads");
        final long bytes = count(row(threads, "thread", SINGLE), "bytes");
        final Map<String, Object> only = json("alloc", "--thread", SINGLE, "--top", "1000");
        assertEquals(bytes, count(only, "estimatedBytes"));
        assertEquals(List.of(SINGLE), list(only, "threads").stream().map(t -> t.get("thread")).toList());
        assertEquals(true, only.get("counted"), "the fixture gives " + SINGLE + " a counter's stretch");
        assertEquals(1, count(only, "countedThreads"));
        // A filter that selects nothing says so; it does not send the reader to re-record.
        for (final String[] none : List.of(new String[] {"--thread", "nobody-*"},
                new String[] {"--class", "NoSuch*"})) {
            final String text = text("alloc", none[0], none[1]);
            assertTrue(text.contains("No allocation events of the threads and classes selected"), text);
            assertFalse(text.contains("Record with"), text);
        }
    }

    /// `--lines` names a site by its method and line on every command that takes it, and only with it.
    @Test
    void linesNamesTheSiteWithItsLine() {
        final String plain = text("hot", "--thread", PROBES);
        assertTrue(plain.contains("FiltersTest$Spin.run\n"), plain);
        final String hot = text("hot", "--thread", PROBES, "--lines");
        assertTrue(hot.matches("(?s).*FiltersTest\\$Spin\\.run:\\d+\n.*"), hot);
        final String procs = text("procs", "--thread", "starter-*", "--lines");
        assertTrue(procs.matches("(?s).*FiltersTest\\$Starts\\.a:\\d+ 1.*"), procs);
        final String waits = text("waits", "--thread", WAITER, "--lines");
        assertTrue(waits.matches("(?s).*FiltersTest\\.waits:\\d+.*"), waits);
        final String alloc = text("alloc", "--thread", SINGLE, "--lines");
        assertTrue(alloc.matches("(?s).*FiltersTest\\$Alloc\\.fill:\\d+.*"), alloc);
    }

    /// A filter's bad value, or a new option on a command that does not take it, is a usage error that names
    /// the option.
    @Test
    void aBadValueOrAForeignOptionIsAUsageError() {
        final List<String[]> wrong = List.of(
                new String[] {"hot", "--thread", ","}, new String[] {"procs", "--thread", ","},
                new String[] {"alloc", "--thread", ","}, new String[] {"alloc", "--class", ","},
                new String[] {"waits", "--min", "10"}, new String[] {"waits", "--min", "-1s"},
                new String[] {"procs", "--sites", "0"}, new String[] {"procs", "--sites", "x"},
                new String[] {"hot", "--lines=yes"}, new String[] {"hot", "--class", "byte[]"},
                new String[] {"procs", "--min", "1s"}, new String[] {"locks", "--gap", "1s"},
                new String[] {"locks", "--sites", "0"}, new String[] {"health", "--sites", "0"},
                new String[] {"info", "--sites", "2"}, new String[] {"health", "--thread", "x"});
        for (final String[] argv : wrong) {
            final MainTest.Run r = run(argv);
            assertEquals(2, r.status(), String.join(" ", argv));
            assertTrue(r.err().contains(argv[1].split("=")[0]), String.join(" ", argv) + ": " + r.err());
        }
        // health takes --sites: a zero is refused for its value, not as an option it does not know.
        final MainTest.Run sites = run("health", "--sites", "0");
        assertTrue(sites.err().contains("--sites must be positive"), sites.err());
    }
}
