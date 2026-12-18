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

/**
 * Reads what the other commands leave: the garbage collector's own events, the JVM's
 * once-a-second statistics (CPU, resident set, threads, throwables) and the throwables
 * created, then builds a {@link HealthReport}.
 *
 * <p>Every source but the throwables arrives about once a second or once a collection, so
 * the per-event work is an append to a flat list. The throwables can arrive by the
 * thousand; each is one probe for its class and one for its stack, whose site row is
 * resolved once per distinct stack (G-2.2).
 */
public final class HealthCollector implements JfrReader.Sink {

    /** The one {@code jdk.UnsignedLongFlag} read: G1's region size. */
    private static final String REGION_FLAG = "G1HeapRegionSize";
    /** G1's smallest region: until the flag is read, half of it is the least a humongous object can be. */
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

    /**
     * How far past its timeout a timed sleep or park must wake to be a finding. On 2026-12-06 three
     * JVMs on JDK 25 GA overslept a 250 ms sleep by 1.3 s to 37.6 s, 11 times in 20 minutes
     * (JDK-8369227, virtual threads left parked); on 25.0.5.1 none of about 22,400 such sleeps
     * overran by this much. A GC pause or a busy machine delays a wake-up by milliseconds.
     */
    static final long LATE_WAKEUP_NANOS = 1_000_000_000L;

    /** Collectors whose every collection is of the whole heap, in a pause. */
    static final Set<String> FULL_COLLECTORS = Set.of("G1Full", "SerialOld", "ParallelOld");
    private static final String HUMONGOUS = "G1 Humongous Allocation";
    private static final String METASPACE = "Metadata GC Threshold";
    private static final String SYSTEM_GC = "System.gc()";
    private static final String OUT_OF_MEMORY = "java.lang.OutOfMemoryError";
    private static final String ERROR = "java.lang.Error";
    /** The window of {@link #pausedIn} with no bound. */
    private static final Interval ALL_TIME = new Interval(Long.MIN_VALUE, Long.MAX_VALUE);

    private final ObjLongHashMap<String> collections = new ObjLongHashMap<>(8);
    private final ObjLongHashMap<String> causes = new ObjLongHashMap<>(8);
    /** When each {@link Finding.Kind} first and last happened, epoch nanoseconds, by ordinal. */
    private final long[] first = new long[Finding.Kind.values().length];
    private final long[] last = new long[Finding.Kind.values().length];
    private long oldCycles;
    /** The collection of each {@code jdk.EvacuationFailed}: one collection can report several. */
    private final LongList evacuationFailures = new LongList(8);
    /** Each collection's start, end, sum of pauses, longest pause and GC id, five slots per collection. */
    private final LongList pauses = new LongList(256);
    /** Each top-level pause's start, end and GC id ({@code jdk.GCPhasePause}), three slots per pause. */
    private final LongList phasePauses = new LongList(128);
    /** Where each run read starts in {@link #pauses} and {@link #phasePauses}, two slots per run. */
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
    /** Native memory committed, per NMT category, and in total. */
    private final ObjObjHashMap<String, Points> nativeMemory = new ObjObjHashMap<>(32);
    private final Points nativeTotal = new Points();
    /** The operating system, as {@code jdk.OSInformation} names it; null until read. */
    private String osVersion;
    /** The JVM, as {@code jdk.JVMInformation} names it; null until read. */
    private String jvmVersion;

    /** Per throwable class, when each was created, and an example message. */
    private final ObjObjHashMap<String, Thrown> byClass = new ObjObjHashMap<>(64);
    /** Site rows by site and class, with the first stack seen at each. */
    private final ObjObjHashMap<String, Site> bySite = new ObjObjHashMap<>(64);
    /** A stack's site row, resolved once per distinct stack: the construction frames name the class. */
    private final ObjObjHashMap<Stack, Site> sites = new ObjObjHashMap<>(256);
    private final ObjLongHashMap<String> errors = new ObjLongHashMap<>(8);
    /** When each {@code jdk.JavaErrorThrow} happened: each is one throwable the running total counted twice. */
    private final LongList errorTimes = new LongList(8);
    /** The run of the file each of {@link #errorTimes} was read in. */
    private final LongList errorRuns = new LongList(8);
    /** The run of the file being read, as {@link #run} last announced it. */
    private int currentRun;
    private long samples;
    /** Timed sleeps and parks that woke {@link #LATE_WAKEUP_NANOS} or more after their timeout. */
    private long lateWakeups;
    private long lateOnVirtual;
    /** The worst of them: how far past its timeout, what it asked for, and its thread (null until one). */
    private long worstLateNanos;
    private long worstLateAskedNanos;
    private ThreadRef worstLateThread;

    /** G1's region size, from its flag; {@code Nulls.LONG_NULL} until read. */
    private long regionBytes = Nulls.LONG_NULL;
    /** An outside-TLAB allocation below this cannot be humongous: half the region once it is known. */
    private long keepFromBytes = MIN_REGION_BYTES / 2;
    private long outsideTlab;
    /** The outside-TLAB allocations of at least {@link #keepFromBytes}: their sizes and stacks, by index. */
    private final LongList bigSizes = new LongList(16);
    private final ObjList<Stack> bigStacks = new ObjList<>(16);
    private final ObjObjHashMap<String, Operation> vmOperations = new ObjObjHashMap<>(32);
    private long vmOperationEvents;
    /** Each {@code jdk.GCHeapSummary} after a collection: time, GC id and heap used, three slots per summary. */
    private final LongList afterGc = new LongList(256);

    /** The throwable classes whose paths are listed ({@code --throwable}); {@code null} lists none. */
    private final Glob pathClasses;
    /** A stack's path row, resolved once per distinct stack, for the classes {@link #pathClasses} names. */
    private final ObjObjHashMap<Stack, Path> pathsByStack = new ObjObjHashMap<>(64);
    /** Path rows by class and the path's frames as the site key names them. */
    private final ObjObjHashMap<String, Path> byPath = new ObjObjHashMap<>(64);

    /** What a throwable's site is called, below its own construction. */
    private final SiteKey key;
    private Interner interner = new Interner();
    private HealthReport report;

    public HealthCollector() {
        this(SiteKey.culpritMethod());
    }

    /** @param key what a throwable's site is called, below its own construction ({@code --app}, {@code --lines}) */
    public HealthCollector(final SiteKey key) {
        this(key, null);
    }

    /**
     * @param key         what a site is called ({@code --app}, {@code --lines})
     * @param pathClasses the throwable classes whose creating paths are listed, matched by JVM or printed
     *                    name ({@code --throwable}); {@code null} lists none
     */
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
                pauseTargetNanos = millis == Nulls.LONG_NULL || millis <= 0 ? Nulls.LONG_NULL : millis * 1_000_000L;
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
                final int index = nativeMemory.keyIndex(category);
                final Points points = index < 0 ? nativeMemory.valueAtQuick(index)
                        : nativeMemory.putAt(index, category, new Points());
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

    /**
     * One allocation outside a TLAB. Most are far below half a region, so the size is the only
     * field read before the stack of one that can be humongous; the region size, read later in
     * the file than some of them perhaps, is applied in {@link #humongous}.
     */
    private void outsideTlab(@Transient final RecordedEvent e) {
        outsideTlab++;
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

    /** One VM operation's tally: start and end of each, clipped to the span in {@link #vmOperationRows}. */
    private static final class Operation {
        final LongList times = new LongList(4);
        long atSafepoint;
    }

    /** A {@code jdk.UnsignedLongFlag}: G1's region size, once. */
    private void flag(@Transient final RecordedEvent e) {
        if (regionBytes == Nulls.LONG_NULL && REGION_FLAG.equals(Events.stringOr(e, Fields.NAME, "", interner))) {
            final long value = Events.longOr(e, Fields.VALUE, Nulls.LONG_NULL, interner);
            if (value > 0) {
                regionBytes = value;
                keepFromBytes = Math.max(keepFromBytes, value / 2);
            }
        }
    }

    /**
     * One collection. A G1 concurrent cycle ({@code G1Old}) is reported with the cause of the
     * young pause that started it, a millisecond earlier: counting both would count every
     * humongous or metaspace trigger twice, so the cycle counts as a collection and a pause
     * but not as a cause.
     */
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

    /**
     * Appends one {@code jdk.GarbageCollection}, which started at {@code startNanos}, to
     * {@code pauses} in the five slots {@link #pausedIn} reads: start, end, sum of pauses, longest
     * pause, GC id.
     */
    public static void addCollection(final LongList pauses, final long startNanos, @Transient final RecordedEvent e,
            final Interner interner) {
        pauses.add(startNanos);
        pauses.add(Events.endNanos(e));
        pauses.add(Events.durationNanosOr(e, Fields.SUM_OF_PAUSES, 0, interner));
        pauses.add(Events.durationNanosOr(e, Fields.LONGEST_PAUSE, 0, interner));
        pauses.add(Events.longOr(e, Fields.GC_ID, Nulls.LONG_NULL, interner));
    }

    /**
     * Appends one {@code jdk.GCPhasePause} to {@code phases} in the three slots {@link #pausedIn}
     * reads: start, end, GC id.
     */
    public static void addPhasePause(final LongList phases, @Transient final RecordedEvent e,
            final Interner interner) {
        phases.add(Events.startNanos(e));
        phases.add(Events.endNanos(e));
        phases.add(Events.longOr(e, Fields.GC_ID, Nulls.LONG_NULL, interner));
    }

    /**
     * Appends where a run starts to {@code runs}, in the two slots {@link #pausedIn} reads: the next
     * slot of {@code pauses} and of {@code phases}. Called as each run's events begin
     * ({@link JfrReader.Sink#run}), so a run's collections and phase pauses are the slots up to the
     * next run's.
     */
    public static void addRun(final LongList runs, final LongList pauses, final LongList phases) {
        runs.add(pauses.size());
        runs.add(phases.size());
    }

    /** A timed sleep or park that asked for {@code askedNanos}; one that woke far past it is counted. */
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

    /**
     * One {@code jdk.JavaExceptionThrow}. The JDK emits it from {@code Throwable}'s
     * constructors and, for an {@code Error}, once more from {@code Error}'s: the second one
     * has {@code Error.<init>} on top and is skipped, so every throwable is one event. An
     * {@code OutOfMemoryError} is here only when Java code constructed it (direct buffer
     * memory): the JVM's own, for the heap and metaspace, is never recorded.
     */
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

    /**
     * One throwable class so far. A burst at start-up and a steady trickle differ only in the
     * times: the first and last alone do not tell them apart when one straggler comes late.
     */
    private static final class Thrown {
        /** Creation times, in file order until {@link #classRows} sorts them. */
        final LongList times = new LongList(16);
        /** The first event's message, as an example; {@code null} when it had none. */
        final String message;
        /** Whether {@code --throwable} names the class, decided once per class. */
        final boolean listsPaths;

        Thrown(final long time, final String message, final boolean listsPaths) {
            times.add(time);
            this.message = message;
            this.listsPaths = listsPaths;
        }
    }

    /** The first characters of a message kept as its class's example. */
    static final int MESSAGE_CHARS = 120;

    /**
     * Where a throwable was made. The top of its stack is its own construction, the same for
     * every throwable of its class: {@code Throwable.<init>}, the superclass constructors (an
     * application's own base exception among them), the class's constructor, and sometimes a
     * static factory of the class. The site is the frame the site key names below all that: by
     * default the first one outside the JDK, the first frame there at all when every one is the
     * JDK's; under {@code --app} the first in the packages given. Only below, so the
     * constructor of an application's own exception class is never its site. The stack kept for
     * it starts there too, so it shows the code that made the throwable, not how a throwable is
     * built. Resolved once per distinct stack: the construction frames name the class.
     */
    private Site site(final Stack stack, final String cls) {
        final int index = sites.keyIndex(stack);
        if (index < 0) {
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
        return sites.putAt(index, stack, found);
    }

    /** {@code stack} from the first frame below the construction of a throwable of class {@code cls}. */
    private static Stack belowConstruction(final Stack stack, final String cls) {
        final int depth = stack.depth();
        int from = 0;
        for (int i = 0; i < depth; i++) {
            final Frame f = stack.frameQuick(i);
            if (f.type().equals(cls) && f.method().equals("<init>")) {
                from = i + 1;
                break;
            }
        }
        while (from < depth && stack.frameQuick(from).type().equals(cls)) {
            from++;
        }
        return from == 0 ? stack : new Stack(stack.frames().subList(from, depth), stack.isTruncated());
    }

    /**
     * The path that created a throwable of a class {@code --throwable} names: its stack below the
     * construction, as {@link #site} cuts it, from the frame the site key names down. Two stacks
     * whose frames the key names alike are one path. Resolved once per distinct stack.
     */
    private Path path(final Stack stack, final String cls) {
        final int index = pathsByStack.keyIndex(stack);
        if (index < 0) {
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
        return pathsByStack.putAt(index, stack, found);
    }

    /** One creating path of one class. */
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

    /** One site of one class. */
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

    /**
     * The outside-TLAB allocations of more than half a region, by site, most bytes first; none when
     * the region size is unknown, as the threshold then is. G1 makes an object humongous when it
     * is larger than half a region, so one of exactly half is not.
     */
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
        return new Humongous(regionBytes, outsideTlab, rows);
    }

    /**
     * One row per VM operation, the most total time first. An operation that crosses an edge of
     * the span counts for its part inside, as a {@code --from}/{@code --to} window promises.
     */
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

    /** The paths of the classes {@code --throwable} names, the most events first; {@code null} without it. */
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

    /**
     * The name of {@code p}, told apart from the other paths of its class that share it: those part
     * further down, so the name adds the first frame of {@code p} that differs from all of them.
     */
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

    /**
     * The heap used after each collection, in the order they started, matched to the
     * {@code jdk.GCHeapSummary} taken after it: the one with its GC id taken inside it, as GC ids
     * repeat where a file joins two JVM runs. A collection without one (a window that ends before
     * it, a run that did not record the summaries) has no figure. {@code null} when the summaries
     * were not recorded, or the collections were not, so that the rows would not be all of them.
     */
    private List<HeapAfterGc> heapAfterEachGc(final RecordingInfo info) {
        final boolean collected = pauses.size() > 0
                || info.isEnabledThroughout(EventKinds.nameOf(EventKinds.GARBAGE_COLLECTION));
        final boolean summarised = afterGc.size() > 0
                || info.isEnabledAnywhere(EventKinds.nameOf(EventKinds.GC_HEAP_SUMMARY));
        if (!collected || !summarised) {
            return null;
        }
        final LongObjHashMap<LongList> byId = new LongObjHashMap<>(afterGc.size() / 3 * 2 + 1);
        for (int i = 0, n = afterGc.size(); i < n; i += 3) {
            final long gcId = afterGc.getQuick(i + 1);
            final int index = byId.keyIndex(gcId);
            final LongList at = index < 0 ? byId.valueAtQuick(index) : byId.putAt(index, gcId, new LongList(1));
            at.add(i);
        }
        final int n = pauses.size() / 5;
        final long[][] rows = new long[n][];
        for (int c = 0; c < n; c++) {
            final long start = pauses.getQuick(c * 5);
            final long end = pauses.getQuick(c * 5 + 1);
            final long gcId = pauses.getQuick(c * 5 + 4);
            final LongList candidates = byId.get(gcId);
            int match = -1;
            for (int j = 0, m = candidates == null ? 0 : candidates.size(); j < m; j++) {
                final int i = (int) candidates.getQuick(j);
                final long t = afterGc.getQuick(i);
                if (t - start >= 0 && end - t >= 0) {
                    match = i;
                }
            }
            rows[c] = new long[] {start, gcId, match < 0 ? end : afterGc.getQuick(match),
                    match < 0 ? Nulls.LONG_NULL : afterGc.getQuick(match + 2)};
        }
        Arrays.sort(rows, Comparator.comparingLong(r -> r[0]));
        final List<HeapAfterGc> out = new ArrayList<>(n);
        for (final long[] r : rows) {
            out.add(new HeapAfterGc(r[1], r[2], r[3]));
        }
        return out;
    }

    /**
     * Native memory as NMT committed it, the total first and then each category, largest at the
     * end of the window first; empty without NMT ({@code -XX:NativeMemoryTracking}), which is the
     * only way the JVM writes these events.
     */
    private List<Series> nativeMemory() {
        final List<Series> out = new ArrayList<>(nativeMemory.size() + 1);
        nativeTotal.series("Total", Series.Unit.BYTES, out);
        final List<Series> categories = new ArrayList<>(nativeMemory.size());
        for (int s = 0, n = nativeMemory.slots(); s < n; s++) {
            if (nativeMemory.hasKeyAtSlot(s)) {
                nativeMemory.valueAtSlot(s).series(nativeMemory.keyAtSlot(s), Series.Unit.BYTES, categories);
            }
        }
        categories.sort(Comparator.comparingDouble(Series::end).reversed().thenComparing(Series::name));
        out.addAll(categories);
        return out;
    }

    /**
     * What makes the {@code JVM CPU} trend wrong, or null. First a JVM known to write it wrong:
     * JDK-8326446, where on Apple silicon the JVM took the task's CPU times, which are 24 MHz
     * Mach ticks, for nanoseconds, so its user and system figures are 3/125 of the truth (fixed
     * in 17.0.13, 21.0.4, 22.0.2 and 23). Three busy threads on 12 cores read 0.60 % on
     * 21.0.2, 21.0.3 and 22.0.1 and 24.8 % on 25.0.4, the 25 % they used. The trend is
     * labelled, not corrected: the factor is the JDK's arithmetic, not a reading.
     *
     * <p>Otherwise, a process uses at least the CPU its Java threads use, so a JVM total below
     * theirs is wrong: the JDK 21.0.3 JVMs of one macOS soak, in 67 recordings (killed nodes'
     * readable chunks among them), averaged 0.02 % to 0.45 % of their CPUs in
     * {@code jdk.CPULoad} (no reading above 1.02 %) while {@code ps} saw them at 150 % to 236 %
     * of a core, and their threads' own readings summed to 0.8 % to 16.9 % (JDK-8326446 again,
     * found later). The margin (half again, plus a point) keeps two figures read over slightly
     * different stretches from tripping it: on the 22 JDK 25 recordings of the same soak the
     * threads read 0.28 to 1.03 times the JVM's figure.
     *
     * <p>The two compare only where they divide by the same count. {@code jdk.ThreadCPULoad}
     * divides by the JVM's active processor count everywhere; {@code jdk.CPULoad}'s JVM figure
     * does too on macOS, but on Linux it divides by the host's CPUs ({@code /proc/stat}), so a
     * JVM held to fewer CPUs reads lower there than its threads with nothing wrong. The JDK 25
     * sources show both; no other system was checked. So that comparison is made only for a
     * recording whose {@code jdk.OSInformation} names Darwin.
     */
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

    /**
     * Whether {@code jvmVersion}, {@code jdk.JVMInformation}'s
     * {@code "... for bsd-aarch64 JRE (21.0.3+7-LTS-152), ..."}, is a JVM with JDK-8326446:
     * macOS on Apple silicon, before 17.0.13, 21.0.4, 22.0.2 or 23. The bug is as old as the
     * event, so every earlier release has it. A version it cannot read is not one.
     */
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
        final int feature;
        final int update;
        try {
            feature = Integer.parseInt(parts[0]);
            update = parts.length > 2 ? Integer.parseInt(parts[2]) : 0;
        } catch (final NumberFormatException e) {
            return false;
        }
        return switch (feature) {
            case 17 -> update < 13;
            case 21 -> update < 4;
            case 22 -> update < 2;
            default -> feature < 23;
        };
    }

    /**
     * The throwables created between the first and last {@code jdk.ExceptionStatistics}
     * reading. The JDK's running total counts an {@code Error} twice, once in
     * {@code Throwable}'s constructor and once in {@code Error}'s ({@code OutOfMemoryError}
     * excepted, which the second skips), and {@code jdk.JavaErrorThrow} is emitted by the
     * second: one fewer for each inside the stretch. A file joined from several JVM runs adds
     * each run's own count, and an error counts against its own run's stretch.
     *
     * @param counts     the {@code jdk.ExceptionStatistics} readings
     * @param errorTimes when each {@code jdk.JavaErrorThrow} happened
     * @param errorRuns  the run of the file each of {@code errorTimes} was read in
     */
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

    /**
     * The collections' pauses in the span read, summed, or the longest of them. A whole file
     * counts each collection's own longest pause. In a {@code --from}/{@code --to}
     * window, a collection gives its pauses as one figure, not when each was: a 1 ms window
     * inside an 8.78 ms pause said 8.78 ms paused in 1.00 ms. So the window counts the part of
     * each collection's own phase pauses inside it (see {@link #phaseShares}); a collection with
     * none inside counts zero when its phases were recorded (the window fell between its pauses),
     * and otherwise at most its overlap with the window, which bounds its pauses. The sum is the
     * pause time {@link #pausedPerBucket} places over the span read, whole file or window, so a
     * {@code timeline} of the same span adds up to it.
     */
    private long paused(final RecordingInfo info, final boolean longest) {
        return pausedIn(pauses, phasePauses, runs, info.isWindowed() || !longest ? info.span() : null,
                phaseTimed(info), longest);
    }

    /**
     * Whether a collection starting at a time had every phase pause recorded: {@code jdk.GCPhasePause}
     * enabled then with no threshold to drop the short ones, both as in force at that time, since
     * settings can change between chunks.
     */
    public static LongPredicate phaseTimed(final RecordingInfo info) {
        final String phase = EventKinds.nameOf(EventKinds.GC_PHASE_PAUSE);
        return startNanos -> info.isEnabledAt(phase, startNanos) && info.thresholdNanosAt(phase, startNanos) == 0;
    }

    /**
     * {@link #pausedIn(LongList, LongList, Interval, LongPredicate, boolean)} of each run on its own,
     * {@code runs} holding where each starts ({@link #addRun}; empty for one run): the sum of the
     * runs' figures, or the longest. Each JVM of a joined file paused on its own, so an estimate
     * takes its time only from its own run's pauses, and a phase pause belongs only to a collection
     * of its own run, GC ids restarting in each JVM.
     */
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

    /** Run {@code r}'s slots of {@code list}, whose runs start at slot {@code column} of each pair in {@code runs}. */
    private static LongList ofRun(final LongList list, final LongList runs, final int r, final int column) {
        final int from = (int) runs.getQuick(r * 2 + column);
        final int to = r * 2 + 2 < runs.size() ? (int) runs.getQuick(r * 2 + 2 + column) : list.size();
        final LongList out = new LongList(Math.max(1, to - from));
        for (int i = from; i < to; i++) {
            out.add(list.getQuick(i));
        }
        return out;
    }

    /**
     * {@link #paused} of one run over {@code pauses} (five slots per collection: start, end, sum of
     * pauses, longest pause, GC id) and {@code phases} (three slots per pause: start, end, GC id).
     * {@code windowOrNull} is {@code null} for no bound: the longest is then each collection's
     * own, and the sum is placed as {@link #pausedPerBucket} places it, over all time;
     * {@code phaseTimedAt} says whether a collection starting at a time had its phase pauses
     * recorded, for one with none in the window.
     */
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

    /** Whether the collection at slot {@code i} of {@code pauses} had its phase pauses recorded: it needs a GC id. */
    private static boolean isPhaseTimed(final LongList pauses, final int i, final LongPredicate phaseTimedAt) {
        return pauses.getQuick(i + 4) != Nulls.LONG_NULL && phaseTimedAt.test(pauses.getQuick(i));
    }

    /**
     * Each collection's own phase pauses that overlap {@code window}, four slots per collection:
     * their parts inside it summed, the longest part, the longest pause whole ({@code -1} when it
     * has none), and when that pause started. A phase pause is a collection's when it carries the
     * collection's GC id and starts within it: a file joined from two JVMs numbers both from 0.
     */
    static long[] phaseShares(final LongList pauses, final LongList phases, final Interval window) {
        return phaseShares(pauses, phases, window, null);
    }

    /** {@link #phaseShares(LongList, LongList, Interval)} of each run on its own, in the runs' order. */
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

    /** {@link #phaseShares}, adding each counted phase pause's part inside {@code window} to {@code insideOrNull}. */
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

    /**
     * {@link #pausedIn} over {@code window} cut into consecutive buckets, the first starting at the
     * window's start and bucket {@code b} ending at {@code bucketEnds[b]}: each bucket gets the
     * pause time {@link #place} puts inside it, and the buckets an estimate's span covers are set
     * in {@code estimated}. The buckets add up to the window's figure whatever their width, and no
     * bucket holds more than its length unless two JVMs joined in one file paused at once. Each run
     * of {@code runs} ({@link #addRun}; empty for one run) is placed on its own and the runs' parts
     * added up, as {@link #pausedIn(LongList, LongList, LongList, Interval, LongPredicate, boolean)}
     * adds them.
     *
     * @return the pause per bucket
     */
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

    /**
     * Puts the collections' pause time on the time line inside {@code window}. Pauses stop every
     * thread, so no instant of one JVM holds two. A collection's own phase pauses go first, at
     * their times, each counted whole: in a file joined from two JVMs that ran at the same time,
     * the two JVMs' pauses can overlap. Then each collection without them, in file order, takes
     * its figure (its sum of pauses, at most its overlap with the window) from the time no pause
     * holds yet in its span, earliest first; what finds none is not placed, since its span is
     * already paused throughout. The earliest free time does not depend on bucket edges, so any
     * cut of the window adds up to the total. With {@code bucketEndsOrNull}, adds each bucket's
     * part to {@code pausedOrNull} and sets {@code estimatedOrNull} over every bucket an
     * estimate's span covers.
     *
     * @return the time placed
     */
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

    /** Adds the part of {@code [startNanos, endNanos)} inside each bucket to {@code paused}. */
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

    /** The first bucket that ends after {@code nanos}. */
    private static int firstBucketAfter(final long[] bucketEnds, final long nanos) {
        final int i = Arrays.binarySearch(bucketEnds, nanos);
        return i >= 0 ? i + 1 : -i - 1;
    }

    /** The first segment at or after {@code g} that is not full, shortening the path walked for the next call. */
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

    /**
     * The collections that paused longer than {@code targetNanos}, two slots each: the pause, and
     * when it started. A pause is over its target or not as a whole, so one that crosses a window's
     * edge is compared and quoted whole. In a window ({@code sharesOrNull} from {@link #phaseShares})
     * only pauses that reach into it count: a collection's own phase pauses there, none when its
     * phases were recorded and none is there, or else the collection's longest.
     */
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

    /** The conditions the JVM reports about itself, in {@link Finding.Kind} order. */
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
        final long failed = distinct(evacuationFailures);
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

    /** A finding that happened at instants: when goes between what and why. */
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

    /** How many distinct values, the unknown one counted like any other. */
    private static long distinct(final LongList values) {
        values.sort();
        long n = 0;
        for (int i = 0, size = values.size(); i < size; i++) {
            n += i == 0 || values.getQuick(i) != values.getQuick(i - 1) ? 1 : 0;
        }
        return n;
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

    /** A counting table as a map, most first, ties by name, so two runs print alike. */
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

    /**
     * Timestamped values, flat until the end and sorted there: delivery is file order, not
     * time order. Doubles are kept as their bits so one list type serves every series.
     */
    static final class Points {
        private final LongList times = new LongList(256);
        private final LongList values = new LongList(256);
        /** The run of the file each reading was read in, numbered as {@link #run} was told. */
        private final LongList runs = new LongList(256);
        private final ObjList<double[]> sorted = new ObjList<>(1);
        private int run;

        /** The readings added from here on are of this run of the file. */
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

        /** Values in time order, sorted once. */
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

        /**
         * The last value minus the first, for a running total, added up over the runs of the file:
         * each JVM's total starts again. {@code Nulls.LONG_NULL} when no run has two readings.
         */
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

        /** The time between each run's first reading and its last, added up; 0 under two. */
        long duration() {
            long sum = 0;
            for (int r = 0, n = runCount(); r < n; r++) {
                final long from = firstTime(r);
                final long to = lastTime(r);
                sum += to > from ? to - from : 0;
            }
            return sum;
        }

        /** One more than the highest run read; 0 with no readings. */
        int runCount() {
            long max = -1;
            for (int i = 0, n = runs.size(); i < n; i++) {
                max = Math.max(max, runs.getQuick(i));
            }
            return (int) max + 1;
        }

        /** The run's first reading time; {@code Long.MAX_VALUE} when it has none. */
        long firstTime(final int run) {
            long min = Long.MAX_VALUE;
            for (int i = 0, n = times.size(); i < n; i++) {
                if (runs.getQuick(i) == run) {
                    min = Math.min(min, times.getQuick(i));
                }
            }
            return min;
        }

        /** The run's last reading time; {@code Long.MIN_VALUE} when it has none. */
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
