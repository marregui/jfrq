// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.jfr;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.UnaryOperator;

import dev.jfrq.core.coll.Nulls;
import dev.jfrq.core.model.Interval;
import dev.jfrq.core.model.ThreadRef;
import dev.jfrq.core.util.Durations;
import dev.jfrq.core.util.TestOnly;

/// What one pass learns about the recording itself. Section 2 of `CONTRACT.md` says what each component holds.
///
/// @param file the recording
/// @param span what the answers cover: the file's span, or the window in it
/// @param chunks how many complete chunks the file holds
/// @param eventCounts events per type, of those read
/// @param settings per type, each setting's value read last
/// @param threads the event threads of the events counted
/// @param warnings what limits the answers
/// @param fileSpan the span of the whole file
/// @param settingHistory per type, each setting where its value changed (R33)
/// @param windowed whether `--from` or `--to` was given
public record RecordingInfo(
        Path file,
        Interval span,
        int chunks,
        Map<String, Long> eventCounts,
        Map<String, Map<String, String>> settings,
        Set<ThreadRef> threads,
        List<String> warnings,
        Interval fileSpan,
        Map<String, List<Setting>> settingHistory,
        boolean windowed) {

    /// The copies iterate in one order on every run, which `Map.copyOf` and `Set.copyOf` do not.
    public RecordingInfo {
        eventCounts = sorted(eventCounts);
        final Map<String, Map<String, String>> copy = new TreeMap<>();
        settings.forEach((k, v) -> copy.put(k, sorted(v)));
        settings = Collections.unmodifiableMap(new LinkedHashMap<>(copy));
        threads = ThreadRef.ordered(threads);
        warnings = List.copyOf(warnings);
        final Map<String, List<Setting>> history = new TreeMap<>();
        settingHistory.forEach((k, v) -> history.put(k, changesOnly(v)));
        settingHistory = Collections.unmodifiableMap(new LinkedHashMap<>(history));
    }

    /// The settings in time order, one per name and instant, without repeats (R33): every chunk writes every setting
    /// again.
    static List<Setting> changesOnly(final List<Setting> settings) {
        final List<Setting> sorted = settings.stream().sorted(Comparator.comparingLong(Setting::atNanos)).toList();
        final Map<Written, Setting> lastWritten = new LinkedHashMap<>();
        for (final Setting s : sorted) {
            lastWritten.put(new Written(s.atNanos(), s.name()), s);
        }
        final Map<String, String> last = new HashMap<>();
        final List<Setting> out = new ArrayList<>();
        for (final Setting s : lastWritten.values()) {
            if (!last.containsKey(s.name()) || !Objects.equals(last.get(s.name()), s.value())) {
                out.add(s);
            }
            last.put(s.name(), s.value());
        }
        return List.copyOf(out);
    }

    /// A recording read whole.
    @TestOnly
    public RecordingInfo(
            final Path file,
            final Interval span,
            final int chunks,
            final Map<String, Long> eventCounts,
            final Map<String, Map<String, String>> settings,
            final Set<ThreadRef> threads,
            final List<String> warnings
    ) {
        this(file, span, chunks, eventCounts, settings, threads, warnings, span, Map.of());
    }

    /// A recording read in a window wherever `span` is not `fileSpan`.
    @TestOnly
    public RecordingInfo(
            final Path file,
            final Interval span,
            final int chunks,
            final Map<String, Long> eventCounts,
            final Map<String, Map<String, String>> settings,
            final Set<ThreadRef> threads,
            final List<String> warnings,
            final Interval fileSpan,
            final Map<String, List<Setting>> settingHistory
    ) {
        this(file, span, chunks, eventCounts, settings, threads, warnings, fileSpan, settingHistory,
                !span.equals(fileSpan));
    }

    /// Whether `--from` or `--to` was given, also when the window is the whole file (R26, R40).
    public boolean isWindowed() {
        return windowed;
    }

    /// The part of an event that an analysis counts (R40).
    public Interval clip(final Interval event) {
        if (isWindowed()) {
            return event.clampTo(span);
        }
        if (event.start() >= span.start() || event.end() <= span.start()) {
            return event;
        }
        return new Interval(span.start(), event.end());
    }

    /// What the answer covers, in words.
    public String spanName() {
        return isWindowed() ? "the window" : "the recording";
    }

    /// What the events did that [#clip] cut, in words.
    public String clippedWhat() {
        return isWindowed() ? "began before the window or outlived it" : "began before the recording";
    }

    /// What is counted of them, in words.
    public String clippedRule() {
        return isWindowed() ? "only the part inside the window is counted" : "the time before its start is not counted";
    }

    private static <V> Map<String, V> sorted(final Map<String, V> map) {
        return Collections.unmodifiableMap(new LinkedHashMap<>(new TreeMap<>(map)));
    }

    /// Where printed offsets are measured from (R42).
    public long originNanos() {
        return fileSpan.start();
    }

    public long startNanos() {
        return span.start();
    }

    public long endNanos() {
        return span.end();
    }

    public Duration duration() {
        return Duration.ofNanos(span.duration());
    }

    public Instant start() {
        return Instant.ofEpochSecond(0, span.start());
    }

    public long count(final String eventType) {
        return eventCounts.getOrDefault(eventType, 0L);
    }

    public boolean has(final String eventType) {
        return count(eventType) > 0;
    }

    /// Whether the file states its settings; a recording made by hand may not.
    public boolean hasSettings() {
        return !settings.isEmpty();
    }

    /// The value in force at the end of the span (R36).
    public Optional<String> setting(final String eventType, final String name) {
        if ("enabled".equals(name)) {
            return Optional.ofNullable(settingAt(eventType, name, span.end() > span.start() ? span.end() - 1
                    : span.end()));
        }
        final List<Setting> over = settingOver(eventType, name);
        return over.isEmpty() ? Optional.empty() : Optional.ofNullable(over.getLast().value());
    }

    /// Whether the type was on at the end of the span (R36).
    public boolean isEnabled(final String eventType) {
        return setting(eventType, "enabled").map(Boolean::parseBoolean).orElse(false);
    }

    /// Whether the type was known to be on at `atNanos` (R34).
    public boolean isEnabledAt(final String eventType, final long atNanos) {
        final String value = settingAt(eventType, "enabled", atNanos);
        return value != null && Boolean.parseBoolean(value);
    }

    /// Whether it is unknown if the type was on at `atNanos` (R38).
    public boolean isUnknownAt(final String eventType, final long atNanos) {
        return settingAt(eventType, "enabled", atNanos) == null && !valuesOver(eventType, "enabled").isEmpty();
    }

    /// The threshold at `atNanos`, or [Nulls#LONG_NULL] (R34).
    public long thresholdNanosAt(final String eventType, final long atNanos) {
        final String value = settingAt(eventType, "threshold", atNanos);
        return value == null ? Nulls.LONG_NULL : Durations.parseNanosQuiet(value);
    }

    /// Whether the type was known to be on in all of the span (R37): only then is a count of 0 a fact.
    public boolean isEnabledThroughout(final String eventType) {
        final List<Setting> over = settingOver(eventType, "enabled");
        for (final Setting s : over) {
            if (!Boolean.parseBoolean(s.value())) {
                return false;
            }
        }
        return !over.isEmpty();
    }

    /// Whether the type was known to be on in some part of the span (R37).
    public boolean isEnabledAnywhere(final String eventType) {
        for (final Setting s : settingOver(eventType, "enabled")) {
            if (Boolean.parseBoolean(s.value())) {
                return true;
            }
        }
        return false;
    }

    /// Whether the setting is unknown in some part of the span (R38).
    public boolean isUnknownAnywhere(final String eventType, final String name) {
        for (final Setting s : valuesOver(eventType, name)) {
            if (s.value() == null) {
                return true;
            }
        }
        return false;
    }

    /// The sampler spacing to allow for over the span, or [Nulls#LONG_NULL] (R39). A shorter one would take the
    /// sampler's own gaps for a stall. `runPeriods` is the distance, in periods, at which the caller still chains two
    /// samples.
    public long largestPeriodNanos(final String eventType, final int runPeriods) {
        final List<Setting> periods = settingOver(eventType, "period");
        final long[] nanos = new long[periods.size()];
        final long[] onNanos = new long[periods.size()];
        long largest = Nulls.LONG_NULL;
        long spacing = Nulls.LONG_NULL;
        for (int i = 0; i < periods.size(); i++) {
            nanos[i] = Durations.parseNanosQuiet(periods.get(i).value());
            if (nanos[i] == Nulls.LONG_NULL) {
                continue;
            }
            largest = largest == Nulls.LONG_NULL ? nanos[i] : Math.max(largest, nanos[i]);
            final long until = i + 1 < periods.size() ? periods.get(i + 1).atNanos() : span.end();
            onNanos[i] = enabledNanos(eventType, periods.get(i).atNanos(), until);
            if (onNanos[i] >= nanos[i]) {
                spacing = spacing == Nulls.LONG_NULL ? nanos[i] : Math.max(spacing, nanos[i]);
            }
        }
        if (spacing == Nulls.LONG_NULL) {
            return largest;
        }
        long used = spacing;
        for (int i = 0; i < periods.size(); i++) {
            if (nanos[i] != Nulls.LONG_NULL && onNanos[i] < nanos[i] && onNanos[i] >= runPeriods * spacing) {
                used = Math.max(used, nanos[i]);
            }
        }
        return used;
    }

    /// How long in `[fromNanos, toNanos)` the type was not known to be off (R39).
    private long enabledNanos(final String eventType, final long fromNanos, final long toNanos) {
        final List<Setting> enabled = settingOver(eventType, "enabled");
        if (enabled.isEmpty()) {
            return toNanos - fromNanos;
        }
        long on = 0;
        for (int i = 0; i < enabled.size(); i++) {
            final long start = Math.max(fromNanos, enabled.get(i).atNanos());
            final long end = Math.min(toNanos, i + 1 < enabled.size() ? enabled.get(i + 1).atNanos() : span.end());
            final String value = enabled.get(i).value();
            if (end > start && (value == null || Boolean.parseBoolean(value))) {
                on += end - start;
            }
        }
        return on;
    }

    /// Whether the type was throttled in some part of the span (R37).
    public boolean isThrottledAnywhere(final String eventType) {
        for (final Setting s : settingOver(eventType, "throttle")) {
            if (isThrottle(s.value())) {
                return true;
            }
        }
        return false;
    }

    /// The values a setting took over the span while its type was not known to be off (R35).
    public List<Setting> settingOver(final String eventType, final String name) {
        final List<Setting> values = valuesOver(eventType, name);
        if (values.isEmpty() || "enabled".equals(name)) {
            return known(values);
        }
        final List<Setting> enabled = valuesOver(eventType, "enabled");
        if (enabled.isEmpty()) {
            return known(values);
        }
        final List<Setting> out = new ArrayList<>(values.size());
        int e = 0;
        int v = 0;
        while (e < enabled.size() || v < values.size()) {
            final long at = Math.min(
                    e < enabled.size() ? enabled.get(e).atNanos() : Long.MAX_VALUE,
                    v < values.size() ? values.get(v).atNanos() : Long.MAX_VALUE);
            while (e < enabled.size() && enabled.get(e).atNanos() == at) {
                e++;
            }
            while (v < values.size() && values.get(v).atNanos() == at) {
                v++;
            }
            final String value = values.get(Math.max(v - 1, 0)).value();
            final String on = enabled.get(e - 1).value();
            if (v > 0 && (on == null || Boolean.parseBoolean(on))
                    && (out.isEmpty() || !Objects.equals(out.getLast().value(), value))) {
                out.add(new Setting(at, name, value));
            }
        }
        return known(out);
    }

    /// `values`, or none when none of them is known (R35).
    private static List<Setting> known(final List<Setting> values) {
        for (final Setting s : values) {
            if (s.value() != null) {
                return values;
            }
        }
        return List.of();
    }

    /// Every value over the span, whether the type was on or not; empty when the file has no such setting.
    private List<Setting> valuesOver(final String eventType, final String name) {
        final List<Setting> out = new ArrayList<>(2);
        out.add(new Setting(span.start(), name, settingAt(eventType, name, span.start())));
        boolean held = out.getFirst().value() != null;
        for (final Setting s : settingHistory.getOrDefault(eventType, List.of())) {
            if (s.name().equals(name)) {
                held = true;
                if (s.atNanos() > span.start() && s.atNanos() < span.end()
                        && !Objects.equals(s.value(), out.getLast().value())) {
                    out.add(s);
                }
            }
        }
        return held ? out : List.of();
    }

    /// The values in words, each from where it starts; one value alone.
    public String inWords(final List<Setting> values, final UnaryOperator<String> format) {
        if (values.size() == 1) {
            return inWords(values.getFirst().value(), format);
        }
        final StringBuilder sb = new StringBuilder();
        for (final Setting s : values) {
            sb.append(sb.isEmpty() ? "" : ", ").append(inWords(s.value(), format)).append(" from ")
                    .append(Durations.offset(s.atNanos() - originNanos()));
        }
        return sb.toString();
    }

    private static String inWords(final String value, final UnaryOperator<String> format) {
        return value == null ? "unknown" : format.apply(value);
    }

    /// A value as a duration, or as JFR wrote it when it is none (`endChunk`).
    public static String asDuration(final String value) {
        final long nanos = Durations.parseNanosQuiet(value);
        return nanos == Nulls.LONG_NULL ? value : Durations.format(nanos);
    }

    /// The value at `atNanos` (R34); `null` when unknown or missing.
    private String settingAt(final String eventType, final String name, final long atNanos) {
        String first = null;
        String value = null;
        boolean seen = false;
        boolean reached = false;
        for (final Setting s : settingHistory.getOrDefault(eventType, List.of())) {
            if (!s.name().equals(name)) {
                continue;
            }
            if (!seen) {
                first = s.value();
                seen = true;
            }
            if (s.atNanos() > atNanos) {
                break;
            }
            value = s.value();
            reached = true;
        }
        if (seen) {
            return reached ? value : first;
        }
        final Map<String, String> s = settings.get(eventType);
        return s == null ? null : s.get(name);
    }

    public Optional<Duration> threshold(final String eventType) {
        return durationSetting(eventType, "threshold");
    }

    /// [#threshold] in nanoseconds, or [Nulls#LONG_NULL].
    public long thresholdNanos(final String eventType) {
        return nanosSetting(eventType, "threshold");
    }

    public Optional<Duration> period(final String eventType) {
        return durationSetting(eventType, "period");
    }

    /// [#period] in nanoseconds, or [Nulls#LONG_NULL].
    public long periodNanos(final String eventType) {
        return nanosSetting(eventType, "period");
    }

    /// The throttle, when it samples (R37): then not every event is in the file.
    public Optional<String> throttle(final String eventType) {
        return setting(eventType, "throttle").filter(RecordingInfo::isThrottle);
    }

    /// Whether a throttle samples (R37).
    public static boolean isThrottle(final String value) {
        return value != null && !value.isBlank() && !"off".equalsIgnoreCase(value.trim());
    }

    private Optional<Duration> durationSetting(final String eventType, final String name) {
        final long nanos = nanosSetting(eventType, name);
        return nanos == Nulls.LONG_NULL ? Optional.empty() : Optional.of(Duration.ofNanos(nanos));
    }

    /// A period such as `endChunk` is no duration, and no error either (G-5.1).
    private long nanosSetting(final String eventType, final String name) {
        final String value = setting(eventType, name).orElse(null);
        return value == null ? Nulls.LONG_NULL : Durations.parseNanosQuiet(value);
    }

    /// A setting of an event type as JFR wrote it, from `atNanos` on; a `null` value says that it is unknown from
    /// there (R32).
    public record Setting(long atNanos, String name, String value) {
    }

    /// What of a setting can have one value only: its name at one instant (R33).
    private record Written(long atNanos, String name) {
    }
}
