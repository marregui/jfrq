// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.io;

import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.jfrq.core.jfr.JfrFixtures;
import dev.jfrq.core.jfr.JfrReader;
import dev.jfrq.core.jfr.OutsideSpan;
import dev.jfrq.core.jfr.RecordingInfo;
import dev.jfrq.core.model.Frame;
import dev.jfrq.core.model.Interval;
import dev.jfrq.core.model.SiteKey;
import dev.jfrq.core.model.Stack;
import dev.jfrq.core.model.ThreadRef;
import dev.jfrq.core.report.Series;
import dev.jfrq.core.util.Count;
import dev.jfrq.core.util.Glob;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// `io`'s analysis: hand-built operations for `--min`, clipping, `--thread`, families and sites, and one real
/// recording of a file and a loopback socket for the bytes and counts the JDK's events carry.
class IoCollectorTest {

    private static final long MS = 1_000_000L;
    private static final long T0 = 1_000_000 * MS;
    private static final long SPAN_NANOS = 60_000 * MS;

    /// The longest the real fixture waits on its peer: generous for a loaded machine, finite so it cannot hang.
    private static final Duration PEER_LIMIT = Duration.ofSeconds(60);

    @TempDir
    Path dir;

    /// Innermost first, each `"pkg.Class.method"`.
    private static Stack stack(final String... frames) {
        final Frame[] out = new Frame[frames.length];
        for (int i = 0; i < frames.length; i++) {
            final int dot = frames[i].lastIndexOf('.');
            out[i] = new Frame(frames[i].substring(0, dot), frames[i].substring(dot + 1), i + 1, "JIT compiled");
        }
        return new Stack(List.of(out), false);
    }

    /// A file operation read from an event, through the steps `accept` takes once the event's fields are read.
    private static void file(final IoCollector c, final IoReport.Kind kind, final ThreadRef thread, final String path,
            final long startNanos, final long endNanos, final long bytes, final Stack stack) {
        if (c.watches(thread)) {
            c.fileOps(kind, path).add(startNanos, endNanos, bytes, stack, thread);
        }
    }

    /// The same for a socket operation.
    private static void socket(final IoCollector c, final IoReport.Kind kind, final ThreadRef thread,
            final String host, final long port, final long startNanos, final long endNanos, final long bytes,
            final Stack stack) {
        if (c.watches(thread)) {
            c.socketOps(kind, host, port).add(startNanos, endNanos, bytes, stack, thread);
        }
    }

    /// The targets without their timelines, to compare by their figures: a series has no value equality.
    private static List<IoReport.Target> untimed(final List<IoReport.Target> targets) {
        final List<IoReport.Target> out = new ArrayList<>(targets.size());
        for (final IoReport.Target t : targets) {
            out.add(new IoReport.Target(t.kind(), t.target(), t.totalNanos(), t.operations(), t.bytes(),
                    t.maxNanos(), t.threads(), t.sites(), null));
        }
        return out;
    }

    private static IoReport finish(final IoCollector c) {
        c.finish(new RecordingInfo(Path.of("t.jfr"), new Interval(T0, T0 + SPAN_NANOS), 1, Map.of(), Map.of(),
                Set.of(), List.of()));
        return c.report();
    }

    /// On a whole read an operation that began before the recording is cut at its start, and the note says so.
    @Test
    void aWholeReadSaysWhatItCountsOfAnOperationThatBeganBefore() {
        final IoCollector c = new IoCollector(Glob.any(), SiteKey.culpritMethod(), 0, Series.AUTO);
        socket(c, IoReport.Kind.SOCKET_READ, new ThreadRef(1, "worker"), "peer", 1, T0 - 100 * MS, T0 + 20 * MS, 5,
                stack("com.app.Net.read"));
        final IoReport r = finish(c);
        assertEquals("1 operation began before the recording; the time before its start is not counted, and its bytes"
                + " whole", r.clippedNote());
    }

    /// The same span, as a window of a file that runs a minute further on each side.
    private static IoReport finishWindowed(final IoCollector c) {
        c.finish(new RecordingInfo(Path.of("t.jfr"), new Interval(T0, T0 + SPAN_NANOS), 1, Map.of(), Map.of(),
                Set.of(), List.of(), new Interval(T0 - SPAN_NANOS, T0 + 2 * SPAN_NANOS), Map.of()));
        return c.report();
    }

    /// Targets are ranked per kind by time; each carries its operations, bytes, longest, families and sites,
    /// and the totals, families and sites sum over every target.
    @Test
    void operationsByTargetFamilyAndSite() {
        final IoCollector c = new IoCollector(Glob.any(), SiteKey.inPackages(List.of("com.app")), 0, Series.AUTO);
        final ThreadRef w1 = new ThreadRef(1, "writer-1");
        final ThreadRef w2 = new ThreadRef(2, "writer-2");
        final ThreadRef net = new ThreadRef(3, "net");
        final Stack log = stack("java.io.FileOutputStream.write", "com.app.Log.append");
        final Stack snap = stack("java.io.FileOutputStream.write", "com.app.Snapshot.save");
        final Stack call = stack("sun.nio.ch.NioSocketImpl.read", "com.app.Client.call");
        file(c, IoReport.Kind.FILE_WRITE, w1, "/var/app.log", T0, T0 + 4 * MS, 100, log);
        file(c, IoReport.Kind.FILE_WRITE, w2, "/var/app.log", T0 + 10 * MS, T0 + 13 * MS, 50, log);
        file(c, IoReport.Kind.FILE_WRITE, w1, "/var/snap.bin", T0, T0 + 20 * MS, 4096, snap);
        socket(c, IoReport.Kind.SOCKET_READ, net, "db.local", 5432, T0, T0 + 30 * MS, 7, call);
        socket(c, IoReport.Kind.SOCKET_READ, net, "db.local", 5433, T0, T0 + MS, 9, call);
        socket(c, IoReport.Kind.SOCKET_READ, net, "fe80::1", 80, T0, T0 + MS, 1, call);
        socket(c, IoReport.Kind.SOCKET_READ, net, "10.0.0.9", IoCollector.NO_PORT, T0, T0 + MS, 2, call);
        // A read at the end of a stream says -1 bytes: it counts as an operation of none.
        file(c, IoReport.Kind.FILE_READ, net, "/etc/hosts", T0, T0 + 2 * MS, -1, call);

        final IoReport r = finish(c);
        assertEquals(List.of(
                new IoReport.Target(IoReport.Kind.FILE_READ, "/etc/hosts", 2 * MS, 1, 0, 2 * MS,
                        List.of(new Count("net", 1)), List.of(new IoReport.Site("com.app.Client.call", 2 * MS, 1, 0)),
                        null),
                new IoReport.Target(IoReport.Kind.FILE_WRITE, "/var/snap.bin", 20 * MS, 1, 4096, 20 * MS,
                        List.of(new Count("writer-*", 1)),
                        List.of(new IoReport.Site("com.app.Snapshot.save", 20 * MS, 1, 4096)), null),
                new IoReport.Target(IoReport.Kind.FILE_WRITE, "/var/app.log", 7 * MS, 2, 150, 4 * MS,
                        List.of(new Count("writer-*", 2)),
                        List.of(new IoReport.Site("com.app.Log.append", 7 * MS, 2, 150)), null)),
                untimed(r.targets().subList(0, 3)));
        // The busiest over every kind, as the timeline's columns: socket db.local:5432 (30 ms) leads.
        assertEquals(List.of("db.local:5432", "/var/snap.bin", "/var/app.log"),
                r.busiest(3).stream().map(IoReport.Target::target).toList());
        assertEquals(List.of("db.local:5432", "10.0.0.9", "[fe80::1]:80", "db.local:5433"),
                r.targets(IoReport.Kind.SOCKET_READ).stream().map(IoReport.Target::target).toList());
        assertEquals(List.of(new IoReport.Total(IoReport.Kind.FILE_READ, 2 * MS, 1, 0),
                new IoReport.Total(IoReport.Kind.FILE_WRITE, 27 * MS, 3, 4246),
                new IoReport.Total(IoReport.Kind.SOCKET_READ, 33 * MS, 4, 19),
                new IoReport.Total(IoReport.Kind.SOCKET_WRITE, 0, 0, 0)), r.totals());
        assertEquals(8, r.operations());
        assertEquals(List.of(new IoReport.Family("net", 1, 35 * MS, 5, 19, List.of()),
                new IoReport.Family("writer-*", 2, 27 * MS, 3, 4246, List.of())), r.families());
        assertEquals(List.of(new IoReport.Site("com.app.Client.call", 35 * MS, 5, 19),
                new IoReport.Site("com.app.Snapshot.save", 20 * MS, 1, 4096),
                new IoReport.Site("com.app.Log.append", 7 * MS, 2, 150)), r.sites());
        assertEquals("file read 2.00 ms, 1 op, 0 B; file write 27.0 ms, 3 ops, 4.25 KB; "
                + "socket read 33.0 ms, 4 ops, 19 B; socket write none", r.totalsLine());
    }

    /// `--min` keeps an operation exactly as long as it and a longer one, and leaves the shorter one out.
    @Test
    void theMinimumKeepsOperationsAtLeastThatLong() {
        final IoCollector c = new IoCollector(Glob.any(), SiteKey.culpritMethod(), 10 * MS, Series.AUTO);
        final ThreadRef t = new ThreadRef(1, "worker");
        final Stack s = stack("com.app.Store.read");
        file(c, IoReport.Kind.FILE_READ, t, "/d", T0, T0 + 10 * MS - 1, 1, s);
        file(c, IoReport.Kind.FILE_READ, t, "/d", T0, T0 + 10 * MS, 10, s);
        file(c, IoReport.Kind.FILE_READ, t, "/d", T0, T0 + 10 * MS + 1, 100, s);

        final IoReport r = finish(c);
        final IoReport.Target d = r.targets().getFirst();
        assertEquals(2, d.operations());
        assertEquals(110, d.bytes());
        assertEquals(20 * MS + 1, d.totalNanos());
        assertTrue(r.recordedNote().endsWith("each operation here took at least 10.0 ms"), r.recordedNote());
    }

    /// An operation that crosses an end of the window counts the time inside it and its bytes whole, and `--min`
    /// tests that time: a long read clipped short is dropped. One wholly outside is not reported; one that took
    /// no time counts when it began inside.
    @Test
    void operationsAreClippedToTheWindow() {
        final IoCollector c = new IoCollector(Glob.any(), SiteKey.culpritMethod(), 5 * MS, Series.AUTO);
        final ThreadRef t = new ThreadRef(1, "worker");
        final Stack s = stack("com.app.Net.read");
        socket(c, IoReport.Kind.SOCKET_READ, t, "peer", 1, T0 - 100 * MS, T0 + 20 * MS, 5, s);
        socket(c, IoReport.Kind.SOCKET_READ, t, "peer", 1, T0 + SPAN_NANOS - 2 * MS, T0 + SPAN_NANOS + 90 * MS, 3, s);
        socket(c, IoReport.Kind.SOCKET_READ, t, "peer", 1, T0 - 90 * MS, T0 - 10 * MS, 4, s);
        final IoReport r = finishWindowed(c);
        assertEquals(1, r.operations());
        assertEquals(1, r.clipped());
        final IoReport.Target peer = r.targets().getFirst();
        assertEquals(20 * MS, peer.totalNanos());
        assertEquals(20 * MS, peer.maxNanos());
        assertEquals(5, peer.bytes());
        assertEquals("1 operation began before the window or outlived it; only the part inside the window is counted,"
                + " and its bytes whole", r.clippedNote());
        // The timeline holds the same clipped part, so its buckets add up to the target's total.
        assertEquals(20 * MS, peer.timeline().sum());

        final IoCollector none = new IoCollector(Glob.any(), SiteKey.culpritMethod(), 0, Series.AUTO);
        file(none, IoReport.Kind.FILE_WRITE, t, "/z", T0 + MS, T0 + MS, 8, s);
        file(none, IoReport.Kind.FILE_WRITE, t, "/z", T0 + SPAN_NANOS, T0 + SPAN_NANOS, 8, s);
        file(none, IoReport.Kind.FILE_WRITE, t, "/z", T0 + 3 * MS, T0 + 2 * MS, 8, s);
        final IoReport z = finishWindowed(none);
        assertEquals(List.of(new IoReport.Total(IoReport.Kind.FILE_READ, 0, 0, 0),
                new IoReport.Total(IoReport.Kind.FILE_WRITE, 0, 2, 16),
                new IoReport.Total(IoReport.Kind.SOCKET_READ, 0, 0, 0),
                new IoReport.Total(IoReport.Kind.SOCKET_WRITE, 0, 0, 0)), z.totals());
        assertEquals(0, z.clipped());
    }

    /// On a whole read the span is the chunk headers', and an operation wholly outside it is still one the file
    /// holds (its time and the headers' come from different clocks): it counts whole, as one that took no time
    /// does wherever it lies. One that crosses the start is clipped at it: it may have begun before the recording.
    @Test
    void aWholeReadCountsAnOperationWhollyOutsideTheSpan() {
        final IoCollector c = new IoCollector(Glob.any(), SiteKey.culpritMethod(), 5 * MS, Series.AUTO);
        final ThreadRef t = new ThreadRef(1, "worker");
        final Stack s = stack("com.app.Net.read");
        socket(c, IoReport.Kind.SOCKET_READ, t, "peer", 1, T0 - 100 * MS, T0 + 20 * MS, 5, s);
        socket(c, IoReport.Kind.SOCKET_READ, t, "peer", 1, T0 - 90 * MS, T0 - 10 * MS, 4, s);
        socket(c, IoReport.Kind.SOCKET_READ, t, "peer", 1, T0 + SPAN_NANOS + 10 * MS, T0 + SPAN_NANOS + 16 * MS, 2,
                s);
        final IoReport r = finish(c);
        assertEquals(3, r.operations());
        assertEquals(1, r.clipped());
        final IoReport.Target peer = r.targets().getFirst();
        assertEquals((20 + 80 + 6) * MS, peer.totalNanos());
        assertEquals(80 * MS, peer.maxNanos());
        assertEquals(11, peer.bytes());

        final IoCollector none = new IoCollector(Glob.any(), SiteKey.culpritMethod(), 0, Series.AUTO);
        file(none, IoReport.Kind.FILE_WRITE, t, "/z", T0 + MS, T0 + MS, 8, s);
        file(none, IoReport.Kind.FILE_WRITE, t, "/z", T0 + SPAN_NANOS, T0 + SPAN_NANOS, 8, s);
        assertEquals(new IoReport.Total(IoReport.Kind.FILE_WRITE, 0, 2, 16), finish(none).totals().get(1));
    }

    /// On a whole read an operation that crosses the span's end counts whole: the span ends with the last chunk,
    /// which holds the operation, so its time past the end is the clocks' disagreement. Its timeline holds it all.
    @Test
    void aWholeReadCountsAnOperationCrossingTheEndWhole() {
        final IoCollector c = new IoCollector(Glob.any(), SiteKey.culpritMethod(), 0, Series.AUTO);
        final ThreadRef t = new ThreadRef(1, "worker");
        final Stack s = stack("com.app.Log.write");
        file(c, IoReport.Kind.FILE_WRITE, t, "/log", T0 + SPAN_NANOS - 2 * MS, T0 + SPAN_NANOS + 3 * MS, 32, s);
        final IoReport r = finish(c);
        assertEquals(1, r.operations());
        assertEquals(0, r.clipped());
        final IoReport.Target log = r.targets().getFirst();
        assertEquals(5 * MS, log.totalNanos());
        assertEquals(5 * MS, log.timeline().sum());
        assertEquals(5 * MS, log.timeline().value(log.timeline().size() - 1));
    }

    /// A target's timeline holds the time of the operations `--min` keeps, each as counted (cut at the span's
    /// start, whole past its end on a whole read) and split across the buckets it overlaps, the time outside the
    /// span in the bucket at that end, so its buckets add up to the target's total.
    @Test
    void aTargetsTimelineAddsUpToItsTotal() {
        final long bucketNanos = 10_000 * MS;
        final IoCollector c = new IoCollector(Glob.any(), SiteKey.culpritMethod(), 5 * MS, bucketNanos);
        final ThreadRef t = new ThreadRef(1, "worker");
        final Stack s = stack("com.app.Net.read");
        socket(c, IoReport.Kind.SOCKET_READ, t, "peer", 1, T0 - 100 * MS, T0 + 20 * MS, 5, s);
        socket(c, IoReport.Kind.SOCKET_READ, t, "peer", 1, T0 + bucketNanos - 3 * MS, T0 + bucketNanos + 7 * MS, 5,
                s);
        socket(c, IoReport.Kind.SOCKET_READ, t, "peer", 1, T0 + SPAN_NANOS - 8 * MS, T0 + SPAN_NANOS + 90 * MS, 5, s);
        // Under --min: in no bucket.
        socket(c, IoReport.Kind.SOCKET_READ, t, "peer", 1, T0 + 30_000 * MS, T0 + 30_002 * MS, 5, s);
        final IoReport.Target peer = finish(c).targets().getFirst();
        assertEquals(128 * MS, peer.totalNanos());
        final Series timeline = peer.timeline();
        assertEquals(bucketNanos, timeline.bucketNanos());
        assertEquals(T0, timeline.startNanos());
        final List<Long> values = new ArrayList<>(timeline.size());
        for (int b = 0; b < timeline.size(); b++) {
            values.add(timeline.value(b));
        }
        assertEquals(List.of(23 * MS, 7 * MS, 0L, 0L, 0L, 98 * MS), values);
        assertEquals(peer.totalNanos(), timeline.sum());
    }

    /// `Series.AUTO` gives a target the auto width of the span: 30 s over ten minutes, not a fixed one.
    @Test
    void anAutoTimelineTakesTheSpansWidth() {
        final long spanNanos = 600_000 * MS;
        final IoCollector c = new IoCollector(Glob.any(), SiteKey.culpritMethod(), 0, Series.AUTO);
        socket(c, IoReport.Kind.SOCKET_READ, new ThreadRef(1, "worker"), "peer", 1, T0 + MS, T0 + 2 * MS, 5,
                stack("com.app.Net.read"));
        c.finish(new RecordingInfo(Path.of("t.jfr"), new Interval(T0, T0 + spanNanos), 1, Map.of(), Map.of(),
                Set.of(), List.of()));
        final Series timeline = c.report().targets().getFirst().timeline();
        assertEquals(Series.autoNanos(spanNanos), timeline.bucketNanos());
        assertEquals(30_000 * MS, timeline.bucketNanos());
    }

    /// A socket event's peer is its host; an empty host gives way to its address, and no address to `(unknown)`.
    @Test
    void aSocketWithNoHostIsNamedByItsAddress() {
        assertEquals("db.local", IoCollector.host("db.local", "10.0.0.9"));
        assertEquals("10.0.0.9", IoCollector.host("", "10.0.0.9"));
        assertEquals(IoCollector.NO_TARGET, IoCollector.host("", ""));
        assertEquals("10.0.0.9:5432", IoCollector.target(IoCollector.host("", "10.0.0.9"), 5432));
    }

    /// `--thread` keeps one thread's operations out of two, and its family is named by that thread alone.
    @Test
    void theThreadFilterKeepsOneThread() {
        final IoCollector c = new IoCollector(Glob.of("pool-1"), SiteKey.culpritMethod(), 0, Series.AUTO);
        final Stack s = stack("com.app.Job.run");
        file(c, IoReport.Kind.FILE_READ, new ThreadRef(1, "pool-1"), "/a", T0, T0 + MS, 3, s);
        file(c, IoReport.Kind.FILE_READ, new ThreadRef(2, "pool-2"), "/a", T0, T0 + 9 * MS, 30, s);
        file(c, IoReport.Kind.FILE_READ, new ThreadRef(2, "pool-2"), "/b", T0, T0 + 9 * MS, 30, s);
        final IoReport r = finish(c);
        assertEquals(1, r.targets().size());
        final IoReport.Target a = r.targets().getFirst();
        assertEquals(1, a.operations());
        assertEquals(3, a.bytes());
        assertEquals(List.of(new Count("pool-1", 1)), a.threads());
        assertEquals(List.of(new IoReport.Family("pool-1", 1, MS, 1, 3, List.of())), r.families());
    }

    /// The real thing: a worker writes and reads back a file and talks to a peer over a loopback socket, with all
    /// four events at threshold 0; each target has exactly the operations and bytes the code made.
    @Test
    void aRealRecordingOfAFileAndALoopbackSocket() throws Exception {
        final Path data = Files.createTempFile(dir, "payload", ".bin");
        final byte[] payload = new byte[1000];
        final AtomicInteger peerPort = new AtomicInteger();
        final AtomicReference<Throwable> peerFailure = new AtomicReference<>();
        final Path file;
        try (final ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            server.setSoTimeout((int) PEER_LIMIT.toMillis());
            final Thread peer = Thread.ofPlatform().name("io-test-peer").start(() -> {
                try (final Socket s = server.accept()) {
                    s.setSoTimeout((int) PEER_LIMIT.toMillis());
                    peerPort.set(s.getPort());
                    final byte[] in = new byte[7];
                    readFully(s.getInputStream(), in);
                    s.getOutputStream().write(new byte[3]);
                } catch (final IOException e) {
                    peerFailure.set(e);
                }
            });
            file = JfrFixtures.record(dir, "io", r -> {
                for (final String type : IoReport.TYPES) {
                    r.enable(type).withThreshold(Duration.ZERO).withStackTrace();
                }
            }, () -> JfrFixtures.onThread("io-test-worker", () -> {
                try (final OutputStream out = new FileOutputStream(data.toFile())) {
                    out.write(payload);
                }
                try (final InputStream in = new FileInputStream(data.toFile())) {
                    assertEquals(payload.length, in.read(new byte[payload.length], 0, payload.length));
                }
                try (final Socket s = new Socket(InetAddress.getLoopbackAddress(), server.getLocalPort())) {
                    s.setSoTimeout((int) PEER_LIMIT.toMillis());
                    s.getOutputStream().write(new byte[7]);
                    readFully(s.getInputStream(), new byte[3]);
                }
            }));
            peer.join(PEER_LIMIT);
            assertNull(peerFailure.get());
        }

        final IoCollector c = new IoCollector(Glob.of("io-test-*"), SiteKey.culpritMethod(), 0, Series.AUTO);
        JfrReader.read(file, c);
        final IoReport r = c.report();
        final String path = data.toString();
        final String server = "localhost:" + serverPortOf(r);
        assertEquals(List.of(1L, 1000L), measured(r, IoReport.Kind.FILE_WRITE, path));
        assertEquals(List.of(1L, 1000L), measured(r, IoReport.Kind.FILE_READ, path));
        assertEquals(List.of(1L, 7L), measured(r, IoReport.Kind.SOCKET_WRITE, server));
        assertEquals(List.of(1L, 3L), measured(r, IoReport.Kind.SOCKET_READ, server));
        final String client = ":" + peerPort.get();
        assertEquals(List.of(1L, 7L), measured(r, IoReport.Kind.SOCKET_READ, peerTarget(r, client)));
        assertEquals(List.of(1L, 3L), measured(r, IoReport.Kind.SOCKET_WRITE, peerTarget(r, client)));
        assertEquals(List.of(new Count("io-test-worker", 1)), target(r, IoReport.Kind.FILE_WRITE, path).threads());
        assertTrue(r.eventsRead() >= 6, "events read: " + r.eventsRead());
    }

    /// Reads until `into` is full; a stream that ends first is an error.
    private static void readFully(final InputStream in, final byte[] into) throws IOException {
        int at = 0;
        while (at < into.length) {
            final int n = in.read(into, at, into.length - at);
            if (n < 0) {
                throw new IOException("stream ended early [read=" + at + ", wanted=" + into.length + "]");
            }
            at += n;
        }
    }

    private static IoReport.Target target(final IoReport r, final IoReport.Kind kind, final String name) {
        for (final IoReport.Target t : r.targets(kind)) {
            if (t.target().equals(name)) {
                return t;
            }
        }
        throw new AssertionError(kind + " " + name + " not in " + r.targets(kind));
    }

    /// Operations and bytes of one target.
    private static List<Long> measured(final IoReport r, final IoReport.Kind kind, final String name) {
        final IoReport.Target t = target(r, kind, name);
        return List.of(t.operations(), t.bytes());
    }

    /// The server's port, from the worker's socket write: the one `localhost` target.
    private static String serverPortOf(final IoReport r) {
        for (final IoReport.Target t : r.targets(IoReport.Kind.SOCKET_WRITE)) {
            if (t.target().startsWith("localhost:")) {
                return t.target().substring("localhost:".length());
            }
        }
        throw new AssertionError("no write to localhost in " + r.targets(IoReport.Kind.SOCKET_WRITE));
    }

    /// The peer's side of the connection: the target ending in the client's port.
    private static String peerTarget(final IoReport r, final String clientPort) {
        for (final IoReport.Target t : r.targets(IoReport.Kind.SOCKET_READ)) {
            if (t.target().endsWith(clientPort)) {
                return t.target();
            }
        }
        throw new AssertionError("no read from port " + clientPort + " in " + r.targets(IoReport.Kind.SOCKET_READ));
    }

    /// No operations: the message names the events that were off or the setting that records every operation;
    /// when events were read but the filters left none, it says so; asking before `finish` is an error.
    @Test
    void emptyAnswersSayWhy() {
        final IoCollector c = new IoCollector(Glob.of("nobody"), SiteKey.culpritMethod(), 0, Series.AUTO);
        assertThrows(IllegalStateException.class, c::report);
        file(c, IoReport.Kind.FILE_READ, new ThreadRef(1, "worker"), "/a", T0, T0 + MS, 1, stack("com.app.A.b"));
        final IoReport r = finish(c);
        assertEquals(0, r.operations());
        assertTrue(r.noOperations().contains("jdk.FileRead#threshold=0ms"), r.noOperations());
        assertTrue(r.noOperations().startsWith("No file or socket operations recorded."), r.noOperations());
        assertTrue(r.noOperations().contains("this recording does not say which was in force"), r.noOperations());
        // No settings: any type may have been throttled, so the advice lifts every throttle with the thresholds.
        assertTrue(r.noOperations().contains("their throttles, if set, keep at most a rate of them; "
                + "jdk.FileRead#threshold=0ms,jdk.FileWrite#threshold=0ms,jdk.SocketRead#threshold=0ms,"
                + "jdk.SocketWrite#threshold=0ms,jdk.FileRead#throttle=off,jdk.FileWrite#throttle=off,"
                + "jdk.SocketRead#throttle=off,jdk.SocketWrite#throttle=off records every one."), r.noOperations());
        assertEquals("", r.sampledNote());

        final IoReport read = new IoReport(r.info(), r.siteKey(), 0, 4, 0, OutsideSpan.NONE, r.totals(), List.of(),
                List.of(), List.of());
        assertTrue(read.noOperations().contains("4 events were read, and --thread and --min leave none"),
                read.noOperations());
    }

    /// The thresholds and throttles named are the recording's own: an event type that was off is named, the
    /// thresholds in force are quoted, and a throttled type is said to be a sample.
    @Test
    void theRecordingsOwnSettingsAreQuoted() {
        final Map<String, Map<String, String>> settings = Map.of(
                "jdk.FileRead", Map.of("enabled", "true", "threshold", "7 ms", "throttle", "40/s"),
                "jdk.FileWrite", Map.of("enabled", "true", "threshold", "7 ms", "throttle", "off"),
                "jdk.SocketRead", Map.of("enabled", "true", "threshold", "3 ms"),
                "jdk.SocketWrite", Map.of("enabled", "false", "threshold", "3 ms"));
        final IoCollector c = new IoCollector(Glob.any(), SiteKey.culpritMethod(), 0, Series.AUTO);
        c.finish(new RecordingInfo(Path.of("t.jfr"), new Interval(T0, T0 + SPAN_NANOS), 1, Map.of(), settings,
                Set.of(), List.of()));
        final IoReport r = c.report();
        final String none = r.noOperations();
        assertTrue(none.contains("Off in this recording: jdk.SocketWrite; jdk.SocketWrite#enabled=true records it."),
                none);
        assertTrue(none.contains("jdk.FileRead, jdk.FileWrite, jdk.SocketRead record only operations"), none);
        assertTrue(none.contains("in this recording: ") && none.contains("7.00 ms") && none.contains("3.00 ms"), none);
        // FileRead is throttled: a zero threshold alone would still drop operations, so the advice lifts both.
        assertTrue(none.contains(", and jdk.FileRead keeps at most a rate of them (FileRead 40/s)"), none);
        assertTrue(none.contains("; jdk.FileRead#threshold=0ms,jdk.FileWrite#threshold=0ms,"
                + "jdk.SocketRead#threshold=0ms,jdk.FileRead#throttle=off records every one."), none);
        assertFalse(none.contains("jdk.SocketWrite#threshold") || none.contains("jdk.FileWrite#throttle"), none);
        assertEquals("jdk.FileRead was throttled: its operations are a sample of those over the threshold, and its "
                + "operations, time and bytes here are the sample's, not every operation's", r.sampledNote());
        assertTrue(r.totalsLine().endsWith("socket write off"), r.totalsLine());
    }

    /// A type whose setting is unknown in part of the span (a run that wrote no settings) and off in the
    /// rest is not named off: it may have been on, and recorded nothing, in the unknown part.
    @Test
    void aTypeUnknownInPartIsNotNamedOff() {
        final Map<String, Map<String, String>> settings = Map.of(
                "jdk.FileRead", Map.of("enabled", "true"),
                "jdk.FileWrite", Map.of("enabled", "true"),
                "jdk.SocketRead", Map.of("enabled", "true"),
                "jdk.SocketWrite", Map.of("enabled", "false"));
        final Interval span = new Interval(T0, T0 + SPAN_NANOS);
        final Map<String, List<RecordingInfo.Setting>> history = Map.of("jdk.SocketWrite", List.of(
                new RecordingInfo.Setting(T0, "enabled", null),
                new RecordingInfo.Setting(T0 + SPAN_NANOS / 2, "enabled", "false")));
        final IoCollector c = new IoCollector(Glob.any(), SiteKey.culpritMethod(), 0, Series.AUTO);
        c.finish(new RecordingInfo(Path.of("t.jfr"), span, 2, Map.of(), settings, Set.of(), List.of(), span,
                history));
        final IoReport r = c.report();
        assertFalse(r.noOperations().contains("Off in this recording"), r.noOperations());
        assertTrue(r.totalsLine().endsWith("socket write none"), r.totalsLine());
    }
}
