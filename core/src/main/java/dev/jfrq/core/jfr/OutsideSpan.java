// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.jfr;

import dev.jfrq.core.model.Interval;
import dev.jfrq.core.util.Durations;

/// The counted events with time outside the span the file's headers state (R41). [RecordingInfo#clip] keeps them whole
/// in a read without a window.
///
/// @param beforeStart how many have time before the start
/// @param beforeStartNanos that time, in all
/// @param pastEnd how many have time past the end
/// @param pastEndNanos that time, in all
public record OutsideSpan(long beforeStart, long beforeStartNanos, long pastEnd, long pastEndNanos) {

    /// Nothing outside.
    public static final OutsideSpan NONE = new OutsideSpan(0, 0, 0, 0);

    public boolean isEmpty() {
        return beforeStart == 0 && pastEnd == 0;
    }

    /// What text and HTML say of them, `noun` naming one event; empty when there are none.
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

    /// Adds up one counted event at a time.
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

        /// Counts `counted`, what [RecordingInfo#clip] kept of an event (R41).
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
