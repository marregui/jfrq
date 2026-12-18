// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.io;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import jdk.jfr.consumer.RecordedEvent;

import dev.jfrq.core.coll.LongList;
import dev.jfrq.core.coll.LongObjHashMap;
import dev.jfrq.core.coll.ObjList;
import dev.jfrq.core.coll.ObjObjHashMap;
import dev.jfrq.core.jfr.Absent;
import dev.jfrq.core.jfr.EventKinds;
import dev.jfrq.core.jfr.Events;
import dev.jfrq.core.jfr.Fields;
import dev.jfrq.core.jfr.JfrReader;
import dev.jfrq.core.jfr.OutsideSpan;
import dev.jfrq.core.jfr.RecordingInfo;
import dev.jfrq.core.jfr.ThreadFilter;
import dev.jfrq.core.jfr.Transient;
import dev.jfrq.core.model.Interner;
import dev.jfrq.core.model.Interval;
import dev.jfrq.core.model.SiteKey;
import dev.jfrq.core.model.Stack;
import dev.jfrq.core.model.ThreadRef;
import dev.jfrq.core.report.RecordingSummary;
import dev.jfrq.core.report.Series;
import dev.jfrq.core.util.Count;

/**
 * Collects {@code jdk.FileRead}, {@code jdk.FileWrite}, {@code jdk.SocketRead} and
 * {@code jdk.SocketWrite} into an {@link IoReport}: by kind and target (a file's path, a socket's
 * {@code host:port}), by the family of the thread that made each operation ({@link RecordingSummary#glob},
 * named by {@link RecordingSummary#selector}) and by the frame a {@link SiteKey} names in its stack.
 *
 * <p>The thread filter runs once per thread, not per event. A kept operation is its start, end,
 * bytes, interned stack and thread appended to its target's lists; a socket's target is found by its
 * host, then its port, so no {@code host:port} string is built per event. The span the time is
 * clipped to is known only in {@link #finish}, which clips each operation the way {@code waits} does
 * ({@link RecordingInfo#clip}), drops those under {@code --min} by their time inside, sums each
 * target's time per {@code --bucket} and resolves the site once per distinct stack.
 */
public final class IoCollector implements JfrReader.Sink {

    private static final Set<String> TYPES = Set.copyOf(IoReport.TYPES);

    /** Who made an operation when the event names no thread. */
    private static final ThreadRef NO_THREAD = new ThreadRef(-1, Absent.NO_THREAD);

    /** The target of an operation whose event names no path, or no host and no address. */
    static final String NO_TARGET = "(unknown)";

    /** A socket event with no port: its target is its host alone. */
    static final long NO_PORT = -1;

    private final ThreadFilter threads;
    private final SiteKey key;
    private final long minNanos;
    private final long bucketNanos;
    private final ObjObjHashMap<String, Ops> fileReads = new ObjObjHashMap<>(64);
    private final ObjObjHashMap<String, Ops> fileWrites = new ObjObjHashMap<>(64);
    private final ObjObjHashMap<String, LongObjHashMap<Ops>> socketReads = new ObjObjHashMap<>(64);
    private final ObjObjHashMap<String, LongObjHashMap<Ops>> socketWrites = new ObjObjHashMap<>(64);
    private Interner interner = new Interner();
    private IoReport report;

    /**
     * @param threads  which threads' operations are read, by name ({@code --thread}); an event that
     *                 names no thread is tested as {@link Absent#NO_THREAD}
     * @param key      which frame of an operation's stack names its site
     * @param minNanos the shortest operation counted, by its time inside the recording ({@code --min}); 0 counts all
     * @param bucketNanos each target's timeline resolution ({@code --bucket}), positive, or {@link Series#AUTO}
     */
    public IoCollector(final Predicate<String> threads, final SiteKey key, final long minNanos,
            final long bucketNanos) {
        this.threads = new ThreadFilter(threads);
        this.key = key;
        this.minNanos = minNanos;
        this.bucketNanos = bucketNanos;
    }

    @Override
    public void begin(final Interner interner) {
        this.interner = interner;
    }

    @Override
    public Set<String> eventTypes() {
        return TYPES;
    }

    @Override
    public void accept(@Transient final RecordedEvent e) {
        accept(e, EventKinds.kindOf(e.getEventType().getName()));
    }

    @Override
    public void accept(@Transient final RecordedEvent e, final int kind) {
        final IoReport.Kind k;
        final int bytesField;
        switch (kind) {
            case EventKinds.FILE_READ -> {
                k = IoReport.Kind.FILE_READ;
                bytesField = Fields.BYTES_READ;
            }
            case EventKinds.FILE_WRITE -> {
                k = IoReport.Kind.FILE_WRITE;
                bytesField = Fields.BYTES_WRITTEN;
            }
            case EventKinds.SOCKET_READ -> {
                k = IoReport.Kind.SOCKET_READ;
                bytesField = Fields.BYTES_READ;
            }
            case EventKinds.SOCKET_WRITE -> {
                k = IoReport.Kind.SOCKET_WRITE;
                bytesField = Fields.BYTES_WRITTEN;
            }
            default -> {
                return;
            }
        }
        final ThreadRef thread = interner.thread(e);
        final ThreadRef by = thread == null ? NO_THREAD : thread;
        if (!watches(by)) {
            // Most events of a filtered pass are other threads': their target is not read.
            return;
        }
        final Ops into;
        if (k == IoReport.Kind.FILE_READ || k == IoReport.Kind.FILE_WRITE) {
            into = fileOps(k, Events.stringOr(e, Fields.PATH, NO_TARGET, interner));
        } else {
            // Both fields are read as parsed with the event: neither builds a string here.
            into = socketOps(k, host(Events.stringOr(e, Fields.HOST, "", interner),
                    Events.stringOr(e, Fields.ADDRESS, "", interner)),
                    Events.longOr(e, Fields.PORT, NO_PORT, interner));
        }
        into.add(Events.startNanos(e), Events.endNanos(e), Events.longOr(e, bytesField, 0, interner),
                Events.stack(e, interner), by);
    }

    /**
     * Whether {@code --thread} keeps {@code thread}'s operations: the first step
     * {@link #accept(RecordedEvent, int)} takes per event, decided once per thread.
     */
    boolean watches(final ThreadRef thread) {
        return threads.passes(thread);
    }

    /** What names a socket's peer: its {@code host}, else its {@code address}, else {@link #NO_TARGET}. */
    static String host(final String host, final String address) {
        if (!host.isEmpty()) {
            return host;
        }
        return address.isEmpty() ? NO_TARGET : address;
    }

    /** Where a file operation of {@code kind} on {@code path} is kept. */
    Ops fileOps(final IoReport.Kind kind, final String path) {
        final ObjObjHashMap<String, Ops> byPath = kind == IoReport.Kind.FILE_READ ? fileReads : fileWrites;
        final int index = byPath.keyIndex(path);
        return index < 0 ? byPath.valueAtQuick(index) : byPath.putAt(index, path, new Ops());
    }

    /** Where a socket operation of {@code kind} on {@code host} and {@code port} ({@link #NO_PORT}) is kept. */
    Ops socketOps(final IoReport.Kind kind, final String host, final long port) {
        final ObjObjHashMap<String, LongObjHashMap<Ops>> byHost =
                kind == IoReport.Kind.SOCKET_READ ? socketReads : socketWrites;
        final int index = byHost.keyIndex(host);
        final LongObjHashMap<Ops> byPort = index < 0 ? byHost.valueAtQuick(index)
                : byHost.putAt(index, host, new LongObjHashMap<>(4));
        final int at = byPort.keyIndex(port);
        return at < 0 ? byPort.valueAtQuick(at) : byPort.putAt(at, port, new Ops());
    }

    @Override
    public void finish(final RecordingInfo info) {
        final List<Pending> pending = new ArrayList<>();
        final OutsideSpan.Counter outside = new OutsideSpan.Counter(info);
        files(IoReport.Kind.FILE_READ, fileReads, info, pending, outside);
        files(IoReport.Kind.FILE_WRITE, fileWrites, info, pending, outside);
        sockets(IoReport.Kind.SOCKET_READ, socketReads, info, pending, outside);
        sockets(IoReport.Kind.SOCKET_WRITE, socketWrites, info, pending, outside);

        // Families are keyed by glob, then named by what --thread takes to select them, which needs every
        // family's threads: a family of one is its thread's name, a larger one its glob.
        final Map<String, Set<ThreadRef>> familyThreads = new HashMap<>();
        for (final Pending p : pending) {
            for (final ThreadRef t : p.byThread.keySet()) {
                familyThreads.computeIfAbsent(RecordingSummary.glob(t.name()), _ -> new HashSet<>()).add(t);
            }
        }
        final Map<String, List<ThreadRef>> members = new HashMap<>();
        final Map<String, String> selectors = new HashMap<>();
        for (final Map.Entry<String, Set<ThreadRef>> e : familyThreads.entrySet()) {
            final List<ThreadRef> sorted = new ArrayList<>(e.getValue());
            sorted.sort(ThreadRef.ORDER);
            members.put(e.getKey(), sorted);
            selectors.put(e.getKey(), RecordingSummary.selector(sorted.getFirst().name(), sorted.size()));
        }

        final Map<Stack, String> siteOf = new IdentityHashMap<>();
        final Map<String, Acc> allSites = new HashMap<>();
        final Map<String, Acc> byFamily = new HashMap<>();
        final Acc[] totals = new Acc[IoReport.Kind.values().length];
        for (int i = 0; i < totals.length; i++) {
            totals[i] = new Acc();
        }
        long clipped = 0;
        final List<IoReport.Target> targets = new ArrayList<>(pending.size());
        for (final Pending p : pending) {
            clipped += p.clipped;
            totals[p.kind.ordinal()].merge(p.all);
            final Map<String, Long> threadCounts = new HashMap<>();
            for (final Map.Entry<ThreadRef, Acc> e : p.byThread.entrySet()) {
                final String glob = RecordingSummary.glob(e.getKey().name());
                threadCounts.merge(selectors.get(glob), e.getValue().operations, Long::sum);
                byFamily.computeIfAbsent(glob, _ -> new Acc()).merge(e.getValue());
            }
            final Map<String, Acc> sites = new HashMap<>();
            for (final Map.Entry<Stack, Acc> e : p.byStack.entrySet()) {
                // Once per distinct stack over every target, not once per target that holds it.
                final String site = siteOf.computeIfAbsent(e.getKey(), key::of);
                sites.computeIfAbsent(site, _ -> new Acc()).merge(e.getValue());
                allSites.computeIfAbsent(site, _ -> new Acc()).merge(e.getValue());
            }
            targets.add(new IoReport.Target(p.kind, p.target, p.all.totalNanos, p.all.operations, p.all.bytes,
                    p.all.maxNanos, Count.ranked(threadCounts), siteRows(sites), p.timeline.build()));
        }
        targets.sort(Comparator.comparing(IoReport.Target::kind)
                .thenComparing(Comparator.comparingLong(IoReport.Target::totalNanos).reversed())
                .thenComparing(IoReport.Target::target));
        final List<IoReport.Total> totalRows = new ArrayList<>(totals.length);
        for (final IoReport.Kind k : IoReport.Kind.values()) {
            final Acc a = totals[k.ordinal()];
            totalRows.add(new IoReport.Total(k, a.totalNanos, a.operations, a.bytes));
        }
        final List<IoReport.Family> families = new ArrayList<>(byFamily.size());
        for (final Map.Entry<String, Acc> e : byFamily.entrySet()) {
            final Acc a = e.getValue();
            families.add(new IoReport.Family(selectors.get(e.getKey()), familyThreads.get(e.getKey()).size(),
                    a.totalNanos, a.operations, a.bytes, RecordingSummary.alsoMatches(e.getKey(), members)));
        }
        families.sort(Comparator.comparingLong(IoReport.Family::totalNanos).reversed()
                .thenComparing(IoReport.Family::name));
        long eventsRead = 0;
        for (final String type : IoReport.TYPES) {
            eventsRead += info.count(type);
        }
        report = new IoReport(info, key.description(), minNanos, eventsRead, clipped, outside.done(),
                List.copyOf(totalRows), List.copyOf(targets), List.copyOf(families), siteRows(allSites));
    }

    private void files(final IoReport.Kind kind, final ObjObjHashMap<String, Ops> byPath, final RecordingInfo info,
            final List<Pending> pending, final OutsideSpan.Counter outside) {
        for (int s = 0, n = byPath.slots(); s < n; s++) {
            if (byPath.hasKeyAtSlot(s)) {
                add(kind, byPath.keyAtSlot(s), byPath.valueAtSlot(s), info, pending, outside);
            }
        }
    }

    private void sockets(final IoReport.Kind kind, final ObjObjHashMap<String, LongObjHashMap<Ops>> byHost,
            final RecordingInfo info, final List<Pending> pending, final OutsideSpan.Counter outside) {
        for (int s = 0, n = byHost.slots(); s < n; s++) {
            if (byHost.hasKeyAtSlot(s)) {
                final String host = byHost.keyAtSlot(s);
                final LongObjHashMap<Ops> byPort = byHost.valueAtSlot(s);
                for (int t = 0, m = byPort.slots(); t < m; t++) {
                    if (byPort.hasKeyAtSlot(t)) {
                        add(kind, target(host, byPort.keyAtSlot(t)), byPort.valueAtSlot(t), info, pending,
                                outside);
                    }
                }
            }
        }
    }

    /** {@code host:port}; an IPv6 address in brackets, so its own colons do not read as the port's. */
    static String target(final String host, final long port) {
        if (port == NO_PORT) {
            return host;
        }
        return (host.indexOf(':') >= 0 ? "[" + host + "]" : host) + ":" + port;
    }

    /**
     * {@code ops} clipped ({@link RecordingInfo#clip}), cut by {@code --min}, by stack, thread and bucket; none
     * left, no row; what a whole read counted outside the span goes to {@code outside}.
     */
    private void add(final IoReport.Kind kind, final String target, final Ops ops, final RecordingInfo info,
            final List<Pending> pending, final OutsideSpan.Counter outside) {
        final Pending p = new Pending(kind, target, Series.over(info.span(), bucketNanos));
        for (int i = 0, n = ops.stacks.size(); i < n; i++) {
            final Interval whole = new Interval(ops.startsNanos.getQuick(i), ops.endsNanos.getQuick(i));
            final Interval counted = info.clip(whole);
            final long insideNanos = counted.duration();
            // An operation the clock saw take no time still moved its bytes: it counts when it began
            // inside, and on a whole read wherever it lies.
            final boolean inside = insideNanos > 0
                    || whole.duration() == 0 && (!info.isWindowed() || info.span().contains(whole.start()));
            if (!inside || insideNanos < minNanos) {
                continue;
            }
            if (insideNanos < whole.duration()) {
                p.clipped++;
            }
            outside.add(counted);
            final long bytes = ops.bytes.getQuick(i);
            p.all.add(insideNanos, bytes);
            p.byStack.computeIfAbsent(ops.stacks.getQuick(i), _ -> new Acc()).add(insideNanos, bytes);
            p.byThread.computeIfAbsent(ops.threads.getQuick(i), _ -> new Acc()).add(insideNanos, bytes);
            p.timeline.counted(counted.start(), counted.end());
        }
        if (p.all.operations > 0) {
            pending.add(p);
        }
    }

    private static List<IoReport.Site> siteRows(final Map<String, Acc> sites) {
        final List<IoReport.Site> rows = new ArrayList<>(sites.size());
        for (final Map.Entry<String, Acc> e : sites.entrySet()) {
            final Acc a = e.getValue();
            rows.add(new IoReport.Site(e.getKey(), a.totalNanos, a.operations, a.bytes));
        }
        rows.sort(Comparator.comparingLong(IoReport.Site::totalNanos).reversed().thenComparing(IoReport.Site::frame));
        return List.copyOf(rows);
    }

    /** The answer, after {@link #finish}. */
    public IoReport report() {
        if (report == null) {
            throw new IllegalStateException("finish() has not run");
        }
        return report;
    }

    /** One target's operations while reading, in file order: start, end, bytes, stack and thread of each. */
    static final class Ops {

        private final LongList startsNanos = new LongList(16);
        private final LongList endsNanos = new LongList(16);
        private final LongList bytes = new LongList(16);
        private final ObjList<Stack> stacks = new ObjList<>(16);
        private final ObjList<ThreadRef> threads = new ObjList<>(16);

        /**
         * An operation; an end before the start (a clock step between the two reads) is taken as the
         * start, and a negative byte count (none read at the end of a file or stream) as none.
         */
        void add(final long startNanos, final long endNanos, final long byteCount, final Stack stack,
                final ThreadRef thread) {
            startsNanos.add(startNanos);
            endsNanos.add(Math.max(startNanos, endNanos));
            bytes.add(Math.max(0, byteCount));
            stacks.add(stack);
            threads.add(thread);
        }
    }

    /** One target's operations inside the span, in {@link #finish}. */
    private static final class Pending {

        final IoReport.Kind kind;
        final String target;
        final Acc all = new Acc();
        final Map<Stack, Acc> byStack = new IdentityHashMap<>();
        final Map<ThreadRef, Acc> byThread = new HashMap<>();
        final Series.Builder timeline;
        long clipped;

        Pending(final IoReport.Kind kind, final String target, final Series.Builder timeline) {
            this.kind = kind;
            this.target = target;
            this.timeline = timeline;
        }
    }

    /** Time, count, bytes and longest of a group of operations, in {@link #finish}. */
    private static final class Acc {

        long totalNanos;
        long operations;
        long bytes;
        long maxNanos;

        void add(final long nanos, final long byteCount) {
            totalNanos += nanos;
            operations++;
            bytes += byteCount;
            maxNanos = Math.max(maxNanos, nanos);
        }

        void merge(final Acc o) {
            totalNanos += o.totalNanos;
            operations += o.operations;
            bytes += o.bytes;
            maxNanos = Math.max(maxNanos, o.maxNanos);
        }
    }
}
