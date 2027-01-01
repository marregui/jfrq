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
 *                    every analysis clips events to it ({@link #clip}) and takes rates over it
 * @param chunks      how many chunks the file holds
 * @param eventCounts events per type name, only for types present among those the pass
 *                    read (all of them for {@code info}, the subscribed ones otherwise), with 0 for a
 *                    type none of whose events was in the window and readable; iterates in type-name order
 * @param settings    per event type, setting name to value as JFR recorded it ({@code "10 ms"}), the
 *                    file's last; read on every pass, filtered or not; both levels iterate in name order
 * @param threads     every thread that appeared as an event thread in the events the pass read;
 *                    iterates in {@link ThreadRef#ORDER}
 * @param warnings    what limits the answers: structural problems with the file, as truncation or
 *                    chunks that do not follow one another (files joined); and events that could not
 *                    be read or that a sink failed on
 * @param fileSpan    the data span of the whole file, which {@code span} is unless a window was asked for
 * @param settingHistory per event type, each setting the file carries with when it was written, in time
 *                    order and kept only where its value changed: a setting can change between chunks,
 *                    which {@code settings} (the last value) hides. Every read below answers from it, and
 *                    from {@code settings} for a setting it does not hold. A value of {@code null} marks
 *                    a setting unknown from then on, as in a run's chunks before the first that wrote it
 * @param windowed    whether {@code --from} or {@code --to} was given: then {@code span} is a window, cut
 *                    at both edges, even where its bounds resolve to the whole file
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
        Map<String, List<Setting>> settingHistory,
        boolean windowed) {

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
        settingHistory.forEach((k, v) -> history.put(k, changesOnly(v)));
        settingHistory = Collections.unmodifiableMap(new LinkedHashMap<>(history));
    }

    /**
     * {@code settings} in time order, each kept only where its value differs from the one before it
     * of the same name: every chunk writes every setting again, and a long recording repeats the
     * same value thousands of times.
     */
    static List<Setting> changesOnly(final List<Setting> settings) {
        final Map<String, String> last = new HashMap<>();
        final List<Setting> out = new ArrayList<>();
        for (final Setting s : settings.stream().sorted(Comparator.comparingLong(Setting::atNanos)).toList()) {
            if (!last.containsKey(s.name()) || !Objects.equals(last.get(s.name()), s.value())) {
                out.add(s);
            }
            last.put(s.name(), s.value());
        }
        return List.copyOf(out);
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

    /** A recording read in a window wherever {@code span} is less than {@code fileSpan}. */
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

    /**
     * Whether {@code --from} or {@code --to} was given, whatever the bounds resolve to: a window
     * equal to {@link #fileSpan} is still a window, cut at both edges.
     */
    public boolean isWindowed() {
        return windowed;
    }

    /**
     * The part of {@code event} an analysis counts. A window ({@code --from}/{@code --to}) cuts it
     * to {@link #span}, at both edges. A whole read cuts it only where it crosses the span's start;
     * an event's time runs on ticks from its chunk's start and the headers' on the wall clock, so
     * the file can hold an event milliseconds outside the span the headers give, and:
     * <ul>
     *   <li>one wholly before the start counts whole: it cannot have ended before the recording
     *       began, so it is there only by the clocks' disagreement;</li>
     *   <li>one that crosses the start is cut at it: it may truly have begun before the
     *       recording;</li>
     *   <li>one that begins at or after the start counts whole, whatever its end: the span ends
     *       with the last chunk, and no event ends after the chunk that holds it, so any time past
     *       the end is the clocks' disagreement (a write at the end of a recording on Windows,
     *       whose wall clock ticks coarsely).</li>
     * </ul>
     * Returns {@code event} when nothing is cut.
     */
    public Interval clip(final Interval event) {
        if (isWindowed()) {
            return event.clampTo(span);
        }
        if (event.start() >= span.start() || event.end() <= span.start()) {
            return event;
        }
        return new Interval(span.start(), event.end());
    }

    /** What the answer covers, in the words it prints: {@code the window} or {@code the recording}. */
    public String spanName() {
        return isWindowed() ? "the window" : "the recording";
    }

    /** What the events {@link #clip} cut did, in the words the notes print: a window cuts at both edges. */
    public String clippedWhat() {
        return isWindowed() ? "began before the window or outlived it" : "began before the recording";
    }

    /** What the answer counts of the events {@link #clip} cut, in the words the notes print after {@link #clippedWhat}. */
    public String clippedRule() {
        return isWindowed() ? "only the part inside the window is counted" : "the time before its start is not counted";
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

    /**
     * The raw setting value in force at the end of the span, e.g.
     * {@code setting("jdk.JavaMonitorEnter", "threshold")}: the file's last, unless a window ends
     * before a later chunk changed it. The span ends before {@code --to}, so a value written at that
     * instant is not yet in force. A threshold, period or throttle is the last that applied while the
     * type was enabled ({@link #settingOver}), and none when it was off in all of the span: a value set
     * after the type was turned off applied to nothing. {@link #settingOver} has the values before it.
     */
    public Optional<String> setting(final String eventType, final String name) {
        if ("enabled".equals(name)) {
            return Optional.ofNullable(settingAt(eventType, name, span.end() > span.start() ? span.end() - 1
                    : span.end()));
        }
        final List<Setting> over = settingOver(eventType, name);
        return over.isEmpty() ? Optional.empty() : Optional.ofNullable(over.getLast().value());
    }

    /**
     * {@code true} when the event type was enabled at the end of the span ({@link #setting}). A
     * question about all of the span asks {@link #isEnabledThroughout} or {@link #isEnabledAnywhere}.
     */
    public boolean isEnabled(final String eventType) {
        return setting(eventType, "enabled").map(Boolean::parseBoolean).orElse(false);
    }

    /**
     * Whether the event type was enabled at {@code atNanos}: the last {@code enabled} setting
     * written at or before it, so a chunk recorded with the type off answers {@code false} though a
     * later chunk turned it on. A chunk writes its settings a moment after it starts (14 ms into a
     * JDK 25 recording), and they describe it from its start: {@link JfrReader} stamps them there, and
     * a history without that stamp reads its first value back to the span's start. Where the history
     * marks the setting unknown (chunks before the first that wrote it), {@code false}: not known on.
     * Two recordings in one JVM each write their own settings, and the last one written stands for both.
     */
    public boolean isEnabledAt(final String eventType, final long atNanos) {
        final String value = settingAt(eventType, "enabled", atNanos);
        return value != null && Boolean.parseBoolean(value);
    }

    /**
     * Whether it is unknown if the event type was on at {@code atNanos}: the file has the setting, and
     * the run there did not write it ({@link #isEnabledAt} answers {@code false}).
     */
    public boolean isUnknownAt(final String eventType, final long atNanos) {
        return settingAt(eventType, "enabled", atNanos) == null && !valuesOver(eventType, "enabled").isEmpty();
    }

    /**
     * {@link #thresholdNanos} in force at {@code atNanos}, as {@link #isEnabledAt} reads it, or
     * {@link Nulls#LONG_NULL} when the file has no threshold for the type.
     */
    public long thresholdNanosAt(final String eventType, final long atNanos) {
        final String value = settingAt(eventType, "threshold", atNanos);
        return value == null ? Nulls.LONG_NULL : Durations.parseNanosQuiet(value);
    }

    /**
     * Whether the event type was enabled at the start of the span and at every change inside it:
     * only then does a count of zero, or a life with no start event, mean what it says for all of it.
     * A part of the span where the setting is unknown is not known enabled.
     */
    public boolean isEnabledThroughout(final String eventType) {
        final List<Setting> over = settingOver(eventType, "enabled");
        for (final Setting s : over) {
            if (!Boolean.parseBoolean(s.value())) {
                return false;
            }
        }
        return !over.isEmpty();
    }

    /**
     * Whether the event type was known enabled anywhere in the span: at its start or at a change inside
     * it. A part where the setting is unknown ({@link #isUnknownAnywhere}) is neither on nor off.
     */
    public boolean isEnabledAnywhere(final String eventType) {
        for (final Setting s : settingOver(eventType, "enabled")) {
            if (Boolean.parseBoolean(s.value())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether the {@code name} setting of the event type is unknown in some part of the span: the file
     * has the setting, and the part was recorded by a run that did not write it ({@link Setting}).
     */
    public boolean isUnknownAnywhere(final String eventType, final String name) {
        for (final Setting s : valuesOver(eventType, name)) {
            if (s.value() == null) {
                return true;
            }
        }
        return false;
    }

    /**
     * The longest {@code period} of the event type in force anywhere in the span, or
     * {@link Nulls#LONG_NULL} when none is a duration. Where one sampler period has to stand for a
     * span the period changed in, the longest claims the least: a silence up to it may be the
     * sampler's own spacing, and a shorter one would call that spacing a stall in the part of the
     * span recorded at the longer period. A period that applied, with the type on, for less time than
     * itself spaced no two samples, and the silence it leaves is no longer than the time it applied:
     * it is passed over when that time is also shorter than {@code runPeriods} of the longest period
     * that did space samples, the distance at which the caller chains samples into one run (a sampler turned on
     * at 200 ms for 2 ms, then set to 10 ms, samples at 10 ms; at 200 ms for 150 ms between 20 ms and
     * 50 ms, it leaves a 150 ms silence that 50 ms would call a stall). When every period is passed
     * over, the longest stands. Only periods known where they were in force count: a part of the span
     * where the period is unknown has none.
     */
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


    /** How long in {@code [fromNanos, toNanos)} the event type was enabled; counted on where unknown. */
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

    /** Whether the event type was throttled ({@link #throttle}) anywhere in the span. */
    public boolean isThrottledAnywhere(final String eventType) {
        for (final Setting s : settingOver(eventType, "throttle")) {
            if (isThrottle(s.value())) {
                return true;
            }
        }
        return false;
    }

    /**
     * The values {@code name} of the event type took over the span while the type was enabled, in
     * time order, each stamped with where it starts to apply: the one in force at the span's start (or
     * where the type was first turned on), then each change. A threshold, period or throttle set while
     * the type was off applied to nothing, so it is left out; {@code enabled} itself is every value it
     * took. One element when the setting held throughout; empty when the file has no such setting,
     * the setting is unknown in all of the span, or the type was off in all of it. A {@code null}
     * value marks where the setting is unknown ({@link Setting}); a value applies where {@code enabled}
     * is unknown.
     */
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

    /** {@code values}, or none when no value in it is known. */
    private static List<Setting> known(final List<Setting> values) {
        for (final Setting s : values) {
            if (s.value() != null) {
                return values;
            }
        }
        return List.of();
    }

    /**
     * Every value {@code name} of the event type took over the span, enabled or not, {@code null} where
     * unknown: the one in force at its start, stamped with the span's start, then each change inside it.
     * Empty when the file has no such setting.
     */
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

    /**
     * {@code values} ({@link #settingOver}) in words, each from where it starts as an offset from the
     * file's start, {@code 20 ms from +0.000s, 0 ns from +1.250s}; the value alone when there is one.
     * A value not known reads {@code unknown}.
     */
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

    /** A setting value as a duration, {@code 20.0 ms}, when it is one; as JFR wrote it otherwise ({@code endChunk}). */
    public static String asDuration(final String value) {
        final long nanos = Durations.parseNanosQuiet(value);
        return nanos == Nulls.LONG_NULL ? value : Durations.format(nanos);
    }

    /**
     * The {@code name} setting of the event type in force at {@code atNanos}: the last written at or
     * before it, else the first written ({@link #isEnabledAt}); from {@code settings} when the history
     * has none of that name; {@code null} when the file has no such setting or it is unknown there.
     */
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
        return setting(eventType, "throttle").filter(RecordingInfo::isThrottle);
    }

    /** Whether a {@code throttle} value samples: set, and not "off". */
    public static boolean isThrottle(final String value) {
        return value != null && !value.isBlank() && !"off".equalsIgnoreCase(value.trim());
    }

    private Optional<Duration> durationSetting(final String eventType, final String name) {
        final long nanos = nanosSetting(eventType, name);
        return nanos == Nulls.LONG_NULL ? Optional.empty() : Optional.of(Duration.ofNanos(nanos));
    }

    /** "everyChunk", "beginChunk", "endChunk" are periods without a duration: a sentinel, not an exception (G-5.1). */
    private long nanosSetting(final String eventType, final String name) {
        final String value = setting(eventType, name).orElse(null);
        return value == null ? Nulls.LONG_NULL : Durations.parseNanosQuiet(value);
    }

    /**
     * One setting of an event type as JFR wrote it: {@code name} has {@code value} from {@code atNanos} on.
     * A chunk's settings are stamped at the chunk's start, which they describe; a {@code null} value
     * marks the setting unknown from {@code atNanos} on (chunks that did not write it).
     */
    public record Setting(long atNanos, String name, String value) {
    }
}
