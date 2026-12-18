// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.health;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongPredicate;
import java.util.regex.Pattern;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.jfrq.core.coll.LongList;
import dev.jfrq.core.coll.Nulls;
import dev.jfrq.core.health.HealthReport.ClassRow;
import dev.jfrq.core.health.HealthReport.Finding;
import dev.jfrq.core.health.HealthReport.Series;
import dev.jfrq.core.health.HealthReport.SiteRow;
import dev.jfrq.core.jfr.Events;
import dev.jfrq.core.jfr.JfrFixtures;
import dev.jfrq.core.jfr.JfrReader;
import dev.jfrq.core.jfr.RecordingInfo;
import dev.jfrq.core.jfr.Window;
import dev.jfrq.core.model.Interval;
import dev.jfrq.core.model.SiteKey;
import dev.jfrq.core.report.Html;
import dev.jfrq.core.report.Json;
import dev.jfrq.core.report.JsonParser;
import dev.jfrq.core.util.Durations;
import dev.jfrq.core.util.Glob;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * {@link HealthCollector} on one real recording of a JVM in trouble: two {@code System.gc()}
 * calls, an {@code OutOfMemoryError} constructed the way the JDK's direct-memory code does,
 * fifty {@code Error}s, and a few hundred exceptions made at one site through a factory and
 * a base class of their own. The counts the test controls are exact; what the JVM decides
 * (how many young collections, the CPU) is only checked for shape.
 */
class HealthCollectorTest {

    static final int THROWN = 400;
    static final int ERRORS = 50;
    static final String OOM_MESSAGE = "Cannot reserve 1048576 bytes of direct buffer memory (a test)";
    static Path file;

    @TempDir
    static Path dir;

    static HealthReport report;

    /** An application's own base exception: its constructor is part of every subclass's construction. */
    static class BaseException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        BaseException(final String message) {
            super(message);
        }
    }

    static final class LeafException extends BaseException {
        private static final long serialVersionUID = 1L;

        private LeafException(final String message) {
            super(message);
        }

        static LeafException of(final int i) {
            return new LeafException("request " + i + " refused");
        }
    }

    /** The site every {@link LeafException} is made at. */
    static int makeTrouble() {
        int made = 0;
        for (int i = 0; i < THROWN; i++) {
            try {
                throw LeafException.of(i);
            } catch (final LeafException _) {
                made++;
            }
        }
        return made;
    }

    @BeforeAll
    static void record() throws Exception {
        file = JfrFixtures.record(dir, "health", HealthCollectorTest::settings, () -> {
            // The throwable count is the difference of the statistics read at the chunk's two ends.
            JfrFixtures.sleep(150);
            assertEquals(THROWN, makeTrouble());
            for (int i = 0; i < ERRORS; i++) {
                assertNotNull(new AssertionError("error " + i));
            }
            assertNotNull(new OutOfMemoryError(OOM_MESSAGE));
            System.gc();
            JfrFixtures.sleep(150);
            System.gc();
            JfrFixtures.sleep(150);
        });
        final HealthCollector health = new HealthCollector();
        JfrReader.read(file, health);
        report = health.report();
    }

    static void settings(final Recording r) {
        for (final String type : List.of("jdk.GarbageCollection", "jdk.OldGarbageCollection", "jdk.GCHeapSummary",
                "jdk.JavaErrorThrow", "jdk.EvacuationFailed")) {
            r.enable(type);
        }
        for (final String type : List.of("jdk.CPULoad", "jdk.ResidentSetSize")) {
            r.enable(type).withPeriod(Duration.ofMillis(50));
        }
        // Read when the chunk begins and when it ends, so the two readings bracket the body
        // whatever the platform's timer does: on Windows the first 50 ms reading can come only
        // after the body has thrown everything, and the threads started need two readings. The
        // collector's configuration is read the same way: a run on Windows held no 50 ms reading of it.
        r.enable("jdk.GCConfiguration").with("period", "everyChunk");
        r.enable("jdk.GCHeapConfiguration").with("period", "everyChunk");
        r.enable("jdk.ExceptionStatistics").with("period", "everyChunk");
        r.enable("jdk.JavaThreadStatistics").with("period", "everyChunk");
        r.enable("jdk.JavaExceptionThrow").withStackTrace().with("throttle", "off");
        r.enable("jdk.ExecuteVMOperation").withThreshold(Duration.ZERO);
    }

    @Test
    void theFindingsAreTheOnesTheJvmReportedInTheirRankOrder() {
        final List<Finding.Kind> kinds = new ArrayList<>();
        for (final Finding f : report.findings()) {
            kinds.add(f.kind());
        }
        // Whatever else this JVM did (a humongous allocation of its own), these are there, in this order.
        final List<Finding.Kind> expected = List.of(Finding.Kind.OUT_OF_MEMORY, Finding.Kind.FULL_GC,
                Finding.Kind.SYSTEM_GC);
        assertEquals(expected, kinds.stream().filter(expected::contains).toList(), kinds.toString());
        for (int i = 1; i < kinds.size(); i++) {
            assertTrue(kinds.get(i - 1).compareTo(kinds.get(i)) < 0, kinds.toString());
        }
        assertEquals(1, finding(Finding.Kind.OUT_OF_MEMORY).count());
        assertEquals(2, finding(Finding.Kind.SYSTEM_GC).count());
        assertTrue(finding(Finding.Kind.FULL_GC).count() >= 2);
    }

    @Test
    void theMedianTellsAStartUpBurstFromASteadyRate() {
        // Field case: 341 ClassNotFoundExceptions from +5.1 s to +605.6 s read as ~0.3/s all
        // along; half of them were made by +6.0 s. The median says so, a straggler or not.
        final long s = 1_000_000_000L;
        final ClassRow burst = new ClassRow("java.lang.ClassNotFoundException", 341, 0.02, null, 5_111_000_000L,
                5_972_000_000L, 605_594_000_000L);
        assertEquals("+5.111s, +5.972s, +605.594s", HealthReport.when(burst, 0));
        final ClassRow once = new ClassRow("java.lang.OutOfMemoryError", 1, 0.01, null, 7 * s, 7 * s, 7 * s);
        assertEquals("+7.000s", HealthReport.when(once, 0));
    }

    @Test
    void aFindingSaysWhenItHappenedWithinTheRecording() {
        final RecordingInfo info = report.info();
        final Finding gc = finding(Finding.Kind.SYSTEM_GC);
        assertTrue(info.startNanos() <= gc.firstNanos() && gc.firstNanos() < gc.lastNanos()
                && gc.lastNanos() <= info.span().end(), gc.toString());
        assertTrue(gc.text().startsWith("2 collections caused by System.gc(), from +"), gc.text());
        final Finding oom = finding(Finding.Kind.OUT_OF_MEMORY);
        assertEquals(oom.firstNanos(), oom.lastNanos());
        assertTrue(oom.text().startsWith("1 OutOfMemoryError created, at +"), oom.text());
        assertTrue(oom.text().contains("\"" + OOM_MESSAGE + "\""), oom.text());
    }

    @Test
    void theGcAccountAddsUpAndKeepsItsOrder() {
        final HealthReport.Gc gc = report.gc();
        assertEquals(2L, gc.causes().get("System.gc()"));
        long sum = 0;
        long previous = Long.MAX_VALUE;
        for (final long n : gc.collections().values()) {
            assertTrue(n <= previous, gc.collections().toString());
            previous = n;
            sum += n;
        }
        assertEquals(sum, gc.count());
        final long concurrent = gc.collections().getOrDefault(HealthReport.CONCURRENT_CYCLE, 0L);
        assertEquals(gc.count() - concurrent, gc.causes().values().stream().mapToLong(Long::longValue).sum());
        assertEquals(concurrent == 0, gc.causesNote().isEmpty());
        assertTrue(gc.pauseNanos() > 0 && gc.longestPauseNanos() > 0 && gc.longestPauseNanos() <= gc.pauseNanos());
        assertTrue(gc.gcTimeRatio() > 0, "GCConfiguration read");
        assertTrue(gc.maxHeapBytes() > 0, "GCHeapConfiguration read");
    }

    @Test
    void everyTrendTheSettingsAskedForIsThere() {
        final List<String> names = report.trends().stream().map(Series::name).toList();
        // In this order; the CPU load was missing from one run of a recording this short, under a
        // full parallel build, so it is not required.
        final List<String> all = List.of("Heap after GC", "Resident set", "Live threads", "JVM CPU", "Machine CPU");
        assertEquals(all.stream().filter(names::contains).toList(), names);
        assertTrue(names.containsAll(all.subList(0, 3)), names.toString());
        for (final Series s : report.trends()) {
            assertTrue(s.points() >= 1, s.toString());
            assertTrue(s.min() <= s.mean() && s.mean() <= s.max(), s.toString());
            assertTrue(s.min() <= s.start() && s.start() <= s.max() && s.min() <= s.end() && s.end() <= s.max());
            if (s.points() >= 3) {
                assertTrue(s.floorFirst() >= s.min() && s.floorLast() >= s.min(), s.toString());
            } else {
                assertTrue(Double.isNaN(s.floorFirst()) && Double.isNaN(s.floorLast()), s.toString());
            }
        }
        assertTrue(report.threads().peak() >= 1);
        assertTrue(report.threads().started() >= 0);
    }

    @Test
    void everyThrowableMadeIsCountedAndTheSiteIsTheCodeThatMadeIt() {
        final HealthReport.Throwables t = report.throwables();
        assertNull(t.throttle(), "throttle off");
        // Created counts between the first and last statistics reading, which bracket the body.
        assertTrue(t.created() >= THROWN + 2, String.valueOf(t.created()));
        assertTrue(t.rate() > 0);
        final String leaf = LeafException.class.getName();
        final ClassRow row = t.byClass().stream().filter(c -> c.className().equals(leaf)).findFirst().orElseThrow();
        assertEquals(THROWN, row.samples());
        // One of them, in file order, which is not time order.
        assertTrue(row.message().matches("request \\d+ refused"), row.message());
        assertEquals((double) THROWN / t.samples(), row.share(), 1e-9);
        // When the first and the last of the class were made, inside the recording.
        final long start = report.info().startNanos();
        assertTrue(start <= row.firstNanos() && row.firstNanos() <= row.medianNanos()
                && row.medianNanos() <= row.lastNanos() && row.firstNanos() < row.lastNanos()
                && row.lastNanos() <= report.info().span().end(), row.toString());
        assertTrue(HealthReport.when(row, start).matches("\\+\\d+\\.\\d{3}s, \\+\\d+\\.\\d{3}s, \\+\\d+\\.\\d{3}s"),
                HealthReport.when(row, start));
        final ClassRow once = t.byClass().stream().filter(c -> c.className().equals("java.lang.OutOfMemoryError"))
                .findFirst().orElseThrow();
        assertEquals(once.firstNanos(), once.lastNanos());
        assertTrue(HealthReport.when(once, start).matches("\\+\\d+\\.\\d{3}s"), HealthReport.when(once, start));
        final SiteRow site = t.bySite().stream().filter(s -> s.className().equals(leaf)).findFirst().orElseThrow();
        // Past Throwable.<init>, BaseException.<init>, LeafException.<init> and LeafException.of.
        assertEquals(HealthCollectorTest.class.getName() + ".makeTrouble", site.site());
        assertEquals(THROWN, site.samples());
        assertEquals("makeTrouble", site.stack().frames().getFirst().method());
        // An Error is emitted twice, from Throwable's constructor and from Error's: counted once.
        assertEquals(ERRORS, t.byClass().stream().filter(c -> c.className().equals("java.lang.AssertionError"))
                .findFirst().orElseThrow().samples());
        assertEquals(ERRORS, t.errors().get("java.lang.AssertionError"));
        // Error's constructor skips an OutOfMemoryError; Throwable's does not.
        assertFalse(t.errors().containsKey("java.lang.OutOfMemoryError"));
        assertEquals(1, t.byClass().stream().filter(c -> c.className().equals("java.lang.OutOfMemoryError"))
                .findFirst().orElseThrow().samples());
        assertEquals(HealthReport.SITE_RULE, t.siteRule());
    }

    /// Under `--app` the site is the innermost frame in the prefixes below the throwable's own construction: a
    /// prefix that covers the application's exception class still names the method that made it, never the
    /// class's constructor or factory, and a prefix further out names the frame there. `--lines` adds the line.
    @Test
    void theSiteKeyNamesTheSiteBelowTheThrowablesOwnConstruction() throws Exception {
        final String leaf = LeafException.class.getName();
        final String test = HealthCollectorTest.class.getName();
        final SiteKey app = SiteKey.inPackages(List.of(test));
        final SiteRow own = leafSite(app, leaf);
        assertEquals(test + ".makeTrouble", own.site());
        assertEquals(THROWN, own.samples());
        assertEquals("makeTrouble", own.stack().frames().getFirst().method());

        final String fixtures = JfrFixtures.class.getName();
        final SiteRow outer = leafSite(SiteKey.inPackages(List.of(fixtures)), leaf);
        assertEquals(fixtures + ".record", outer.site());
        assertEquals(THROWN, outer.samples());

        final SiteRow lined = leafSite(app.withLines(), leaf);
        assertTrue(lined.site().matches(Pattern.quote(test + ".makeTrouble:") + "\\d+"), lined.site());
        assertEquals(THROWN, lined.samples());
    }

    /// The rule printed above the sites says which frame the key in force names.
    @Test
    void theSiteRuleSaysWhichFrameTheKeyNames() {
        assertEquals(HealthReport.SITE_RULE, HealthReport.siteRule(SiteKey.culpritMethod()));
        final String app = HealthReport.siteRule(SiteKey.inPackages(List.of("dev.app")).withLines());
        assertTrue(app.contains("below the throwable's own construction"), app);
        assertTrue(app.contains("the innermost frame in dev.app"), app);
        assertTrue(app.endsWith("with its line number"), app);
    }

    /// `--throwable` lists the paths that created the classes it names, by JVM name or as printed: every
    /// `LeafException` was made in `makeTrouble`, so one path holds them all, named below the construction as
    /// the site is, with its caller. Without the option no path is kept.
    @Test
    void theCreatingPathsOfTheNamedThrowablesAreListedBelowTheirConstruction() throws Exception {
        final String test = HealthCollectorTest.class.getName();
        final SiteKey app = SiteKey.inPackages(List.of(test));
        for (final String glob : List.of("*$LeafException", LeafException.class.getName())) {
            final HealthCollector health = new HealthCollector(app, Glob.of(glob));
            JfrReader.read(file, health);
            final HealthReport.ThrowablePaths paths = health.report().throwablePaths();
            assertEquals(glob, paths.glob());
            assertEquals(1, paths.classes().size(), paths.toString());
            final HealthReport.ClassPaths leaf = paths.classes().getFirst();
            assertEquals(LeafException.class.getName(), leaf.className());
            assertEquals(THROWN, leaf.count());
            assertEquals(1, leaf.paths().size(), leaf.toString());
            final HealthReport.PathRow path = leaf.paths().getFirst();
            assertTrue(path.site().startsWith(test + ".makeTrouble <- "), path.site());
            assertEquals(THROWN, path.count());
            assertEquals("makeTrouble", path.stack().frames().getFirst().method());
        }
        final HealthCollector none = new HealthCollector(app, Glob.of("*NoSuchException"));
        JfrReader.read(file, none);
        assertTrue(none.report().throwablePaths().classes().isEmpty());
        assertNull(report.throwablePaths(), "no --throwable, no paths");
    }

    /// Two paths through the same site and caller that part further down are two rows, each named by the
    /// first frame where it leaves the other.
    @Test
    void pathsThatShareTheirFirstFramesAreNamedWhereTheyPart() throws Exception {
        final Path parted = JfrFixtures.record(dir, "parted",
                r -> r.enable("jdk.JavaExceptionThrow").withStackTrace().with("throttle", "off"), () -> {
                    assertNotNull(Parted.viaFirst());
                    assertNotNull(Parted.viaSecond());
                    assertNotNull(Parted.viaSecond());
                });
        final String test = HealthCollectorTest.class.getName();
        final HealthCollector health = new HealthCollector(SiteKey.inPackages(List.of(test)),
                Glob.of("*$PartedException"));
        JfrReader.read(parted, health);
        final List<HealthReport.PathRow> paths = health.report().throwablePaths().classes().getFirst().paths();
        final String shared = Parted.class.getName() + ".make <- " + Parted.class.getName() + ".relay … <- "
                + Parted.class.getName();
        assertEquals(List.of(shared + ".viaSecond", shared + ".viaFirst"),
                paths.stream().map(HealthReport.PathRow::site).toList());
        assertEquals(List.of(2L, 1L), paths.stream().map(HealthReport.PathRow::count).toList());
    }

    /// The VM-operation rows count every `jdk.ExecuteVMOperation` event of the recording once; `--top`
    /// cuts the rows the document lists, never the totals it gives beside them.
    @Test
    void theVmOperationRowsSumToTheRecordedOperationsAndTopCutsOnlyTheRows() throws Exception {
        long recorded = 0;
        for (final RecordedEvent e : RecordingFile.readAllEvents(file)) {
            if (e.getEventType().getName().equals("jdk.ExecuteVMOperation")) {
                recorded++;
            }
        }
        assertTrue(recorded > 0, "System.gc() runs a VM operation");
        final HealthReport.VmOperations ops = report.vmOperations();
        assertEquals(recorded, ops.events());
        assertEquals(recorded, ops.byOperation().stream().mapToLong(HealthReport.VmOperation::count).sum());
        for (int i = 1; i < ops.byOperation().size(); i++) {
            assertTrue(ops.byOperation().get(i - 1).totalNanos() >= ops.byOperation().get(i).totalNanos(),
                    ops.toString());
        }
        final Map<String, Object> vm = map(JsonParser.object(Json.health(report, 1, 4, "test")), "vmOperations");
        assertEquals(1, list(vm, "byOperation").size(), "--top 1");
        assertEquals(recorded, vm.get("events"));
        assertEquals((long) ops.byOperation().size(), vm.get("operationsFound"));
        assertEquals(HealthReport.NO_HANDSHAKE, vm.get("note"));
    }

    /// One heap reading after each collection, matched by its id; a recording without `jdk.GCHeapSummary`
    /// has none, and says so with `null` rather than an empty list.
    @Test
    void theHeapAfterEachCollectionIsReadAndNullWithoutTheSummaries() throws Exception {
        final List<HealthReport.HeapAfterGc> after = report.heapAfterGc();
        assertEquals(report.gc().count(), after.size());
        for (final HealthReport.HeapAfterGc h : after) {
            assertTrue(h.usedBytes() > 0, h.toString());
        }
        final List<Object> doc = list(JsonParser.object(Json.health(report, 1, 4, "test")), "heapAfterGc");
        assertEquals(after.size(), doc.size());
        assertEquals(after.getFirst().atNanos() - report.info().startNanos(),
                object(doc.getFirst()).get("atOffsetNanos"));

        final Path off = JfrFixtures.record(dir, "no-summary", r -> r.enable("jdk.GarbageCollection"), System::gc);
        final HealthCollector health = new HealthCollector();
        JfrReader.read(off, health);
        final HealthReport r = health.report();
        assertTrue(r.gc().count() > 0, r.gc().toString());
        assertNull(r.heapAfterGc());
        assertTrue(JsonParser.object(Json.health(r, 1, 4, "test")).containsKey("heapAfterGc"));
        assertNull(JsonParser.object(Json.health(r, 1, 4, "test")).get("heapAfterGc"));
    }

    /// The fixture leaves `jdk.ObjectAllocationOutsideTLAB` off: no site is listed and the note names the
    /// setting that records it.
    @Test
    void humongousSitesNameTheSettingWhenTheEventWasOff() {
        assertTrue(report.isOutsideTlabOff());
        assertTrue(report.humongous().sites().isEmpty());
        assertTrue(report.humongousNote().contains(HealthReport.ENABLE_HUMONGOUS), report.humongousNote());
    }

    /// A G1 JVM with 1 MiB regions that allocates 2 MiB arrays in one known method, in a process of its own
    /// with the outside-TLAB event on: health names that method among the humongous sites, and the text
    /// says nothing is missing.
    @Test
    void humongousAllocationsAreListedByTheMethodThatMadeThem() throws Exception {
        final Path file = dir.resolve("humongous.jfr");
        final Process p = new ProcessBuilder(ProcessHandle.current().info().command().orElseThrow(),
                "-Xmx128m", "-XX:+UseG1GC", "-XX:G1HeapRegionSize=1m", "-XX:StartFlightRecording=filename=" + file
                + ",settings=default," + HealthReport.ENABLE_HUMONGOUS, "-Xlog:disable", "-Xlog:all=error:stderr",
                "-cp", System.getProperty("java.class.path"), Humongous.class.getName())
                .redirectErrorStream(true).redirectOutput(dir.resolve("humongous.log").toFile()).start();
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), "the JVM finished");
        assertEquals(0, p.exitValue(), () -> read(dir.resolve("humongous.log")));

        final HealthCollector health = new HealthCollector();
        JfrReader.read(file, health);
        final HealthReport r = health.report();
        final HealthReport.Humongous h = r.humongous();
        assertEquals(1L << 20, h.regionBytes());
        assertEquals(1L << 19, h.thresholdBytes());
        assertFalse(r.isOutsideTlabOff());
        assertNull(r.humongousNote());
        final HealthReport.AllocationSite site = h.sites().stream()
                .filter(s -> s.site().endsWith(Humongous.class.getSimpleName() + ".allocateHumongous"))
                .findFirst().orElseThrow(() -> new AssertionError(h.sites().toString()));
        assertTrue(site.count() >= Humongous.ARRAYS, site.toString());
        assertTrue(site.bytes() >= Humongous.ARRAYS * (long) Humongous.BYTES, site.toString());
        final Map<String, Object> doc = map(JsonParser.object(Json.health(r, 3, 1, "test")), "humongous");
        assertEquals(1, list(doc, "sites").size(), "--sites 1");
        assertEquals((long) h.sites().size(), doc.get("sitesFound"));
        assertTrue(Html.health(r, 3, 4).contains("allocateHumongous"), "the page lists the site");
    }

    /// G1 makes an object humongous only when it is larger than half a region: with 1 MiB regions and
    /// every allocation outside a TLAB, an array of exactly 512 KiB is not listed and one 8 bytes larger
    /// is. A window that starts after the region-size flag, written once at the chunk's start, still
    /// knows the region and lists the site.
    @Test
    void anObjectOfExactlyHalfARegionIsNotHumongousAndAWindowKnowsTheRegion() throws Exception {
        final Path file = dir.resolve("half-region.jfr");
        final Process p = new ProcessBuilder(ProcessHandle.current().info().command().orElseThrow(),
                "-Xmx128m", "-XX:+UseG1GC", "-XX:G1HeapRegionSize=1m", "-XX:-UseTLAB",
                "-XX:StartFlightRecording=filename=" + file + ",settings=default," + HealthReport.ENABLE_HUMONGOUS,
                "-Xlog:disable", "-Xlog:all=error:stderr", "-cp", System.getProperty("java.class.path"),
                HalfRegion.class.getName())
                .redirectErrorStream(true).redirectOutput(dir.resolve("half-region.log").toFile()).start();
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), "the JVM finished");
        assertEquals(0, p.exitValue(), () -> read(dir.resolve("half-region.log")));
        // The recorded sizes: exactly half a region, and over it.
        long halfBytes = 0;
        long overBytes = 0;
        long overFromNanos = Long.MAX_VALUE;
        for (final RecordedEvent e : RecordingFile.readAllEvents(file)) {
            if (e.getEventType().getName().equals("jdk.ObjectAllocationOutsideTLAB") && e.getStackTrace() != null) {
                final String method = e.getStackTrace().getFrames().getFirst().getMethod().getName();
                if (method.equals("allocateHalf")) {
                    halfBytes = e.getLong("allocationSize");
                } else if (method.equals("allocateOver")) {
                    overBytes = e.getLong("allocationSize");
                    overFromNanos = Math.min(overFromNanos, Events.startNanos(e));
                }
            }
        }
        assertEquals(1L << 19, halfBytes, "an array of exactly half a region");
        assertTrue(overBytes > 1L << 19, String.valueOf(overBytes));

        final HealthCollector health = new HealthCollector();
        final RecordingInfo info = JfrReader.read(file, health);
        assertEquals(List.of("allocateOver"), humongousMethods(health.report()));
        final HealthCollector windowed = new HealthCollector();
        JfrReader.read(file, new Window(Window.bound(Instant.ofEpochSecond(0, overFromNanos).toString()),
                Window.bound(Instant.ofEpochSecond(0, info.span().end()).toString())), windowed);
        assertEquals(1L << 20, windowed.report().humongous().regionBytes());
        assertEquals(List.of("allocateOver"), humongousMethods(windowed.report()));
    }

    /// The methods of the humongous sites of {@link HalfRegion}.
    private static List<String> humongousMethods(final HealthReport r) {
        return r.humongous().sites().stream().map(HealthReport.AllocationSite::site)
                .filter(s -> s.contains(HalfRegion.class.getSimpleName() + "."))
                .map(s -> s.substring(s.lastIndexOf('.') + 1)).toList();
    }

    /// A window that cuts a VM operation counts only its part inside: the operation's row in a window
    /// over the middle half of the longest operation is the recorded operations' overlap with it.
    @Test
    void aVmOperationCountsOnlyItsPartInsideTheWindow() throws Exception {
        RecordedEvent longest = null;
        final List<RecordedEvent> ops = new ArrayList<>();
        for (final RecordedEvent e : RecordingFile.readAllEvents(file)) {
            if (e.getEventType().getName().equals("jdk.ExecuteVMOperation")) {
                ops.add(e);
                if (longest == null || e.getDuration().compareTo(longest.getDuration()) > 0) {
                    longest = e;
                }
            }
        }
        assertNotNull(longest, "System.gc() runs a VM operation");
        final long durationNanos = longest.getDuration().toNanos();
        assertTrue(durationNanos >= 4, longest.toString());
        final long fromNanos = Events.startNanos(longest) + durationNanos / 4;
        final long toNanos = Events.startNanos(longest) + durationNanos * 3 / 4;
        final String name = longest.getString("operation");
        long insideNanos = 0;
        for (final RecordedEvent e : ops) {
            if (e.getString("operation").equals(name)) {
                insideNanos += overlapNanos(Events.startNanos(e), Events.endNanos(e), fromNanos, toNanos);
            }
        }
        final HealthCollector health = new HealthCollector();
        JfrReader.read(file, new Window(Window.bound(Instant.ofEpochSecond(0, fromNanos).toString()),
                Window.bound(Instant.ofEpochSecond(0, toNanos).toString())), health);
        final HealthReport.VmOperation row = health.report().vmOperations().byOperation().stream()
                .filter(o -> o.operation().equals(name)).findFirst()
                .orElseThrow(() -> new AssertionError(health.report().vmOperations().toString()));
        assertEquals(insideNanos, row.totalNanos(), row.toString());
        assertTrue(row.longestNanos() <= toNanos - fromNanos, row.toString());
    }

    /// With the summaries on and `jdk.GarbageCollection` off, the collections are unknown, and so
    /// is the heap after each: `null`, not an empty list.
    @Test
    void theHeapAfterEachCollectionIsNullWhenTheCollectionsWereNotRecorded() throws Exception {
        final Path off = JfrFixtures.record(dir, "summaries-only", r -> r.enable("jdk.GCHeapSummary"), System::gc);
        final HealthCollector health = new HealthCollector();
        JfrReader.read(off, health);
        assertTrue(RecordingFile.readAllEvents(off).stream()
                .anyMatch(e -> e.getEventType().getName().equals("jdk.GCHeapSummary")), "the summaries were taken");
        assertNull(health.report().heapAfterGc());
    }

    /// A window that ends inside a collection, before the summary taken after it: the collection is
    /// counted, and its row says the heap is unknown, at the collection's end.
    @Test
    void aCollectionWhoseSummaryTheWindowCutsHasARowWithoutAFigure() throws Exception {
        final List<RecordedEvent> events = RecordingFile.readAllEvents(file);
        final RecordedEvent first = events.stream()
                .filter(e -> e.getEventType().getName().equals("jdk.GarbageCollection"))
                .min(Comparator.comparingLong(Events::startNanos)).orElseThrow();
        final long id = first.getLong("gcId");
        final long summaryNanos = events.stream().filter(e -> e.getEventType().getName().equals("jdk.GCHeapSummary")
                && e.getLong("gcId") == id && e.getString("when").equals("After GC"))
                .mapToLong(Events::startNanos).findFirst().orElseThrow();
        assertTrue(summaryNanos > Events.startNanos(first), "the summary comes after the collection started");
        final HealthCollector health = new HealthCollector();
        JfrReader.read(file, new Window(Window.bound(Instant.ofEpochSecond(0, Events.startNanos(first)).toString()),
                Window.bound(Instant.ofEpochSecond(0, summaryNanos).toString())), health);
        final HealthReport r = health.report();
        assertNotNull(r.heapAfterGc(), "the summaries were recorded");
        final HealthReport.HeapAfterGc row = r.heapAfterGc().stream().filter(h -> h.gcId() == id).findFirst()
                .orElseThrow(() -> new AssertionError(r.heapAfterGc().toString()));
        assertEquals(Nulls.LONG_NULL, row.usedBytes());
        assertEquals(Events.endNanos(first), row.atNanos());
    }

    /// Two JVM runs joined in one file number their collections from the same ids: each collection
    /// takes the summary taken inside it, so the joined file's rows are each run's own.
    @Test
    void aJoinedFileMatchesEachCollectionToItsOwnRunsSummary() throws Exception {
        final Path joined = dir.resolve("collected-twice.jfr");
        final List<HealthReport.HeapAfterGc> expected = new ArrayList<>();
        for (final String run : List.of("collected-1", "collected-2")) {
            final Path part = dir.resolve(run + ".jfr");
            final Process p = new ProcessBuilder(ProcessHandle.current().info().command().orElseThrow(),
                    "-XX:StartFlightRecording=filename=" + part + ",settings=default", "-Xlog:disable",
                    "-Xlog:all=error:stderr", "-cp", System.getProperty("java.class.path"), Collect.class.getName())
                    .redirectErrorStream(true).redirectOutput(dir.resolve(run + ".log").toFile()).start();
            assertTrue(p.waitFor(60, TimeUnit.SECONDS), "the JVM finished");
            assertEquals(0, p.exitValue(), () -> read(dir.resolve(run + ".log")));
            final HealthCollector alone = new HealthCollector();
            JfrReader.read(part, alone);
            assertFalse(alone.report().heapAfterGc().isEmpty(), run);
            expected.addAll(alone.report().heapAfterGc());
            Files.write(joined, Files.readAllBytes(part), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
        final HealthCollector health = new HealthCollector();
        JfrReader.read(joined, health);
        assertEquals(expected, health.report().heapAfterGc());
    }

    /// The site row of `cls` in the fixture recording read under `key`.
    static SiteRow leafSite(final SiteKey key, final String cls) throws Exception {
        final HealthCollector health = new HealthCollector(key);
        JfrReader.read(file, health);
        final HealthReport.Throwables t = health.report().throwables();
        assertEquals(HealthReport.siteRule(key), t.siteRule());
        final List<SiteRow> rows = t.bySite().stream().filter(s -> s.className().equals(cls)).toList();
        assertEquals(1, rows.size(), rows.toString());
        return rows.getFirst();
    }

    /**
     * The JDK's running total counts an Error twice too; corrected, it is exactly the number
     * of throwables whose event falls between the first and last reading.
     */
    @Test
    void theCountCreatedIsExactOnceErrorsAreCountedOnce() throws Exception {
        long first = Long.MAX_VALUE;
        long last = Long.MIN_VALUE;
        final List<RecordedEvent> events = RecordingFile.readAllEvents(file);
        for (final RecordedEvent e : events) {
            if (e.getEventType().getName().equals("jdk.ExceptionStatistics")) {
                final long t = e.getStartTime().getEpochSecond() * 1_000_000_000L + e.getStartTime().getNano();
                first = Math.min(first, t);
                last = Math.max(last, t);
            }
        }
        long inside = 0;
        for (final RecordedEvent e : events) {
            final long t = e.getStartTime().getEpochSecond() * 1_000_000_000L + e.getStartTime().getNano();
            if (e.getEventType().getName().equals("jdk.JavaExceptionThrow") && t > first && t <= last
                    && !e.getStackTrace().getFrames().getFirst().getMethod().getType().getName()
                            .equals("java.lang.Error")) {
                inside++;
            }
        }
        assertTrue(inside >= THROWN + ERRORS + 1, String.valueOf(inside));
        assertEquals(inside, report.throwables().created());
    }

    /**
     * A JVM whose live set fills its heap, in a process of its own: G1 fails to evacuate,
     * then collects the whole heap. The collections that failed are counted once each,
     * however many events one of them reported, and ranked above the full collections.
     */
    @Test
    void aHeapWithNoRoomLeftIsAFailedEvacuationBeforeAFullCollection() throws Exception {
        final Path file = dir.resolve("squeeze.jfr");
        final Process p = new ProcessBuilder(ProcessHandle.current().info().command().orElseThrow(),
                "-Xms48m", "-Xmx48m", "-XX:+UseG1GC", "-XX:StartFlightRecording=filename=" + file + ",settings=default",
                "-Xlog:disable", "-Xlog:all=error:stderr", "-cp", System.getProperty("java.class.path"),
                Squeeze.class.getName(), "1500").redirectErrorStream(true)
                .redirectOutput(dir.resolve("squeeze.log").toFile())
                .start();
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), "the squeezed JVM finished");
        assertEquals(0, p.exitValue(), () -> read(dir.resolve("squeeze.log")));

        final HealthCollector health = new HealthCollector();
        JfrReader.read(file, health);
        final HealthReport squeezed = health.report();
        final Finding failed = squeezed.findings().stream().filter(f -> f.kind() == Finding.Kind.EVACUATION_FAILED)
                .findFirst().orElseThrow(() -> new AssertionError(squeezed.findings().toString()));
        final Set<Long> gcIds = new HashSet<>();
        for (final RecordedEvent e : RecordingFile.readAllEvents(file)) {
            if (e.getEventType().getName().equals("jdk.EvacuationFailed")) {
                gcIds.add(e.getLong("gcId"));
            }
        }
        assertEquals(gcIds.size(), failed.count());
        assertTrue(failed.text().contains(" failed to evacuate, from +"), failed.text());
        assertEquals(Finding.Kind.EVACUATION_FAILED, squeezed.findings().getFirst().kind());
        assertTrue(squeezed.findings().stream().anyMatch(f -> f.kind() == Finding.Kind.FULL_GC));
        // G1's concurrent cycles carry the cause of the pause that started them and are not counted twice.
        final HealthReport.Gc gc = squeezed.gc();
        assertTrue(gc.collections().getOrDefault(HealthReport.CONCURRENT_CYCLE, 0L) > 0, gc.collections().toString());
        assertEquals(gc.count() - gc.collections().get(HealthReport.CONCURRENT_CYCLE),
                gc.causes().values().stream().mapToLong(Long::longValue).sum());
    }

    /// A pause is over its target as a whole: a 100 µs window inside a phase pause longer than a
    /// 1 ms target counts the collection over it and quotes that pause whole, never the part of it
    /// inside the window.
    @Test
    void aPauseOverTheTargetIsComparedAndQuotedWholeInAWindow() throws Exception {
        final Path file = dir.resolve("target.jfr");
        final Process p = new ProcessBuilder(ProcessHandle.current().info().command().orElseThrow(),
                "-Xms48m", "-Xmx48m", "-XX:+UseG1GC", "-XX:MaxGCPauseMillis=1",
                "-XX:StartFlightRecording=filename=" + file + ",settings=default", "-Xlog:disable",
                "-Xlog:all=error:stderr", "-cp", System.getProperty("java.class.path"), Squeeze.class.getName(), "1500")
                .redirectErrorStream(true).redirectOutput(dir.resolve("target.log").toFile()).start();
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), "the JVM finished");
        assertEquals(0, p.exitValue(), () -> read(dir.resolve("target.log")));

        final long targetNanos = 1_000_000L;
        final List<RecordedEvent> events = RecordingFile.readAllEvents(file);
        final RecordedEvent phase = events.stream()
                .filter(e -> e.getEventType().getName().equals("jdk.GCPhasePause")
                        && e.getDuration().toNanos() > 2 * targetNanos)
                .findFirst().orElseThrow(() -> new AssertionError("no phase pause over 2 ms"));
        final long fromNanos = Events.startNanos(phase) + phase.getDuration().toNanos() / 2;
        final long toNanos = fromNanos + 100_000L;
        // The phase pauses that reach into the window, each whole.
        long expectedNanos = 0;
        for (final RecordedEvent e : events) {
            final long startNanos = Events.startNanos(e);
            if (e.getEventType().getName().equals("jdk.GCPhasePause") && startNanos < toNanos
                    && startNanos + e.getDuration().toNanos() > fromNanos) {
                expectedNanos = Math.max(expectedNanos, e.getDuration().toNanos());
            }
        }
        assertTrue(expectedNanos > targetNanos, "a phase pause over the target holds the window");

        final HealthCollector health = new HealthCollector();
        JfrReader.read(file, new Window(Window.bound(Instant.ofEpochSecond(0, fromNanos).toString()),
                Window.bound(Instant.ofEpochSecond(0, toNanos).toString())), health);
        final HealthReport r = health.report();
        final Finding over = r.findings().stream().filter(f -> f.kind() == Finding.Kind.PAUSE_OVER_TARGET)
                .findFirst().orElseThrow(() -> new AssertionError(r.findings().toString()));
        assertTrue(over.text().contains("the longest " + Durations.format(expectedNanos)), over.text());
        assertTrue(r.gc().longestPauseNanos() <= 100_000L, r.gc().toString());
    }

    /**
     * A JVM run with native memory tracking, in a process of its own, with one thread burning
     * CPU: NMT's committed memory is read by category with the total first, and the burning
     * thread's CPU comes from its own readings.
     */
    @Test
    void nativeMemoryAndThreadCpuAreReadFromAJvmThatRecordsThem() throws Exception {
        final Path file = dir.resolve("nmt.jfr");
        final Process p = new ProcessBuilder(ProcessHandle.current().info().command().orElseThrow(),
                "-XX:NativeMemoryTracking=summary", "-XX:StartFlightRecording=filename=" + file + ",settings=default,"
                + "jdk.NativeMemoryUsage#period=100ms,jdk.NativeMemoryUsageTotal#period=100ms,"
                + "jdk.ThreadCPULoad#period=100ms", "-Xlog:disable", "-Xlog:all=error:stderr",
                "-cp", System.getProperty("java.class.path"), Burn.class.getName(), "1500")
                .redirectErrorStream(true).redirectOutput(dir.resolve("nmt.log").toFile()).start();
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), "the JVM finished");
        assertEquals(0, p.exitValue(), () -> read(dir.resolve("nmt.log")));

        final HealthCollector health = new HealthCollector();
        JfrReader.read(file, health);
        final HealthReport r = health.report();
        final List<Series> nmt = r.nativeMemory();
        assertEquals("Total", nmt.getFirst().name(), nmt.toString());
        assertTrue(nmt.stream().anyMatch(s -> s.name().equals("Java Heap")), nmt.toString());
        for (int i = 0; i < nmt.size(); i++) {
            assertEquals(Series.Unit.BYTES, nmt.get(i).unit());
            if (i > 1) {
                assertTrue(nmt.get(i - 1).end() >= nmt.get(i).end(), "largest at the end first: " + nmt);
            }
        }
        assertTrue(nmt.getFirst().end() > 0);
        final ThreadCpu.Result cpu = r.threadCpu();
        assertTrue(cpu.isKnown());
        final double burner = cpu.byThread().entrySet().stream().filter(e -> e.getKey().name().equals(Burn.THREAD))
                .mapToDouble(Map.Entry::getValue).findFirst().orElseThrow(() -> new AssertionError(cpu.byThread()));
        // One thread of the machine's, busy for most of the window, and nothing above the whole machine.
        assertTrue(burner > 0 && burner <= 1, String.valueOf(burner));
        assertTrue(cpu.share() >= burner && cpu.share() <= 1, cpu.toString());
        assertTrue(r.threadCpuLine().startsWith("Java threads used "), r.threadCpuLine());
        final Map<String, Object> doc = JsonParser.object(Json.health(r, 3, 4, "test"));
        assertEquals(4, list(doc, "nativeMemory").size(), "the total and --top categories");
        assertEquals((long) nmt.size() - 1, doc.get("nativeMemoryCategories"));
        assertEquals(cpu.share(), (double) map(doc, "threadCpu").get("share"), 1e-9);
        assertTrue(Html.health(r, 3, 4).contains("Native memory ("), "the page has the section");
    }

    /// A JVM stopped (SIGSTOP) for 1.5 s while a thread sleeps 50 ms at a time: that sleep wakes
    /// more than a second past its timeout, the finding counts it and names the thread, and a
    /// sleep that woke on time is not counted. No SIGSTOP on Windows.
    @Test
    void aTimedSleepThatWokeLongAfterItsTimeoutIsAFinding() throws Exception {
        assumeFalse(System.getProperty("os.name").startsWith("Windows"), "no SIGSTOP");
        final Path file = dir.resolve("late.jfr");
        final Process p = new ProcessBuilder(ProcessHandle.current().info().command().orElseThrow(),
                "-XX:StartFlightRecording=filename=" + file + ",settings=default", "-Xlog:disable",
                "-Xlog:all=error:stderr", "-cp", System.getProperty("java.class.path"), Sleeper.class.getName())
                .redirectError(dir.resolve("late.log").toFile()).start();
        try {
            final BufferedReader out = new BufferedReader(new InputStreamReader(p.getInputStream(),
                    StandardCharsets.UTF_8));
            assertEquals(Sleeper.READY, out.readLine(), () -> read(dir.resolve("late.log")));
            signal("-STOP", p.pid());
            try {
                Thread.sleep(1_500);
            } finally {
                signal("-CONT", p.pid());
            }
            p.getOutputStream().close();
            assertTrue(p.waitFor(60, TimeUnit.SECONDS), "the sleeping JVM finished");
        } finally {
            p.destroy();
        }
        assertEquals(0, p.exitValue(), () -> read(dir.resolve("late.log")));

        final HealthCollector health = new HealthCollector();
        JfrReader.read(file, health);
        final Finding late = health.report().findings().stream().filter(f -> f.kind() == Finding.Kind.LATE_WAKEUP)
                .findFirst().orElseThrow(() -> new AssertionError(health.report().findings().toString()));
        // The sleeper's one sleep straddles the stop; a timed park of the JVM's own can too.
        long expected = 0;
        boolean sleeperLate = false;
        for (final RecordedEvent e : RecordingFile.readAllEvents(file)) {
            final String type = e.getEventType().getName();
            final long asked = type.equals("jdk.ThreadSleep") ? e.getDuration("time").toNanos()
                    : type.equals("jdk.ThreadPark") ? e.getLong("timeout") : 0;
            if (asked > 0 && e.getDuration().toNanos() - asked >= HealthCollector.LATE_WAKEUP_NANOS) {
                expected++;
                sleeperLate |= Sleeper.THREAD.equals(e.getThread().getJavaName());
            }
        }
        assertTrue(sleeperLate, "the stop made the sleeper late");
        assertEquals(expected, late.count(), late.text());
        assertTrue(late.text().contains(" woke 1.00 s or more after the timeout ("), late.text());
    }

    /// A sleep asked to last forever (`Thread.sleep(Long.MAX_VALUE)`, recorded as `ChronoUnit.FOREVER`)
    /// and interrupted is read like any other: no event is dropped, and it is not a late wake-up.
    @Test
    void aSleepForeverThatWasInterruptedIsNeitherDroppedNorLate() throws Exception {
        final Path forever = JfrFixtures.record(dir, "forever", r -> r.enable("jdk.ThreadSleep").withThreshold(
                Duration.ZERO), () -> {
            final Thread sleeper = Thread.ofPlatform().name("forever-sleeper").start(() -> {
                try {
                    Thread.sleep(Long.MAX_VALUE);
                } catch (final InterruptedException _) {
                    // Asked to stop.
                }
            });
            JfrFixtures.sleep(100);
            sleeper.interrupt();
            sleeper.join(10_000);
        });
        final HealthCollector health = new HealthCollector();
        final RecordingInfo info = JfrReader.read(forever, health);
        assertTrue(info.warnings().isEmpty(), info.warnings().toString());
        assertTrue(health.report().findings().stream().noneMatch(f -> f.kind() == Finding.Kind.LATE_WAKEUP),
                health.report().findings().toString());
    }

    private static void signal(final String signal, final long pid) throws Exception {
        final Process kill = new ProcessBuilder("kill", signal, Long.toString(pid)).inheritIO().start();
        assertTrue(kill.waitFor(10, TimeUnit.SECONDS));
        assertEquals(0, kill.exitValue(), "kill " + signal);
    }

    /** Sleeps 50 ms at a time on one named thread until its standard input closes. */
    static final class Sleeper {
        static final String THREAD = "sleeper";
        static final String READY = "sleeping";

        public static void main(final String[] args) throws Exception {
            final Thread t = new Thread(() -> {
                try {
                    while (true) {
                        Thread.sleep(50);
                    }
                } catch (final InterruptedException _) {
                    // Asked to stop.
                }
            }, THREAD);
            t.start();
            System.out.print(READY + "\n");
            System.out.flush();
            while (System.in.read() >= 0) {
                // Run until the parent closes the pipe.
            }
            t.interrupt();
            t.join(10_000);
        }
    }

    /** Burns CPU on one named thread for as many milliseconds as it is told. */
    static final class Burn {
        static final String THREAD = "burner";

        public static void main(final String[] args) throws InterruptedException {
            final long millis = Long.parseLong(args[0]);
            final Thread t = new Thread(() -> JfrFixtures.burn(millis), THREAD);
            t.start();
            t.join();
        }
    }

    /** Keeps about 40 MB alive in a 48 MB heap and churns it, for as many milliseconds as it is told. */
    static final class Squeeze {
        public static void main(final String[] args) {
            final long end = System.nanoTime() + Long.parseLong(args[0]) * 1_000_000L;
            final List<byte[]> live = new ArrayList<>();
            final Random random = new Random(1);
            while (System.nanoTime() < end) {
                final byte[] b = new byte[1024 + random.nextInt(4096)];
                if (live.size() < 13_000) {
                    live.add(b);
                } else {
                    live.set(random.nextInt(live.size()), b);
                }
            }
        }
    }

    /** Makes one exception class at one site, through one caller, from two methods further out. */
    static final class Parted {
        static final class PartedException extends RuntimeException {
            private static final long serialVersionUID = 1L;
        }

        static RuntimeException viaFirst() {
            return relay();
        }

        static RuntimeException viaSecond() {
            return relay();
        }

        static RuntimeException relay() {
            return make();
        }

        static RuntimeException make() {
            return new PartedException();
        }
    }

    /** Allocates {@link #ARRAYS} arrays of {@link #BYTES}, each two G1 regions of 1 MiB, in one method. */
    static final class Humongous {
        static final int ARRAYS = 20;
        static final int BYTES = 2 << 20;
        static volatile byte[] kept;

        public static void main(final String[] args) {
            for (int i = 0; i < ARRAYS; i++) {
                allocateHumongous();
            }
        }

        static void allocateHumongous() {
            kept = new byte[BYTES];
        }
    }

    /// Allocates arrays of exactly half a 1 MiB region (with a 16-byte array header) and 8 bytes more.
    static final class HalfRegion {
        static volatile byte[] kept;

        public static void main(final String[] args) {
            for (int i = 0; i < 4; i++) {
                allocateHalf();
                allocateOver();
            }
        }

        static void allocateHalf() {
            kept = new byte[(1 << 19) - 16];
        }

        static void allocateOver() {
            kept = new byte[(1 << 19) - 8];
        }
    }

    /// Collects twice, each with a summary of the heap after it.
    static final class Collect {
        public static void main(final String[] args) {
            System.gc();
            System.gc();
        }
    }

    static String read(final Path file) {
        try {
            return Files.readString(file);
        } catch (final IOException e) {
            return e.toString();
        }
    }

    @Test
    void theJsonDocumentCarriesTheReportInUnitsAProgramCanUse() {
        final Map<String, Object> doc = JsonParser.object(Json.health(report, 1, 4, "test"));
        assertEquals("health", doc.get("command"));
        final List<Object> findings = list(doc, "findings");
        assertEquals(report.findings().size(), findings.size());
        for (int i = 0; i < findings.size(); i++) {
            final Map<String, Object> f = object(findings.get(i));
            final Finding expected = report.findings().get(i);
            assertEquals(expected.kind().name(), f.get("kind"));
            assertEquals(expected.count(), f.get("count"));
            if (expected.firstNanos() == Nulls.LONG_NULL) {
                // A finding about the whole window (GC time over the goal, on a slow machine) has no time.
                assertNull(f.get("first"), f.toString());
                assertNull(f.get("firstOffsetNanos"), f.toString());
                assertNull(f.get("lastOffsetNanos"), f.toString());
            } else {
                assertEquals(expected.firstNanos() - report.info().startNanos(), f.get("firstOffsetNanos"));
                assertEquals(expected.lastNanos() - report.info().startNanos(), f.get("lastOffsetNanos"));
                assertTrue(((String) f.get("first")).endsWith("Z"), f.toString());
            }
        }
        final Map<String, Object> gc = map(doc, "gc");
        assertEquals(report.gc().count(), gc.get("collections"));
        assertEquals(2L, map(gc, "byCause").get("System.gc()"));
        assertEquals(List.copyOf(report.gc().collections().keySet()), List.copyOf(map(gc, "byCollector").keySet()));
        assertEquals(report.trends().size(), list(doc, "trends").size());
        final Map<String, Object> t = map(doc, "throwables");
        assertEquals(report.throwables().created(), t.get("created"));
        assertEquals((long) report.throwables().byClass().size(), t.get("classesFound"));
        assertEquals(1, list(t, "byClass").size(), "--top 1");
        final Map<String, Object> firstClass = object(list(t, "byClass").getFirst());
        final ClassRow top = report.throwables().byClass().getFirst();
        assertEquals(top.firstNanos() - report.info().startNanos(), firstClass.get("firstOffsetNanos"));
        assertEquals(top.lastNanos() - report.info().startNanos(), firstClass.get("lastOffsetNanos"));
        assertTrue(((String) firstClass.get("last")).endsWith("Z"), firstClass.toString());
        assertEquals(1, list(t, "bySite").size(), "--top 1");
        assertEquals((long) ERRORS, map(t, "errors").get("java.lang.AssertionError"));
        assertTrue(Html.health(report, 3, 4).contains("caused by System.gc()"));
    }

    /** A recording without one of the events health reads: every number is unknown, not zero. */
    @Test
    void aRecordingWithNothingToReadSaysSoRatherThanZero() throws Exception {
        final Path file = JfrFixtures.record(dir, "empty", r -> {
        }, () -> JfrFixtures.sleep(20));
        final HealthCollector health = new HealthCollector();
        JfrReader.read(file, health);
        final HealthReport empty = health.report();
        assertTrue(empty.findings().isEmpty());
        assertTrue(empty.trends().isEmpty());
        assertEquals("", empty.gc().causesNote());
        final Map<String, Object> doc = JsonParser.object(Json.health(empty, 5, 4, "test"));
        final Map<String, Object> gc = map(doc, "gc");
        assertNull(gc.get("collections"));
        assertNull(gc.get("pauseNanos"));
        assertNull(gc.get("oldCycles"));
        assertNull(gc.get("gcTimeRatio"));
        assertNull(gc.get("maxHeapBytes"));
        assertNull(doc.get("threadsStarted"));
        final Map<String, Object> t = map(doc, "throwables");
        assertNull(t.get("created"));
        assertNull(t.get("createdNanos"));
        assertNull(t.get("perSecond"));
        assertNull(t.get("events"));
        assertNull(t.get("classesFound"));
        final String html = Html.health(empty, 5, 4);
        assertTrue(html.contains(HealthReport.NO_TRENDS), html);
        assertTrue(html.contains("jdk.ExceptionStatistics was not recorded twice"), html);
    }

    @SuppressWarnings("unchecked") // the test knows the document's shape
    static Map<String, Object> object(final Object o) {
        return (Map<String, Object>) o;
    }

    static Map<String, Object> map(final Map<String, Object> doc, final String name) {
        return object(doc.get(name));
    }

    @SuppressWarnings("unchecked") // the test knows the document's shape
    static List<Object> list(final Map<String, Object> doc, final String name) {
        return (List<Object>) doc.get(name);
    }

    @Test
    void aReportIsOnlyThereAfterARecordingWasRead() {
        assertThrows(IllegalStateException.class, () -> new HealthCollector().report());
    }

    @Test
    void aSeriesFormatsInItsOwnUnitAndADashForNothing() {
        final Series bytes = new Series("b", Series.Unit.BYTES, 1, 0, 0, 0, 0, 0, Double.NaN, Double.NaN);
        assertEquals("—", bytes.format(Double.NaN));
        assertEquals("2.00 KB", bytes.format(2000));
        assertEquals("12", new Series("c", Series.Unit.COUNT, 1, 0, 0, 0, 0, 0, 0, 0).format(12));
        assertEquals("12.5%", new Series("f", Series.Unit.FRACTION, 1, 0, 0, 0, 0, 0, 0, 0).format(0.125));
        final HealthReport.Throwables none = new HealthReport.Throwables(Nulls.LONG_NULL, 0, 0, null, List.of(),
                List.of(), Map.of(), HealthReport.SITE_RULE);
        assertTrue(Double.isNaN(none.rate()));
        assertFalse(none.errors().containsKey("x"));
    }

    static Finding finding(final Finding.Kind kind) {
        return report.findings().stream().filter(f -> f.kind() == kind).findFirst()
                .orElseThrow(() -> new AssertionError(kind + " not in " + report.findings()));
    }

    /// A collection's pauses come as one figure: a whole file is placed over its span, by the same
    /// rule as a window; a window counts the
    /// part of the collection's own `jdk.GCPhasePause`s inside it, none inside being zero, so a
    /// 1 ms window inside an 8.78 ms pause is not 878 % paused and one between a concurrent
    /// cycle's pauses is not paused at all; a collection made while the phases were not recorded
    /// counts at most its overlap with the window, whatever a later chunk's setting says.
    @Test
    void aWindowCountsOnlyThePausesInsideIt() {
        final long ms = 1_000_000L;
        // Young [1, 10) id 1; young [20, 21) id 2; concurrent cycle [30, 60) id 3, paused twice;
        // young [45, 46) id 4 during the cycle.
        final LongList pauses = longs(ms, 10 * ms, 8_780_000L, 8_780_000L, 1,
                20 * ms, 21 * ms, ms / 2, ms / 2, 2,
                30 * ms, 60 * ms, 2 * ms, ms, 3,
                45 * ms, 46 * ms, 800_000L, 800_000L, 4);
        final LongList phases = longs(1_100_000L, 9_880_000L, 1, 20 * ms, 20 * ms + ms / 2, 2,
                31 * ms, 32 * ms, 3, 50 * ms, 51 * ms, 3, 45_100_000L, 45_900_000L, 4);
        final LongPredicate always = _ -> true;
        final LongPredicate never = _ -> false;
        assertEquals(12_080_000L, HealthCollector.pausedIn(pauses, phases, null, always, false));
        assertEquals(8_780_000L, HealthCollector.pausedIn(pauses, phases, null, never, true));
        // Window edges: the part of the pause inside.
        final Interval inside = new Interval(4 * ms, 5 * ms);
        assertEquals(ms, HealthCollector.pausedIn(pauses, phases, inside, always, false));
        assertEquals(ms, HealthCollector.pausedIn(pauses, phases, inside, always, true));
        assertEquals(0L, HealthCollector.pausedIn(pauses, phases, new Interval(11 * ms, 19 * ms), always, false));
        // Between a concurrent cycle's pauses: not paused with the phases, the overlap without.
        final Interval between = new Interval(40 * ms, 41 * ms);
        assertEquals(0L, HealthCollector.pausedIn(pauses, phases, between, always, false));
        assertEquals(ms, HealthCollector.pausedIn(pauses, phases, between, never, false));
        // A young collection inside the cycle counts its own phases, not the cycle's as well.
        assertEquals(800_000L, HealthCollector.pausedIn(pauses, phases, new Interval(45 * ms, 46 * ms), always,
                false));
        // The phases were enabled from 20 ms on: the first collection has none recorded, and
        // counts its overlap (6 ms of [4, 21)), the second its phase.
        final LongList laterPhases = longs(20 * ms, 20 * ms + ms / 2, 2);
        assertEquals(6 * ms + ms / 2, HealthCollector.pausedIn(pauses, laterPhases, new Interval(4 * ms, 21 * ms),
                t -> t >= 20 * ms, false));
        assertEquals(ms / 2, HealthCollector.pausedIn(pauses, laterPhases, new Interval(4 * ms, 21 * ms),
                always, false));
        // Phases in the window show themselves recorded, though the file carries no setting.
        assertEquals(ms, HealthCollector.pausedIn(pauses, phases, inside, never, false));
        // A file joined from two JVMs numbers both JVMs' collections from the same ids: a phase
        // pause is its collection's only when it also starts within it.
        final LongList joined = longs(ms, 10 * ms, 4 * ms, 4 * ms, 1, 100 * ms, 110 * ms, 4 * ms, 4 * ms, 1);
        final LongList joinedPhases = longs(2 * ms, 6 * ms, 1);
        assertEquals(4 * ms, HealthCollector.pausedIn(joined, joinedPhases, new Interval(0, 200 * ms), always, false));
        assertEquals(8 * ms, HealthCollector.pausedIn(joined, joinedPhases, new Interval(0, 200 * ms), t -> t < 50 * ms,
                false));
        // The phase is the second collection's, though the first has its id: with the phases not
        // recorded before 50 ms, the first counts its overlap and the second its phase.
        final LongList laterJoinedPhases = longs(102 * ms, 106 * ms, 1);
        assertEquals(8 * ms, HealthCollector.pausedIn(joined, laterJoinedPhases, new Interval(0, 200 * ms),
                t -> t >= 50 * ms, false));
        // A collection with no GC id takes no phase pause, and none without an id is anyone's.
        final LongList noId = longs(ms, 10 * ms, 4 * ms, 4 * ms, Nulls.LONG_NULL);
        assertEquals(4 * ms, HealthCollector.pausedIn(noId, longs(2 * ms, 6 * ms, Nulls.LONG_NULL),
                new Interval(0, 20 * ms), always, false));
    }

    /// The pause-target finding under a window counts only pauses that reach into it, whole: a
    /// collection's own phase pause there, nothing for a collection whose phases were recorded and
    /// none is there, and the collection's longest for one recorded without phases.
    @Test
    void aPauseOverTheTargetCountsInAWindowOnlyWhenItReachesIntoIt() {
        final long ms = 1_000_000L;
        // A concurrent cycle [30, 60) paused at [31, 33) and [50, 53); a young collection [45, 46).
        final LongList pauses = longs(30 * ms, 60 * ms, 5 * ms, 3 * ms, 3, 45 * ms, 46 * ms, ms / 2, ms / 2, 4);
        final LongList phases = longs(31 * ms, 33 * ms, 3, 50 * ms, 53 * ms, 3, 45 * ms, 45 * ms + ms / 2, 4);
        final LongPredicate always = _ -> true;
        final Interval between = new Interval(40 * ms, 41 * ms);
        assertEquals(0, HealthCollector.overTarget(pauses, HealthCollector.phaseShares(pauses, phases, between),
                always, ms).size());
        assertEquals(List.of(3 * ms, 30 * ms), toList(HealthCollector.overTarget(pauses,
                HealthCollector.phaseShares(pauses, phases, between), _ -> false, ms)));
        // A window inside the second pause: that pause, whole, at its own start.
        final Interval inPause = new Interval(51 * ms, 51 * ms + 100_000L);
        assertEquals(List.of(3 * ms, 50 * ms), toList(HealthCollector.overTarget(pauses,
                HealthCollector.phaseShares(pauses, phases, inPause), always, ms)));
        assertEquals(List.of(2 * ms, 31 * ms), toList(HealthCollector.overTarget(pauses,
                HealthCollector.phaseShares(pauses, phases, new Interval(32 * ms, 34 * ms)), always, ms)));
        // A whole file: each collection's longest.
        assertEquals(List.of(3 * ms, 30 * ms), toList(HealthCollector.overTarget(pauses, null, always, ms)));
    }

    /// Phase pauses tell a collection's pause time only when every one was written: enabled at the
    /// collection's start, with no threshold then to drop the short ones; both can change between chunks.
    @Test
    void phasesCountOnlyWhenEnabledThenWithNoThreshold() {
        final Map<String, List<RecordingInfo.Setting>> history = Map.of("jdk.GCPhasePause", List.of(
                new RecordingInfo.Setting(100, "enabled", "true"), new RecordingInfo.Setting(100, "threshold", "5 ms"),
                new RecordingInfo.Setting(300, "threshold", "0 ns")));
        final RecordingInfo info = new RecordingInfo(Path.of("a.jfr"), new Interval(0, 400), 2, Map.of(),
                Map.of("jdk.GCPhasePause", Map.of("enabled", "true", "threshold", "0 ns")), Set.of(), List.of(),
                new Interval(0, 400), history);
        final LongPredicate timed = HealthCollector.phaseTimed(info);
        assertFalse(timed.test(50));
        // The file's last threshold is 0, but the one in force at 150 dropped pauses under 5 ms.
        assertFalse(timed.test(150));
        assertTrue(timed.test(350));
    }

    /// A real recording whose first chunk was made with `jdk.GCPhasePause` off and the next with it
    /// on: a window over the first chunk's collection counts the collection's own figure, bounded
    /// by the window, and one over the second chunk's collection counts its phase pauses.
    @Test
    void aWindowReadsWhetherPhasesWereRecordedFromTheChunkItIsIn() throws Exception {
        final Path file = dir.resolve("phases-later.jfr");
        try (final Recording r = new Recording()) {
            r.enable("jdk.ActiveSetting");
            r.enable("jdk.GarbageCollection");
            r.enable("jdk.GCConfiguration");
            r.start();
            System.gc();
            r.dump(dir.resolve("phases-later-1.jfr"));
            r.enable("jdk.GCPhasePause").withThreshold(Duration.ZERO);
            System.gc();
            r.dump(dir.resolve("phases-later-2.jfr"));
            r.stop();
            r.dump(file);
        }
        final List<RecordedEvent> events = RecordingFile.readAllEvents(file);
        final List<RecordedEvent> gcs = events.stream()
                .filter(e -> e.getEventType().getName().equals("jdk.GarbageCollection")).toList();
        final Set<Long> phased = new HashSet<>();
        long firstPhaseNanos = Long.MAX_VALUE;
        for (final RecordedEvent e : events) {
            if (e.getEventType().getName().equals("jdk.GCPhasePause")) {
                phased.add(e.getLong("gcId"));
                firstPhaseNanos = Math.min(firstPhaseNanos, Events.startNanos(e));
            }
        }
        final long phasesFromNanos = firstPhaseNanos;
        final RecordedEvent without = gcs.stream().filter(e -> Events.startNanos(e) < phasesFromNanos)
                .reduce((a, b) -> b).orElseThrow(() -> new AssertionError("no collection before the phases " + gcs));
        final RecordedEvent with = gcs.stream().filter(e -> phased.contains(e.getLong("gcId"))).findFirst()
                .orElseThrow(() -> new AssertionError("no collection with phases " + gcs));
        assertFalse(phased.contains(without.getLong("gcId")));

        // Another collection can reach into either window (a full collection inside a concurrent
        // cycle): each window holds every collection's part inside it.
        assertEquals(insideWindowOf(without, gcs, events, phased), pausedOver(file, without));
        assertEquals(insideWindowOf(with, gcs, events, phased), pausedOver(file, with));
    }

    /// The pauses inside `[collection.start, collection.end + 1)` from the recorded events, summed
    /// over every collection: a collection with phase pauses counts their parts inside, one without
    /// counts its `sumOfPauses` up to its overlap with the window.
    private static long insideWindowOf(final RecordedEvent collection, final List<RecordedEvent> gcs,
            final List<RecordedEvent> events, final Set<Long> phased) {
        final long fromNanos = Events.startNanos(collection);
        final long toNanos = Events.endNanos(collection) + 1;
        long totalNanos = 0;
        for (final RecordedEvent gc : gcs) {
            final long id = gc.getLong("gcId");
            if (phased.contains(id)) {
                for (final RecordedEvent e : events) {
                    if (e.getEventType().getName().equals("jdk.GCPhasePause") && e.getLong("gcId") == id) {
                        totalNanos += overlapNanos(Events.startNanos(e), Events.endNanos(e), fromNanos, toNanos);
                    }
                }
            } else {
                totalNanos += Math.min(gc.getDuration("sumOfPauses").toNanos(),
                        overlapNanos(Events.startNanos(gc), Events.endNanos(gc), fromNanos, toNanos));
            }
        }
        return totalNanos;
    }

    private static long overlapNanos(final long startNanos, final long endNanos, final long fromNanos,
            final long toNanos) {
        return Math.max(0, Math.min(endNanos, toNanos) - Math.max(startNanos, fromNanos));
    }

    /// A full collection inside the concurrent cycle that encloses it, no phases recorded: the
    /// cycle's window counts its own 10,135,042 ns and the full collection's 1,467,375 ns, and the
    /// full collection's window holds no more than its own length, since two pauses never overlap.
    @Test
    void aFullCollectionInsideAnEnclosingCycleAddsToTheCyclesWindow() {
        final long startNanos = 20_000_000L;
        final long endNanos = 32_000_000L;
        // Full collection [29, 30.467375) ms, id 10, then the enclosing cycle [20, 32) ms, id 11, in file order.
        final LongList pauses = longs(29_000_000L, 30_467_375L, 1_467_375L, 1_467_375L, 10,
                startNanos, endNanos, 10_135_042L, 10_135_042L, 11);
        final LongPredicate never = _ -> false;
        assertEquals(11_602_417L, HealthCollector.pausedIn(pauses, new LongList(1),
                new Interval(startNanos, endNanos + 1), never, false));
        // The window ends 1 ns after the full collection, inside the cycle. Each estimate alone fits the
        // window, their sum does not; pauses never overlap, so the window holds at most its own length.
        assertEquals(1_467_376L, HealthCollector.pausedIn(pauses, new LongList(1),
                new Interval(29_000_000L, 30_467_376L), never, false));
        // The cycle first in the file: it takes [20, 30.135042) ms, and the full collection only
        // the 332,333 ns of its span the cycle leaves free.
        final LongList cycleFirst = longs(startNanos, endNanos, 10_135_042L, 10_135_042L, 11,
                29_000_000L, 30_467_375L, 1_467_375L, 1_467_375L, 10);
        assertEquals(10_467_375L, HealthCollector.pausedIn(cycleFirst, new LongList(1),
                new Interval(startNanos, endNanos + 1), never, false));
    }

    /// A file joined from two JVMs that ran at the same time: their phase pauses overlap, and each
    /// counts whole, since each JVM was paused for its own; an estimate takes only the time neither
    /// pause holds. A bucket can then hold more than its length.
    @Test
    void twoJvmsPhasePausesAtTheSameTimeAreSummed() {
        final long ms = 1_000_000L;
        // JVM a: [0, 10) ms, id 1, paused [2, 6) ms; JVM b: [1, 12) ms, id 2, paused [4, 8) ms;
        // [0, 10) ms paused 5 ms, no GC id: [0, 2) and [8, 10) ms are free.
        final LongList pauses = longs(0, 10 * ms, 4 * ms, 4 * ms, 1, ms, 12 * ms, 4 * ms, 4 * ms, 2,
                0, 10 * ms, 5 * ms, 5 * ms, Nulls.LONG_NULL);
        final LongList phases = longs(2 * ms, 6 * ms, 1, 4 * ms, 8 * ms, 2);
        final LongPredicate always = _ -> true;
        assertEquals(12 * ms, HealthCollector.pausedIn(pauses, phases, new Interval(0, 10 * ms), always, false));
        assertEquals(12 * ms, HealthCollector.pausedIn(pauses, phases, null, always, false));
        final boolean[] estimated = new boolean[2];
        assertArrayEquals(new long[] {6 * ms, 6 * ms}, HealthCollector.pausedPerBucket(pauses, phases,
                new LongList(1), new Interval(0, 10 * ms), always, new long[] {5 * ms, 10 * ms}, estimated));
        assertArrayEquals(new boolean[] {true, true}, estimated);
    }

    /// A file joined from two JVMs that ran at the same time, neither with phase pauses where their
    /// collections overlap: each run's estimates take time only from that run's own pauses, so the
    /// joined figure is the two runs' figures added up, over all time, in a window and per bucket.
    /// GC ids restart in each JVM: the first run's phase pause is not the second run's collection's.
    @Test
    void overlappingRunsEstimateEachAgainstItsOwnPauses() {
        final long ms = 1_000_000L;
        // Run a: [0, 10) ms paused 5 ms, no GC id; [20, 30) ms, id 1, paused [22, 24) ms by its phase.
        final LongList a = longs(0, 10 * ms, 5 * ms, 5 * ms, Nulls.LONG_NULL, 20 * ms, 30 * ms, 2 * ms, 2 * ms, 1);
        final LongList aPhases = longs(22 * ms, 24 * ms, 1);
        // Run b: [0, 10) ms paused 6 ms, no GC id; [21, 29) ms, id 1, paused 3 ms with no phase recorded.
        final LongList b = longs(0, 10 * ms, 6 * ms, 6 * ms, Nulls.LONG_NULL, 21 * ms, 29 * ms, 3 * ms, 3 * ms, 1);
        final LongList bPhases = new LongList(1);
        final LongPredicate never = _ -> false;
        final Interval window = new Interval(0, 40 * ms);
        final long aNanos = HealthCollector.pausedIn(a, aPhases, window, never, false);
        final long bNanos = HealthCollector.pausedIn(b, bPhases, window, never, false);
        assertEquals(7 * ms, aNanos);
        assertEquals(9 * ms, bNanos);

        final LongList pauses = new LongList(20);
        final LongList phases = new LongList(3);
        final LongList runs = new LongList(4);
        HealthCollector.addRun(runs, pauses, phases);
        append(pauses, a);
        append(phases, aPhases);
        HealthCollector.addRun(runs, pauses, phases);
        append(pauses, b);
        assertEquals(aNanos + bNanos, HealthCollector.pausedIn(pauses, phases, runs, window, never, false));
        assertEquals(aNanos + bNanos, HealthCollector.pausedIn(pauses, phases, runs, null, never, false));
        assertEquals(6 * ms, HealthCollector.pausedIn(pauses, phases, runs, null, never, true));
        final long[] perBucket = HealthCollector.pausedPerBucket(pauses, phases, runs, window, never,
                new long[] {10 * ms, 20 * ms, 30 * ms, 40 * ms}, new boolean[4]);
        assertArrayEquals(new long[] {11 * ms, 0, 5 * ms, 0}, perBucket);
    }

    /// A file joined from two JVM runs that were recorded at the same time: each JVM's running total
    /// of throwables starts again, so the joined count is the two runs' counts added up (20 + 30),
    /// not the last reading minus the first across both. An error counts twice only inside its own
    /// run's stretch: the second run's error falls after that run's last reading, though inside
    /// the first run's.
    @Test
    void aJoinedFileAddsTheRunningTotalOfEachRun() {
        final LongList noErrors = new LongList(1);
        final HealthCollector.Points a = new HealthCollector.Points();
        addReadings(a, 0, 100, 4, 300, 14, 500, 24);
        assertEquals(20, HealthCollector.created(a, noErrors, noErrors));
        assertEquals(400, a.duration());
        final HealthCollector.Points b = new HealthCollector.Points();
        addReadings(b, 0, 150, 4, 400, 34);
        assertEquals(30, HealthCollector.created(b, longs(450), longs(0)));
        assertEquals(250, b.duration());

        final HealthCollector.Points joined = new HealthCollector.Points();
        addReadings(joined, 0, 100, 4, 300, 14, 500, 24);
        addReadings(joined, 1, 150, 4, 400, 34);
        assertEquals(20 + 30, joined.span());
        assertEquals(20 + 30, HealthCollector.created(joined, longs(450), longs(1)));
        assertEquals(400 + 250, joined.duration());
    }

    /// Adds readings of one run, given as time and value pairs.
    private static void addReadings(final HealthCollector.Points points, final int run, final long... timeValue) {
        points.run(run);
        for (int i = 0; i < timeValue.length; i += 2) {
            points.add(timeValue[i], timeValue[i + 1]);
        }
    }

    private static void append(final LongList to, final LongList from) {
        for (int i = 0, n = from.size(); i < n; i++) {
            to.add(from.getQuick(i));
        }
    }

    /// A collection without phases takes its figure only from the time no other pause holds: inside
    /// a window, and over all time, a phase pause comes first and the estimate gets what is left of
    /// its span. A collection whose span is paused throughout adds nothing.
    @Test
    void anEstimateCountsOnlyTheTimeOtherPausesLeaveFree() {
        final long ms = 1_000_000L;
        // [2, 6) ms, id 1, paused [3, 5) ms by its phase; [0, 10) ms paused 9 ms, no GC id: 8 ms is free.
        final LongList pauses = longs(2 * ms, 6 * ms, 2 * ms, 2 * ms, 1,
                0, 10 * ms, 9 * ms, 9 * ms, Nulls.LONG_NULL);
        final LongList phases = longs(3 * ms, 5 * ms, 1);
        final LongPredicate always = _ -> true;
        assertEquals(10 * ms, HealthCollector.pausedIn(pauses, phases, new Interval(0, 10 * ms), always, false));
        assertEquals(10 * ms, HealthCollector.pausedIn(pauses, phases, null, always, false));
        assertEquals(4 * ms, HealthCollector.pausedIn(pauses, phases, new Interval(2 * ms, 6 * ms), always, false));
        // A third collection, [4, 5) ms with no GC id, finds its span already paused.
        final LongList third = longs(2 * ms, 6 * ms, 2 * ms, 2 * ms, 1, 4 * ms, 5 * ms, ms, ms, Nulls.LONG_NULL);
        assertEquals(2 * ms, HealthCollector.pausedIn(third, phases, null, always, false));
    }

    /// The same layout with each collection's phase pauses recorded: the cycle's window counts its
    /// own phases and the full collection's, a phase starting at the window's exclusive end adds
    /// nothing.
    @Test
    void aPhasedCollectionSharesItsWindowWithAnotherCollectionsPhase() {
        final long startNanos = 20_000_000L;
        final long endNanos = 32_000_000L;
        final LongList pauses = longs(10_000_000L, 40_000_000L, 1_467_375L, 1_467_375L, 10,
                startNanos, endNanos, 10_135_042L, 10_135_042L, 11);
        final LongList phases = longs(startNanos, startNanos + 1_467_375L, 10,
                endNanos - 10_135_042L, endNanos, 11, endNanos + 1, endNanos + 2_000_000L, 10);
        final LongPredicate always = _ -> true;
        assertEquals(11_602_417L, HealthCollector.pausedIn(pauses, phases, new Interval(startNanos, endNanos + 1),
                always, false));
    }

    /// A real recording whose first chunk sampled `jdk.JavaExceptionThrow` and the second did not: the
    /// throwables of the first part are a sample, so the throttle stands, though it is off at the end.
    @Test
    void aThrottleInForceInPartOfTheRecordingIsReportedWithWhereItApplied() throws Exception {
        final Path sampled = JfrFixtures.recordTwoChunks(dir, "throttle-first",
                r -> r.enable("jdk.JavaExceptionThrow").with("throttle", "100/s"),
                () -> {
                    for (int i = 0; i < 5; i++) {
                        try {
                            throw new IllegalStateException("thrown " + i);
                        } catch (final IllegalStateException _) {
                            // thrown only to be recorded
                        }
                    }
                    JfrFixtures.sleep(100);
                }, r -> r.enable("jdk.JavaExceptionThrow").with("throttle", "off"),
                () -> JfrFixtures.sleep(100));
        final HealthCollector health = new HealthCollector();
        final RecordingInfo info = JfrReader.read(sampled, health);
        assertTrue(info.throttle("jdk.JavaExceptionThrow").isEmpty(), info.settings().toString());
        final HealthReport r = health.report();
        assertEquals("100/s", r.throwables().throttle());
        assertTrue(r.throttleInWords().startsWith("100/s from +0"), r.throttleInWords());
        assertTrue(r.throttleInWords().contains(", off from +"), r.throttleInWords());
        assertTrue(r.throwables().samples() > 0, "the first part threw");
        final String html = Html.health(r, 2, 4);
        assertTrue(html.contains("(throttled at " + r.throttleInWords()), html);
    }

    /// The pause time health reports for a window that is exactly `collection`.
    private static long pausedOver(final Path file, final RecordedEvent collection) throws IOException {
        final long fromNanos = Events.startNanos(collection);
        final long toNanos = Events.endNanos(collection) + 1;
        final HealthCollector health = new HealthCollector();
        JfrReader.read(file, new Window(Window.bound(Instant.ofEpochSecond(0, fromNanos).toString()),
                Window.bound(Instant.ofEpochSecond(0, toNanos).toString())), health);
        return health.report().gc().pauseNanos();
    }

    private static List<Long> toList(final LongList values) {
        final List<Long> out = new ArrayList<>(values.size());
        for (int i = 0; i < values.size(); i++) {
            out.add(values.getQuick(i));
        }
        return out;
    }

    private static LongList longs(final long... values) {
        final LongList out = new LongList(values.length);
        for (final long v : values) {
            out.add(v);
        }
        return out;
    }

}
