// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.io;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

import dev.jfrq.core.jfr.EventKinds;
import dev.jfrq.core.jfr.OutsideSpan;
import dev.jfrq.core.jfr.RecordingInfo;
import dev.jfrq.core.report.RecordingSummary;
import dev.jfrq.core.report.Series;
import dev.jfrq.core.util.Bytes;
import dev.jfrq.core.util.Count;
import dev.jfrq.core.util.Durations;

/**
 * The file and socket operations the recording holds, from {@code jdk.FileRead}, {@code jdk.FileWrite},
 * {@code jdk.SocketRead} and {@code jdk.SocketWrite}: by target (a file's path, a socket's
 * {@code host:port}) per kind, by thread family and by site. Every time counts only the part inside the
 * recording's span; an operation's bytes count whole. Every list is ranked by time, most first, then by
 * name.
 *
 * <p>These events record only operations at least as long as their threshold and, where the recording
 * throttles them, a sample of those at most their throttle per second, so the totals are what was recorded,
 * never all of the JVM's I/O.
 *
 * @param info       the recording
 * @param siteKey    what a site is, in the words the report prints ({@code SiteKey.description})
 * @param minNanos   the shortest operation reported, by its time inside the span ({@code --min}); 0 reports all
 * @param eventsRead the file and socket events read, before {@code --thread} and {@code --min}
 * @param clipped    how many reported operations {@link RecordingInfo#clip} cut
 * @param outside    the reported operations a whole read counted with time outside the span the file states
 * @param totals     time, operations and bytes per kind, in {@link Kind} order, a kind with none included
 * @param targets    the operations by kind and target: kinds in {@link Kind} order, each kind's targets ranked
 * @param families   the operations by the family of the thread that made them
 * @param sites      the operations by the frame a site key names in their stack, over every kind and target
 */
public record IoReport(RecordingInfo info, String siteKey, long minNanos, long eventsRead, long clipped,
        OutsideSpan outside, List<Total> totals, List<Target> targets, List<Family> families, List<Site> sites) {

    /** Threads listed beside each target by text and HTML; the rest are summed as one entry. */
    public static final int SHOWN = 3;

    /** The four event types, in {@link Kind} order. */
    public static final List<String> TYPES = List.of(Kind.FILE_READ.eventType(), Kind.FILE_WRITE.eventType(),
            Kind.SOCKET_READ.eventType(), Kind.SOCKET_WRITE.eventType());

    /** Every operation reported, over the four kinds. */
    public long operations() {
        long n = 0;
        for (final Total t : totals) {
            n += t.operations();
        }
        return n;
    }

    /** The targets of one kind, ranked. */
    public List<Target> targets(final Kind kind) {
        final List<Target> of = new ArrayList<>();
        for (final Target t : targets) {
            if (t.kind() == kind) {
                of.add(t);
            }
        }
        return of;
    }

    /**
     * The {@code limit} targets with the most time over every kind, most first, then by kind and target: the
     * columns of the timeline text and HTML draw.
     */
    public List<Target> busiest(final int limit) {
        final List<Target> ranked = new ArrayList<>(targets);
        ranked.sort(Comparator.comparingLong(Target::totalNanos).reversed().thenComparing(Target::kind)
                .thenComparing(Target::target));
        return List.copyOf(ranked.subList(0, Math.min(limit, ranked.size())));
    }

    /**
     * What text and HTML print on the totals line: each kind's time, operations and bytes,
     * {@code file read 12.0 ms, 3 ops, 12.0 KB; file write none; socket read off; ...}, where
     * {@code off} is a kind whose event was not enabled anywhere in the span.
     */
    public String totalsLine() {
        final StringBuilder sb = new StringBuilder();
        for (final Total t : totals) {
            sb.append(sb.isEmpty() ? "" : "; ").append(t.kind().label()).append(' ');
            if (t.operations() > 0) {
                sb.append(measure(t.totalNanos(), t.operations(), t.bytes()));
            } else {
                sb.append(isOff(t.kind().eventType()) ? "off" : "none");
            }
        }
        return sb.toString();
    }

    /** {@code 12.0 ms, 3 ops, 12.0 KB}, as every row of text and HTML puts it. */
    public static String measure(final long totalNanos, final long operations, final long bytes) {
        return Durations.format(totalNanos) + ", " + operations + (operations == 1 ? " op, " : " ops, ")
                + Bytes.format(bytes);
    }

    /** What text and HTML say beside the totals: they are what the thresholds and throttles let through. */
    public String recordedNote() {
        return "only operations at least as long as each event's threshold, and within its throttle, are recorded: "
                + "these totals are not all of the JVM's file and socket I/O"
                + (minNanos > 0 ? "; each operation here took at least " + Durations.format(minNanos) : "");
    }

    /** What text and HTML say of the {@link #clipped} operations; only printed when there are any. */
    public String clippedNote() {
        return clipped + (clipped == 1 ? " operation " : " operations ") + info.clippedWhat()
                + "; " + info.clippedRule() + ", and its bytes whole";
    }

    /**
     * What text and HTML say when no operation is reported: the filters left none of the events
     * read; or none was recorded, with the event types that were off and the setting that turns
     * them on, and the thresholds in force for the others and the setting that records every
     * operation: their throttles lifted too where one was set, or for every type when the recording
     * does not say.
     */
    public String noOperations() {
        if (eventsRead > 0) {
            return "No file or socket operations of the threads selected: " + eventsRead
                    + (eventsRead == 1 ? " event was" : " events were") + " read, and --thread and --min leave "
                    + "none of them; 'jfrq io' without them lists what is there.";
        }
        final List<String> off = new ArrayList<>();
        final List<String> on = new ArrayList<>();
        for (final String type : TYPES) {
            (isOff(type) ? off : on).add(type);
        }
        final StringBuilder sb = new StringBuilder("No file or socket operations recorded.");
        if (!off.isEmpty()) {
            sb.append(off.size() == TYPES.size() ? " All four events were off: " : " Off in this recording: ")
                    .append(String.join(", ", off)).append("; ").append(settingFor(off, "enabled=true"))
                    .append(off.size() == 1 ? " records it." : " record them.");
        }
        if (!on.isEmpty()) {
            sb.append(' ').append(String.join(", ", on)).append(" record only operations at least as long as ")
                    .append(on.size() == 1 ? "its threshold (" : "their threshold (")
                    .append(info.hasSettings()
                            ? "in this recording: " + RecordingSummary.settings(info, on.toArray(String[]::new))
                            : "this recording does not say which was in force")
                    .append(')');
            // A throttle caps how many of those over the threshold are kept: a zero threshold alone leaves it.
            // With no settings any of them may have one, so the advice lifts every one's.
            final List<String> throttled = new ArrayList<>();
            for (final String type : on) {
                if (!info.hasSettings() || info.isThrottledAnywhere(type)) {
                    throttled.add(type);
                }
            }
            if (!info.hasSettings()) {
                sb.append(", and ").append(on.size() == 1 ? "its throttle, if set, keeps" : "their throttles, if set, "
                        + "keep").append(" at most a rate of them");
            } else if (!throttled.isEmpty()) {
                sb.append(", and ").append(String.join(", ", throttled))
                        .append(throttled.size() == 1 ? " keeps" : " keep").append(" at most a rate of them (")
                        .append(RecordingSummary.throttles(info, throttled.toArray(String[]::new))).append(')');
            }
            sb.append("; ").append(settingFor(on, "threshold=0ms"));
            if (!throttled.isEmpty()) {
                sb.append(',').append(settingFor(throttled, "throttle=off"));
            }
            sb.append(" records every one.");
        }
        return sb.toString();
    }

    /**
     * {@code jdk.FileRead#threshold=0ms,jdk.FileWrite#threshold=0ms}: {@code setting} for each of
     * {@code types}, joined as one {@code -XX:StartFlightRecording} option list takes them.
     */
    private static String settingFor(final List<String> types, final String setting) {
        final List<String> each = new ArrayList<>(types.size());
        for (final String type : types) {
            each.add(type + "#" + setting);
        }
        return String.join(",", each);
    }

    /**
     * What text and HTML say when any of the four event types was throttled somewhere in the span: its
     * operations are a sample of those over the threshold, so its figures are the sample's; empty when
     * none was.
     */
    public String sampledNote() {
        final List<String> throttled = new ArrayList<>();
        for (final String type : TYPES) {
            if (info.isThrottledAnywhere(type)) {
                throttled.add(type);
            }
        }
        if (throttled.isEmpty()) {
            return "";
        }
        final boolean one = throttled.size() == 1;
        return String.join(", ", throttled) + (one ? " was" : " were") + " throttled: "
                + (one ? "its" : "their") + " operations are a sample of those over the threshold, and "
                + (one ? "its" : "their") + " operations, time and bytes here are the sample's, not every operation's";
    }

    /** Whether the recording says {@code type} was not enabled anywhere in the span; unknown is not off. */
    private boolean isOff(final String type) {
        return info.hasSettings() && !info.isEnabledAnywhere(type) && !info.isUnknownAnywhere(type, "enabled");
    }

    /** The event an operation came from; JSON names it by the constant's name. */
    public enum Kind {
        /** {@code jdk.FileRead}. */
        FILE_READ(EventKinds.FILE_READ),
        /** {@code jdk.FileWrite}. */
        FILE_WRITE(EventKinds.FILE_WRITE),
        /** {@code jdk.SocketRead}. */
        SOCKET_READ(EventKinds.SOCKET_READ),
        /** {@code jdk.SocketWrite}. */
        SOCKET_WRITE(EventKinds.SOCKET_WRITE);

        private final int eventKind;

        Kind(final int eventKind) {
            this.eventKind = eventKind;
        }

        /** {@code jdk.FileRead} and the rest. */
        public String eventType() {
            return EventKinds.nameOf(eventKind);
        }

        /** {@code file read} and the rest, as the report prints it. */
        public String label() {
            return name().toLowerCase(Locale.ROOT).replace('_', ' ');
        }
    }

    /**
     * One kind's operations.
     *
     * @param kind       the event type
     * @param totalNanos their time
     * @param operations how many
     * @param bytes      their bytes
     */
    public record Total(Kind kind, long totalNanos, long operations, long bytes) {
    }

    /**
     * One target of one kind.
     *
     * @param kind       the event type
     * @param target     the file's path, or the socket's {@code host:port} (its address when the event names
     *                   no host)
     * @param totalNanos its operations' time
     * @param operations how many
     * @param bytes      their bytes
     * @param maxNanos   the longest single operation
     * @param threads    its operations by thread family, named as {@link Family#name}, a count each
     * @param sites      its operations by site
     * @param timeline   its operations' time per {@code --bucket}, the time each one counts split across the
     *                   buckets it overlaps, any part outside the span in the bucket at that end: the buckets add
     *                   up to {@code totalNanos}
     */
    public record Target(Kind kind, String target, long totalNanos, long operations, long bytes, long maxNanos,
            List<Count> threads, List<Site> sites, Series timeline) {
    }

    /**
     * The frame a site key names in the stacks of a group of operations.
     *
     * @param frame      {@code pkg.Class.method}, or {@code SiteKey.NO_STACK}
     * @param totalNanos their time
     * @param operations how many
     * @param bytes      their bytes
     */
    public record Site(String frame, long totalNanos, long operations, long bytes) {
    }

    /**
     * One thread family (the threads of one {@code RecordingSummary.glob}) and its operations.
     *
     * @param name        what {@code --thread} takes to select it ({@code RecordingSummary.selector})
     * @param threads     how many of its threads made an operation reported
     * @param totalNanos  their time
     * @param operations  how many
     * @param bytes       their bytes
     * @param alsoMatches the other families its name also selects a thread of, by their names; empty for most
     */
    public record Family(String name, int threads, long totalNanos, long operations, long bytes,
            List<String> alsoMatches) {
    }
}
