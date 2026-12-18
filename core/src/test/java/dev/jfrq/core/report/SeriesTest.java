// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.report;

import org.junit.jupiter.api.Test;

import dev.jfrq.core.model.Interval;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The timeline every `--bucket` command draws: the `auto` width, the anchor at the window's start, durations
/// split across the buckets they overlap, points on a boundary, the partial last bucket and the 1,000 cap.
class SeriesTest {

    private static final long MS = 1_000_000L;
    private static final long SECOND = 1_000 * MS;
    private static final long MINUTE = 60 * SECOND;
    private static final long START = 1_000 * SECOND;

    /// `auto` is the window over 24, rounded up to the next round width.
    @Test
    void autoIsTheWindowOverTwentyFourRoundedUpToTheNextStep() {
        assertEquals(2 * SECOND, Series.autoNanos(30 * SECOND));
        assertEquals(10 * SECOND, Series.autoNanos(2 * MINUTE + 22 * SECOND));
        assertEquals(5 * MINUTE, Series.autoNanos(60 * MINUTE));
        assertEquals(30 * MINUTE, Series.autoNanos(600 * MINUTE));
        // The ends of the table: a tiny window gets the smallest step, a week the largest.
        assertEquals(SECOND, Series.autoNanos(MS));
        assertEquals(60 * MINUTE, Series.autoNanos(7 * 24 * 60 * MINUTE));
        assertEquals(10 * SECOND, Series.widthNanos(Series.AUTO, 2 * MINUTE + 22 * SECOND));
    }

    /// A duration that straddles boundaries counts in each bucket for its part, a point exactly on a boundary
    /// counts in the later bucket, and a last bucket the window's end cuts short is marked partial.
    @Test
    void aStraddlingSpanIsSplitExactlyAndAPointOnABoundaryIsInTheLaterBucket() {
        final Series s = Series.over(new Interval(START, START + 10 * SECOND + 3 * MS), SECOND)
                .span(START + 500 * MS, START + 2_250 * MS)
                .point(START + 3 * SECOND, 7)
                .span(START + 10 * SECOND, START + 20 * SECOND)
                .build();
        assertEquals(11, s.size());
        assertEquals(START, s.startNanos());
        assertEquals(SECOND, s.bucketNanos());
        assertEquals(500 * MS, s.value(0));
        assertEquals(SECOND, s.value(1));
        assertEquals(250 * MS, s.value(2));
        assertEquals(7, s.value(3));
        // Only the 3 ms inside the window count, in the partial last bucket.
        assertEquals(3 * MS, s.value(10));
        assertTrue(s.isLastPartial());
        assertEquals(START + 10 * SECOND, s.bucketStartNanos(10));
        assertEquals(1_750 * MS + 7 + 3 * MS, s.sum());

        final Series whole = Series.over(new Interval(START, START + 10 * SECOND), SECOND).build();
        assertEquals(10, whole.size());
        assertFalse(whole.isLastPartial());
    }

    /// Only the part of a duration inside the window counts; a point outside counts in the bucket at that end.
    @Test
    void aSpanIsClippedToTheWindowAndAPointOutsideIsInTheEdgeBucket() {
        final Series s = Series.over(new Interval(START, START + 4 * SECOND), SECOND)
                .span(START - 5 * SECOND, START + 200 * MS)
                .span(START - 9 * SECOND, START - 8 * SECOND)
                .point(START - SECOND, 1)
                .point(START + 9 * SECOND, 2)
                .build();
        assertEquals(200 * MS + 1, s.value(0));
        assertEquals(2, s.value(3));
        assertEquals(4, s.size());
    }

    /// A counted duration keeps all its time: the part inside is split as a span's, the part before the window goes
    /// to the first bucket and the part after it to the last, so the buckets add up to every duration counted.
    @Test
    void aCountedDurationPutsItsTimeOutsideTheWindowInTheEdgeBuckets() {
        final Series s = Series.over(new Interval(START, START + 4 * SECOND), SECOND)
                .counted(START - 300 * MS, START + 1_200 * MS)
                .counted(START - 9 * SECOND, START - 8 * SECOND)
                .counted(START + 3_900 * MS, START + 4_050 * MS)
                .counted(START + 7 * SECOND, START + 7 * SECOND)
                .counted(START - 2 * SECOND, START + 6 * SECOND)
                .build();
        assertEquals(300 * MS + SECOND + SECOND + 2 * SECOND + SECOND, s.value(0));
        assertEquals(200 * MS + SECOND, s.value(1));
        assertEquals(SECOND, s.value(2));
        assertEquals(100 * MS + 50 * MS + SECOND + 2 * SECOND, s.value(3));
        assertEquals(1_500 * MS + SECOND + 150 * MS + 8 * SECOND, s.sum());
    }

    /// A legal width wider than the window, on an epoch-nanosecond start where start plus width passes
    /// `Long.MAX_VALUE`: one bucket, holding the part of each duration inside the window, and marked partial.
    @Test
    void aWidthWiderThanTheWindowOnAnEpochStartIsOnePartialBucket() {
        final long epoch = 1_765_000_000L * SECOND;
        final long width = 8_000_000_000L * SECOND;
        // The sum the series must never form: it wraps to a negative time.
        assertTrue(epoch + width < 0);
        final Series s = Series.over(new Interval(epoch, epoch + 1_470 * MS), width)
                .span(epoch - SECOND, epoch + 400 * MS)
                .span(epoch + SECOND, epoch + 2 * SECOND)
                .point(epoch + 5 * MS, 3)
                .build();
        assertEquals(1, s.size());
        assertEquals(width, s.bucketNanos());
        assertEquals(400 * MS + 470 * MS + 3, s.value(0));
        assertTrue(s.isLastPartial());
    }

    /// A width that would make more than 1,000 buckets is widened to the smallest multiple of it that does not;
    /// an empty window is still one bucket; a negative width is refused.
    @Test
    void aWidthOverTheCapIsWidenedToAMultiple() {
        assertEquals(3_600 * MS, Series.widthNanos(MS, 60 * MINUTE));
        assertEquals(14 * SECOND, Series.widthNanos(7 * SECOND, 10_000 * SECOND));
        assertEquals(SECOND, Series.widthNanos(SECOND, 10 * SECOND));
        final Series big = Series.over(new Interval(START, START + 60 * MINUTE), MS).build();
        assertEquals(Series.MAX_BUCKETS, big.size());
        final Series empty = Series.over(new Interval(START, START), SECOND).point(START, 1).build();
        assertEquals(1, empty.size());
        assertEquals(1, empty.value(0));
        assertThrows(IllegalArgumentException.class, () -> Series.widthNanos(-SECOND, MINUTE));
    }
}
