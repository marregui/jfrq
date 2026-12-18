// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.jfr;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import dev.jfrq.core.coll.Nulls;
import dev.jfrq.core.model.Interval;
import dev.jfrq.core.model.ThreadRef;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RecordingInfoTest {

    @Test
    void countsSettingsAndThreadsIterateInOneOrderWhateverOrderTheyCameIn() {
        // Map.copyOf and Set.copyOf iterate in an order salted per JVM; a consumer that forgot to sort
        // would print differently on every run over the same file.
        final Map<String, Long> counts = new HashMap<>();
        final Map<String, Map<String, String>> settings = new HashMap<>();
        for (int i = 0; i < 40; i++) {
            counts.put("jdk.Type" + (char) ('z' - i % 26) + i, (long) i);
            settings.put("jdk.Type" + i, Map.of("threshold", i + " ms", "enabled", "true", "period", "1 s"));
        }
        final Set<ThreadRef> threads = new HashSet<>(List.of(new ThreadRef(9, "worker"), new ThreadRef(3, "worker"),
                new ThreadRef(3, "worker", true), new ThreadRef(1, "main"), new ThreadRef(2, "Reference Handler")));
        final RecordingInfo info = new RecordingInfo(Path.of("a.jfr"), new Interval(0, 1), 1, counts, settings,
                threads, List.of());

        final List<String> types = new ArrayList<>(counts.keySet());
        types.sort(null);
        assertEquals(types, List.copyOf(info.eventCounts().keySet()));
        final List<String> settingTypes = new ArrayList<>(settings.keySet());
        settingTypes.sort(null);
        assertEquals(settingTypes, List.copyOf(info.settings().keySet()));
        assertEquals(List.of("enabled", "period", "threshold"), List.copyOf(info.settings().get("jdk.Type7").keySet()));
        // Name, then id, then platform before virtual.
        assertEquals(List.of(new ThreadRef(2, "Reference Handler"), new ThreadRef(1, "main"), new ThreadRef(3, "worker"),
                new ThreadRef(3, "worker", true), new ThreadRef(9, "worker")), List.copyOf(info.threads()));
        // Still a map and a set by value, and lookups still answer.
        assertEquals(counts, info.eventCounts());
        assertEquals(threads, info.threads());
        assertEquals(7L, info.count("jdk.Types7"));
        assertEquals("7 ms", info.setting("jdk.Type7", "threshold").orElseThrow());
    }

    /// A setting can change between chunks: whether a type was enabled, and its threshold, are asked at
    /// an instant and answered by the last value written at or before it, in time order whatever order
    /// it came in.
    @Test
    void enabledIsAnsweredAtAnInstantFromTheSettingInForceThen() {
        final Map<String, List<RecordingInfo.Setting>> history = Map.of("jdk.GCPhasePause",
                List.of(new RecordingInfo.Setting(300, "enabled", "false"),
                        new RecordingInfo.Setting(100, "enabled", "false"),
                        new RecordingInfo.Setting(200, "threshold", "5 ms"),
                        new RecordingInfo.Setting(200, "enabled", "true"),
                        new RecordingInfo.Setting(350, "threshold", "0 ns")));
        final RecordingInfo info = new RecordingInfo(Path.of("a.jfr"), new Interval(0, 400), 3, Map.of(),
                Map.of("jdk.GCPhasePause", Map.of("enabled", "false")), Set.of(), List.of(), new Interval(0, 400),
                history);
        assertFalse(info.isEnabledAt("jdk.GCPhasePause", 50));
        assertFalse(info.isEnabledAt("jdk.GCPhasePause", 150));
        assertTrue(info.isEnabledAt("jdk.GCPhasePause", 200));
        assertTrue(info.isEnabledAt("jdk.GCPhasePause", 299));
        assertFalse(info.isEnabledAt("jdk.GCPhasePause", 300));
        assertFalse(info.isEnabledAt("jdk.ThreadStart", 250));
        // A threshold is read the same way, and before the first one written it is that first one.
        assertEquals(5_000_000L, info.thresholdNanosAt("jdk.GCPhasePause", 150));
        assertEquals(5_000_000L, info.thresholdNanosAt("jdk.GCPhasePause", 300));
        assertEquals(0L, info.thresholdNanosAt("jdk.GCPhasePause", 350));
        assertEquals(Nulls.LONG_NULL, info.thresholdNanosAt("jdk.ThreadStart", 350));
    }

    /// A chunk writes its settings a moment after it starts (14 ms into a JDK 25 recording), and they
    /// describe it from its start: asked before the first one written, a setting is that first one, not
    /// unknown and not off.
    @Test
    void aSettingAskedBeforeItsFirstStampIsTheFirstStamped() {
        final Map<String, List<RecordingInfo.Setting>> history = Map.of("jdk.GCPhasePause",
                List.of(new RecordingInfo.Setting(14_000_000L, "enabled", "true"),
                        new RecordingInfo.Setting(14_000_000L, "threshold", "0 ns")));
        final RecordingInfo info = new RecordingInfo(Path.of("a.jfr"), new Interval(0, 1_000_000_000L), 1, Map.of(),
                Map.of("jdk.GCPhasePause", Map.of("enabled", "true", "threshold", "0 ns")), Set.of(), List.of(),
                new Interval(0, 1_000_000_000L), history);
        assertTrue(info.isEnabledAt("jdk.GCPhasePause", 0));
        assertTrue(info.isEnabledAt("jdk.GCPhasePause", 13_999_999L));
        assertEquals(0L, info.thresholdNanosAt("jdk.GCPhasePause", 0));
        assertTrue(info.isEnabledThroughout("jdk.GCPhasePause"));
    }

    /// Over the span a setting is the value in force at its start, then each change inside it: repeats
    /// are dropped, a window sees only its own part, and the single reads answer at the span's end.
    @Test
    void overTheSpanASettingIsTheValueAtItsStartThenEachChangeInIt() {
        final String type = "jdk.ExecutionSample";
        final Map<String, List<RecordingInfo.Setting>> history = Map.of(type,
                List.of(new RecordingInfo.Setting(14_000_000L, "enabled", "false"),
                        new RecordingInfo.Setting(14_000_000L, "period", "20 ms"),
                        new RecordingInfo.Setting(1_000_000_000L, "enabled", "true"),
                        new RecordingInfo.Setting(1_000_000_000L, "period", "10 ms"),
                        new RecordingInfo.Setting(1_500_000_000L, "enabled", "true"),
                        new RecordingInfo.Setting(2_000_000_000L, "period", "10 ms")));
        final Map<String, Map<String, String>> last = Map.of(type, Map.of("enabled", "true", "period", "10 ms"));
        final Interval file = new Interval(0, 3_000_000_000L);
        final RecordingInfo whole = new RecordingInfo(Path.of("a.jfr"), file, 3, Map.of(), last, Set.of(), List.of(),
                file, history);

        assertEquals(List.of(new RecordingInfo.Setting(0, "enabled", "false"),
                new RecordingInfo.Setting(1_000_000_000L, "enabled", "true")), whole.settingOver(type, "enabled"));
        assertTrue(whole.isEnabled(type));
        assertFalse(whole.isEnabledThroughout(type));
        assertTrue(whole.isEnabledAnywhere(type));
        assertEquals(10_000_000L, whole.periodNanos(type));
        // The 20 ms period was set while the sampler was off: it spaced no sample.
        assertEquals(10_000_000L, whole.largestPeriodNanos(type, 3));
        assertEquals(List.of(new RecordingInfo.Setting(1_000_000_000L, "period", "10 ms")),
                whole.settingOver(type, "period"));
        assertEquals("true", whole.inWords(whole.settingOver(type, "enabled").subList(1, 2), v -> v));

        final RecordingInfo late = new RecordingInfo(Path.of("a.jfr"), new Interval(1_200_000_000L, 3_000_000_000L),
                3, Map.of(), last, Set.of(), List.of(), file, history);
        assertEquals(List.of(new RecordingInfo.Setting(1_200_000_000L, "enabled", "true")),
                late.settingOver(type, "enabled"));
        assertTrue(late.isEnabledThroughout(type));
        assertEquals(10_000_000L, late.largestPeriodNanos(type, 3));

        final RecordingInfo early = new RecordingInfo(Path.of("a.jfr"), new Interval(0, 500_000_000L), 3, Map.of(),
                last, Set.of(), List.of(), file, history);
        assertFalse(early.isEnabled(type));
        assertFalse(early.isEnabledAnywhere(type));
        // The sampler was off in all of the window: no period applied.
        assertTrue(early.setting(type, "period").isEmpty());

        assertEquals(List.of(), whole.settingOver("jdk.ThreadStart", "enabled"));
        assertFalse(whole.isEnabledThroughout("jdk.ThreadStart"));
        assertFalse(whole.isEnabledAnywhere("jdk.ThreadStart"));
        assertEquals(Nulls.LONG_NULL, whole.largestPeriodNanos("jdk.ThreadStart", 3));
    }

    /// A threshold, period or throttle applies only where its type is enabled: over the span each is
    /// listed from where it starts to apply, a value set while the type was off is left out, and a type
    /// off in all of the span has none.
    @Test
    void aSettingOverTheSpanHoldsOnlyWhereItsTypeIsEnabled() {
        final String type = "jdk.ThreadSleep";
        final Map<String, List<RecordingInfo.Setting>> history = Map.of(type,
                List.of(new RecordingInfo.Setting(0, "enabled", "true"),
                        new RecordingInfo.Setting(0, "threshold", "20 ms"),
                        new RecordingInfo.Setting(0, "throttle", "off"),
                        new RecordingInfo.Setting(100, "enabled", "false"),
                        new RecordingInfo.Setting(200, "threshold", "90 ms"),
                        new RecordingInfo.Setting(200, "throttle", "1/s"),
                        new RecordingInfo.Setting(300, "threshold", "5 ms"),
                        new RecordingInfo.Setting(300, "throttle", "off"),
                        new RecordingInfo.Setting(400, "enabled", "true"),
                        new RecordingInfo.Setting(500, "threshold", "20 ms")));
        final Map<String, Map<String, String>> last = Map.of(type,
                Map.of("enabled", "true", "threshold", "20 ms", "throttle", "off"));
        final Interval file = new Interval(0, 600);
        final RecordingInfo whole = new RecordingInfo(Path.of("a.jfr"), file, 6, Map.of(), last, Set.of(), List.of(),
                file, history);

        // 90 ms and 1/s were in force only while the type was off; 5 ms starts to apply when it is turned on.
        assertEquals(List.of(new RecordingInfo.Setting(0, "threshold", "20 ms"),
                new RecordingInfo.Setting(400, "threshold", "5 ms"),
                new RecordingInfo.Setting(500, "threshold", "20 ms")), whole.settingOver(type, "threshold"));
        assertEquals(List.of(new RecordingInfo.Setting(0, "throttle", "off")), whole.settingOver(type, "throttle"));
        assertFalse(whole.isThrottledAnywhere(type));
        // enabled itself keeps every value it took, off included.
        assertEquals(List.of(new RecordingInfo.Setting(0, "enabled", "true"),
                new RecordingInfo.Setting(100, "enabled", "false"),
                new RecordingInfo.Setting(400, "enabled", "true")), whole.settingOver(type, "enabled"));

        final RecordingInfo off = new RecordingInfo(Path.of("a.jfr"), new Interval(150, 350), 6, Map.of(), last,
                Set.of(), List.of(), file, history);
        assertEquals(List.of(), off.settingOver(type, "threshold"));
        assertEquals(List.of(), off.settingOver(type, "throttle"));
        assertFalse(off.isThrottledAnywhere(type));
        // Off in all of the span: no threshold applied, whatever was set.
        assertTrue(off.threshold(type).isEmpty());
        assertEquals(Nulls.LONG_NULL, off.thresholdNanos(type));
        assertEquals("false", off.setting(type, "enabled").orElseThrow());

        // Off at the end, after 5 ms was set while off: the single read is the last value that applied.
        final RecordingInfo endsOff = new RecordingInfo(Path.of("a.jfr"), new Interval(0, 350), 6, Map.of(), last,
                Set.of(), List.of(), file, history);
        assertFalse(endsOff.isEnabled(type));
        assertEquals("20 ms", endsOff.setting(type, "threshold").orElseThrow());
        assertEquals(20_000_000L, endsOff.thresholdNanos(type));
        assertTrue(endsOff.throttle(type).isEmpty());
    }

    /// A sampler period that applied for less time than itself spaced no two samples: a sampler turned on
    /// at 200 ms for 2 ms and then set to 10 ms samples at 10 ms, so 10 ms is the period a silence is
    /// judged by. When no period applied that long, the longest stands.
    @Test
    void aPeriodShorterLivedThanItselfDoesNotSetTheCadence() {
        final String type = "jdk.ExecutionSample";
        final long ms = 1_000_000L;
        final Map<String, List<RecordingInfo.Setting>> history = Map.of(type,
                List.of(new RecordingInfo.Setting(0, "enabled", "false"),
                        new RecordingInfo.Setting(0, "period", "20 ms"),
                        new RecordingInfo.Setting(381 * ms, "enabled", "true"),
                        new RecordingInfo.Setting(381 * ms, "period", "200 ms"),
                        new RecordingInfo.Setting(383 * ms, "period", "10 ms")));
        final Map<String, Map<String, String>> last = Map.of(type, Map.of("enabled", "true", "period", "10 ms"));
        final Interval file = new Interval(0, 3_000 * ms);
        final RecordingInfo whole = new RecordingInfo(Path.of("a.jfr"), file, 3, Map.of(), last, Set.of(), List.of(),
                file, history);
        assertEquals(10 * ms, whole.largestPeriodNanos(type, 3));

        final RecordingInfo brief = new RecordingInfo(Path.of("a.jfr"), new Interval(0, 390 * ms), 3, Map.of(), last,
                Set.of(), List.of(), file, history);
        assertEquals(200 * ms, brief.largestPeriodNanos(type, 3));

        // 200 ms for 150 ms between 20 ms and 50 ms: no sample in those 150 ms, a silence three 50 ms
        // periods long, so 200 ms stands; for 140 ms it would not.
        final Map<String, List<RecordingInfo.Setting>> middle = Map.of(type,
                List.of(new RecordingInfo.Setting(0, "enabled", "true"),
                        new RecordingInfo.Setting(0, "period", "20 ms"),
                        new RecordingInfo.Setting(450 * ms, "period", "200 ms"),
                        new RecordingInfo.Setting(600 * ms, "period", "50 ms")));
        assertEquals(200 * ms, new RecordingInfo(Path.of("a.jfr"), file, 3, Map.of(), last, Set.of(), List.of(), file,
                middle).largestPeriodNanos(type, 3));
        final Map<String, List<RecordingInfo.Setting>> shorter = Map.of(type,
                List.of(new RecordingInfo.Setting(0, "enabled", "true"),
                        new RecordingInfo.Setting(0, "period", "20 ms"),
                        new RecordingInfo.Setting(450 * ms, "period", "200 ms"),
                        new RecordingInfo.Setting(590 * ms, "period", "50 ms")));
        assertEquals(50 * ms, new RecordingInfo(Path.of("a.jfr"), file, 3, Map.of(), last, Set.of(), List.of(), file,
                shorter).largestPeriodNanos(type, 3));
    }

    /// The span ends before its end instant, as `--to` does: a setting written at that instant is not
    /// yet in force for the single reads, as it is not for the reads over the span.
    @Test
    void aSettingWrittenAtTheSpansEndIsNotInForceInIt() {
        final String type = "jdk.GCPhasePause";
        final Map<String, List<RecordingInfo.Setting>> history = Map.of(type,
                List.of(new RecordingInfo.Setting(0, "enabled", "false"),
                        new RecordingInfo.Setting(0, "threshold", "5 ms"),
                        new RecordingInfo.Setting(200, "enabled", "true"),
                        new RecordingInfo.Setting(200, "threshold", "0 ns")));
        final Map<String, Map<String, String>> last = Map.of(type, Map.of("enabled", "true", "threshold", "0 ns"));
        final Interval file = new Interval(0, 400);
        final RecordingInfo window = new RecordingInfo(Path.of("a.jfr"), new Interval(0, 200), 2, Map.of(), last,
                Set.of(), List.of(), file, history);
        assertFalse(window.isEnabled(type));
        // Off in all of the window, so the 0 ns written at its end did not apply, and neither did 5 ms.
        assertTrue(window.setting(type, "threshold").isEmpty());
        assertEquals(List.of(new RecordingInfo.Setting(0, "enabled", "false")), window.settingOver(type, "enabled"));

        final RecordingInfo oneLater = new RecordingInfo(Path.of("a.jfr"), new Interval(0, 201), 2, Map.of(), last,
                Set.of(), List.of(), file, history);
        assertTrue(oneLater.isEnabled(type));
        assertEquals("0 ns", oneLater.setting(type, "threshold").orElseThrow());
    }
}
