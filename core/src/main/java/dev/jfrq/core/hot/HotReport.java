// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.hot;

import java.time.Instant;
import java.util.List;

import dev.jfrq.core.jfr.EventKinds;
import dev.jfrq.core.jfr.RecordingInfo;
import dev.jfrq.core.model.SiteKey;
import dev.jfrq.core.report.Series;
import dev.jfrq.core.util.Count;

/**
 * Where the CPU went, from {@code jdk.ExecutionSample}: every list ranked by samples, most first,
 * then by name. A sample is a thread found running Java code; its share of all samples is its
 * share of the Java threads' CPU as the sampler saw it ({@code docs/design/hot.md}). From
 * {@code jdk.NativeMethodSample} ({@link #isNative}) a sample is a thread found in native code,
 * running or blocked, so a share is of the time threads sat there, not of CPU.
 *
 * @param info        the recording
 * @param event       the event type the samples are: {@code jdk.ExecutionSample} or {@code jdk.NativeMethodSample}
 * @param samples     every sample of {@code event} read
 * @param siteKey     what a site is, in the words the report prints ({@code SiteKey.description})
 * @param timeline    every family's samples per bucket, over the window: its buckets are every
 *                    {@link Group#timeline}'s
 * @param groups      the thread families
 * @param leaves      the innermost frame of every sample, across families, with its samples
 */
public record HotReport(RecordingInfo info, String event, long samples, String siteKey, Series timeline,
        List<Group> groups, List<Count> leaves) {

    /** Families given a column of their own in the timeline, beside the total. */
    public static final int TIMELINE_GROUPS = 5;

    /** What a native sample is, in the words every output's header uses. */
    private static final String NATIVE_SAMPLES = "native samples (where threads sat in native code; not CPU)";

    private static final String NATIVE_METHOD_SAMPLE = EventKinds.nameOf(EventKinds.NATIVE_METHOD_SAMPLE);

    /** Whether the samples are {@code jdk.NativeMethodSample}: where threads sat in native code, not CPU. */
    public boolean isNative() {
        return event.equals(NATIVE_METHOD_SAMPLE);
    }

    /** What the samples are, after their count on the report's header line. */
    public String samplesAre() {
        return isNative() ? NATIVE_SAMPLES : "of threads running Java code";
    }

    /**
     * Why there is nothing to show. A sampler that was on found no thread in the window and the
     * filters; one that was off is named with the setting that records it: the defaults' period
     * is 20 ms for native samples in both JDK 25 settings files ({@code lib/jfr/*.jfc}).
     */
    public String noSamples() {
        final String filters = "; with --thread or --from/--to, check them against 'jfrq info'.";
        if (info.isEnabledAnywhere(event)) {
            return (isNative() ? "No native samples: jdk.NativeMethodSample"
                    : "No execution samples: jdk.ExecutionSample")
                    + " was on, and no sample matched the query (the window and --thread)" + filters;
        }
        return (isNative()
                ? "No native samples. Record with jdk.NativeMethodSample#enabled=true,"
                        + "jdk.NativeMethodSample#period=20ms (as the 'default' and 'profile' settings do)"
                : "No execution samples. Record with the 'profile' or 'default' settings, or enable "
                        + "jdk.ExecutionSample") + filters;
    }

    /** {@code part}'s share of every sample, 0 when there are none. */
    public double share(final long part) {
        return samples == 0 ? 0 : (double) part / samples;
    }

    /** The timeline's bucket width: the one asked for, or the smallest multiple of it that fits the window. */
    public long bucketNanos() {
        return timeline.bucketNanos();
    }

    public int buckets() {
        return timeline.size();
    }

    /** When bucket {@code index} starts, epoch nanoseconds. */
    public long bucketStartNanos(final int index) {
        return timeline.bucketStartNanos(index);
    }

    /** {@link #bucketStartNanos} as an instant. */
    public Instant bucketStart(final int index) {
        final long nanos = bucketStartNanos(index);
        return Instant.ofEpochSecond(Math.floorDiv(nanos, 1_000_000_000L), Math.floorMod(nanos, 1_000_000_000L));
    }

    /** The samples of every family in bucket {@code index}. */
    public long bucketTotal(final int index) {
        return timeline.value(index);
    }

    /**
     * One thread family.
     *
     * @param name        what {@code --thread} takes to select it: {@code pool-*-thread-*}, or the
     *                    thread's name, escaped, for a family of one
     * @param threads     how many sampled threads it has
     * @param samples     its samples
     * @param sites       its samples by site, each split by the frame below the site
     * @param timeline    its samples per bucket, in {@link HotReport#timeline}'s buckets
     * @param alsoMatches the other families its name also selects a sampled thread of, by their names;
     *                    empty for most
     */
    public record Group(String name, int threads, long samples, List<Site> sites, Series timeline,
            List<String> alsoMatches) {
    }

    /**
     * The frame a site key names, and what the samples under it were doing.
     *
     * @param frame   {@code pkg.Class.method}, or {@code pkg.Class.method:123} under {@code --lines}
     * @param samples the samples whose stack names this site
     * @param next    the same samples by {@link SiteKey#below}: the outermost non-JDK frame below the
     *                site, else the frame the site called, else {@link SiteKey#AT_SITE}; a count is samples
     */
    public record Site(String frame, long samples, List<Count> next) {
    }
}
