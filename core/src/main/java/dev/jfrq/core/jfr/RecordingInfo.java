// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.jfr;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

import dev.jfrq.core.coll.Nulls;
import dev.jfrq.core.model.Interval;
import dev.jfrq.core.model.ThreadRef;
import dev.jfrq.core.util.Durations;
import dev.jfrq.core.util.TestOnly;

/**
 * What a single pass over a recording learns about the recording itself: its time span,
 * how many events of each type it holds, which threads appear, and the settings
 * (thresholds, periods, throttles) that were active when it was made. The settings matter
 * because they bound what an analysis can see: a 20 ms monitor threshold means no wait
 * shorter than 20 ms exists in the file.
 *
 * @param file        the recording that was read
 * @param span        what the analyses cover: the data span (first chunk start to last chunk
 *                    end, from the chunk headers alone, see {@link Chunks}, so the same for
 *                    every command), or the part of it {@code --from}/{@code --to} chose;
 *                    every analysis clips events to it and takes rates over it
 * @param chunks      how many chunks the file holds
 * @param eventCounts events per type name, only for types present among those the pass
 *                    read (all of them for {@code info}, the subscribed ones otherwise); iterates
 *                    in type-name order
 * @param settings    per event type, setting name to value as JFR recorded it ({@code "10 ms"});
 *                    read on every pass, filtered or not; both levels iterate in name order
 * @param threads     every thread that appeared as an event thread in the events the pass read;
 *                    iterates in {@link ThreadRef#ORDER}
 * @param warnings    structural problems with the file that limit every answer: truncation,
 *                    chunks that do not follow one another (files joined)
 * @param fileSpan    the data span of the whole file, which {@code span} is unless a window was asked for
 * @param settingHistory per event type, each {@code enabled} and {@code threshold} setting the file
 *                    carries, in time order: a setting can change between chunks, which {@code settings}
 *                    (the last value) hides
 */
public record RecordingInfo(
        Path file,
        Interval span,
        int chunks,
        Map<String, Long> eventCounts,
        Map<String, Map<String, String>> settings,
        Set<ThreadRef> threads,
        List<String> warnings,
        Interval fileSpan,
        Map<String, List<Setting>> settingHistory) {

    /**
     * The copies iterate in a fixed order (see the parameters) and stay hashed for lookups:
     * {@code Map.copyOf} and {@code Set.copyOf} iterate in an order salted per JVM, so a consumer
     * that did not sort would print differently on every run.
     */
    public RecordingInfo {
        eventCounts = sorted(eventCounts);
        final Map<String, Map<String, String>> copy = new TreeMap<>();
        settings.forEach((k, v) -> copy.put(k, sorted(v)));
        settings = Collections.unmodifiableMap(new LinkedHashMap<>(copy));
        threads = ThreadRef.ordered(threads);
        warnings = List.copyOf(warnings);
        final Map<String, List<Setting>> history = new TreeMap<>();
        settingHistory.forEach((k, v) -> history.put(k, v.stream()
                .sorted(Comparator.comparingLong(Setting::atNanos)).toList()));
        settingHistory = Collections.unmodifiableMap(new LinkedHashMap<>(history));
    }

    /** A recording read whole: the span is the file's. */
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

    /**
     * Whether {@code --from}/{@code --to} chose a part of the file: {@link #span} is then less
     * than {@link #fileSpan}.
     */
    public boolean isWindowed() {
        return !span.equals(fileSpan);
    }

    /** What the answer covers, in the words it prints: {@code the window} or {@code the recording}. */
    public String spanName() {
        return isWindowed() ? "the window" : "the recording";
    }

    private static <V> Map<String, V> sorted(final Map<String, V> map) {
        return Collections.unmodifiableMap(new LinkedHashMap<>(new TreeMap<>(map)));
    }

    /**
     * Where every {@code +offset} jfrq prints is measured from: the start of the file, not of the
     * window, so an offset shown pastes back into {@code --from +D}.
     */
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

    /**
     * Whether the recording carries its own settings. They travel as {@code jdk.ActiveSetting}
     * events, which every JDK profile enables but a hand-built {@code Recording} may not;
     * without them every threshold and period is unknown.
     */
    public boolean hasSettings() {
        return !settings.isEmpty();
    }

    /** The raw setting value, e.g. {@code setting("jdk.JavaMonitorEnter", "threshold")}. */
    public Optional<String> setting(final String eventType, final String name) {
        final Map<String, String> s = settings.get(eventType);
        return s == null ? Optional.empty() : Optional.ofNullable(s.get(name));
    }

    /** {@code true} when the event type was enabled in the recording's settings. */
    public boolean isEnabled(final String eventType) {
        return setting(eventType, "enabled").map(Boolean::parseBoolean).orElse(false);
    }

    /**
     * Whether the event type was enabled at {@code atNanos}: the last {@code enabled} setting
     * written at or before it, so a chunk recorded with the type off answers {@code false} though a
     * later chunk turned it on. {@code false} before the first setting. Two recordings in one JVM
     * each write their own settings, and the last one written stands for both.
     */
    public boolean isEnabledAt(final String eventType, final long atNanos) {
        final String value = settingAt(eventType, "enabled", atNanos);
        return value != null && Boolean.parseBoolean(value);
    }

    /**
     * {@link #thresholdNanos} in force at {@code atNanos}, as {@link #isEnabledAt} reads it, or
     * {@link Nulls#LONG_NULL} before the first threshold written.
     */
    public long thresholdNanosAt(final String eventType, final long atNanos) {
        final String value = settingAt(eventType, "threshold", atNanos);
        return value == null ? Nulls.LONG_NULL : Durations.parseNanosQuiet(value);
    }

    /** The last {@code name} setting of {@code eventType} written at or before {@code atNanos}, or {@code null}. */
    private String settingAt(final String eventType, final String name, final long atNanos) {
        String value = null;
        for (final Setting s : settingHistory.getOrDefault(eventType, List.of())) {
            if (s.atNanos() > atNanos) {
                break;
            }
            value = s.name().equals(name) ? s.value() : value;
        }
        return value;
    }

    public Optional<Duration> threshold(final String eventType) {
        return durationSetting(eventType, "threshold");
    }

    /** {@link #threshold} as nanoseconds, or {@link Nulls#LONG_NULL} when unknown (G-1.1). */
    public long thresholdNanos(final String eventType) {
        return nanosSetting(eventType, "threshold");
    }

    public Optional<Duration> period(final String eventType) {
        return durationSetting(eventType, "period");
    }

    /** {@link #period} as nanoseconds, or {@link Nulls#LONG_NULL} when unknown (G-1.1). */
    public long periodNanos(final String eventType) {
        return nanosSetting(eventType, "period");
    }

    /**
     * The event's throttle ({@code "300/s"}) when one is set and is not "off": a throttled
     * event type is sampled, so not every occurrence is in the file.
     */
    public Optional<String> throttle(final String eventType) {
        return setting(eventType, "throttle").filter(v -> !v.isBlank() && !"off".equalsIgnoreCase(v.trim()));
    }

    private Optional<Duration> durationSetting(final String eventType, final String name) {
        final long nanos = nanosSetting(eventType, name);
        return nanos == Nulls.LONG_NULL ? Optional.empty() : Optional.of(Duration.ofNanos(nanos));
    }

    /** "everyChunk", "beginChunk", "endChunk" are periods without a duration: a sentinel, not an exception (G-5.1). */
    private long nanosSetting(final String eventType, final String name) {
        final Map<String, String> s = settings.get(eventType);
        final String value = s == null ? null : s.get(name);
        return value == null ? Nulls.LONG_NULL : Durations.parseNanosQuiet(value);
    }

    /** One setting of an event type as JFR wrote it: {@code name} has {@code value} from {@code atNanos} on. */
    public record Setting(long atNanos, String name, String value) {
    }
}
