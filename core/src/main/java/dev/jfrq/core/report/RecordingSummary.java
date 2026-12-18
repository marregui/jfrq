// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.report;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.LongFunction;

import dev.jfrq.core.coll.Nulls;
import dev.jfrq.core.health.HealthReport;
import dev.jfrq.core.health.ThreadCpu;
import dev.jfrq.core.jfr.Absent;
import dev.jfrq.core.jfr.RecordingInfo;
import dev.jfrq.core.model.Stack;
import dev.jfrq.core.model.ThreadRef;
import dev.jfrq.core.timeline.TimelineReport;
import dev.jfrq.core.util.Bytes;
import dev.jfrq.core.util.Durations;
import dev.jfrq.core.util.Glob;

/**
 * What {@code info} says about a recording besides its event counts, derived once for
 * both renderers so the text and the HTML report cannot drift apart: the settings that
 * decide what the file can show, and the thread names folded into the families that
 * {@code --thread} is written against.
 */
public final class RecordingSummary {

    private RecordingSummary() {
    }

    /**
     * Threads that differ only in the numbers a pool gives its workers. The four life counts
     * are {@link Nulls#INT_NULL} when the recording cannot say ({@link ThreadCensus}).
     *
     * @param name         the family, {@code pool-N-thread-N}
     * @param count        how many distinct threads are in it, seen in events or in the census
     * @param seen         how many of them appear as the thread of some event
     * @param virtual      how many of them are virtual threads, which no census covers
     * @param aliveAtStart how many were alive when the recording began
     * @param started      how many starts there were inside it (a thread can start more than once)
     * @param ended        how many ends
     * @param aliveAtEnd   how many were alive when it ended
     * @param attached     how many native code attached to the JVM ({@link ThreadCensus}); {@link Nulls#INT_NULL}
     *                     when the recording cannot say
     * @param cpu          the family's share of the JVM's CPUs across the window ({@link ThreadCpu}); NaN when the
     *                     recording cannot say, which it cannot for a thread outside the census either
     * @param example      the first of them in name order
     * @param alsoMatches  the other families the printed glob of this one selects threads of, by their printed
     *                     names: {@code probe-*-thread-*} selects {@code probe-3-thread-main}, since a glob cannot
     *                     tell a number from a name; empty for a family of one, printed as its literal name
     */
    public record Family(String name, int count, int seen, int virtual, int aliveAtStart, int started, int ended,
                         int aliveAtEnd, int attached, double cpu, String example, List<String> alsoMatches) {

        public Family {
            alsoMatches = List.copyOf(alsoMatches);
        }

        /** A family whose glob selects no other family. */
        public Family(final String name, final int count, final int seen, final int virtual, final int aliveAtStart,
                final int started, final int ended, final int aliveAtEnd, final int attached, final double cpu,
                final String example) {
            this(name, count, seen, virtual, aliveAtStart, started, ended, aliveAtEnd, attached, cpu, example,
                    List.of());
        }
    }

    /**
     * The setting in force for each of {@code types} that has one, as
     * {@code ExecutionSample 10.0 ms, NativeMethodSample 10.0 ms}: its threshold, else its
     * period, else its throttle. A type the settings say was disabled in all of the span is
     * {@code off}; one turned on or off inside it has where each state starts after its value,
     * {@code ExecutionSample 10.0 ms (on from +0.000s, off from +5.000s)}. Empty when none of
     * them has any, and when the recording holds no settings at all
     * ({@link RecordingInfo#hasSettings()} tells the two apart).
     */
    public static String settings(final RecordingInfo info, final String... types) {
        return list(info, false, types);
    }

    /**
     * The throttle in force for each of {@code types} that has one, as
     * {@code JavaExceptionThrow 300/s}, for the {@code Throttled} line: a type that is both
     * thresholded and throttled (a file read) has its threshold on the other line.
     */
    public static String throttles(final RecordingInfo info, final String... types) {
        return list(info, true, types);
    }

    private static String list(final RecordingInfo info, final boolean throttles, final String... types) {
        final StringBuilder sb = new StringBuilder();
        for (final String t : types) {
            final String value;
            final List<RecordingInfo.Setting> enabled = info.settingOver(t, "enabled");
            if (throttles) {
                value = info.isThrottledAnywhere(t) ? settingCell(info, t, "throttle") : "";
            } else if (!enabled.isEmpty() && !info.isEnabledAnywhere(t)) {
                // The settings say the type was disabled: that is an answer, unlike a type with none.
                value = "off";
            } else {
                final String inForce;
                if (info.threshold(t).isPresent() || isChanged(info, t, "threshold")) {
                    inForce = settingCell(info, t, "threshold");
                } else if (info.period(t).isPresent() || isChanged(info, t, "period")) {
                    inForce = settingCell(info, t, "period");
                } else {
                    // A throttle of "off" lets every event through: said as such, it would read as a disabled type.
                    inForce = info.setting(t, "throttle").map(v -> v.equals("off") ? "no limit" : v).orElse("");
                }
                if (enabled.size() > 1) {
                    final String onOff = info.inWords(enabled, v -> Boolean.parseBoolean(v) ? "on" : "off");
                    value = inForce.isEmpty() ? onOff : inForce + " (" + onOff + ")";
                } else {
                    value = inForce;
                }
            }
            if (value.isEmpty()) {
                continue;
            }
            if (!sb.isEmpty()) {
                sb.append(", ");
            }
            sb.append(t.startsWith("jdk.") ? t.substring("jdk.".length()) : t).append(' ').append(value);
        }
        return sb.toString();
    }

    /**
     * The {@code name} setting of the event type as a cell of the {@code info} table: {@code yes} or
     * {@code no} for {@code enabled}, a duration for {@code threshold} and {@code period}. When it
     * changed in the span, each value with where it starts ({@link RecordingInfo#inWords}), since the
     * last alone would describe the whole span by its end; empty when the type has no such setting.
     * Where the setting is unknown in part of the span, {@code unknown from +offset} among them, and
     * {@code unknown} alone where nothing of it is known.
     */
    public static String settingCell(final RecordingInfo info, final String type, final String name) {
        final List<RecordingInfo.Setting> over = info.settingOver(type, name);
        if (over.size() > 1) {
            return info.inWords(over, switch (name) {
                case "enabled" -> v -> Boolean.parseBoolean(v) ? "yes" : "no";
                case "threshold", "period" -> RecordingInfo::asDuration;
                default -> v -> v;
            });
        }
        if (over.isEmpty() && info.isUnknownAnywhere(type, name)) {
            return "unknown";
        }
        return switch (name) {
            case "enabled" -> info.settings().containsKey(type) ? (info.isEnabled(type) ? "yes" : "no") : "";
            case "threshold" -> info.threshold(type).map(Durations::format).orElse("");
            case "period" -> info.period(type).map(Durations::format).or(() -> info.setting(type, name)).orElse("");
            case "throttle" -> info.throttle(type).orElse("");
            default -> info.setting(type, name).orElse("");
        };
    }

    private static boolean isChanged(final RecordingInfo info, final String type, final String name) {
        return info.settingOver(type, name).size() > 1;
    }

    /**
     * Every event type enabled in some part of the span whose threshold suppresses something in
     * some part of it, in name order. A threshold
     * of zero lets every event through, so it is the absence of one: the JDK's own profiles set
     * it on dozens of types nobody chose, and listing those buried the handful that were chosen
     * under 41 entries. The zeroes are still in the per-type table, where they answer a
     * question about one event type rather than about the recording.
     */
    public static String[] thresholded(final RecordingInfo info) {
        final List<String> types = new ArrayList<>();
        for (final String type : info.settings().keySet()) {
            if (info.isEnabledAnywhere(type) && isThresholdAnywhere(info, type)) {
                types.add(type);
            }
        }
        return sorted(types);
    }

    /** Whether a threshold above zero was in force anywhere in the span: a later zero does not undo it. */
    private static boolean isThresholdAnywhere(final RecordingInfo info, final String type) {
        for (final RecordingInfo.Setting s : info.settingOver(type, "threshold")) {
            final long nanos = Durations.parseNanosQuiet(s.value());
            if (nanos != Nulls.LONG_NULL && nanos > 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * Every event type enabled and throttled in some part of the span: those are sampled, so the
     * file is not complete for them there.
     */
    public static String[] throttled(final RecordingInfo info) {
        final List<String> types = new ArrayList<>();
        for (final String type : info.settings().keySet()) {
            if (info.isEnabledAnywhere(type) && info.isThrottledAnywhere(type)) {
                types.add(type);
            }
        }
        return sorted(types);
    }

    /** Name order, because the settings come out of a hash map and two reports have to diff. */
    private static String[] sorted(final List<String> types) {
        types.sort(Comparator.naturalOrder());
        return types.toArray(new String[0]);
    }

    /**
     * The threads in the file, folded into families by the numbers a pool varies per worker,
     * the largest family first, then in family order: {@code --top} cuts the table, and a cut
     * in name order kept the Attach Listener and dropped the pools. {@code stalls} and {@code locks}
     * take a {@code --thread} glob and this is the only place that can say what to pass them.
     * The threads are those seen in events
     * and those only the census names: a thread parked through the whole window is in no
     * event, and is alive all the same. A family with a thread the census does not cover
     * ({@link ThreadCensus.Result#covered}: a virtual thread, a GC worker) has no life counts,
     * because zero would be a claim the recording does not make; without a census, a virtual
     * thread is the one kind known to be outside it.
     */
    public static List<Family> threadFamilies(final RecordingInfo info, final ThreadCensus.Result census) {
        final Set<ThreadRef> all = new HashSet<>(info.threads());
        addAll(all, census.aliveAtStart());
        addAll(all, census.started() == null ? null : census.started().keySet());
        addAll(all, census.ended() == null ? null : census.ended().keySet());
        addAll(all, census.aliveAtEnd());
        // Keyed by the glob, which escapes a literal '*', so 'pool-1-worker-N' and 'pool-3-worker-2' are
        // two families; keyed by family() they were one, as both fold to 'pool-N-worker-N'.
        final Map<String, List<ThreadRef>> families = new TreeMap<>();
        for (final ThreadRef t : all) {
            families.computeIfAbsent(glob(t.name()), _ -> new ArrayList<>()).add(t);
        }
        final List<Family> out = new ArrayList<>(families.size());
        for (final Map.Entry<String, List<ThreadRef>> e : families.entrySet()) {
            final List<ThreadRef> threads = e.getValue();
            threads.sort(ThreadRef.ORDER);
            boolean outside = false;
            int virtual = 0;
            double cpu = 0;
            boolean measured = false;
            for (final ThreadRef t : threads) {
                outside |= t.isVirtual() || census.covered() != null && !census.covered().contains(t);
                virtual += t.isVirtual() ? 1 : 0;
                final double share = census.cpu().of(t);
                measured |= !Double.isNaN(share);
                cpu += Double.isNaN(share) ? 0 : share;
            }
            out.add(new Family(family(threads.getFirst().name()), threads.size(), count(threads, info.threads()),
                    virtual,
                    outside ? Nulls.INT_NULL : count(threads, census.aliveAtStart()),
                    outside ? Nulls.INT_NULL : events(threads, census.started()),
                    outside ? Nulls.INT_NULL : events(threads, census.ended()),
                    outside ? Nulls.INT_NULL : count(threads, census.aliveAtEnd()),
                    outside ? Nulls.INT_NULL : count(threads, census.attached()),
                    // The readings stand on their own, census or not. A Java thread with none used under a
                    // millisecond a period; a family outside the census with none (a collector's threads,
                    // virtual threads) is not measured at all.
                    !census.cpu().isKnown() || outside && !measured ? Double.NaN : cpu, threads.getFirst().name(),
                    alsoMatches(e.getKey(), families)));
        }
        // Stable: equal counts keep the TreeMap's family order.
        out.sort(Comparator.comparingInt(Family::count).reversed());
        return out;
    }

    private static void addAll(final Set<ThreadRef> to, final Set<ThreadRef> from) {
        if (from != null) {
            to.addAll(from);
        }
    }

    /** How many of {@code threads} are in {@code set}; {@link Nulls#INT_NULL} when the set is unknown. */
    private static int count(final List<ThreadRef> threads, final Set<ThreadRef> set) {
        if (set == null) {
            return Nulls.INT_NULL;
        }
        int n = 0;
        for (final ThreadRef t : threads) {
            if (set.contains(t)) {
                n++;
            }
        }
        return n;
    }

    /** How many events {@code threads} have in {@code events}; {@link Nulls#INT_NULL} when unknown. */
    private static int events(final List<ThreadRef> threads, final Map<ThreadRef, Long> events) {
        if (events == null) {
            return Nulls.INT_NULL;
        }
        long n = 0;
        for (final ThreadRef t : threads) {
            n += events.getOrDefault(t, 0L);
        }
        return (int) n;
    }

    /**
     * The columns of the families table, both renderers': the life counts the recording can
     * say, and none it cannot; how many are virtual when any family has one, since their life
     * counts are dashes for that reason and a dash alone reads like a VM thread's; how many
     * native code attached when any was; the CPU when the recording has the threads' readings.
     */
    public static List<String> familyHeaders(final ThreadCensus.Result census, final List<Family> families) {
        final List<String> headers = new ArrayList<>(List.of("Family", "Threads", "Seen"));
        if (hasVirtual(families)) {
            headers.add("Virtual");
        }
        if (census.aliveAtStart() != null) {
            headers.add("At start");
        }
        if (census.started() != null) {
            headers.add("Started");
            headers.add("Ended");
        }
        if (census.aliveAtEnd() != null) {
            headers.add("At end");
        }
        if (hasAttached(families)) {
            headers.add("Attached");
        }
        if (census.cpu().isKnown()) {
            headers.add("CPU");
        }
        headers.add("Example");
        return headers;
    }

    /**
     * One family's row under {@link #familyHeaders}. Each is named by what {@code --thread}
     * takes to select it: a family of one by its thread, a larger one by its glob
     * ({@code event-loop-*}), with its first thread as the example.
     */
    public static Object[] familyCells(final Family f, final ThreadCensus.Result census, final List<Family> families) {
        final List<Object> cells = new ArrayList<>(11);
        cells.add(selector(f.example(), f.count()));
        cells.add(f.count());
        cells.add(f.seen());
        if (hasVirtual(families)) {
            cells.add(f.virtual() == 0 ? "" : f.virtual());
        }
        if (census.aliveAtStart() != null) {
            cells.add(cell(f.aliveAtStart()));
        }
        if (census.started() != null) {
            cells.add(cell(f.started()));
            cells.add(cell(f.ended()));
        }
        if (census.aliveAtEnd() != null) {
            cells.add(cell(f.aliveAtEnd()));
        }
        if (hasAttached(families)) {
            cells.add(f.attached() == 0 ? "" : cell(f.attached()));
        }
        if (census.cpu().isKnown()) {
            cells.add(Double.isNaN(f.cpu()) ? "—" : String.format(Locale.ROOT, "%.1f%%", f.cpu() * 100));
        }
        cells.add(f.count() > 1 ? f.example() : "");
        return cells.toArray();
    }

    /** Whether any family has a thread native code attached: the table then has a column for them. */
    public static boolean hasAttached(final List<Family> families) {
        for (final Family f : families) {
            if (f.attached() > 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * What the families table's own columns mean, as both renderers print them under it: one
     * line per column that needs one, none when the table has neither column.
     */
    public static List<String> familyNotes(final ThreadCensus.Result census, final List<Family> families) {
        final List<String> notes = new ArrayList<>(2);
        if (hasAttached(families)) {
            notes.add("Attached: threads native code attached to the JVM (JNI AttachCurrentThread, an upcall); their "
                    + "starts carry no stack and no parent thread. Each attach is a thread of its own, so a library "
                    + "that attaches for every callback starts one each time. The java launcher attaches main.");
        }
        for (final Family f : families) {
            if (!f.alsoMatches().isEmpty()) {
                notes.add(alsoMatchesNote(glob(f.example()), f.alsoMatches()));
            }
        }
        if (census.cpu().isKnown()) {
            notes.add("CPU: the share of the JVM's CPUs (the machine's, unless -XX:ActiveProcessorCount, a container "
                    + "limit or a CPU affinity mask sets fewer) across the window, from jdk.ThreadCPULoad"
                    + HealthReport.leftOut(census.cpu().leftOut()) + ". A dash is a family the JVM does not measure "
                    + "(the collector's threads, virtual threads).");
        }
        return notes;
    }

    /**
     * Fills, per family glob of {@code familyThreads}, its threads in {@link ThreadRef#ORDER} into {@code members}
     * and what {@code --thread} takes to select it ({@link #selector}) into {@code selectors}.
     */
    public static void selectors(final Map<String, Set<ThreadRef>> familyThreads,
            final Map<String, List<ThreadRef>> members, final Map<String, String> selectors) {
        for (final Map.Entry<String, Set<ThreadRef>> e : familyThreads.entrySet()) {
            final List<ThreadRef> sorted = new ArrayList<>(e.getValue());
            sorted.sort(ThreadRef.ORDER);
            members.put(e.getKey(), sorted);
            selectors.put(e.getKey(), selector(sorted.getFirst().name(), sorted.size()));
        }
    }

    /**
     * What {@code --thread} takes to select a family of {@code count} threads whose first is
     * {@code example}: a family of one by its thread's name, a larger one by its glob
     * ({@code event-loop-*}). {@code info}, {@code hot} and {@code procs} print a family by it.
     */
    public static String selector(final String example, final int count) {
        return count > 1 ? glob(example) : literal(example);
    }

    /** The note under a family table for a family whose glob also selects threads of {@code also}. */
    public static String alsoMatchesNote(final String selector, final List<String> also) {
        return selector + " also matches " + String.join(", ", also)
                + " (a glob cannot tell a number from a name); name the threads to select one family alone.";
    }

    /**
     * The other families of {@code families}, keyed by {@link #glob}, that the glob {@code key}
     * selects a thread of, by their printed names ({@link #selector}); every thread of every
     * other family is tried, not one example. None for a family of one, printed literally.
     */
    public static List<String> alsoMatches(final String key, final Map<String, List<ThreadRef>> families) {
        if (families.get(key).size() == 1) {
            return List.of();
        }
        final Glob glob = Glob.of(key);
        final List<String> also = new ArrayList<>();
        for (final Map.Entry<String, List<ThreadRef>> other : families.entrySet()) {
            if (other.getKey().equals(key)) {
                continue;
            }
            for (final ThreadRef t : other.getValue()) {
                if (glob.test(t.name())) {
                    also.add(other.getValue().size() > 1 ? other.getKey()
                            : literal(other.getValue().getFirst().name()));
                    break;
                }
            }
        }
        return also;
    }

    /** The windows {@link #starts} reports the busiest of: a burst, and a sustained second. */
    static final long BURST_NANOS = 100_000_000L;
    static final long SECOND_NANOS = 1_000_000_000L;

    /**
     * How the threads {@code glob} matches were started: when, how fast at the busiest, and by
     * which code. A pool that makes one thread per task when none is idle shows as a count of
     * starts far above its size and a burst of them in a hundred milliseconds; the code that
     * submitted the tasks is the creator. The creator is the innermost frame outside the JDK in
     * the starting thread's stack, the same rule {@code alloc}'s site table uses, since the frames
     * above it ({@code Thread.start}, a pool's {@code addWorker}) are the same for every pool.
     *
     * @param top creators listed, the most starts first
     */
    public static Starts starts(final ThreadCensus.Result census, final Glob glob, final int top) {
        final List<Long> times = new ArrayList<>();
        final Map<String, Creator.Builder> creators = new LinkedHashMap<>();
        final Set<ThreadRef> threads = new HashSet<>();
        int attached = 0;
        for (final ThreadCensus.Start s : census.startEvents()) {
            if (!glob.test(s.thread().name())) {
                continue;
            }
            times.add(s.time());
            threads.add(s.thread());
            attached += s.isAttached() ? 1 : 0;
            final Stack stack = s.stack();
            int from = 0;
            while (from < stack.depth() && stack.frameQuick(from).isJdk()) {
                from++;
            }
            if (from == stack.depth()) {
                from = 0;
            }
            final String site = s.isAttached() ? ATTACHED : stack.isEmpty() ? NO_STACK : stack.frameQuick(from).stableName();
            final int below = from;
            creators.computeIfAbsent(site, k -> new Creator.Builder(k, below == 0 ? stack
                    : new Stack(stack.frames().subList(below, stack.depth()), stack.isTruncated()))).add(s.parent());
        }
        final int n = times.size();
        final List<Creator> rows = new ArrayList<>(creators.size());
        for (final Creator.Builder b : creators.values()) {
            rows.add(b.build(n));
        }
        rows.sort(Comparator.comparingInt(Creator::starts).reversed().thenComparing(Creator::site));
        return new Starts(glob.toString(), threads.size(), n, attached, n == 0 ? Nulls.LONG_NULL : times.getFirst(),
                n == 0 ? Nulls.LONG_NULL : times.getLast(), peak(times, BURST_NANOS), peak(times, SECOND_NANOS),
                rows.size() > top ? List.copyOf(rows.subList(0, top)) : rows, rows.size());
    }

    /**
     * A name for each recording that tells it from the others: its file name, or as many of the
     * directories above it as it takes. Three nodes' recordings are often all {@code node.jfr},
     * in a directory per node.
     */
    public static List<String> labels(final List<Path> files) {
        int depth = 1;
        while (true) {
            final List<String> labels = new ArrayList<>(files.size());
            final Set<String> seen = new HashSet<>();
            boolean distinct = true;
            boolean deeper = false;
            for (final Path f : files) {
                final Path p = f.toAbsolutePath().normalize();
                final int n = p.getNameCount();
                final String label = p.subpath(Math.max(0, n - depth), n).toString();
                labels.add(label);
                distinct &= seen.add(label);
                deeper |= n > depth;
            }
            if (distinct) {
                return labels;
            }
            if (!deeper) {
                // The same file given twice cannot be told apart by a suffix; its whole path can.
                final List<String> whole = new ArrayList<>(files.size());
                for (final Path f : files) {
                    whole.add(f.toAbsolutePath().normalize().toString());
                }
                return whole;
            }
            depth++;
        }
    }

    /**
     * The part of the recording {@code --from}/{@code --to} chose, as both renderers print it:
     * {@code +30.000s 15:15:08.631Z to +60.000s 15:15:38.631Z, 30.0 s of 2m22s}, in offsets
     * that paste back into the options.
     */
    public static String window(final RecordingInfo info) {
        return Durations.at(info.startNanos(), info.originNanos()) + " to " + Durations.at(info.endNanos(),
                info.originNanos()) + ", " + Durations.format(info.span().duration()) + " of "
                + Durations.format(info.fileSpan().duration());
    }

    /** Where an absence was looked for: {@code in the window} under {@code --from}/{@code --to}. */
    public static String scope(final RecordingInfo info) {
        return "in " + info.spanName();
    }

    /** What a creator is, in the words both renderers print above them. */
    public static final String CREATOR_RULE = "the innermost frame outside the JDK in the stack of the thread that "
            + "started it";

    /**
     * {@code 2155 starts of 2155 threads from +5.200s 11:37:19.748Z to +1056.0s ...}, as both
     * renderers print it; says so when there were none.
     */
    public static String startsLine(final Starts s, final RecordingInfo info) {
        final long recordingStart = info.originNanos();
        if (s.starts() == 0) {
            return "no jdk.ThreadStart of a thread matching " + s.glob() + " " + scope(info);
        }
        return s.starts() + (s.starts() == 1 ? " start" : " starts") + " of " + s.threads()
                + (s.threads() == 1 ? " thread" : " threads") + ", from " + Durations.at(s.firstNanos(), recordingStart)
                + " to " + Durations.at(s.lastNanos(), recordingStart)
                + (s.attached() == 0 ? "" : "; " + s.attached() + " attached from native code");
    }

    /** {@code 470 in 100 ms from +301.285s 12:41:00.064Z; 571 in 1.00 s from ...}, as both renderers print it. */
    public static String peaksLine(final Starts s, final long recordingStart) {
        return peak(s.burst(), recordingStart) + "; " + peak(s.second(), recordingStart);
    }

    private static String peak(final Peak p, final long recordingStart) {
        return p.count() + " in " + Durations.format(p.windowNanos()) + " from " + Durations.at(p.startNanos(), recordingStart);
    }

    /** What the marks of a {@code timeline} cell mean, in the words both renderers print under the table. */
    public static final String TIMELINE_LEGEND = "~ partial evidence: recorded over part of the bucket only, one of "
            + "the column's event types off, or estimated; off: not recorded, which is not zero";

    /**
     * A {@code timeline} row as both renderers print it: {@code from}, then each quantity in its
     * unit, {@code off} where its events were not recorded over the bucket (which is not 0) and
     * marked {@code ~} where its evidence is partial.
     */
    public static Object[] timelineCells(final String from, final TimelineReport.Row row) {
        return new Object[] {from, timelineCell(row.cpuSamples(), Long::toString),
                timelineCell(row.gcPauseNanos(), Durations::format), timelineCell(row.allocationBytes(), Bytes::format),
                timelineCell(row.lockWaitNanos(), Durations::format)};
    }

    static String timelineCell(final TimelineReport.Cell cell, final LongFunction<String> format) {
        if (cell.isOff()) {
            return "off";
        }
        return (cell.isPartial() ? "~" : "") + format.apply(cell.value());
    }

    /** What a creator row says for a thread native code attached: its start has no stack to name a site. */
    public static final String ATTACHED = "<attached from native code>";
    /** What a creator row says for a start recorded without its stack. */
    public static final String NO_STACK = Absent.NO_STACK;

    /** The most starts in any window of {@code width}, and when that window began; times ascending. */
    static Peak peak(final List<Long> times, final long width) {
        int best = 0;
        long at = Nulls.LONG_NULL;
        for (int i = 0, j = 0, n = times.size(); j < n; j++) {
            while (times.get(j) - times.get(i) >= width) {
                i++;
            }
            if (j - i + 1 > best) {
                best = j - i + 1;
                at = times.get(i);
            }
        }
        return new Peak(width, best, at);
    }

    /**
     * {@link #starts}' answer.
     *
     * @param glob         the {@code --thread} patterns, as given
     * @param threads      the distinct threads started
     * @param starts       the starts; a thread can start more than once (the JVM's compiler threads)
     * @param attached     how many of them were native code attaching a thread
     * @param firstNanos   the first start, epoch nanoseconds; {@link Nulls#LONG_NULL} with none
     * @param lastNanos    the last
     * @param burst        the most starts in a hundred milliseconds
     * @param second       the most in a second
     * @param creators     at most {@code top} of them, the most starts first
     * @param creatorsFound how many there were
     */
    public record Starts(String glob, int threads, int starts, int attached, long firstNanos, long lastNanos,
                         Peak burst, Peak second, List<Creator> creators, int creatorsFound) {

        public Starts {
            creators = List.copyOf(creators);
        }
    }

    /**
     * @param windowNanos how wide the window is
     * @param count       the most starts in one window of that width
     * @param startNanos  when the first such window began, epoch nanoseconds; {@link Nulls#LONG_NULL} with none
     */
    public record Peak(long windowNanos, int count, long startNanos) {
    }

    /**
     * @param site    the innermost frame outside the JDK in the starting thread's stack, as
     *                {@code package.Class.method}; {@link #ATTACHED} or {@link #NO_STACK} without one
     * @param starts  how many starts it made
     * @param share   of all the starts
     * @param parents the threads that ran it, in {@link ThreadRef#ORDER}: the renderers print and fold
     *                them in the order they iterate, so a set salted per JVM printed differently on
     *                every run. The order is fixed here, not in {@link #threadNames}, because lock
     *                waiters and owners reach that method in the order they were seen, which it keeps
     * @param stack   the first stack seen there, from the site down: the frames above it start a thread
     *                the same way for every pool
     */
    public record Creator(String site, int starts, double share, Set<ThreadRef> parents, Stack stack) {

        public Creator {
            parents = ThreadRef.ordered(parents);
        }

        private static final class Builder {
            private final String site;
            private final Stack stack;
            private final Set<ThreadRef> parents = new HashSet<>();
            private int starts;

            Builder(final String site, final Stack stack) {
                this.site = site;
                this.stack = stack;
            }

            void add(final ThreadRef parent) {
                starts++;
                if (parent != null) {
                    parents.add(parent);
                }
            }

            Creator build(final int total) {
                return new Creator(site, starts, total == 0 ? 0 : (double) starts / total, parents, stack);
            }
        }
    }

    /** Whether any family has a virtual thread: the table then has a column for them. */
    public static boolean hasVirtual(final List<Family> families) {
        for (final Family f : families) {
            if (f.virtual() > 0) {
                return true;
            }
        }
        return false;
    }

    /** An unknown count prints as a dash, as an unknown cadence does. */
    private static Object cell(final int value) {
        return value == Nulls.INT_NULL ? "—" : value;
    }

    /**
     * The census as one line, {@code platform threads: 117 alive at start, 58 started, 58 ended,
     * 117 alive at end}, leaving out what the recording cannot say; empty when it can say none of it.
     */
    public static String lives(final ThreadCensus.Result census) {
        final StringBuilder sb = new StringBuilder();
        life(sb, census.aliveAtStart() == null ? Nulls.LONG_NULL : census.aliveAtStart().size(), "alive at start");
        life(sb, census.starts(), "started");
        life(sb, census.ends(), "ended");
        life(sb, census.aliveAtEnd() == null ? Nulls.LONG_NULL : census.aliveAtEnd().size(), "alive at end");
        return sb.isEmpty() ? "" : "platform threads: " + sb;
    }

    private static void life(final StringBuilder sb, final long count, final String label) {
        if (count != Nulls.LONG_NULL) {
            sb.append(sb.isEmpty() ? "" : ", ").append(count).append(' ').append(label);
        }
    }

    /**
     * Thread names for a table cell or a line, as every renderer prints them: all of them when
     * they are at most {@code shown}; otherwise the threads of one pool are one entry,
     * {@code ForkJoinPool.commonPool-worker-* (11 threads)}, named by the glob {@code --thread}
     * selects them with, as the families table names it, and the entries past {@code shown} are
     * counted. Four workers of one pool by name made a
     * 251-character row that still said "+7 more"; two event loops folded into a pattern lost
     * the names for nothing.
     */
    public static String threadNames(final Collection<ThreadRef> threads, final int shown) {
        final List<String> entries = new ArrayList<>(threads.size());
        if (threads.size() <= shown) {
            for (final ThreadRef t : threads) {
                entries.add(t.name());
            }
        } else {
            // Grouped by the glob itself, as the families table is: folding to N would put
            // pool-N-worker-3 and pool-1-worker-N in one entry no glob selects whole.
            final Map<String, List<String>> families = new LinkedHashMap<>();
            for (final ThreadRef t : threads) {
                families.computeIfAbsent(glob(t.name()), _ -> new ArrayList<>()).add(t.name());
            }
            for (final Map.Entry<String, List<String>> f : families.entrySet()) {
                final List<String> members = f.getValue();
                if (members.size() == 1) {
                    entries.add(members.getFirst());
                } else if (reachesAnother(f.getKey(), families)) {
                    // pool-*-worker-N also selects pool-N-worker-N: the names, then, not a glob that
                    // selects more threads than it counts.
                    entries.addAll(members);
                } else {
                    entries.add(f.getKey() + " (" + members.size() + " threads)");
                }
            }
        }
        final StringBuilder sb = new StringBuilder();
        for (int i = 0, n = entries.size(); i < n; i++) {
            if (i == shown) {
                sb.append(" (+").append(n - i).append(" more)");
                break;
            }
            sb.append(i > 0 ? ", " : "").append(entries.get(i));
        }
        return sb.toString();
    }

    /** Whether the glob {@code key} selects a thread of a group other than its own. */
    private static boolean reachesAnother(final String key, final Map<String, List<String>> groups) {
        final Glob glob = Glob.of(key);
        for (final Map.Entry<String, List<String>> other : groups.entrySet()) {
            if (!other.getKey().equals(key)) {
                for (final String name : other.getValue()) {
                    if (glob.test(name)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * {@code milo-shared-thread-pool-17} and {@code pool-36-thread-2} are one family each:
     * the trailing run of digits, and any digits between two separators, are what a pool
     * varies per worker.
     */
    public static String family(final String name) {
        return fold(name, 'N');
    }

    /**
     * The {@code --thread} glob that matches every thread of {@code name}'s family:
     * {@code pool-*-thread-*}. The same fold as {@link #family}, with a wildcard where the
     * family has {@code N}, so a name that has a capital N of its own keeps it, over the
     * name made {@link #literal}.
     */
    public static String glob(final String name) {
        return fold(literal(name), '*');
    }

    /**
     * {@code name} as a glob that matches it and nothing else: its metacharacters and commas
     * escaped, and whitespace at either end put in a class ({@code [ ]}), since a glob's parts
     * are trimmed.
     */
    public static String literal(final String name) {
        final StringBuilder sb = new StringBuilder(name.length() + 4);
        for (int i = 0, n = name.length(); i < n; i++) {
            final char c = name.charAt(i);
            if (c == '*' || c == '?' || c == '[' || c == ']' || c == '\\' || c == ',') {
                sb.append('\\').append(c);
            } else if (Character.isWhitespace(c) && (i == 0 || i == n - 1)) {
                sb.append('[').append(c).append(']');
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String fold(final String name, final char wildcard) {
        final StringBuilder sb = new StringBuilder(name.length());
        boolean digits = false;
        for (int i = 0, n = name.length(); i < n; i++) {
            final char c = name.charAt(i);
            if (c >= '0' && c <= '9') {
                digits = true;
                continue;
            }
            if (digits) {
                sb.append(wildcard);
                digits = false;
            }
            sb.append(c);
        }
        if (digits) {
            sb.append(wildcard);
        }
        return sb.toString();
    }
}
