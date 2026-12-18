// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.report;

import java.util.ArrayList;
import java.util.List;
import java.util.function.LongFunction;

import dev.jfrq.core.model.Interval;
import dev.jfrq.core.util.Durations;
import dev.jfrq.core.util.TestOnly;

/**
 * One quantity over a window in buckets of one width, anchored at the window's start: bucket
 * {@code k} is {@code [start + k*width, start + (k+1)*width)}, and the last one ends at the
 * window's end, so it is shorter than the others when the width does not divide the window
 * ({@link #isLastPartial}). A point event counts in the bucket its time falls in, so one exactly
 * on a boundary counts in the later bucket; a duration counts in every bucket it overlaps, each
 * for the part inside it. Every command that draws a timeline ({@code --bucket}) builds this one
 * type, so one window cut the same way gives the same buckets everywhere.
 */
public final class Series {

    /** The width that asks for {@link #autoNanos}: {@code --bucket auto}, and the default. */
    public static final long AUTO = 0;

    /**
     * The most buckets a series holds: a width asked for that would make more over the window is
     * widened to the smallest multiple of it that fits. A thousand rows is already more than a
     * reader scrolls through; the cap keeps a {@code --bucket 1ms} over a day from asking for a
     * table of 86 million rows.
     */
    public static final int MAX_BUCKETS = 1_000;

    /**
     * How many buckets {@link #autoNanos} aims for over a window: about a screen of rows, enough
     * to see a burst begin and end.
     */
    private static final int AUTO_BUCKETS = 24;

    private static final long SECOND = 1_000_000_000L;
    private static final long MINUTE = 60 * SECOND;
    /** The widths {@link #autoNanos} picks from: the round ones a reader adds up without a calculator. */
    private static final long[] STEPS = {
            SECOND, 2 * SECOND, 5 * SECOND, 10 * SECOND, 30 * SECOND,
            MINUTE, 2 * MINUTE, 5 * MINUTE, 10 * MINUTE, 30 * MINUTE, 60 * MINUTE};

    private final long startNanos;
    private final long endNanos;
    private final long bucketNanos;
    private final long[] values;

    private Series(final long startNanos, final long endNanos, final long bucketNanos, final long[] values) {
        this.startNanos = startNanos;
        this.endNanos = endNanos;
        this.bucketNanos = bucketNanos;
        this.values = values;
    }

    /**
     * The width {@code auto} gives a window of {@code spanNanos}: the window over 24, rounded up
     * to the next of 1s 2s 5s 10s 30s 1m 2m 5m 10m 30m 1h; one hour for any window longer than a
     * day.
     */
    public static long autoNanos(final long spanNanos) {
        final long target = Math.ceilDiv(Math.max(spanNanos, 0), AUTO_BUCKETS);
        for (final long step : STEPS) {
            if (step >= target) {
                return step;
            }
        }
        return STEPS[STEPS.length - 1];
    }

    /**
     * The width a series over {@code spanNanos} uses when {@code askedNanos} is asked for:
     * {@link #autoNanos} for {@link #AUTO}, else the width asked, widened to the smallest multiple
     * of it that keeps the window within {@link #MAX_BUCKETS} buckets.
     */
    public static long widthNanos(final long askedNanos, final long spanNanos) {
        if (askedNanos < 0) {
            throw new IllegalArgumentException("bucket must be positive or AUTO [bucketNanos=" + askedNanos + "]");
        }
        final long width = askedNanos == AUTO ? autoNanos(spanNanos) : askedNanos;
        if (spanNanos <= 0) {
            return width;
        }
        return Math.multiplyExact(Math.max(1, Math.ceilDiv(Math.ceilDiv(spanNanos, MAX_BUCKETS), width)), width);
    }

    /** An empty series over {@code window}, in buckets of {@link #widthNanos} for {@code askedNanos}. */
    public static Builder over(final Interval window, final long askedNanos) {
        return new Builder(window.start(), window.end(), widthNanos(askedNanos, window.duration()));
    }

    public long startNanos() {
        return startNanos;
    }

    public long bucketNanos() {
        return bucketNanos;
    }

    /** How many buckets: at least one, even over an empty window. */
    public int size() {
        return values.length;
    }

    public long value(final int index) {
        return values[index];
    }

    /**
     * Every bucket's value added up: the row's total, for a row built by {@link Builder#point} and
     * {@link Builder#counted} alone.
     */
    @TestOnly
    public long sum() {
        long sum = 0;
        for (final long v : values) {
            sum += v;
        }
        return sum;
    }

    /** When bucket {@code index} starts, epoch nanoseconds. */
    public long bucketStartNanos(final int index) {
        return startNanos + index * bucketNanos;
    }

    /** Whether the last bucket is cut short by the window's end: its value covers less time than the others'. */
    public boolean isLastPartial() {
        // By the remainder, not start + n * width > end: a width near Long.MAX_VALUE wraps that sum.
        final long spanNanos = endNanos - startNanos;
        return spanNanos == 0 || spanNanos % bucketNanos != 0;
    }

    /** A series being summed, one event at a time; {@link #build} hands over a copy. */
    public static final class Builder {

        private final long startNanos;
        private final long endNanos;
        private final long bucketNanos;
        private final long[] values;

        Builder(final long startNanos, final long endNanos, final long bucketNanos) {
            this.startNanos = startNanos;
            this.endNanos = Math.max(startNanos, endNanos);
            this.bucketNanos = bucketNanos;
            this.values = new long[(int) Math.max(1, Math.ceilDiv(this.endNanos - startNanos, bucketNanos))];
        }

        /**
         * Adds {@code amount} at {@code timeNanos}. A time outside the window counts in the bucket
         * at that end, so the buckets add up to every event the caller counted: a reader delivers
         * an event that straddles the edge, and a whole-file span is the chunks' own, which a
         * sample may sit a tick outside.
         */
        public Builder point(final long timeNanos, final long amount) {
            values[index(timeNanos)] += amount;
            return this;
        }

        /**
         * Adds the part of {@code [fromNanos, toNanos)} inside the window, split across the
         * buckets it overlaps, each getting the nanoseconds that fall in it.
         */
        public Builder span(final long fromNanos, final long toNanos) {
            // Offsets from the window's start, compared by subtraction: an epoch time plus a wide
            // width wraps past Long.MAX_VALUE.
            long offset = Math.max(fromNanos, startNanos) - startNanos;
            final long toOffset = Math.min(toNanos, endNanos) - startNanos;
            while (offset < toOffset) {
                final long step = Math.min(toOffset - offset, bucketNanos - offset % bucketNanos);
                values[(int) Math.min(offset / bucketNanos, values.length - 1)] += step;
                offset += step;
            }
            return this;
        }

        /**
         * Adds all of {@code [fromNanos, toNanos)}: the part inside the window split across buckets
         * as {@link #span} does, the part before it to the first bucket and the part after it to
         * the last, so the buckets add up to every interval the caller counted, as {@link #point}'s
         * do to every point.
         */
        public Builder counted(final long fromNanos, final long toNanos) {
            if (toNanos <= fromNanos) {
                return this;
            }
            if (fromNanos < startNanos) {
                values[0] += Math.min(toNanos, startNanos) - fromNanos;
            }
            if (toNanos > endNanos) {
                values[values.length - 1] += toNanos - Math.max(fromNanos, endNanos);
            }
            return span(fromNanos, toNanos);
        }

        private int index(final long timeNanos) {
            if (timeNanos <= startNanos) {
                return 0;
            }
            return (int) Math.min((timeNanos - startNanos) / bucketNanos, values.length - 1);
        }

        public Series build() {
            return new Series(startNanos, endNanos, bucketNanos, values.clone());
        }
    }

    /**
     * A timeline table's rows, one per bucket of the cut the {@code series} share: the bucket's start against
     * {@code originNanos}, marked when the window's end cuts the last one short, then each series' value through
     * {@code cell}.
     */
    public static List<Object[]> rows(final List<Series> series, final long originNanos,
            final LongFunction<Object> cell) {
        final Series cut = series.getFirst();
        final List<Object[]> rows = new ArrayList<>(cut.size());
        for (int b = 0; b < cut.size(); b++) {
            final Object[] cells = new Object[series.size() + 1];
            final String from = Durations.at(cut.bucketStartNanos(b), originNanos);
            cells[0] = b == cut.size() - 1 && cut.isLastPartial() ? from + " (partial)" : from;
            for (int s = 0; s < series.size(); s++) {
                cells[s + 1] = cell.apply(series.get(s).value(b));
            }
            rows.add(cells);
        }
        return rows;
    }
}
