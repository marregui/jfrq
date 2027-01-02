// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.alloc;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.SplittableRandom;

import dev.jfrq.core.model.Frame;
import dev.jfrq.core.model.Stack;
import dev.jfrq.core.model.ThreadRef;
import dev.jfrq.core.util.Glob;

/// The package's own cost per event, without the JFR parser: the performance part of `CONTRACT.md`. A program, not a
/// test: a timing on a shared machine is a reading, not a verdict.
///
/// One round feeds a new collector the same events of a fixed seed twice: the first pass fills the tables, the second
/// finds every key present. The numbers of events, threads, stacks and of pairs of both are those of real recordings of
/// a server, 50 000 to 280 000 events each: which design is the fastest depends on them.
final class AllocationBench {

    private static final long SEED = 20_270_102L;
    private static final int EVENTS = 125_000;
    private static final int ROUNDS = 75;
    /// Rounds before the median is taken: the JIT has settled by then on the machine the contract names.
    private static final int WARM_UP = 50;
    private static final int THREADS = 1_500;
    /// One thread in five is virtual.
    private static final int VIRTUAL_EVERY = 5;
    private static final int CLASSES = 1_000;
    private static final int STACKS = 5_000;
    /// A thread allocates at this many places at most, and at the first of them most often.
    private static final int STACKS_PER_THREAD = 64;
    /// 300 samples a second, the rate of the JDK's `profile` settings.
    private static final long NANOS_BETWEEN = 1_000_000_000L / 300;

    private static final ThreadMXBean MEMORY = (ThreadMXBean) ManagementFactory.getThreadMXBean();

    private final ThreadRef[] threads = new ThreadRef[THREADS];
    private final String[] classes = new String[CLASSES];
    private final Stack[] stacks = new Stack[STACKS];
    private final int[] picks = new int[EVENTS];

    private AllocationBench() {
        for (int i = 0; i < THREADS; i++) {
            threads[i] = new ThreadRef(i + 1, "thread-" + i, i % VIRTUAL_EVERY == 0);
        }
        for (int i = 0; i < CLASSES; i++) {
            classes[i] = "com.example.Type" + i;
        }
        for (int i = 0; i < STACKS; i++) {
            stacks[i] = new Stack(List.of(new Frame("com.example.Type" + i % CLASSES, "run", i, false)), false);
        }
        final SplittableRandom random = new SplittableRandom(SEED);
        for (int i = 0; i < EVENTS; i++) {
            picks[i] = random.nextInt(Integer.MAX_VALUE);
        }
    }

    static void main() {
        final AllocationBench bench = new AllocationBench();
        for (final boolean samples : new boolean[] {true, false}) {
            final double[][] readings = new double[7][ROUNDS - WARM_UP];
            for (int round = 0; round < ROUNDS; round++) {
                final double[] reading = bench.round(samples);
                for (int i = 0; round >= WARM_UP && i < reading.length; i++) {
                    readings[i][round - WARM_UP] = reading[i];
                }
            }
            IO.println(String.format(Locale.ROOT,
                    "%-8s fill %5.1f ns %5.1f B, steady %5.1f ns %5.1f B, finish %6.2f ms; cost %5.1f ns %5.1f B",
                    samples ? "samples" : "TLAB", median(readings[0]), median(readings[1]), median(readings[2]),
                    median(readings[3]), median(readings[4]), median(readings[5]), median(readings[6])));
        }
    }

    private static double median(final double[] readings) {
        Arrays.sort(readings);
        return readings[readings.length / 2];
    }

    /// Nanoseconds and bytes per event of the first pass, the same of the second, the milliseconds of `finish`, and
    /// the cost by which the contract ranks: nanoseconds and bytes per event with `finish` included.
    private double[] round(final boolean samples) {
        final AllocationCollector collector = new AllocationCollector(Glob.any(), Optional.empty());
        final double[] reading = new double[7];
        for (int pass = 0; pass < 2; pass++) {
            final long bytes = MEMORY.getCurrentThreadAllocatedBytes();
            final long startNanos = System.nanoTime();
            feed(collector, samples, pass * EVENTS * NANOS_BETWEEN);
            reading[2 * pass] = (double) (System.nanoTime() - startNanos) / EVENTS;
            reading[2 * pass + 1] = (double) (MEMORY.getCurrentThreadAllocatedBytes() - bytes) / EVENTS;
        }
        final long bytes = MEMORY.getCurrentThreadAllocatedBytes();
        final long startNanos = System.nanoTime();
        collector.finish(AllocationTest.info("bench.jfr", Math.ceilDiv(2 * EVENTS, 300)));
        reading[4] = (System.nanoTime() - startNanos) / 1e6;
        reading[5] = (reading[0] + reading[2]) / 2 + reading[4] * 1e6 / (2 * EVENTS);
        reading[6] = (reading[1] + reading[3]) / 2
                + (double) (MEMORY.getCurrentThreadAllocatedBytes() - bytes) / (2 * EVENTS);
        if (collector.report().events() != 2L * EVENTS) {
            throw new IllegalStateException("events lost [seen=" + collector.report().events() + "]");
        }
        return reading;
    }

    private void feed(final AllocationCollector collector, final boolean samples, final long fromNanos) {
        for (int i = 0; i < EVENTS; i++) {
            final int pick = picks[i];
            final int of = pick % THREADS;
            final ThreadRef thread = threads[of];
            final int skewed = (pick >>> 12) % STACKS_PER_THREAD * ((pick >>> 20) % STACKS_PER_THREAD)
                    / STACKS_PER_THREAD;
            final int place = (of * 31 + skewed) % STACKS;
            final Stack stack = stacks[place];
            final String cls = classes[place % CLASSES];
            final long timeNanos = fromNanos + i * NANOS_BETWEEN;
            if (samples) {
                collector.sample(thread, timeNanos, 1_024 + (pick & 0xFFF), cls, stack);
            } else {
                collector.tlab(thread, timeNanos, 1_024 + (pick & 0xFFF), cls, stack);
            }
        }
    }

}
