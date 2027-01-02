// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.health;

import java.util.HashMap;
import java.util.Map;

import dev.jfrq.core.coll.LongList;
import dev.jfrq.core.coll.Nulls;
import dev.jfrq.core.coll.ObjList;
import dev.jfrq.core.jfr.EventKinds;
import dev.jfrq.core.jfr.RecordingInfo;
import dev.jfrq.core.model.ThreadRef;

/// The CPU each Java thread used, from `jdk.ThreadCPULoad` (R33 to R37). A reading is the thread's CPU since the JVM
/// last evaluated it, as a share of the JVM's CPUs over that time. The event does not say how long that was: weighing
/// every reading as a period read six threads of one second each as 5.6 % of a 12-core machine, for 0.6 %. Readings
/// and starts arrive in file order, so they are kept flat and weighed once, at the end.
public final class ThreadCpu {

    private final LongList times = new LongList(256);
    private final LongList shares = new LongList(256);
    private final ObjList<ThreadRef> threads = new ObjList<>(256);
    /// Every start in the file, of every life of every thread.
    private final LongList startTimes = new LongList(64);
    private final ObjList<ThreadRef> startThreads = new ObjList<>(64);
    /// The starts that were native code attaching a thread, a subset of the above.
    private final LongList attachTimes = new LongList(16);
    private final ObjList<ThreadRef> attachThreads = new ObjList<>(16);

    /// One reading.
    ///
    /// @param share the thread's user and system CPU as a share of the JVM's CPUs over the stretch it covers
    public void add(final ThreadRef thread, final long time, final double share) {
        times.add(time);
        shares.add(Double.doubleToRawLongBits(share));
        threads.add(thread);
    }

    /// The name HotSpot gives the thread that created the VM, the one attach that brings no CPU.
    static final String VM_CREATOR = "main";
    /// How close to one core, 1/N, a reading is taken as capped: above two floats' rounding, far below a real gap.
    private static final double CAP_TOLERANCE = 1e-6;

    /// `thread` started at `time`. `attach`: native code attached it, and its readings then hold CPU from before
    /// (R35).
    public void start(final ThreadRef thread, final long time, final boolean attach) {
        startTimes.add(time);
        startThreads.add(thread);
        if (attach && !VM_CREATOR.equals(thread.name())) {
            attachTimes.add(time);
            attachThreads.add(thread);
        }
    }

    /// What the readings say, over `info`'s window; [Result#UNKNOWN] when there are none.
    public Result result(final RecordingInfo info) {
        final long window = info.span().duration();
        final int n = times.size();
        if (n == 0 || window <= 0) {
            return Result.UNKNOWN;
        }
        final LongList[] evaluations = sharedInstants();
        final Map<ThreadRef, LongList> readingsOf = byThread(times, threads);
        final Map<ThreadRef, LongList> startsOf = byThread(startTimes, startThreads);
        final Map<ThreadRef, LongList> attachesOf = byThread(attachTimes, attachThreads);
        final Map<ThreadRef, LongList> belowCapOf = belowCap();
        // With jdk.ThreadStart on, a thread with no start in the file was alive when the recording
        // began, so every shared instant in the file evaluated it. Without it, a thread first read
        // after a shared instant may not have existed then. On for only part of the window, a
        // thread started in the other part has no start either.
        final boolean startsRecorded = info.isEnabledThroughout(EventKinds.nameOf(EventKinds.THREAD_START));
        final Map<ThreadRef, Double> byThread = new HashMap<>(readingsOf.size() * 2);
        double total = 0;
        long leftOut = 0;
        for (int i = 0; i < n; i++) {
            final ThreadRef t = threads.getQuick(i);
            final long time = times.getQuick(i);
            final long previous = before(readingsOf.get(t), time);
            final long start = atOrBefore(startsOf.get(t), time);
            final long known = Math.max(previous, start);
            // Since an attach, the native thread's earlier CPU comes out in readings at the cap,
            // and its rest in the first one below it.
            final boolean draining = start != Nulls.LONG_NULL && atOrBefore(attachesOf.get(t), time) == start
                    && before(belowCapOf.get(t), time) < start;
            final long from = draining ? Nulls.LONG_NULL : known != Nulls.LONG_NULL || startsRecorded
                    ? Math.max(before(evaluations[t.run()], time), known) : Nulls.LONG_NULL;
            final Double sofar = byThread.get(t);
            if (from == Nulls.LONG_NULL) {
                leftOut++;
                if (sofar == null) {
                    byThread.put(t, 0.0);
                }
                continue;
            }
            final double cpu = Double.longBitsToDouble(shares.getQuick(i)) * (time - from) / window;
            byThread.put(t, (sofar == null ? 0 : sofar) + cpu);
            total += cpu;
        }
        return new Result(byThread, total, n - leftOut, leftOut);
    }

    /// Each thread's readings below its run's cap, by time (R36). The JVM caps a reading at one core, exactly 1/N.
    private Map<ThreadRef, LongList> belowCap() {
        final double[] caps = new double[runCount()];
        for (int i = 0, n = shares.size(); i < n; i++) {
            final int run = threads.getQuick(i).run();
            caps[run] = Math.max(caps[run], Double.longBitsToDouble(shares.getQuick(i)));
        }
        for (int r = 0; r < caps.length; r++) {
            final long cpus = caps[r] > 0 ? Math.round(1 / caps[r]) : 0;
            if (cpus == 0 || Math.abs(caps[r] * cpus - 1) >= CAP_TOLERANCE) {
                caps[r] = Double.POSITIVE_INFINITY;
            }
        }
        final LongList below = new LongList(times.size());
        final ObjList<ThreadRef> owners = new ObjList<>(times.size());
        for (int i = 0, n = times.size(); i < n; i++) {
            final double cap = caps[threads.getQuick(i).run()];
            if (Double.longBitsToDouble(shares.getQuick(i)) < cap * (1 - CAP_TOLERANCE)) {
                below.add(times.getQuick(i));
                owners.add(threads.getQuick(i));
            }
        }
        return byThread(below, owners);
    }

    /// One more than the highest run that has a reading.
    private int runCount() {
        int max = -1;
        for (int i = 0, n = threads.size(); i < n; i++) {
            max = Math.max(max, threads.getQuick(i).run());
        }
        return max + 1;
    }

    /// Per run, the instants two or more of its readings share, ascending: its evaluations (R33).
    private LongList[] sharedInstants() {
        final LongList[] shared = new LongList[runCount()];
        final LongList[] sorted = new LongList[shared.length];
        for (int r = 0; r < shared.length; r++) {
            shared[r] = new LongList(64);
            sorted[r] = new LongList(64);
        }
        for (int i = 0, n = times.size(); i < n; i++) {
            sorted[threads.getQuick(i).run()].add(times.getQuick(i));
        }
        for (int r = 0; r < shared.length; r++) {
            sorted[r].sort();
            for (int i = 1, n = sorted[r].size(); i < n; i++) {
                final long t = sorted[r].getQuick(i);
                if (t == sorted[r].getQuick(i - 1) && (shared[r].isEmpty() || shared[r].getLast() != t)) {
                    shared[r].add(t);
                }
            }
        }
        return shared;
    }

    /// Each thread's instants, ascending.
    private static Map<ThreadRef, LongList> byThread(final LongList instants, final ObjList<ThreadRef> owners) {
        final Map<ThreadRef, LongList> out = new HashMap<>(64);
        for (int i = 0, n = instants.size(); i < n; i++) {
            final ThreadRef t = owners.getQuick(i);
            LongList list = out.get(t);
            if (list == null) {
                list = new LongList(16);
                out.put(t, list);
            }
            list.add(instants.getQuick(i));
        }
        for (final LongList list : out.values()) {
            list.sort();
        }
        return out;
    }

    /// The latest of the ascending `instants` strictly before `time`; LONG_NULL when none.
    static long before(final LongList instants, final long time) {
        if (instants == null) {
            return Nulls.LONG_NULL;
        }
        final int at = instants.lowerBound(time);
        return at == 0 ? Nulls.LONG_NULL : instants.getQuick(at - 1);
    }

    /// The latest of the ascending `instants` at or before `time`; LONG_NULL when none.
    static long atOrBefore(final LongList instants, final long time) {
        return before(instants, time + 1);
    }

    /// @param byThread each thread's share of the JVM's CPUs over the span; empty when unknown
    /// @param share their sum; NaN when unknown
    /// @param readings the readings counted
    /// @param leftOut the readings left out (R34, R35)
    public record Result(Map<ThreadRef, Double> byThread, double share, long readings, long leftOut) {

        /// No `jdk.ThreadCPULoad` readings, or a recording with no window.
        public static final Result UNKNOWN = new Result(Map.of(), Double.NaN, 0, 0);

        public Result {
            byThread = Map.copyOf(byThread);
        }

        public boolean isKnown() {
            return !Double.isNaN(share);
        }

        /// The share of `thread`, or NaN when it has no reading.
        public double of(final ThreadRef thread) {
            final Double s = byThread.get(thread);
            return s == null ? Double.NaN : s;
        }
    }
}
