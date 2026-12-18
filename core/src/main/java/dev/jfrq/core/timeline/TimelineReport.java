// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.timeline;

import java.util.List;

import dev.jfrq.core.jfr.RecordingInfo;

/**
 * Four quantities per bucket of the span read, one row each, and their totals: CPU samples, GC
 * pause, allocation and lock wait. The buckets are the grid every {@code --bucket} timeline uses
 * ({@link dev.jfrq.core.report.Series}): anchored at the span's start, the last one ending at the
 * span's end and so shorter when the width does not divide it ({@link #lastPartial}).
 *
 * @param info        the recording, as read
 * @param bucketNanos every bucket's width but the last's
 * @param lastPartial whether the last bucket is cut short by the span's end
 * @param buckets     one row per bucket, in time order
 * @param totals      the whole span's figures, each as its own command gives it: {@code hot}'s
 *                    samples, {@code health}'s GC pause, {@code alloc}'s estimate and {@code locks}'
 *                    blocked time
 * @param notes       what the {@link Coverage#PARTIAL} marks rest on, one sentence per column that
 *                    went without one of its event types or spread a GC pause by estimate
 */
public record TimelineReport(RecordingInfo info, long bucketNanos, boolean lastPartial, List<Bucket> buckets,
        Row totals, List<String> notes) {

    /** Whether the events a quantity is counted from were recorded over a bucket. */
    public enum Coverage {
        /** Enabled all through it: the value is the whole answer. */
        FULL,
        /**
         * Partial evidence: enabled for part of it only, one of the quantity's event types off, or a
         * GC pause placed by estimate. The value counts what was recorded.
         */
        PARTIAL,
        /** Disabled all through it: there is no value, which is not the same as zero. */
        OFF
    }

    /** One quantity over one bucket: its value is meaningless when {@link Coverage#OFF}. */
    public record Cell(long value, Coverage coverage) {

        public boolean isOff() {
            return coverage == Coverage.OFF;
        }

        public boolean isPartial() {
            return coverage == Coverage.PARTIAL;
        }
    }

    /**
     * The four quantities over a stretch of time.
     *
     * @param cpuSamples      {@code jdk.ExecutionSample} events of the threads {@code --thread} keeps
     * @param gcPauseNanos    the collections' pauses inside the stretch, JVM-wide: a pause stops every
     *                        thread, so {@code --thread} does not select it
     * @param allocationBytes the estimated bytes allocated by the threads {@code --thread} keeps
     * @param lockWaitNanos   the contended monitor enters and parks on a lock of the threads
     *                        {@code --thread} keeps, the part of each inside the stretch
     */
    public record Row(Cell cpuSamples, Cell gcPauseNanos, Cell allocationBytes, Cell lockWaitNanos) {
    }

    /**
     * One bucket of time.
     *
     * @param startNanos    when it starts, epoch nanoseconds
     * @param durationNanos how long it is: the width, or less for a last bucket cut short
     * @param row           the four quantities over it
     */
    public record Bucket(long startNanos, long durationNanos, Row row) {
    }
}
