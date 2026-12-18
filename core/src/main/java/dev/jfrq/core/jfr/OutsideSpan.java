// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.jfr;

import dev.jfrq.core.model.Interval;
import dev.jfrq.core.util.Durations;

/**
 * The events a whole read counted with time outside the span the file's headers state: {@link RecordingInfo#clip}
 * keeps an event wholly before the start, or one at or after it that runs past the end, whole. A window cuts every
 * event to it, so a windowed read counts none here.
 *
 * @param beforeStart      how many counted events lie before the span's start
 * @param beforeStartNanos their time before it, in all
 * @param pastEnd          how many counted events run past the span's end
 * @param pastEndNanos     their time past it, in all
 */
public record OutsideSpan(long beforeStart, long beforeStartNanos, long pastEnd, long pastEndNanos) {

    /** No event outside the span. */
    public static final OutsideSpan NONE = new OutsideSpan(0, 0, 0, 0);

    /** Whether no counted event lies outside the span. */
    public boolean isEmpty() {
        return beforeStart == 0 && pastEnd == 0;
    }

    /**
     * What text and HTML say of these events, {@code noun} naming one ({@code wait}): {@code 2 waits run 239 ms
     * past the end the file states; that time is counted}, naming the start, the end or both. Empty when there are none.
     */
    public String note(final String noun) {
        if (isEmpty()) {
            return "";
        }
        final StringBuilder sb = new StringBuilder();
        if (beforeStart > 0) {
            sb.append(count(beforeStart, noun)).append(beforeStart == 1 ? " lies " : " lie ")
                    .append(Durations.format(beforeStartNanos)).append(" before the start");
        }
        if (pastEnd > 0) {
            sb.append(beforeStart > 0 ? " and " : "").append(count(pastEnd, noun))
                    .append(pastEnd == 1 ? " runs " : " run ").append(Durations.format(pastEndNanos))
                    .append(" past the end");
        }
        return sb.append(" the file states; that time is counted").toString();
    }

    private static String count(final long n, final String noun) {
        return n + " " + noun + (n == 1 ? "" : "s");
    }

    /** Adds up, one counted event at a time, what lies outside a recording's span. */
    public static final class Counter {
        private final long startNanos;
        private final long endNanos;
        private long beforeStart;
        private long beforeStartNanos;
        private long pastEnd;
        private long pastEndNanos;

        public Counter(final RecordingInfo info) {
            startNanos = info.span().start();
            endNanos = info.span().end();
        }

        /** Counts {@code counted}, the part of an event {@link RecordingInfo#clip} kept. */
        public void add(final Interval counted) {
            final long before = Math.min(counted.end(), startNanos) - counted.start();
            if (before > 0) {
                beforeStart++;
                beforeStartNanos += before;
            }
            final long after = counted.end() - Math.max(counted.start(), endNanos);
            if (after > 0) {
                pastEnd++;
                pastEndNanos += after;
            }
        }

        public OutsideSpan done() {
            return beforeStart == 0 && pastEnd == 0 ? NONE
                    : new OutsideSpan(beforeStart, beforeStartNanos, pastEnd, pastEndNanos);
        }
    }
}
