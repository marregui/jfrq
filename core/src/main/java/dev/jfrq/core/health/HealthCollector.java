// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.health;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongPredicate;
import jdk.jfr.consumer.RecordedEvent;

import dev.jfrq.core.coll.LongList;
import dev.jfrq.core.coll.LongObjHashMap;
import dev.jfrq.core.coll.Nulls;
import dev.jfrq.core.coll.ObjList;
import dev.jfrq.core.coll.ObjLongHashMap;
import dev.jfrq.core.coll.ObjObjHashMap;
import dev.jfrq.core.health.HealthReport.AllocationSite;
import dev.jfrq.core.health.HealthReport.ClassPaths;
import dev.jfrq.core.health.HealthReport.ClassRow;
import dev.jfrq.core.health.HealthReport.Finding;
import dev.jfrq.core.health.HealthReport.Gc;
import dev.jfrq.core.health.HealthReport.HeapAfterGc;
import dev.jfrq.core.health.HealthReport.Humongous;
import dev.jfrq.core.health.HealthReport.PathRow;
import dev.jfrq.core.health.HealthReport.Series;
import dev.jfrq.core.health.HealthReport.SiteRow;
import dev.jfrq.core.health.HealthReport.Threads;
import dev.jfrq.core.health.HealthReport.ThrowablePaths;
import dev.jfrq.core.health.HealthReport.Throwables;
import dev.jfrq.core.health.HealthReport.VmOperation;
import dev.jfrq.core.health.HealthReport.VmOperations;
import dev.jfrq.core.jfr.Absent;
import dev.jfrq.core.jfr.EventKinds;
import dev.jfrq.core.jfr.Events;
import dev.jfrq.core.jfr.Fields;
import dev.jfrq.core.jfr.JfrReader;
import dev.jfrq.core.jfr.RecordingInfo;
import dev.jfrq.core.jfr.Transient;
import dev.jfrq.core.model.Frame;
import dev.jfrq.core.model.Interner;
import dev.jfrq.core.model.Interval;
import dev.jfrq.core.model.SiteKey;
import dev.jfrq.core.model.Stack;
import dev.jfrq.core.model.ThreadRef;
import dev.jfrq.core.util.ClassNames;
import dev.jfrq.core.util.Durations;
import dev.jfrq.core.util.Glob;
import dev.jfrq.core.util.Sorts;

/// Reads what the JVM reports about itself and builds a [HealthReport]. Per event it appends to a flat list or probes
/// a table (P1); placing, matching and ranking wait for [#finish]. `CONTRACT.md` has the rules.
public final class HealthCollector implements JfrReader.Sink {

    /// The one `jdk.UnsignedLongFlag` read: G1's region size.
    private static final String REGION_FLAG = "G1HeapRegionSize";
    /// G1's smallest region: until the flag is read, half of it is the least a humongous object can be.
    private static final long MIN_REGION_BYTES = 1L << 20;

    private static final Set<String> TYPES = EventKinds.names(EventKinds.GARBAGE_COLLECTION,
            EventKinds.OLD_GARBAGE_COLLECTION, EventKinds.GC_HEAP_SUMMARY,
            EventKinds.GC_CONFIGURATION, EventKinds.GC_HEAP_CONFIGURATION, EventKinds.CPU_LOAD,
            EventKinds.JAVA_THREAD_STATISTICS, EventKinds.RESIDENT_SET_SIZE, EventKinds.EXCEPTION_STATISTICS,
            EventKinds.JAVA_EXCEPTION_THROW, EventKinds.JAVA_ERROR_THROW, EventKinds.EVACUATION_FAILED,
            EventKinds.THREAD_CPU_LOAD, EventKinds.THREAD_START, EventKinds.NATIVE_MEMORY_USAGE,
            EventKinds.NATIVE_MEMORY_USAGE_TOTAL, EventKinds.OS_INFORMATION, EventKinds.JVM_INFORMATION,
            EventKinds.THREAD_SLEEP, EventKinds.THREAD_PARK, EventKinds.GC_PHASE_PAUSE,
            EventKinds.OBJECT_ALLOCATION_OUTSIDE_TLAB, EventKinds.EXECUTE_VM_OPERATION,
            EventKinds.UNSIGNED_LONG_FLAG);

    /// How far past its timeout a sleep or park must wake to be a finding (R21). On 2026-12-06 three JVMs on JDK 25 GA
    /// overslept 250 ms by 1.3 s to 37.6 s (JDK-8369227); on 25.0.5.1 none of about 22,400 sleeps overran by this
    /// much. A pause or a busy machine delays a wake-up by milliseconds.
    static final long LATE_WAKEUP_NANOS = 1_000_000_000L;

    /// Collectors whose every collection is of the whole heap, in a pause.
    static final Set<String> FULL_COLLECTORS = Set.of("G1Full", "SerialOld", "ParallelOld");
    private static final String HUMONGOUS = "G1 Humongous Allocation";
    private static final String METASPACE = "Metadata GC Threshold";
    private static final String SYSTEM_GC = "System.gc()";
    private static final String OUT_OF_MEMORY = "java.lang.OutOfMemoryError";
    private static final String ERROR = "java.lang.Error";
    /// The window of [#pausedIn] with no bound.
    private static final Interval ALL_TIME = new Interval(Long.MIN_VALUE, Long.MAX_VALUE);

    private final ObjLongHashMap<String> collections = new ObjLongHashMap<>(8);
    private final ObjLongHashMap<String> causes = new ObjLongHashMap<>(8);
    /// When each [Finding.Kind] first and last happened, epoch nanoseconds, by ordinal.
    private final long[] first = new long[Finding.Kind.values().length];
    private final long[] last = new long[Finding.Kind.values().length];
    private long oldCycles;
    /// The GC id of each `jdk.EvacuationFailed` of the run being read: one collection can report several.
    private final LongList evacuationFailures = new LongList(8);
    /// The collections that failed to evacuate in the runs already read (R17).
    private long failedCollections;
    /// Each collection's start, end, sum of pauses, longest pause and GC id, five slots per collection.
    private final LongList pauses = new LongList(256);
    /// Each top-level pause's start, end and GC id (`jdk.GCPhasePause`), three slots per pause.
    private final LongList phasePauses = new LongList(128);
    /// Where each run read starts in [#pauses] and [#phasePauses], two slots per run.
    private final LongList runs = new LongList(2);
    private int gcTimeRatio = Nulls.INT_NULL;
    private long pauseTargetNanos = Nulls.LONG_NULL;
    private long maxHeapBytes = Nulls.LONG_NULL;

    private final Points heapAfterGc = new Points();
    private final Points residentSet = new Points();
    private final Points liveThreads = new Points();
    private final Points jvmCpu = new Points();
    private final Points machineCpu = new Points();
    private final Points threadsStarted = new Points();
    private final Points throwablesCreated = new Points();
    private long peakThreads = Nulls.LONG_NULL;
    private final ThreadCpu threadCpu = new ThreadCpu();
    /// Native memory committed, per NMT category, and in total.
    private final ObjObjHashMap<String, Points> nativeByCategory = new ObjObjHashMap<>(32);
    private final Points nativeTotal = new Points();
    /// The operating system, as `jdk.OSInformation` names it; null until read.
    private String osVersion;
    /// The JVM, as `jdk.JVMInformation` names it; null until read.
    private String jvmVersion;

    /// Per throwable class, when each was created, and an example message.
    private final ObjObjHashMap<String, Thrown> byClass = new ObjObjHashMap<>(64);
    /// Site rows by site and class, with the first stack seen at each.
    private final ObjObjHashMap<String, Site> bySite = new ObjObjHashMap<>(64);
    /// A stack's site row, for the class last read with it: without stack traces all classes share a stack (P2).
    private final ObjObjHashMap<Stack, Site> sites = new ObjObjHashMap<>(256);
    private final ObjLongHashMap<String> errors = new ObjLongHashMap<>(8);
    /// When each `jdk.JavaErrorThrow` happened: each is one throwable the running total counted twice.
    private final LongList errorTimes = new LongList(8);
    /// The run of the file each of [#errorTimes] was read in.
    private final LongList errorRuns = new LongList(8);
    /// The run of the file being read, as [#run] last announced it.
    private int currentRun;
    private long samples;
    /// Timed sleeps and parks that woke [#LATE_WAKEUP_NANOS] or more after their timeout.
    private long lateWakeups;
    private long lateOnVirtual;
    /// The worst of them: how far past its timeout, what it asked for, and its thread (null until one).
    private long worstLateNanos;
    private long worstLateAskedNanos;
    private ThreadRef worstLateThread;

    /// G1's region size, from its flag; `Nulls.LONG_NULL` until read.
    private long regionBytes = Nulls.LONG_NULL;
    /// An outside-TLAB allocation below this cannot be humongous: half the region once it is known.
    private long keepFromBytes = MIN_REGION_BYTES / 2;
    private long outsideTlabEvents;
    /// The outside-TLAB allocations of at least [#keepFromBytes]: their sizes and stacks, by index.
    private final LongList bigSizes = new LongList(16);
    private final ObjList<Stack> bigStacks = new ObjList<>(16);
    private final ObjObjHashMap<String, Operation> vmOperations = new ObjObjHashMap<>(32);
    private long vmOperationEvents;
    /// Each `jdk.GCHeapSummary` after a collection: time, GC id and heap used, three slots per summary.
    private final LongList afterGc = new LongList(256);
    /// Where each run read starts in [#afterGc].
    private final LongList afterGcRuns = new LongList(2);

    /// The throwable classes whose paths are listed (`--throwable`); `null` lists none.
    private final Glob pathClasses;
    /// A stack's path row, for the class last read with it, of those [#pathClasses] names (P2).
    private final ObjObjHashMap<Stack, Path> pathsByStack = new ObjObjHashMap<>(64);
    /// Path rows by class and the path's frames as the site key names them.
    private final ObjObjHashMap<String, Path> byPath = new ObjObjHashMap<>(64);

    /// What a throwable's site is called, below its own construction.
    private final SiteKey key;
    private Interner interner = new Interner();
    private HealthReport report;

    public HealthCollector() {
        this(SiteKey.culpritMethod());
    }

    /// @param key what a throwable's site is called, below its own construction (`--app`, `--lines`)
    public HealthCollector(final SiteKey key) {
        this(key, null);
    }

    /// @param key what a site is called (`--app`, `--lines`)
    /// @param pathClasses the throwable classes whose paths are listed (`--throwable`, R42); `null` lists none
    public HealthCollector(final SiteKey key, final Glob pathClasses) {
        this.key = key;
        this.pathClasses = pathClasses;
        Arrays.fill(first, Nulls.LONG_NULL);
        Arrays.fill(last, Nulls.LONG_NULL);
    }

    @Override
    public Set<String> eventTypes() {
        return TYPES;
    }

    @Override
    public void begin(final Interner interner) {
        this.interner = interner;
    }

    @Override
    public void run(final int run) {
        addRun(runs, pauses, phasePauses);
        afterGcRuns.add(afterGc.size());
        countFailedCollections();
        currentRun = run;
        // The running totals restart in each JVM; the other series are readings, not totals.
        threadsStarted.run(run);
        throwablesCreated.run(run);
    }

    @Override
    public void accept(@Transient final RecordedEvent e) {
        accept(e, EventKinds.kindOf(e.getEventType().getName()));
    }

    @Override
    public void accept(@Transient final RecordedEvent e, final int kind) {
        switch (kind) {
            case EventKinds.GARBAGE_COLLECTION -> collection(e);
            case EventKinds.OLD_GARBAGE_COLLECTION -> oldCycles++;
            case EventKinds.GC_PHASE_PAUSE -> addPhasePause(phasePauses, e, interner);
            case EventKinds.EVACUATION_FAILED -> {
                evacuationFailures.add(Events.longOr(e, Fields.GC_ID, Nulls.LONG_NULL, interner));
                when(Finding.Kind.EVACUATION_FAILED, Events.startNanos(e));
            }
            case EventKinds.GC_HEAP_SUMMARY -> {
                if ("After GC".equals(Events.stringOr(e, Fields.WHEN, "", interner))) {
                    final long t = Events.startNanos(e);
                    final long used = Events.longOr(e, Fields.HEAP_USED, 0, interner);
                    heapAfterGc.add(t, used);
                    afterGc.add(t);
                    afterGc.add(Events.longOr(e, Fields.GC_ID, Nulls.LONG_NULL, interner));
                    afterGc.add(used);
                }
            }
            case EventKinds.GC_CONFIGURATION -> {
                gcTimeRatio = (int) Events.longOr(e, Fields.GC_TIME_RATIO, Nulls.INT_NULL, interner);
                final long millis = Events.longOr(e, Fields.PAUSE_TARGET, Nulls.LONG_NULL, interner);
                pauseTargetNanos = millis == Nulls.LONG_NULL || millis <= 0 ? Nulls.LONG_NULL
                        : TimeUnit.MILLISECONDS.toNanos(millis);
            }
            case EventKinds.GC_HEAP_CONFIGURATION ->
                    maxHeapBytes = Events.longOr(e, Fields.MAX_SIZE, Nulls.LONG_NULL, interner);
            case EventKinds.CPU_LOAD -> {
                final long t = Events.startNanos(e);
                jvmCpu.add(t, Events.doubleOr(e, Fields.JVM_USER, 0, interner)
                        + Events.doubleOr(e, Fields.JVM_SYSTEM, 0, interner));
                machineCpu.add(t, Events.doubleOr(e, Fields.MACHINE_TOTAL, 0, interner));
            }
            case EventKinds.JAVA_THREAD_STATISTICS -> {
                final long t = Events.startNanos(e);
                liveThreads.add(t, Events.longOr(e, Fields.ACTIVE_COUNT, 0, interner));
                threadsStarted.add(t, Events.longOr(e, Fields.ACCUMULATED_COUNT, 0, interner));
                peakThreads = Math.max(peakThreads, Events.longOr(e, Fields.PEAK_COUNT, Nulls.LONG_NULL, interner));
            }
            case EventKinds.RESIDENT_SET_SIZE ->
                    residentSet.add(Events.startNanos(e), Events.longOr(e, Fields.SIZE, 0, interner));
            case EventKinds.EXCEPTION_STATISTICS ->
                    throwablesCreated.add(Events.startNanos(e), Events.longOr(e, Fields.THROWABLES, 0, interner));
            case EventKinds.JAVA_EXCEPTION_THROW -> throwable(e);
            case EventKinds.THREAD_CPU_LOAD -> {
                final ThreadRef thread = Events.thread(e, Fields.EVENT_THREAD, interner);
                if (thread != null) {
                    threadCpu.add(thread, Events.startNanos(e), Events.doubleOr(e, Fields.USER, 0, interner)
                            + Events.doubleOr(e, Fields.SYSTEM, 0, interner));
                }
            }
            case EventKinds.THREAD_START -> {
                // When a thread's first CPU reading began: see ThreadCpu.
                final ThreadRef thread = Events.thread(e, Fields.THREAD, interner);
                if (thread != null) {
                    threadCpu.start(thread, Events.startNanos(e), Events.isAttach(e,
                            Events.thread(e, Fields.PARENT_THREAD, interner), Events.stack(e, interner), interner));
                }
            }
            case EventKinds.NATIVE_MEMORY_USAGE -> {
                final String category = Events.stringOr(e, Fields.TYPE, "?", interner);
                final int index = nativeByCategory.keyIndex(category);
                final Points points = index < 0 ? nativeByCategory.valueAtQuick(index)
                        : nativeByCategory.putAt(index, category, new Points());
                points.add(Events.startNanos(e), Events.longOr(e, Fields.COMMITTED, 0, interner));
            }
            case EventKinds.NATIVE_MEMORY_USAGE_TOTAL ->
                    nativeTotal.add(Events.startNanos(e), Events.longOr(e, Fields.COMMITTED, 0, interner));
            case EventKinds.OS_INFORMATION -> {
                if (osVersion == null) {
                    osVersion = Events.stringOr(e, Fields.OS_VERSION, null, interner);
                }
            }
            case EventKinds.JVM_INFORMATION -> {
                if (jvmVersion == null) {
                    jvmVersion = Events.stringOr(e, Fields.JVM_VERSION, null, interner);
                }
            }
            case EventKinds.JAVA_ERROR_THROW -> {
                final String cls = Events.className(e, Fields.THROWN_CLASS, interner);
                errors.increment(cls == null ? "?" : cls, 1);
                errorTimes.add(Events.startNanos(e));
                errorRuns.add(currentRun);
            }
            // In the recording's own unit: nanoseconds on JDK 25, milliseconds on JDK 17.
            case EventKinds.THREAD_SLEEP ->
                    wakeup(e, Events.durationNanosOr(e, Fields.TIME, Nulls.LONG_NULL, interner));
            // Nanoseconds on every JDK, Long.MIN_VALUE for an untimed park; a deadline (parkUntil) is
            // on the wall clock, which the event's tick-clock end can disagree with, so it is left out.
            case EventKinds.THREAD_PARK -> wakeup(e, Events.longOr(e, Fields.TIMEOUT, Nulls.LONG_NULL, interner));
            case EventKinds.OBJECT_ALLOCATION_OUTSIDE_TLAB -> outsideTlab(e);
            case EventKinds.EXECUTE_VM_OPERATION -> vmOperation(e);
            case EventKinds.UNSIGNED_LONG_FLAG -> flag(e);
            default -> {
            }
        }
    }

    /// Reads the size alone, unless the allocation can be humongous (P3). The region size can come later in the file,
    /// so [#humongous] applies it.
    private void outsideTlab(@Transient final RecordedEvent e) {
        outsideTlabEvents++;
        final long bytes = Events.longOr(e, Fields.ALLOCATION_SIZE, 0, interner);
        if (bytes >= keepFromBytes) {
            bigSizes.add(bytes);
            bigStacks.add(Events.stack(e, interner));
        }
    }

    private void vmOperation(@Transient final RecordedEvent e) {
        vmOperationEvents++;
        final String name = Events.stringOr(e, Fields.OPERATION, "?", interner);
        final int index = vmOperations.keyIndex(name);
        final Operation op = index < 0 ? vmOperations.valueAtQuick(index)
                : vmOperations.putAt(index, name, new Operation());
        op.times.add(Events.startNanos(e));
        op.times.add(Events.endNanos(e));
        op.atSafepoint += Events.booleanOr(e, Fields.SAFEPOINT, false, interner) ? 1 : 0;
    }

    /// One VM operation's tally: start and end of each, clipped to the span in [#vmOperationRows].
    private static final class Operation {
        final LongList times = new LongList(4);
        long atSafepoint;
    }

    /// A `jdk.UnsignedLongFlag`: G1's region size, once.
    private void flag(@Transient final RecordedEvent e) {
        if (regionBytes == Nulls.LONG_NULL && REGION_FLAG.equals(Events.stringOr(e, Fields.NAME, "", interner))) {
            final long value = Events.longOr(e, Fields.VALUE, Nulls.LONG_NULL, interner);
            if (value > 0) {
                regionBytes = value;
                keepFromBytes = Math.max(keepFromBytes, value / 2);
            }
        }
    }

    /// Counts a collection (R1). A `G1Old` repeats the cause of the young pause that started it, a millisecond
    /// earlier, so its cause is not counted.
    private void collection(@Transient final RecordedEvent e) {
        final long t = Events.startNanos(e);
        final String name = Events.stringOr(e, Fields.NAME, "?", interner);
        collections.increment(name, 1);
        if (!HealthReport.CONCURRENT_CYCLE.equals(name)) {
            final String cause = Events.stringOr(e, Fields.CAUSE, "?", interner);
            causes.increment(cause, 1);
            switch (cause) {
                case HUMONGOUS -> when(Finding.Kind.HUMONGOUS_ALLOCATION, t);
                case METASPACE -> when(Finding.Kind.METASPACE_GC, t);
                case SYSTEM_GC -> when(Finding.Kind.SYSTEM_GC, t);
                default -> {
                }
            }
        }
        if (FULL_COLLECTORS.contains(name)) {
            when(Finding.Kind.FULL_GC, t);
        }
        addCollection(pauses, t, e, interner);
    }

    /// Appends a `jdk.GarbageCollection` to `pauses`: start, end, sum of pauses, longest pause, GC id.
    public static void addCollection(final LongList pauses, final long startNanos, @Transient final RecordedEvent e,
            final Interner interner) {
        pauses.add(startNanos);
        pauses.add(Events.endNanos(e));
        pauses.add(Events.durationNanosOr(e, Fields.SUM_OF_PAUSES, 0, interner));
        pauses.add(Events.durationNanosOr(e, Fields.LONGEST_PAUSE, 0, interner));
        pauses.add(Events.longOr(e, Fields.GC_ID, Nulls.LONG_NULL, interner));
    }

    /// Appends a `jdk.GCPhasePause` to `phases`: start, end, GC id.
    public static void addPhasePause(final LongList phases, @Transient final RecordedEvent e,
            final Interner interner) {
        phases.add(Events.startNanos(e));
        phases.add(Events.endNanos(e));
        phases.add(Events.longOr(e, Fields.GC_ID, Nulls.LONG_NULL, interner));
    }

    /// Appends where a run starts in `pauses` and in `phases` to `runs`. Call it as each run begins.
    public static void addRun(final LongList runs, final LongList pauses, final LongList phases) {
        runs.add(pauses.size());
        runs.add(phases.size());
    }

    /// A timed sleep or park that asked for `askedNanos`; one that woke far past it is counted.
    private void wakeup(@Transient final RecordedEvent e, final long askedNanos) {
        if (askedNanos <= 0) {
            return;
        }
        final long startNanos = Events.startNanos(e);
        final long lateNanos = Events.endNanos(e) - startNanos - askedNanos;
        if (lateNanos < LATE_WAKEUP_NANOS) {
            return;
        }
        final ThreadRef thread = interner.thread(e);
        lateWakeups++;
        lateOnVirtual += thread != null && thread.isVirtual() ? 1 : 0;
        when(Finding.Kind.LATE_WAKEUP, startNanos);
        if (lateNanos > worstLateNanos) {
            worstLateNanos = lateNanos;
            worstLateAskedNanos = askedNanos;
            worstLateThread = thread;
        }
    }

    private void when(final Finding.Kind kind, final long t) {
        final int k = kind.ordinal();
        first[k] = first[k] == Nulls.LONG_NULL ? t : Math.min(first[k], t);
        last[k] = Math.max(last[k], t);
    }

    /// Counts a throwable (R38). The JDK emits the event from the constructor of `Throwable` and again from that of
    /// `Error`; the second has `Error.<init>` on top. The JVM's own `OutOfMemoryError`, for the heap or metaspace,
    /// never runs a constructor and is never recorded.
    private void throwable(@Transient final RecordedEvent e) {
        final Stack stack = Events.stack(e, interner);
        final Frame top = stack.topOrNull();
        if (top != null && top.type().equals(ERROR) && top.method().equals("<init>")) {
            return;
        }
        samples++;
        final String raw = Events.className(e, Fields.THROWN_CLASS, interner);
        final String cls = raw == null ? "?" : raw;
        final long time = Events.startNanos(e);
        if (cls.equals(OUT_OF_MEMORY)) {
            when(Finding.Kind.OUT_OF_MEMORY, time);
        }
        final int index = byClass.keyIndex(cls);
        final Thrown thrown;
        if (index < 0) {
            thrown = byClass.valueAtQuick(index);
            thrown.times.add(time);
        } else {
            final String message = Events.stringOr(e, Fields.MESSAGE, null, interner);
            thrown = byClass.putAt(index, cls, new Thrown(time, message == null || message.length() <= MESSAGE_CHARS
                    ? message : message.substring(0, MESSAGE_CHARS) + "…", pathClasses != null
                    && (pathClasses.test(cls) || pathClasses.test(ClassNames.pretty(cls)))));
        }
        site(stack, cls).samples++;
        if (thrown.listsPaths) {
            path(stack, cls).count++;
        }
    }

    /// One throwable class so far. A burst at start-up and a steady trickle differ only in the times: the first and
    /// last alone do not tell them apart when one straggler comes late.
    private static final class Thrown {
        /// Creation times, in file order until [#classRows] sorts them.
        final LongList times = new LongList(16);
        /// The first event's message, as an example; `null` when it had none.
        final String message;
        /// Whether `--throwable` names the class, decided once per class.
        final boolean listsPaths;

        Thrown(final long time, final String message, final boolean listsPaths) {
            times.add(time);
            this.message = message;
            this.listsPaths = listsPaths;
        }
    }

    /// The first characters of a message kept as its class's example.
    static final int MESSAGE_CHARS = 120;

    /// The row of a throwable's site (R41), worked out once per stack (P2).
    private Site site(final Stack stack, final String cls) {
        final int index = sites.keyIndex(stack);
        // Without a stack trace every class has the same, empty stack (R41).
        if (index < 0 && sites.valueAtQuick(index).className.equals(cls)) {
            return sites.valueAtQuick(index);
        }
        final Stack below = belowConstruction(stack, cls);
        final int site = key.frameIndex(below);
        final String name = site < 0 ? Absent.NO_STACK : key.name(below.frameQuick(site));
        // Stacks that differ above the site, or in line numbers the key leaves out, are one row.
        final String rowKey = name + "\u0000" + cls;
        final int row = bySite.keyIndex(rowKey);
        final Site found = row < 0 ? bySite.valueAtQuick(row) : bySite.putAt(row, rowKey, new Site(name, cls,
                site < 0 ? stack : below));
        sites.put(stack, found);
        return found;
    }

    /// `stack` from the first frame below the construction of a throwable of class `cls`.
    private static Stack belowConstruction(final Stack stack, final String cls) {
        final int depth = stack.depth();
        int from = 0;
        for (int i = 0; i < depth; i++) {
            final Frame f = stack.frameQuick(i);
            if (isOfClass(f, cls) && f.method().equals("<init>")) {
                from = i + 1;
                break;
            }
        }
        while (from < depth && isOfClass(stack.frameQuick(from), cls)) {
            from++;
        }
        return from == 0 ? stack : new Stack(stack.frames().subList(from, depth), stack.isTruncated());
    }

    /// Whether the frame is of the class an event names: a frame of a hidden class also has the JVM's address (R40).
    private static boolean isOfClass(final Frame frame, final String cls) {
        return Frame.stableClass(frame.type()).equals(cls);
    }

    /// The row of a throwable's creating path (R42), worked out once per stack (P2).
    private Path path(final Stack stack, final String cls) {
        final int index = pathsByStack.keyIndex(stack);
        if (index < 0 && pathsByStack.valueAtQuick(index).className.equals(cls)) {
            return pathsByStack.valueAtQuick(index);
        }
        final Stack below = belowConstruction(stack, cls);
        final int site = key.frameIndex(below);
        final Stack path = site <= 0 ? below
                : new Stack(below.frames().subList(site, below.depth()), below.isTruncated());
        // A path is told from its neighbours by its caller: a factory every path goes through is its first frame.
        final String name = path.isEmpty() ? Absent.NO_STACK : path.depth() == 1 ? key.name(path.frameQuick(0))
                : key.name(path.frameQuick(0)) + " <- " + key.name(path.frameQuick(1));
        final StringBuilder rowKey = new StringBuilder(cls);
        for (int i = 0, depth = path.depth(); i < depth; i++) {
            rowKey.append('\n').append(key.name(path.frameQuick(i)));
        }
        final String k = rowKey.toString();
        final int row = byPath.keyIndex(k);
        final Path found = row < 0 ? byPath.valueAtQuick(row) : byPath.putAt(row, k, new Path(name, cls, path));
        pathsByStack.put(stack, found);
        return found;
    }

    /// One creating path of one class.
    private static final class Path {
        final String name;
        final String className;
        final Stack stack;
        long count;

        Path(final String name, final String className, final Stack stack) {
            this.name = name;
            this.className = className;
            this.stack = stack;
        }
    }

    /// One site of one class.
    private static final class Site {
        final String name;
        final String className;
        final Stack stack;
        long samples;

        Site(final String name, final String className, final Stack stack) {
            this.name = name;
            this.className = className;
            this.stack = stack;
        }
    }

    @Override
    public void finish(final RecordingInfo info) {
        final Map<String, Long> collectionsMap = sorted(collections);
        final Map<String, Long> causesMap = sorted(causes);
        final Gc gc = new Gc(collectionsMap, causesMap, oldCycles, paused(info, false), paused(info, true), gcTimeRatio,
                pauseTargetNanos, maxHeapBytes);
        final List<Series> trends = new ArrayList<>(5);
        heapAfterGc.series(HealthReport.HEAP_AFTER_GC, Series.Unit.BYTES, trends);
        residentSet.series(HealthReport.RESIDENT_SET, Series.Unit.BYTES, trends);
        liveThreads.series(HealthReport.LIVE_THREADS, Series.Unit.COUNT, trends);
        jvmCpu.series(HealthReport.JVM_CPU, Series.Unit.FRACTION, trends);
        machineCpu.series("Machine CPU", Series.Unit.FRACTION, trends);
        final Threads threads = new Threads(threadsStarted.span(), peakThreads);
        // Sampled in any part of the span, the file does not hold every throwable thrown: the last
        // throttle that sampled stands for it, and the report says when it changed.
        final String throttle = info.settingOver(EventKinds.nameOf(EventKinds.JAVA_EXCEPTION_THROW), "throttle")
                .stream().map(RecordingInfo.Setting::value).filter(RecordingInfo::isThrottle)
                .reduce((a, b) -> b).orElse(null);
        final Throwables throwables = new Throwables(created(throwablesCreated, errorTimes, errorRuns),
                throwablesCreated.duration(), samples, throttle, classRows(), siteRows(), sorted(errors),
                HealthReport.siteRule(key));
        final ThreadCpu.Result cpu = threadCpu.result(info);
        final List<String> warnings = new ArrayList<>(1);
        final String jvmCpuWarning = jvmCpuWarning(trends, cpu, osVersion, jvmVersion);
        if (jvmCpuWarning != null) {
            warnings.add(jvmCpuWarning);
        }
        report = new HealthReport(info, findings(info, gc), gc, trends, threads, throwables, cpu,
                nativeMemory(), warnings, humongous(), new VmOperations(vmOperationEvents,
                vmOperationRows(info.span())), throwablePaths(), heapAfterEachGc(info));
    }

    /// The allocations of more than half a region, by site (R46).
    private Humongous humongous() {
        final List<AllocationSite> rows = new ArrayList<>();
        if (regionBytes != Nulls.LONG_NULL) {
            final long thresholdBytes = regionBytes / 2;
            final Map<String, long[]> tally = new HashMap<>();
            final Map<String, Stack> firstStack = new HashMap<>();
            for (int i = 0, n = bigSizes.size(); i < n; i++) {
                final long bytes = bigSizes.getQuick(i);
                if (bytes > thresholdBytes) {
                    final Stack stack = bigStacks.getQuick(i);
                    final int at = key.frameIndex(stack);
                    final String site = at < 0 ? Absent.NO_STACK : key.name(stack.frameQuick(at));
                    final long[] t = tally.computeIfAbsent(site, _ -> new long[2]);
                    t[0] += bytes;
                    t[1]++;
                    firstStack.putIfAbsent(site, stack);
                }
            }
            for (final Map.Entry<String, long[]> e : tally.entrySet()) {
                rows.add(new AllocationSite(e.getKey(), e.getValue()[0], e.getValue()[1],
                        firstStack.get(e.getKey())));
            }
            rows.sort(Comparator.comparingLong(AllocationSite::bytes).reversed()
                    .thenComparing(Comparator.comparingLong(AllocationSite::count).reversed())
                    .thenComparing(AllocationSite::site));
        }
        return new Humongous(regionBytes, outsideTlabEvents, rows);
    }

    /// One row per VM operation, its time cut to the span (R47).
    private List<VmOperation> vmOperationRows(final Interval span) {
        final List<VmOperation> rows = new ArrayList<>(vmOperations.size());
        for (int s = 0, n = vmOperations.slots(); s < n; s++) {
            if (vmOperations.hasKeyAtSlot(s)) {
                final Operation op = vmOperations.valueAtSlot(s);
                long totalNanos = 0;
                long longestNanos = 0;
                for (int i = 0, m = op.times.size(); i < m; i += 2) {
                    final long nanos = Math.max(0, Math.min(op.times.getQuick(i + 1), span.end())
                            - Math.max(op.times.getQuick(i), span.start()));
                    totalNanos += nanos;
                    longestNanos = Math.max(longestNanos, nanos);
                }
                rows.add(new VmOperation(vmOperations.keyAtSlot(s), op.times.size() / 2, totalNanos, longestNanos,
                        op.atSafepoint));
            }
        }
        rows.sort(Comparator.comparingLong(VmOperation::totalNanos).reversed().thenComparing(VmOperation::operation));
        return rows;
    }

    /// The paths of the classes `--throwable` names, the most events first; `null` without it.
    private ThrowablePaths throwablePaths() {
        if (pathClasses == null) {
            return null;
        }
        final Map<String, List<Path>> byClassName = new HashMap<>();
        for (int s = 0, n = byPath.slots(); s < n; s++) {
            if (byPath.hasKeyAtSlot(s)) {
                final Path p = byPath.valueAtSlot(s);
                byClassName.computeIfAbsent(p.className, _ -> new ArrayList<>()).add(p);
            }
        }
        final List<ClassPaths> classes = new ArrayList<>(byClassName.size());
        for (final Map.Entry<String, List<Path>> e : byClassName.entrySet()) {
            final List<PathRow> paths = new ArrayList<>(e.getValue().size());
            for (final Path p : e.getValue()) {
                paths.add(new PathRow(distinctName(p, e.getValue()), p.count, p.stack));
            }
            paths.sort(Comparator.comparingLong(PathRow::count).reversed().thenComparing(PathRow::site));
            classes.add(new ClassPaths(e.getKey(), byClass.get(e.getKey()).times.size(), paths));
        }
        classes.sort(Comparator.comparingLong(ClassPaths::count).reversed().thenComparing(ClassPaths::className));
        return new ThrowablePaths(pathClasses.toString(), classes);
    }

    /// The name of `p`, with the first frame that tells it from the paths of its class that share it (R43).
    private String distinctName(final Path p, final List<Path> paths) {
        int differs = -1;
        for (final Path other : paths) {
            if (other != p && other.name.equals(p.name)) {
                int i = 0;
                final int common = Math.min(p.stack.depth(), other.stack.depth());
                while (i < common && key.name(p.stack.frameQuick(i)).equals(key.name(other.stack.frameQuick(i)))) {
                    i++;
                }
                differs = Math.max(differs, i);
            }
        }
        return differs < 2 || differs >= p.stack.depth() ? p.name
                : p.name + " … <- " + key.name(p.stack.frameQuick(differs));
    }

    /// The heap after each collection (R48), or `null` when the rows would not be all of them (R49).
    private List<HeapAfterGc> heapAfterEachGc(final RecordingInfo info) {
        final boolean collected = pauses.size() > 0
                || info.isEnabledThroughout(EventKinds.nameOf(EventKinds.GARBAGE_COLLECTION));
        final boolean summarised = afterGc.size() > 0
                || info.isEnabledAnywhere(EventKinds.nameOf(EventKinds.GC_HEAP_SUMMARY));
        if (!collected || !summarised) {
            return null;
        }
        final long[][] rows = new long[pauses.size() / 5][];
        final int runCount = Math.max(1, afterGcRuns.size());
        for (int r = 0; r < runCount; r++) {
            final boolean isLast = r + 1 == runCount;
            matchHeap(rows, r == 0 ? 0 : (int) runs.getQuick(r * 2) / 5,
                    isLast ? rows.length : (int) runs.getQuick(r * 2 + 2) / 5,
                    r == 0 ? 0 : (int) afterGcRuns.getQuick(r),
                    isLast ? afterGc.size() : (int) afterGcRuns.getQuick(r + 1));
        }
        Arrays.sort(rows, Comparator.comparingLong(r -> r[0]));
        final List<HeapAfterGc> out = new ArrayList<>(rows.length);
        for (final long[] r : rows) {
            out.add(new HeapAfterGc(r[1], r[2], r[3]));
        }
        return out;
    }

    /// Fills the rows of one run's collections, each a start, GC id, time and heap, from that run's summaries:
    /// the slots of `afterGc` from `fromSlot` to before `toSlot` (R48).
    private void matchHeap(final long[][] rows, final int fromRow, final int toRow, final int fromSlot,
            final int toSlot) {
        final LongObjHashMap<LongList> byId = new LongObjHashMap<>((toSlot - fromSlot) / 3 * 2 + 1);
        for (int i = fromSlot; i < toSlot; i += 3) {
            final long gcId = afterGc.getQuick(i + 1);
            final int index = byId.keyIndex(gcId);
            (index < 0 ? byId.valueAtQuick(index) : byId.putAt(index, gcId, new LongList(1))).add(i);
        }
        for (int c = fromRow; c < toRow; c++) {
            final long start = pauses.getQuick(c * 5);
            final long end = pauses.getQuick(c * 5 + 1);
            final long gcId = pauses.getQuick(c * 5 + 4);
            final LongList candidates = byId.get(gcId);
            int match = -1;
            for (int j = 0, m = candidates == null ? 0 : candidates.size(); j < m; j++) {
                final int i = (int) candidates.getQuick(j);
                final long t = afterGc.getQuick(i);
                if (t >= start && t <= end) {
                    match = i;
                }
            }
            rows[c] = new long[] {start, gcId, match < 0 ? end : afterGc.getQuick(match),
                    match < 0 ? Nulls.LONG_NULL : afterGc.getQuick(match + 2)};
        }
    }

    /// The committed memory of each NMT category, the total first (R28). Without `-XX:NativeMemoryTracking` the JVM
    /// writes none.
    private List<Series> nativeMemory() {
        final List<Series> out = new ArrayList<>(nativeByCategory.size() + 1);
        nativeTotal.series("Total", Series.Unit.BYTES, out);
        final List<Series> categories = new ArrayList<>(nativeByCategory.size());
        for (int s = 0, n = nativeByCategory.slots(); s < n; s++) {
            if (nativeByCategory.hasKeyAtSlot(s)) {
                nativeByCategory.valueAtSlot(s).series(nativeByCategory.keyAtSlot(s), Series.Unit.BYTES, categories);
            }
        }
        categories.sort(Comparator.comparingDouble(Series::end).reversed().thenComparing(Series::name));
        out.addAll(categories);
        return out;
    }

    /// What makes the `JVM CPU` trend wrong, or `null` (R30 to R32). `jdk.ThreadCPULoad` divides by the JVM's active
    /// processors everywhere. `jdk.CPULoad` does on macOS, and on Linux divides by the host's, so a JVM held to fewer
    /// CPUs reads lower there with nothing wrong. The margin, half again and a point, is for two figures read over
    /// different stretches: 22 sound recordings had the threads at 0.28 to 1.03 of the JVM's figure.
    static String jvmCpuWarning(final List<Series> trends, final ThreadCpu.Result cpu, final String osVersion,
            final String jvmVersion) {
        Series jvm = null;
        for (final Series s : trends) {
            if (s.name().equals(HealthReport.JVM_CPU)) {
                jvm = s;
            }
        }
        if (jvm == null) {
            return null;
        }
        if (cpuInTicks(jvmVersion)) {
            return String.format(Locale.ROOT, "JVM CPU (jdk.CPULoad) averages %s of the JVM's CPUs, 3/125 of what it "
                    + "used: this JVM, a JDK before 17.0.13, 21.0.4, 22.0.2 and 23 on Apple silicon, reads its CPU "
                    + "time in 24 MHz ticks as nanoseconds (JDK-8326446); times 125/3 the average is %s",
                    jvm.format(jvm.mean()), jvm.format(jvm.mean() * 125 / 3));
        }
        if (cpu.isKnown() && osVersion != null && osVersion.contains("Darwin")
                && cpu.share() > jvm.mean() * 1.5 + 0.01) {
            return String.format(Locale.ROOT, "JVM CPU (jdk.CPULoad) averages %s of the JVM's CPUs, below the %s its "
                    + "own Java threads used (jdk.ThreadCPULoad): the JVM's figure is wrong in this recording; the "
                    + "threads' figure is a floor, as it leaves out the threads that are not Java threads (the "
                    + "collector's)", jvm.format(jvm.mean()), jvm.format(cpu.share()));
        }
        return null;
    }

    /// Whether the JVM has JDK-8326446 (R30): it takes 24 MHz Mach ticks for nanoseconds, so its figures are 3/125 of
    /// the truth.
    static boolean cpuInTicks(final String jvmVersion) {
        final String marker = "for bsd-aarch64 JRE (";
        final int at = jvmVersion == null ? -1 : jvmVersion.indexOf(marker);
        if (at < 0) {
            return false;
        }
        final int from = at + marker.length();
        int to = from;
        while (to < jvmVersion.length() && (Character.isDigit(jvmVersion.charAt(to)) || jvmVersion.charAt(to) == '.')) {
            to++;
        }
        final String[] parts = jvmVersion.substring(from, to).split("\\.");
        if (parts.length == 0) {
            return false;
        }
        final int feature;
        final int update;
        try {
            feature = Integer.parseInt(parts[0]);
            update = parts.length > 2 ? Integer.parseInt(parts[2]) : 0;
        } catch (final NumberFormatException _) {
            return false;
        }
        return switch (feature) {
            case 17 -> update < 13;
            case 21 -> update < 4;
            case 22 -> update < 2;
            default -> feature < 23;
        };
    }

    /// The throwables created between the first and last reading of each run, every `Error` once (R25).
    ///
    /// @param counts the `jdk.ExceptionStatistics` readings
    /// @param errorTimes when each `jdk.JavaErrorThrow` happened
    /// @param errorRuns the run each of them was read in
    static long created(final Points counts, final LongList errorTimes, final LongList errorRuns) {
        final long span = counts.span();
        if (span == Nulls.LONG_NULL) {
            return Nulls.LONG_NULL;
        }
        final int runCount = counts.runCount();
        final long[] from = new long[runCount];
        final long[] to = new long[runCount];
        for (int r = 0; r < runCount; r++) {
            from[r] = counts.firstTime(r);
            to[r] = counts.lastTime(r);
        }
        long twice = 0;
        for (int i = 0, n = errorTimes.size(); i < n; i++) {
            final int run = (int) errorRuns.getQuick(i);
            if (run < runCount) {
                final long t = errorTimes.getQuick(i);
                twice += t > from[run] && t <= to[run] ? 1 : 0;
            }
        }
        return span - twice;
    }

    /// The pause time in the span, or the longest pause (R15). The sum is what [#pausedPerBucket] places, so a
    /// `timeline` of the span adds up to it.
    private long paused(final RecordingInfo info, final boolean longest) {
        return pausedIn(pauses, phasePauses, runs, info.isWindowed() || !longest ? info.span() : null,
                phaseTimed(info), longest);
    }

    /// Whether a collection that starts at a time had every phase pause recorded (R8). Settings change between chunks.
    public static LongPredicate phaseTimed(final RecordingInfo info) {
        final String phase = EventKinds.nameOf(EventKinds.GC_PHASE_PAUSE);
        return startNanos -> info.isEnabledAt(phase, startNanos) && info.thresholdNanosAt(phase, startNanos) == 0;
    }

    /// The pause time of every run, added up, or the longest pause of any (R12, R14). `runs` is what [#addRun] made;
    /// with two slots or fewer the file is one run.
    static long pausedIn(final LongList pauses, final LongList phases, final LongList runs,
            final Interval windowOrNull, final LongPredicate phaseTimedAt, final boolean longest) {
        if (runs.size() <= 2) {
            return pausedIn(pauses, phases, windowOrNull, phaseTimedAt, longest);
        }
        long nanos = 0;
        for (int r = 0, n = runs.size() / 2; r < n; r++) {
            final long runNanos = pausedIn(ofRun(pauses, runs, r, 0), ofRun(phases, runs, r, 1), windowOrNull,
                    phaseTimedAt, longest);
            nanos = longest ? Math.max(nanos, runNanos) : nanos + runNanos;
        }
        return nanos;
    }

    /// Run `r`'s slots of `list`, whose runs start at slot `column` of each pair in `runs`.
    private static LongList ofRun(final LongList list, final LongList runs, final int r, final int column) {
        final int from = (int) runs.getQuick(r * 2 + column);
        final int to = r * 2 + 2 < runs.size() ? (int) runs.getQuick(r * 2 + 2 + column) : list.size();
        final LongList out = new LongList(Math.max(1, to - from));
        for (int i = from; i < to; i++) {
            out.add(list.getQuick(i));
        }
        return out;
    }

    /// The same for one run; `windowOrNull` is `null` for no bound.
    static long pausedIn(final LongList pauses, final LongList phases, final Interval windowOrNull,
            final LongPredicate phaseTimedAt, final boolean longest) {
        if (!longest) {
            return place(pauses, phases, windowOrNull == null ? ALL_TIME : windowOrNull, phaseTimedAt, null, null,
                    null);
        }
        long longestNanos = 0;
        if (windowOrNull == null) {
            for (int i = 0, n = pauses.size(); i < n; i += 5) {
                longestNanos = Math.max(longestNanos, pauses.getQuick(i + 3));
            }
            return longestNanos;
        }
        final long[] shares = phaseShares(pauses, phases, windowOrNull);
        for (int i = 0, c = 0, n = pauses.size(); i < n; i += 5, c += 4) {
            if (shares[c + 2] >= 0) {
                longestNanos = Math.max(longestNanos, shares[c + 1]);
            } else if (!isPhaseTimed(pauses, i, phaseTimedAt)) {
                final long overlapNanos = Math.max(0, Math.min(pauses.getQuick(i + 1), windowOrNull.end())
                        - Math.max(pauses.getQuick(i), windowOrNull.start()));
                longestNanos = Math.max(longestNanos, Math.min(pauses.getQuick(i + 3), overlapNanos));
            }
        }
        return longestNanos;
    }

    /// Whether the collection at slot `i` of `pauses` had its phase pauses recorded: it needs a GC id.
    private static boolean isPhaseTimed(final LongList pauses, final int i, final LongPredicate phaseTimedAt) {
        return pauses.getQuick(i + 4) != Nulls.LONG_NULL && phaseTimedAt.test(pauses.getQuick(i));
    }

    /// Four slots per collection of one run (R7): its phase pauses' parts inside `window`, added up; the longest part;
    /// the longest of those pauses whole, -1 when it has none; when that one started.
    static long[] phaseShares(final LongList pauses, final LongList phases, final Interval window) {
        return phaseShares(pauses, phases, window, null);
    }

    /// The same for every run, each on its own, in the runs' order.
    private static long[] phaseShares(final LongList pauses, final LongList phases, final LongList runs,
            final Interval window) {
        if (runs.size() <= 2) {
            return phaseShares(pauses, phases, window);
        }
        final long[] shares = new long[pauses.size() / 5 * 4];
        for (int r = 0, n = runs.size() / 2; r < n; r++) {
            final long[] run = phaseShares(ofRun(pauses, runs, r, 0), ofRun(phases, runs, r, 1), window);
            System.arraycopy(run, 0, shares, (int) runs.getQuick(r * 2) / 5 * 4, run.length);
        }
        return shares;
    }

    /// [#phaseShares], adding each counted phase pause's part inside `window` to `insideOrNull`.
    private static long[] phaseShares(final LongList pauses, final LongList phases, final Interval window,
            final LongList insideOrNull) {
        final int collections = pauses.size() / 5;
        final long[] shares = new long[collections * 4];
        final LongObjHashMap<LongList> byId = new LongObjHashMap<>(16);
        for (int c = 0; c < collections; c++) {
            shares[c * 4 + 2] = -1;
            final long id = pauses.getQuick(c * 5 + 4);
            if (id != Nulls.LONG_NULL) {
                final int index = byId.keyIndex(id);
                (index < 0 ? byId.valueAtQuick(index) : byId.putAt(index, id, new LongList(2))).add(c);
            }
        }
        for (int i = 0, n = phases.size(); i < n; i += 3) {
            final long startNanos = phases.getQuick(i);
            final long endNanos = phases.getQuick(i + 1);
            final long insideNanos = Math.max(0, Math.min(endNanos, window.end())
                    - Math.max(startNanos, window.start()));
            final long id = phases.getQuick(i + 2);
            final LongList candidates = id == Nulls.LONG_NULL ? null : byId.get(id);
            // The reader delivers only the phases that overlap the window.
            if (insideNanos == 0 || candidates == null) {
                continue;
            }
            for (int k = 0, m = candidates.size(); k < m; k++) {
                final int c = (int) candidates.getQuick(k);
                if (startNanos >= pauses.getQuick(c * 5) && startNanos <= pauses.getQuick(c * 5 + 1)) {
                    shares[c * 4] += insideNanos;
                    shares[c * 4 + 1] = Math.max(shares[c * 4 + 1], insideNanos);
                    if (endNanos - startNanos > shares[c * 4 + 2]) {
                        shares[c * 4 + 2] = endNanos - startNanos;
                        shares[c * 4 + 3] = startNanos;
                    }
                    if (insideOrNull != null) {
                        insideOrNull.add(Math.max(startNanos, window.start()));
                        insideOrNull.add(Math.min(endNanos, window.end()));
                    }
                    break;
                }
            }
        }
        return shares;
    }

    /// The pause time inside each bucket of `window` (R13). Bucket `b` ends at `bucketEnds[b]`. A bucket holds more
    /// than its length only when two JVMs of one file paused at once.
    ///
    /// @param estimated set for each bucket that an estimated collection's span covers
    public static long[] pausedPerBucket(final LongList pauses, final LongList phases, final LongList runs,
            final Interval window, final LongPredicate phaseTimedAt, final long[] bucketEnds,
            final boolean[] estimated) {
        final long[] paused = new long[bucketEnds.length];
        if (runs.size() <= 2) {
            place(pauses, phases, window, phaseTimedAt, bucketEnds, paused, estimated);
            return paused;
        }
        for (int r = 0, n = runs.size() / 2; r < n; r++) {
            place(ofRun(pauses, runs, r, 0), ofRun(phases, runs, r, 1), window, phaseTimedAt, bucketEnds, paused,
                    estimated);
        }
        return paused;
    }

    /// Places one run's pauses on the time line inside `window` (R9 to R11). The earliest free time does not depend on
    /// where buckets end, so any cut of the window adds up to the same. With `bucketEndsOrNull` the parts go to
    /// `pausedOrNull` and the marks to `estimatedOrNull`.
    ///
    /// @return the time placed
    private static long place(final LongList pauses, final LongList phases, final Interval window,
            final LongPredicate phaseTimedAt, final long[] bucketEndsOrNull, final long[] pausedOrNull,
            final boolean[] estimatedOrNull) {
        final LongList exact = new LongList(16);
        final long[] shares = phaseShares(pauses, phases, window, exact);
        // Start, end and figure of each collection without phase pauses, in file order.
        final LongList estimates = new LongList(16);
        for (int i = 0, c = 0, n = pauses.size(); i < n; i += 5, c += 4) {
            if (shares[c + 2] >= 0 || isPhaseTimed(pauses, i, phaseTimedAt)) {
                continue;
            }
            final long startNanos = Math.max(pauses.getQuick(i), window.start());
            final long endNanos = Math.min(pauses.getQuick(i + 1), window.end());
            final long figureNanos = Math.min(pauses.getQuick(i + 2), endNanos - startNanos);
            if (figureNanos > 0) {
                estimates.add(startNanos);
                estimates.add(endNanos);
                estimates.add(figureNanos);
            }
        }
        // Every span's edges cut the time line into segments; a segment is paused from its start,
        // since every span that holds part of it holds all of it.
        final long[] edges = new long[exact.size() + estimates.size() / 3 * 2];
        int k = 0;
        for (int i = 0, n = exact.size(); i < n; i++) {
            edges[k++] = exact.getQuick(i);
        }
        for (int i = 0, n = estimates.size(); i < n; i += 3) {
            edges[k++] = estimates.getQuick(i);
            edges[k++] = estimates.getQuick(i + 1);
        }
        Arrays.sort(edges);
        k = 0;
        for (int i = 0; i < edges.length; i++) {
            if (i == 0 || edges[i] != edges[k - 1]) {
                edges[k++] = edges[i];
            }
        }
        final int segments = Math.max(0, k - 1);
        final long[] usedNanos = new long[segments];
        final boolean[] phased = new boolean[segments];
        // The first segment not yet full at or after each one, the last being a sentinel.
        final int[] next = new int[segments + 1];
        for (int g = 0; g <= segments; g++) {
            next[g] = g;
        }
        for (int i = 0, n = exact.size(); i < n; i += 2) {
            final int to = Arrays.binarySearch(edges, 0, k, exact.getQuick(i + 1));
            for (int g = notFull(next, Arrays.binarySearch(edges, 0, k, exact.getQuick(i))); g < to;
                    g = notFull(next, g + 1)) {
                usedNanos[g] = edges[g + 1] - edges[g];
                phased[g] = true;
                next[g] = g + 1;
            }
        }
        for (int i = 0, n = estimates.size(); i < n; i += 3) {
            final int to = Arrays.binarySearch(edges, 0, k, estimates.getQuick(i + 1));
            long leftNanos = estimates.getQuick(i + 2);
            for (int g = notFull(next, Arrays.binarySearch(edges, 0, k, estimates.getQuick(i)));
                    leftNanos > 0 && g < to; g = notFull(next, g + 1)) {
                final long lengthNanos = edges[g + 1] - edges[g];
                final long takenNanos = Math.min(leftNanos, lengthNanos - usedNanos[g]);
                usedNanos[g] += takenNanos;
                leftNanos -= takenNanos;
                if (usedNanos[g] == lengthNanos) {
                    next[g] = g + 1;
                }
            }
        }
        // Each phase pause counts whole, even where another overlaps it: only two JVMs' pauses in a
        // joined file can, and each JVM was paused for its own.
        long totalNanos = 0;
        for (int i = 0, n = exact.size(); i < n; i += 2) {
            totalNanos += exact.getQuick(i + 1) - exact.getQuick(i);
            if (bucketEndsOrNull != null) {
                addToBuckets(window, bucketEndsOrNull, exact.getQuick(i), exact.getQuick(i + 1), pausedOrNull);
            }
        }
        for (int g = 0; g < segments; g++) {
            if (phased[g]) {
                continue;
            }
            totalNanos += usedNanos[g];
            if (bucketEndsOrNull != null && usedNanos[g] > 0) {
                addToBuckets(window, bucketEndsOrNull, edges[g], edges[g] + usedNanos[g], pausedOrNull);
            }
        }
        // An estimate's place is a convention, so every bucket its span covers is marked.
        for (int i = 0, n = estimates.size(); bucketEndsOrNull != null && i < n; i += 3) {
            for (int j = firstBucketAfter(bucketEndsOrNull, estimates.getQuick(i)); j < bucketEndsOrNull.length;
                    j++) {
                estimatedOrNull[j] = true;
                if (bucketEndsOrNull[j] >= estimates.getQuick(i + 1)) {
                    break;
                }
            }
        }
        return totalNanos;
    }

    /// Adds the part of `[startNanos, endNanos)` inside each bucket to `paused`.
    private static void addToBuckets(final Interval window, final long[] bucketEnds, final long startNanos,
            final long endNanos, final long[] paused) {
        for (int j = firstBucketAfter(bucketEnds, startNanos); j < bucketEnds.length; j++) {
            final long fromNanos = j == 0 ? window.start() : bucketEnds[j - 1];
            paused[j] += Math.min(endNanos, bucketEnds[j]) - Math.max(startNanos, fromNanos);
            if (bucketEnds[j] >= endNanos) {
                break;
            }
        }
    }

    /// The first bucket that ends after `nanos`.
    private static int firstBucketAfter(final long[] bucketEnds, final long nanos) {
        final int i = Arrays.binarySearch(bucketEnds, nanos);
        return i >= 0 ? i + 1 : -i - 1;
    }

    /// The first segment at or after `g` that is not full, shortening the path walked for the next call.
    private static int notFull(final int[] next, final int g) {
        int root = g;
        while (next[root] != root) {
            root = next[root];
        }
        int j = g;
        while (j != root) {
            final int up = next[j];
            next[j] = root;
            j = up;
        }
        return root;
    }

    /// Two slots for each collection that paused longer than `targetNanos` (R20): the pause, whole, and when it
    /// started.
    ///
    /// @param sharesOrNull what [#phaseShares] gave for the window; `null` for no window
    static LongList overTarget(final LongList pauses, final long[] sharesOrNull, final LongPredicate phaseTimedAt,
            final long targetNanos) {
        final LongList over = new LongList(8);
        for (int i = 0, c = 0, n = pauses.size(); i < n; i += 5, c += 4) {
            long pauseNanos = pauses.getQuick(i + 3);
            long atNanos = pauses.getQuick(i);
            if (sharesOrNull != null && sharesOrNull[c + 2] >= 0) {
                pauseNanos = sharesOrNull[c + 2];
                atNanos = sharesOrNull[c + 3];
            } else if (sharesOrNull != null && isPhaseTimed(pauses, i, phaseTimedAt)) {
                continue;
            }
            if (pauseNanos > targetNanos) {
                over.add(pauseNanos);
                over.add(atNanos);
            }
        }
        return over;
    }

    /// The conditions the JVM reports about itself, in [Finding.Kind] order.
    private List<Finding> findings(final RecordingInfo info, final Gc gc) {
        final List<Finding> out = new ArrayList<>();
        final Thrown thrownOom = byClass.get(OUT_OF_MEMORY);
        final long oom = thrownOom == null ? 0 : thrownOom.times.size();
        if (oom > 0) {
            final String message = thrownOom.message;
            add(out, info, Finding.Kind.OUT_OF_MEMORY, oom, oom + " OutOfMemoryError created", (message == null ? ""
                    : "\"" + message + "\" ") + "(JFR records one only when Java code constructs it, as for direct "
                    + "buffer memory; the JVM's own, for the heap or metaspace, never)");
        }
        countFailedCollections();
        final long failed = failedCollections;
        if (failed > 0) {
            add(out, info, Finding.Kind.EVACUATION_FAILED, failed,
                    failed + (failed == 1 ? " collection" : " collections") + " failed to evacuate",
                    "live objects had nowhere to be copied to, so the collector left them in place: "
                    + "a heap this close to full is the step before a full collection and an OutOfMemoryError");
        }
        long full = 0;
        final StringBuilder fullNames = new StringBuilder();
        for (final Map.Entry<String, Long> c : gc.collections().entrySet()) {
            if (FULL_COLLECTORS.contains(c.getKey())) {
                full += c.getValue();
                fullNames.append(fullNames.isEmpty() ? "" : ", ").append(c.getKey()).append(' ').append(c.getValue());
            }
        }
        if (full > 0) {
            add(out, info, Finding.Kind.FULL_GC, full, full + (full == 1 ? " full collection" : " full collections")
                    + " (" + fullNames + ")", "the whole heap collected in one pause, usually because the old "
                    + "generation filled faster than the collector could reclaim it");
        }
        if (gc.gcTimeRatio() != Nulls.INT_NULL && info.span().duration() > 0) {
            final double share = (double) gc.pauseNanos() / info.span().duration();
            final double goal = 1.0 / (1 + gc.gcTimeRatio());
            if (share > goal) {
                out.add(new Finding(Finding.Kind.GC_TIME_OVER_GOAL, gc.count(), Nulls.LONG_NULL, Nulls.LONG_NULL,
                        String.format(Locale.ROOT,
                        "%s paused in %s is %.1f%% of the time, over the JVM's own goal of %.1f%% (GCTimeRatio %d)",
                        Durations.format(gc.pauseNanos()), Durations.format(info.span().duration()), share * 100,
                        goal * 100, gc.gcTimeRatio())));
            }
        }
        if (gc.pauseTargetNanos() != Nulls.LONG_NULL) {
            final LongList over = overTarget(pauses, info.isWindowed()
                    ? phaseShares(pauses, phasePauses, runs, info.span()) : null, phaseTimed(info),
                    gc.pauseTargetNanos());
            long longestOverNanos = 0;
            for (int i = 0, n = over.size(); i < n; i += 2) {
                longestOverNanos = Math.max(longestOverNanos, over.getQuick(i));
                when(Finding.Kind.PAUSE_OVER_TARGET, over.getQuick(i + 1));
            }
            final int count = over.size() / 2;
            if (count > 0) {
                add(out, info, Finding.Kind.PAUSE_OVER_TARGET, count,
                        count + (count == 1 ? " collection" : " collections") + " paused longer than the target of "
                        + Durations.format(gc.pauseTargetNanos()) + " (MaxGCPauseMillis)",
                        "the longest " + Durations.format(longestOverNanos));
            }
        }
        if (lateWakeups > 0) {
            final String what = lateWakeups + (lateWakeups == 1 ? " timed sleep or park" : " timed sleeps or parks")
                    + " woke " + Durations.format(LATE_WAKEUP_NANOS) + " or more after the timeout (" + lateOnVirtual
                    + " on virtual threads)";
            final String on = worstLateThread == null ? "an unknown thread"
                    : "'" + worstLateThread.name() + "'" + (worstLateThread.isVirtual() ? " (virtual)" : "");
            add(out, info, Finding.Kind.LATE_WAKEUP, lateWakeups, what, "the worst asked for "
                    + Durations.format(worstLateAskedNanos) + " and woke " + Durations.format(worstLateNanos)
                    + " late, on " + on + ". A thread that was due ran that much later: the JVM did not schedule it"
                    + " (JDK 25 before 25.0.3 strands virtual threads in timed parks, JDK-8369227), the process was"
                    + " stopped, or the machine had no CPU to give it");
        }
        cause(gc, info, HUMONGOUS, Finding.Kind.HUMONGOUS_ALLOCATION, "an object of more than half a G1 region, "
                + "allocated straight into the old generation, forced a collection", out);
        cause(gc, info, METASPACE, Finding.Kind.METASPACE_GC, "class metadata reached the size at which the JVM "
                + "collects to unload classes, a size it raises after each such collection: a few while the "
                + "application starts are routine, ones that keep coming are classes loaded (or generated) faster "
                + "than they are unloaded", out);
        cause(gc, info, SYSTEM_GC, Finding.Kind.SYSTEM_GC, "something called System.gc()", out);
        return out;
    }

    private void cause(final Gc gc, final RecordingInfo info, final String cause, final Finding.Kind kind,
                       final String why, final List<Finding> out) {
        final long n = gc.causes().getOrDefault(cause, 0L);
        if (n > 0) {
            add(out, info, kind, n, n + (n == 1 ? " collection" : " collections") + " caused by " + cause, why);
        }
    }

    /// A finding that happened at instants: when goes between what and why.
    private void add(final List<Finding> out, final RecordingInfo info, final Finding.Kind kind, final long count,
                     final String what, final String why) {
        final long f = first[kind.ordinal()];
        final long l = last[kind.ordinal()];
        final String when = f == Nulls.LONG_NULL ? ""
                : f == l ? ", at " + Durations.offset(f - info.originNanos())
                : ", from " + Durations.offset(f - info.originNanos()) + " to "
                        + Durations.offset(l - info.originNanos());
        out.add(new Finding(kind, count, f, l, what + when + ": " + why));
    }

    /// Adds the different GC ids of the run that ends here, the unknown one among them (R17).
    private void countFailedCollections() {
        evacuationFailures.sort();
        for (int i = 0, n = evacuationFailures.size(); i < n; i++) {
            failedCollections += i == 0 || evacuationFailures.getQuick(i) != evacuationFailures.getQuick(i - 1) ? 1 : 0;
        }
        evacuationFailures.clear();
    }

    private List<ClassRow> classRows() {
        final List<ClassRow> rows = new ArrayList<>(byClass.size());
        for (int s = 0, n = byClass.slots(); s < n; s++) {
            if (byClass.hasKeyAtSlot(s)) {
                final Thrown t = byClass.valueAtSlot(s);
                final LongList times = t.times;
                times.sort();
                final int count = times.size();
                rows.add(new ClassRow(byClass.keyAtSlot(s), count, samples == 0 ? 0 : (double) count / samples,
                        t.message, times.getQuick(0), times.getQuick(count / 2), times.getQuick(count - 1)));
            }
        }
        rows.sort(Comparator.comparingLong(ClassRow::samples).reversed().thenComparing(ClassRow::className));
        return rows;
    }

    private List<SiteRow> siteRows() {
        final List<SiteRow> rows = new ArrayList<>(bySite.size());
        for (int s = 0, n = bySite.slots(); s < n; s++) {
            if (bySite.hasKeyAtSlot(s)) {
                final Site site = bySite.valueAtSlot(s);
                rows.add(new SiteRow(site.name, site.className, site.samples,
                        samples == 0 ? 0 : (double) site.samples / samples, site.stack));
            }
        }
        rows.sort(Comparator.comparingLong(SiteRow::samples).reversed().thenComparing(SiteRow::site)
                .thenComparing(SiteRow::className));
        return rows;
    }

    /// A counting table as a map, most first, ties by name, so two runs print alike.
    private static Map<String, Long> sorted(final ObjLongHashMap<String> counts) {
        final List<Map.Entry<String, Long>> entries = new ArrayList<>(counts.size());
        for (int s = 0, n = counts.slots(); s < n; s++) {
            if (counts.hasKeyAtSlot(s)) {
                entries.add(Map.entry(counts.keyAtSlot(s), counts.valueAtSlot(s)));
            }
        }
        entries.sort(Map.Entry.<String, Long>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()));
        final Map<String, Long> out = new LinkedHashMap<>();
        for (final Map.Entry<String, Long> e : entries) {
            out.put(e.getKey(), e.getValue());
        }
        return out;
    }

    public HealthReport report() {
        if (report == null) {
            throw new IllegalStateException("no recording has been read");
        }
        return report;
    }

    /// Timestamped values, flat until the end and sorted there: delivery is file order, not time order. Doubles are
    /// kept as their bits so one list type serves every series.
    static final class Points {
        private final LongList times = new LongList(256);
        private final LongList values = new LongList(256);
        /// The run of the file each reading was read in, numbered as [#run] was told.
        private final LongList runs = new LongList(256);
        private final ObjList<double[]> sorted = new ObjList<>(1);
        private int run;

        /// The readings added from here on are of this run of the file.
        void run(final int run) {
            this.run = run;
        }

        void add(final long time, final long value) {
            add(time, (double) value);
        }

        void add(final long time, final double value) {
            times.add(time);
            values.add(Double.doubleToRawLongBits(value));
            runs.add(run);
            sorted.clear();
        }

        /// Values in time order, sorted once.
        private double[] inOrder() {
            if (sorted.notEmpty()) {
                return sorted.getQuick(0);
            }
            final int n = times.size();
            final int[] order = Sorts.order(times);
            final double[] out = new double[n];
            for (int i = 0; i < n; i++) {
                out[i] = Double.longBitsToDouble(values.getQuick(order[i]));
            }
            sorted.add(out);
            return out;
        }

        /// The last value minus the first, for a running total, added up over the runs of the file: each JVM's total
        /// starts again. `Nulls.LONG_NULL` when no run has two readings.
        long span() {
            if (times.size() < 2) {
                return Nulls.LONG_NULL;
            }
            final int runCount = runCount();
            final int[] order = Sorts.order(times);
            final double[] first = new double[runCount];
            final double[] last = new double[runCount];
            final int[] readings = new int[runCount];
            for (final int i : order) {
                final int r = (int) runs.getQuick(i);
                final double v = Double.longBitsToDouble(values.getQuick(i));
                if (readings[r]++ == 0) {
                    first[r] = v;
                }
                last[r] = v;
            }
            long sum = 0;
            boolean any = false;
            for (int r = 0; r < runCount; r++) {
                if (readings[r] > 1) {
                    sum += (long) (last[r] - first[r]);
                    any = true;
                }
            }
            return any ? sum : Nulls.LONG_NULL;
        }

        /// The time between each run's first reading and its last, added up; 0 under two.
        long duration() {
            long sum = 0;
            for (int r = 0, n = runCount(); r < n; r++) {
                final long from = firstTime(r);
                final long to = lastTime(r);
                sum += to > from ? to - from : 0;
            }
            return sum;
        }

        /// One more than the highest run read; 0 with no readings.
        int runCount() {
            long max = -1;
            for (int i = 0, n = runs.size(); i < n; i++) {
                max = Math.max(max, runs.getQuick(i));
            }
            return (int) max + 1;
        }

        /// The run's first reading time; `Long.MAX_VALUE` when it has none.
        long firstTime(final int run) {
            long min = Long.MAX_VALUE;
            for (int i = 0, n = times.size(); i < n; i++) {
                if (runs.getQuick(i) == run) {
                    min = Math.min(min, times.getQuick(i));
                }
            }
            return min;
        }

        /// The run's last reading time; `Long.MIN_VALUE` when it has none.
        long lastTime(final int run) {
            long max = Long.MIN_VALUE;
            for (int i = 0, n = times.size(); i < n; i++) {
                if (runs.getQuick(i) == run) {
                    max = Math.max(max, times.getQuick(i));
                }
            }
            return max;
        }

        void series(final String name, final Series.Unit unit, final List<Series> out) {
            final int n = times.size();
            if (n == 0) {
                return;
            }
            final double[] v = inOrder();
            double min = Double.MAX_VALUE;
            double max = -Double.MAX_VALUE;
            double sum = 0;
            for (final double x : v) {
                min = Math.min(min, x);
                max = Math.max(max, x);
                sum += x;
            }
            final int third = n / 3;
            out.add(new Series(name, unit, n, v[0], v[n - 1], min, max, sum / n,
                    third == 0 ? Double.NaN : floor(v, 0, third), third == 0 ? Double.NaN : floor(v, n - third, n)));
        }

        private static double floor(final double[] v, final int from, final int to) {
            double min = Double.MAX_VALUE;
            for (int i = from; i < to; i++) {
                min = Math.min(min, v[i]);
            }
            return min;
        }
    }
}
