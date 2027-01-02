// Copyright (C) 2027 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.health;

import java.io.InputStream;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Constructor;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.LongPredicate;
import jdk.jfr.Event;
import jdk.jfr.FlightRecorder;
import jdk.jfr.Name;
import jdk.jfr.Recording;
import jdk.jfr.StackTrace;
import jdk.jfr.Timespan;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.jfrq.core.coll.LongList;
import dev.jfrq.core.coll.Nulls;
import dev.jfrq.core.health.HealthReport.Finding;
import dev.jfrq.core.health.HealthReport.Series;
import dev.jfrq.core.jfr.Events;
import dev.jfrq.core.jfr.JfrFixtures;
import dev.jfrq.core.jfr.JfrReader;
import dev.jfrq.core.jfr.RecordingInfo;
import dev.jfrq.core.model.Interner;
import dev.jfrq.core.model.Interval;
import dev.jfrq.core.model.SiteKey;
import dev.jfrq.core.model.ThreadRef;
import dev.jfrq.core.util.Glob;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The rules of `CONTRACT.md` whose edges no real recording reaches at will. The events here are this test's own,
/// under the names of the JDK's, so each field holds what the rule needs. The pauses and the CPU shares are also
/// compared with models that follow the rules one nanosecond, or one reading, at a time.
class HealthContractTest {

    /// How many random cases each model judges.
    private static final int CASES = 20_000;
    private static final long SECOND_NANOS = 1_000_000_000L;

    @TempDir
    static Path dir;

    @Name("jdk.EvacuationFailed")
    static final class EvacuationFailed extends Event {
        int gcId;
    }

    @Name("jdk.GarbageCollection")
    static final class Collection extends Event {
        int gcId;
        String name;
        String cause;
        @Timespan(Timespan.NANOSECONDS)
        long sumOfPauses;
        @Timespan(Timespan.NANOSECONDS)
        long longestPause;
    }

    @Name("jdk.GCHeapSummary")
    static final class HeapSummary extends Event {
        int gcId;
        String when;
        long heapUsed;
    }

    @Name("jdk.GCConfiguration")
    static final class Configuration extends Event {
        int gcTimeRatio;
        long pauseTarget;
    }

    @Name("jdk.ThreadPark")
    static final class Park extends Event {
        long timeout;
    }

    @Name("jdk.JavaExceptionThrow")
    @StackTrace(false)
    static final class Throw extends Event {
        String message;
        Class<?> thrownClass;
    }

    private static final List<Class<? extends Event>> TYPES = List.of(EvacuationFailed.class, Collection.class,
            HeapSummary.class, Configuration.class, Park.class, Throw.class);

    /// The events `body` commits, in the order of the file.
    private static List<RecordedEvent> events(final String name, final JfrFixtures.Body body) throws Exception {
        final Path file = JfrFixtures.record(dir, name, r -> enable(r), body);
        final List<RecordedEvent> out = new ArrayList<>();
        for (final RecordedEvent e : RecordingFile.readAllEvents(file)) {
            // The JVM records the JDK's own event of the same name as well, when it has one to record.
            if (!e.getEventType().getName().equals("jdk.ActiveSetting") && isOurs(e)) {
                out.add(e);
            }
        }
        return out;
    }

    private static void enable(final Recording r) {
        for (final Class<? extends Event> type : TYPES) {
            r.enable(type);
        }
    }

    /// A registered event writes its settings into every recording of this JVM, under the JDK's name: the recordings
    /// of other tests would say that `jdk.GarbageCollection` is enabled.
    @AfterAll
    static void unregister() {
        for (final Class<? extends Event> type : TYPES) {
            FlightRecorder.unregister(type);
        }
    }

    /// Whether the event was committed by this test, whose thread is not the JVM's own.
    private static boolean isOurs(final RecordedEvent e) {
        return e.getThread() != null && e.getThread().getJavaThreadId() == Thread.currentThread().threadId();
    }

    private static RecordingInfo info(final Interval span) {
        return new RecordingInfo(Path.of("a.jfr"), span, 1, Map.of(), Map.of(), Set.of(), List.of());
    }

    /// What a collector reports after reading each list as one run of a file.
    @SafeVarargs
    private static HealthReport read(final HealthCollector health, final Interval span,
            final List<RecordedEvent>... runs) {
        health.begin(new Interner());
        for (int r = 0; r < runs.length; r++) {
            health.run(r);
            for (final RecordedEvent e : runs[r]) {
                health.accept(e);
            }
        }
        health.finish(info(span));
        return health.report();
    }

    private static Interval spanOf(final List<RecordedEvent> events) {
        return new Interval(events.stream().mapToLong(Events::startNanos).min().orElseThrow(),
                events.stream().mapToLong(Events::endNanos).max().orElseThrow() + 1);
    }

    private static Finding finding(final HealthReport report, final Finding.Kind kind) {
        return report.findings().stream().filter(f -> f.kind() == kind).findFirst().orElse(null);
    }

    /// GC ids start again in each JVM: collection 7 failed in both runs, twice in the first. Two collections failed.
    @Test
    void twoRunsWithOneGcIdAreTwoFailedCollections() throws Exception {
        final List<RecordedEvent> events = events("failed", () -> {
            for (int i = 0; i < 3; i++) {
                final EvacuationFailed e = new EvacuationFailed();
                e.gcId = 7;
                e.commit();
            }
        });
        assertEquals(3, events.size());
        final Interval span = spanOf(events);
        assertEquals(1, finding(read(new HealthCollector(), span, events), Finding.Kind.EVACUATION_FAILED).count());
        final Finding joined = finding(read(new HealthCollector(), span, events.subList(0, 2), events.subList(2, 3)),
                Finding.Kind.EVACUATION_FAILED);
        assertEquals(2, joined.count());
        assertTrue(joined.text().startsWith("2 collections failed to evacuate, from "), joined.text());
    }

    /// Two JVMs collected at the same time, both their collection 7: each keeps the heap its own summary states.
    @Test
    void aSummaryOfAnotherRunIsNotACollectionsHeap() throws Exception {
        final List<RecordedEvent> events = events("heaps", () -> {
            final Collection a = collection("G1New", 0);
            final Collection b = collection("G1New", 0);
            for (final long used : new long[] {111, 222}) {
                final HeapSummary s = new HeapSummary();
                s.gcId = 7;
                s.when = "After GC";
                s.heapUsed = used;
                s.commit();
            }
            a.commit();
            b.commit();
        });
        final List<RecordedEvent> gcs = events.stream().filter(e -> e.hasField("sumOfPauses")).toList();
        final List<RecordedEvent> heaps = events.stream().filter(e -> e.hasField("heapUsed")).toList();
        final HealthReport report = read(new HealthCollector(), spanOf(events),
                List.of(gcs.get(0), heaps.get(0)), List.of(gcs.get(1), heaps.get(1)));
        assertEquals(List.of(111L, 222L), report.heapAfterGc().stream().map(HealthReport.HeapAfterGc::usedBytes)
                .toList());
    }

    private static Collection collection(final String name, final long pauseNanos) {
        final Collection c = new Collection();
        c.gcId = 7;
        c.name = name;
        c.cause = "G1 Evacuation Pause";
        c.sumOfPauses = pauseNanos;
        c.longestPause = pauseNanos;
        c.begin();
        return c;
    }

    /// A target whose nanoseconds do not fit a `long` is the largest there is, so no pause is over it.
    @Test
    void aPauseTargetTooLongForNanosecondsIsNeverPassed() throws Exception {
        final List<RecordedEvent> events = events("target", () -> {
            final Configuration c = new Configuration();
            c.pauseTarget = Long.MAX_VALUE / 1_000_000L + 1;
            c.commit();
            collection("G1New", 100).commit();
        });
        final HealthReport report = read(new HealthCollector(), spanOf(events), events);
        assertEquals(Long.MAX_VALUE, report.gc().pauseTargetNanos());
        assertNull(finding(report, Finding.Kind.PAUSE_OVER_TARGET));
    }

    /// A ratio of 12 allows 1/13 of the time: 100 us paused in 1,300 us is within it, 1 ns less time is not.
    @Test
    void aShareOfExactlyTheGoalIsWithinIt() throws Exception {
        final List<RecordedEvent> events = events("goal", () -> {
            final Configuration c = new Configuration();
            c.gcTimeRatio = 12;
            c.commit();
            final Collection gc = collection("G1New", 100_000);
            JfrFixtures.sleep(2);
            gc.commit();
        });
        final long start = Events.startNanos(events.stream().filter(e -> e.hasField("sumOfPauses")).findFirst()
                .orElseThrow());
        assertNull(finding(read(new HealthCollector(), new Interval(start, start + 1_300_000), events),
                Finding.Kind.GC_TIME_OVER_GOAL));
        final Finding over = finding(read(new HealthCollector(), new Interval(start, start + 1_299_999), events),
                Finding.Kind.GC_TIME_OVER_GOAL);
        assertEquals(Nulls.LONG_NULL, over.firstNanos());
        assertTrue(over.text().contains("over the JVM's own goal of 7.7% (GCTimeRatio 12)"), over.text());
    }

    /// Two parks of one length, timed from inside and from outside: the one that lasted its timeout and 1 s, or some
    /// microseconds more, is late; the one 2 ms short of that is not.
    @Test
    void aWakeUpOneSecondLateIsAFindingAndOneALittleLessIsNot() throws Exception {
        final List<RecordedEvent> events = events("late", () -> {
            final Park late = new Park();
            final Park onTime = new Park();
            final long outside = System.nanoTime();
            late.begin();
            onTime.begin();
            final long inside = System.nanoTime();
            JfrFixtures.sleep(1_050);
            final long insideNanos = System.nanoTime() - inside;
            late.end();
            onTime.end();
            final long outsideNanos = System.nanoTime() - outside;
            // The event's clock and nanoTime can differ by less than this.
            late.timeout = insideNanos - SECOND_NANOS - 100_000;
            onTime.timeout = outsideNanos - SECOND_NANOS + 2_000_000;
            late.commit();
            onTime.commit();
        });
        assertEquals(2, events.size());
        final Finding late = finding(read(new HealthCollector(), spanOf(events), events), Finding.Kind.LATE_WAKEUP);
        assertEquals(1, late.count(), late.text());
        assertTrue(late.text().startsWith("1 timed sleep or park woke 1.00 s or more after the timeout (0 on virtual"),
                late.text());
    }

    /// Without stack traces every throwable has the same, empty stack. Each class keeps its own site.
    @Test
    void withoutStacksEachClassKeepsItsOwnRow() throws Exception {
        assertEquals(List.of("(no stack) java.lang.IllegalStateException 2",
                "(no stack) java.lang.ArithmeticException 1"),
                stackless().throwables().bySite().stream().map(s -> s.site() + " " + s.className() + " " + s.samples())
                        .toList());
    }

    /// The same for the creating paths: one of each class.
    @Test
    void withoutStacksEachClassKeepsItsOwnPath() throws Exception {
        assertEquals(List.of("java.lang.IllegalStateException 2 [2]", "java.lang.ArithmeticException 1 [1]"),
                stackless().throwablePaths().classes().stream().map(c -> c.className() + " " + c.count() + " "
                        + c.paths().stream().map(HealthReport.PathRow::count).toList()).toList());
    }

    private static HealthReport stackless() throws Exception {
        final List<RecordedEvent> events = events("stackless", () -> {
            for (final Class<?> type : List.of(IllegalStateException.class, ArithmeticException.class,
                    IllegalStateException.class)) {
                final Throw t = new Throw();
                t.thrownClass = type;
                t.commit();
            }
        });
        return read(new HealthCollector(SiteKey.culpritMethod(), Glob.of("*")), spanOf(events), events);
    }

    /// The JVM gives a hidden class an address in its frames' names, and the class of a throwable is named without it.
    /// Its constructor is still its construction: the site is the method that called it.
    @Test
    void theConstructorOfAHiddenThrowableIsNotItsSite() throws Exception {
        final byte[] bytes;
        try (final InputStream in = HealthContractTest.class.getResourceAsStream("HealthContractTest$Hidden.class")) {
            bytes = in.readAllBytes();
        }
        final Constructor<?> constructor = MethodHandles.lookup().defineHiddenClass(bytes, true).lookupClass()
                .getDeclaredConstructor();
        final Path file = JfrFixtures.record(dir, "hidden", r -> r.enable("jdk.JavaExceptionThrow").withStackTrace(),
                () -> makeHidden(constructor));
        final HealthCollector health = new HealthCollector();
        JfrReader.read(file, health);
        final List<String> sites = health.report().throwables().bySite().stream()
                .filter(s -> s.className().equals(Hidden.class.getName())).map(HealthReport.SiteRow::site).toList();
        assertEquals(List.of(HealthContractTest.class.getName() + ".makeHidden"), sites);
    }

    private static void makeHidden(final Constructor<?> constructor) throws ReflectiveOperationException {
        constructor.newInstance();
    }

    /// Loaded again as a hidden class.
    static final class Hidden extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Hidden() {
            super("hidden");
        }
    }

    /// The example is the first message read: 120 characters are kept whole, one more is cut and marked.
    @Test
    void aMessageIsCutAfterOneHundredAndTwentyCharacters() throws Exception {
        final List<RecordedEvent> events = events("messages", () -> {
            for (final Map.Entry<Class<?>, String> m : List.<Map.Entry<Class<?>, String>>of(
                    Map.entry(ArithmeticException.class, "a".repeat(120)),
                    Map.entry(ArithmeticException.class, "second"),
                    Map.entry(IllegalStateException.class, "b".repeat(121)))) {
                final Throw t = new Throw();
                t.thrownClass = m.getKey();
                t.message = m.getValue();
                t.commit();
            }
        });
        final HealthReport report = read(new HealthCollector(), spanOf(events), events);
        assertEquals(List.of("a".repeat(120), "b".repeat(120) + "…"),
                report.throwables().byClass().stream().map(HealthReport.ClassRow::message).toList());
    }

    /// The first reading already holds the errors made at its instant, the last one too: the second is in the stretch.
    @Test
    void anErrorAtTheFirstReadingIsNotInTheStretchAndOneAtTheLastIs() {
        final HealthCollector.Points counts = new HealthCollector.Points();
        counts.add(100, 10L);
        counts.add(200, 20L);
        assertEquals(10, HealthCollector.created(counts, longs(100), longs(0)));
        assertEquals(9, HealthCollector.created(counts, longs(101), longs(0)));
        assertEquals(9, HealthCollector.created(counts, longs(200), longs(0)));
        assertEquals(10, HealthCollector.created(counts, longs(201), longs(0)));
    }

    /// Three readings have thirds of one; five have thirds of one as well, rounded down; two have none.
    @Test
    void floorsAreOfTheFirstAndLastThirdOfTheReadings() {
        assertEquals(List.of(9.0, 4.0), floors(9, 1, 4));
        assertEquals(List.of(9.0, 7.0), floors(9, 1, 2, 3, 7));
        assertEquals(List.of(2.0, 3.0), floors(9, 2, 1, 1, 3, 7));
        assertEquals(List.of(Double.NaN, Double.NaN), floors(9, 1));
    }

    private static List<Double> floors(final long... values) {
        final HealthCollector.Points points = new HealthCollector.Points();
        // The latest first: a series is in time order, whatever the file's.
        for (int i = values.length - 1; i >= 0; i--) {
            points.add(i, values[i]);
        }
        final List<Series> out = new ArrayList<>();
        points.series("s", Series.Unit.COUNT, out);
        return List.of(out.getFirst().floorFirst(), out.getFirst().floorLast());
    }

    /// A version the marker introduces but that holds no number, or only dots, is no JVM with the defect.
    @Test
    void aVersionWithoutNumbersIsNotAJvmThatCountsTicks() {
        for (final String version : List.of("", ".", "...", ".17", "x")) {
            assertFalse(HealthCollector.cpuInTicks("OpenJDK for bsd-aarch64 JRE (" + version + "), built"), version);
        }
        assertFalse(HealthCollector.cpuInTicks("OpenJDK for bsd-aarch64 JRE ("));
        assertFalse(HealthCollector.cpuInTicks("OpenJDK for bsd-aarch64 JRE (21.0.4+7)"));
        assertTrue(HealthCollector.cpuInTicks("OpenJDK for bsd-aarch64 JRE (21.0.3+7)"));
        assertTrue(HealthCollector.cpuInTicks("OpenJDK for bsd-aarch64 JRE (22)"));
        assertTrue(HealthCollector.cpuInTicks("OpenJDK for bsd-aarch64 JRE (17.0.)"));
        assertFalse(HealthCollector.cpuInTicks("OpenJDK for bsd-aarch64 JRE (23)"));
    }

    /// Two runs on different machines. Run 1's first evaluation is at 3 s: what run 0 did before says nothing of it. A
    /// core is 1/2 in run 0 and 1/10 in run 1, where an attached thread's capped reading is left out as well.
    @Test
    void eachRunHasItsOwnEvaluationsAndItsOwnCap() {
        final ThreadCpu cpu = new ThreadCpu();
        final ThreadRef a = new ThreadRef(1, "a", false, 0);
        final ThreadRef b = new ThreadRef(2, "b", false, 0);
        final ThreadRef c = new ThreadRef(1, "a", false, 1);
        final ThreadRef d = new ThreadRef(2, "b", false, 1);
        cpu.add(a, SECOND_NANOS, 0.5);
        cpu.add(b, SECOND_NANOS, 0.1);
        cpu.add(c, 3 * SECOND_NANOS, 0.01);
        cpu.add(d, 3 * SECOND_NANOS, 0.01);
        cpu.start(d, 3 * SECOND_NANOS + 1, true);
        cpu.add(c, 4 * SECOND_NANOS, 0.02);
        cpu.add(d, 4 * SECOND_NANOS, 0.1);
        cpu.add(c, 5 * SECOND_NANOS, 0.02);
        cpu.add(d, 5 * SECOND_NANOS, 0.05);
        cpu.add(c, 6 * SECOND_NANOS, 0.02);
        cpu.add(d, 6 * SECOND_NANOS, 0.05);
        final ThreadCpu.Result r = cpu.result(ThreadCpuTest.info(10, true));
        assertEquals(0.06 / 10, r.of(c), 1e-12);
        assertEquals(0.05 / 10, r.of(d), 1e-12);
        assertEquals(6, r.leftOut());
        assertEquals(4, r.readings());
    }

    /// One core is 1/2 in run 0 and 1/10 in run 1: a tenth is a capped reading there, so the attached thread's first is
    /// left out and the next one is as well, being the first below.
    @Test
    void oneRunsCoreIsNotTheCapOfAnother() {
        final ThreadCpu cpu = new ThreadCpu();
        final ThreadRef attached = new ThreadRef(2, "b", false, 1);
        cpu.add(new ThreadRef(1, "a", false, 0), SECOND_NANOS, 0.5);
        cpu.start(attached, 3 * SECOND_NANOS, true);
        cpu.add(attached, 4 * SECOND_NANOS, 0.1);
        cpu.add(attached, 5 * SECOND_NANOS, 0.05);
        cpu.add(attached, 6 * SECOND_NANOS, 0.05);
        final ThreadCpu.Result r = cpu.result(ThreadCpuTest.info(10, true));
        assertEquals(0.05 / 10, r.of(attached), 1e-12);
        assertEquals(1, r.readings());
    }

    private static LongList longs(final long... values) {
        final LongList out = new LongList(Math.max(1, values.length));
        for (final long v : values) {
            out.add(v);
        }
        return out;
    }

    /// Random collections and phase pauses of one to three runs on a line of 40 ns, against a model that gives out the
    /// line one nanosecond at a time (R7 to R14, R20).
    @Test
    void pausesAgreeWithAModelThatPlacesEveryNanosecond() {
        final long seed = Long.getLong("jfrq.seed", System.nanoTime());
        final Random random = new Random(seed);
        for (int n = 0; n < CASES; n++) {
            final PauseModel m = new PauseModel(random);
            final String at = "seed " + seed + ", case " + n + ": " + m;
            final LongPredicate timed = t -> m.timed[(int) t];
            final boolean[] marks = new boolean[m.ends.length];
            assertArrayEquals(m.perBucket, HealthCollector.pausedPerBucket(m.pauses, m.phases, m.runs, m.window, timed,
                    m.ends, marks), at);
            assertArrayEquals(m.estimated, marks, at);
            assertEquals(m.total, HealthCollector.pausedIn(m.pauses, m.phases, m.runs, m.window, timed, false), at);
            assertEquals(m.longest, HealthCollector.pausedIn(m.pauses, m.phases, m.runs, m.window, timed, true), at);
            if (m.runs.size() == 2) {
                final LongList over = HealthCollector.overTarget(m.pauses,
                        HealthCollector.phaseShares(m.pauses, m.phases, m.window), timed, 3);
                final List<Long> pairs = new ArrayList<>();
                for (int i = 0; i < over.size(); i++) {
                    pairs.add(over.getQuick(i));
                }
                assertEquals(m.overThree, pairs, at);
            }
        }
    }

    /// One random case and its answers, straight from the rules.
    private static final class PauseModel {
        private static final int LINE = 40;
        final LongList pauses = new LongList(8);
        final LongList phases = new LongList(8);
        final LongList runs = new LongList(8);
        final boolean[] timed = new boolean[LINE + 1];
        final Interval window;
        final long[] ends;
        final long[] perBucket;
        final boolean[] estimated;
        final List<Long> overThree = new ArrayList<>();
        long total;
        long longest;

        PauseModel(final Random random) {
            final int from = random.nextInt(LINE / 2);
            window = new Interval(from, from + 1 + random.nextInt(LINE - from));
            final int width = 1 + random.nextInt(12);
            ends = new long[(int) ((window.duration() + width - 1) / width)];
            for (int b = 0; b < ends.length; b++) {
                ends[b] = Math.min(window.end(), window.start() + (b + 1L) * width);
            }
            perBucket = new long[ends.length];
            estimated = new boolean[ends.length];
            for (int t = 0; t < timed.length; t++) {
                timed[t] = random.nextInt(3) == 0;
            }
            for (int r = 0, n = 1 + random.nextInt(3); r < n; r++) {
                runs.add(pauses.size());
                runs.add(phases.size());
                addRun(random);
            }
        }

        private void addRun(final Random random) {
            final long[][] gcs = new long[random.nextInt(5)][];
            for (int c = 0; c < gcs.length; c++) {
                final long start = random.nextInt(LINE);
                final long end = start + random.nextInt((int) (LINE - start) + 1);
                final long longestPause = random.nextInt(8);
                gcs[c] = new long[] {start, end, longestPause + random.nextInt(8), longestPause,
                        random.nextInt(5) == 0 ? Nulls.LONG_NULL : random.nextInt(3)};
                for (final long v : gcs[c]) {
                    pauses.add(v);
                }
            }
            final long[][] parts = new long[random.nextInt(5)][];
            for (int p = 0; p < parts.length; p++) {
                final long start = random.nextInt(LINE);
                parts[p] = new long[] {start, start + random.nextInt(8),
                        random.nextInt(5) == 0 ? Nulls.LONG_NULL : random.nextInt(3)};
                for (final long v : parts[p]) {
                    phases.add(v);
                }
            }
            place(gcs, parts);
        }

        private void place(final long[][] gcs, final long[][] parts) {
            final boolean[] held = new boolean[2 * LINE];
            final long[] whole = new long[gcs.length];
            final long[] wholeAt = new long[gcs.length];
            Arrays.fill(whole, -1);
            for (final long[] p : parts) {
                final long inside = Math.min(p[1], window.end()) - Math.max(p[0], window.start());
                if (inside <= 0 || p[2] == Nulls.LONG_NULL) {
                    continue;
                }
                for (int c = 0; c < gcs.length; c++) {
                    if (gcs[c][4] == p[2] && gcs[c][0] <= p[0] && p[0] <= gcs[c][1]) {
                        for (long t = Math.max(p[0], window.start()); t < Math.min(p[1], window.end()); t++) {
                            held[(int) t] = true;
                            count(t);
                        }
                        longest = Math.max(longest, inside);
                        if (p[1] - p[0] > whole[c]) {
                            whole[c] = p[1] - p[0];
                            wholeAt[c] = p[0];
                        }
                        break;
                    }
                }
            }
            for (int c = 0; c < gcs.length; c++) {
                final long[] gc = gcs[c];
                final boolean silent = whole[c] < 0 && gc[4] != Nulls.LONG_NULL && timed[(int) gc[0]];
                final long pause = whole[c] >= 0 ? whole[c] : gc[3];
                if (!silent && pause > 3) {
                    overThree.add(pause);
                    overThree.add(whole[c] >= 0 ? wholeAt[c] : gc[0]);
                }
                if (whole[c] >= 0 || silent) {
                    continue;
                }
                final long from = Math.max(gc[0], window.start());
                final long to = Math.min(gc[1], window.end());
                longest = Math.max(longest, Math.min(gc[3], Math.max(0, to - from)));
                long left = Math.min(gc[2], to - from);
                for (int b = 0; left > 0 && b < ends.length; b++) {
                    estimated[b] |= from < ends[b] && to > (b == 0 ? window.start() : ends[b - 1]);
                }
                for (long t = from; t < to && left > 0; t++) {
                    if (!held[(int) t]) {
                        held[(int) t] = true;
                        count(t);
                        left--;
                    }
                }
            }
        }

        private void count(final long t) {
            total++;
            int b = 0;
            while (ends[b] <= t) {
                b++;
            }
            perBucket[b]++;
        }

        @Override
        public String toString() {
            return window + " pauses " + pauses + " phases " + phases + " runs " + runs + " ends "
                    + Arrays.toString(ends) + " timed " + Arrays.toString(timed);
        }
    }

    /// Random readings and starts of five threads in two runs, against a model that looks through all of them for each
    /// reading (R33 to R37).
    @Test
    void threadCpuAgreesWithAModelThatFollowsTheRules() {
        final long seed = Long.getLong("jfrq.seed", System.nanoTime());
        final Random random = new Random(seed);
        final ThreadRef[] threads = {new ThreadRef(1, "a", false, 0), new ThreadRef(2, "b", false, 0),
                new ThreadRef(1, "a", false, 1), new ThreadRef(2, "b", false, 1), new ThreadRef(3, "main", false, 1)};
        final double[] shares = {0, 0.01, 0.1, 0.2, 0.25, 0.24, 0.5 - 1e-9, 0.5, 0.7};
        for (int n = 0; n < CASES; n++) {
            final ThreadCpu cpu = new ThreadCpu();
            final int highest = 1 + random.nextInt(shares.length);
            final List<Reading> readings = new ArrayList<>();
            final List<Start> starts = new ArrayList<>();
            for (int i = 0, m = random.nextInt(14); i < m; i++) {
                final Reading r = new Reading(threads[random.nextInt(threads.length)], random.nextInt(10),
                        shares[random.nextInt(highest)]);
                readings.add(r);
                cpu.add(r.thread, r.time, r.share);
            }
            for (int i = 0, m = random.nextInt(5); i < m; i++) {
                final Start s = new Start(threads[random.nextInt(threads.length)], random.nextInt(10),
                        random.nextBoolean());
                starts.add(s);
                cpu.start(s.thread, s.time, s.attach);
            }
            final boolean recorded = random.nextBoolean();
            final String at = "seed " + seed + ", case " + n + ": " + readings + " " + starts + " " + recorded;
            final ThreadCpu.Result result = cpu.result(ThreadCpuTest.info(1, recorded));
            if (readings.isEmpty()) {
                assertEquals(ThreadCpu.Result.UNKNOWN, result, at);
                continue;
            }
            final Map<ThreadRef, Double> expected = new HashMap<>();
            double total = 0;
            long leftOut = 0;
            for (final Reading r : readings) {
                final long covered = covered(r, readings, starts, recorded);
                final double used = covered < 0 ? 0 : r.share * covered / SECOND_NANOS;
                leftOut += covered < 0 ? 1 : 0;
                total += used;
                expected.merge(r.thread, used, Double::sum);
            }
            assertEquals(leftOut, result.leftOut(), at);
            assertEquals(readings.size() - leftOut, result.readings(), at);
            assertEquals(total, result.share(), 1e-15, at);
            assertEquals(expected.keySet(), result.byThread().keySet(), at);
            for (final Map.Entry<ThreadRef, Double> e : expected.entrySet()) {
                assertEquals(e.getValue(), result.of(e.getKey()), 1e-15, at);
            }
        }
    }

    private record Reading(ThreadRef thread, long time, double share) { }

    private record Start(ThreadRef thread, long time, boolean attach) { }

    /// The time a reading covers, or -1 when it is left out.
    private static long covered(final Reading r, final List<Reading> readings, final List<Start> starts,
            final boolean startsRecorded) {
        final int run = r.thread.run();
        final long evaluated = readings.stream().filter(o -> o.thread.run() == run && o.time < r.time
                && readings.stream().filter(p -> p.thread.run() == run && p.time == o.time).count() > 1)
                .mapToLong(Reading::time).max().orElse(-1);
        final long previous = readings.stream().filter(o -> o.thread.equals(r.thread) && o.time < r.time)
                .mapToLong(Reading::time).max().orElse(-1);
        final long start = starts.stream().filter(s -> s.thread.equals(r.thread) && s.time <= r.time)
                .mapToLong(Start::time).max().orElse(-1);
        final double largest = readings.stream().filter(o -> o.thread.run() == run).mapToDouble(Reading::share).max()
                .orElseThrow();
        final boolean isCore = largest > 0 && Math.abs(largest * Math.round(1 / largest) - 1) < 1e-6;
        final boolean attached = !r.thread.name().equals("main") && starts.stream().anyMatch(s ->
                s.thread.equals(r.thread) && s.time == start && s.attach);
        if (attached && readings.stream().noneMatch(o -> o.thread.equals(r.thread) && o.time >= start && o.time < r.time
                && (!isCore || o.share < largest * 0.999999))) {
            return -1;
        }
        if (previous < 0 && start < 0 && !startsRecorded) {
            return -1;
        }
        final long from = Math.max(evaluated, Math.max(previous, start));
        return from < 0 ? -1 : r.time - from;
    }
}
