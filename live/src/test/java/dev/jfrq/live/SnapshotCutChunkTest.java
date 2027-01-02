// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.live;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.management.ManagementFactory;
import java.lang.management.RuntimeMXBean;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.management.MBeanServerConnection;
import javax.management.remote.JMXConnector;
import jdk.jfr.Recording;
import jdk.management.jfr.FlightRecorderMXBean;
import jdk.management.jfr.RecordingInfo;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.jfrq.core.jfr.Chunks;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// A snapshot whose stream arrives with its first chunk cut short and whole chunks behind it: the cut chunk is damage,
/// never a chunk, wherever the cut falls, so the snapshot holds no complete chunk ahead of its damage and is refused.
/// The snapshots are of this JVM's own recorder, through a stand-in for the connection that cuts the stream.
class SnapshotCutChunkTest {

    // The JFR 2.0 chunk header: the last constant pool's offset at byte 16, the metadata's at 24, flags at 67.
    private static final int HEADER_BYTES = 68;
    // How far from the middle of the first chunk a cut is looked for: the 3001 cuts the chunk scan's own test sweeps.
    private static final int CUTS_EACH_SIDE = 1500;
    private static final String PID = Long.toString(ProcessHandle.current().pid());

    @TempDir
    Path dir;

    /// The stream is cut where the bytes behind the cut, read at the first chunk's last-pool and metadata offsets,
    /// look like those two events: a cut a check of those two offsets alone takes for a whole chunk. After a whole
    /// `full`, a `full` over the same file whose stream is cut that way is refused: the earlier file and the cursor
    /// keep their bytes.
    @Test
    void aFirstChunkCutWhereItsPoolOffsetReadsAsAPoolIsRefusedAndTheCursorStays() throws Exception {
        final AtomicBoolean cutting = new AtomicBoolean();
        final AtomicInteger cutAt = new AtomicInteger(-1);
        final Path file = dir.resolve("cut.jfr");
        final Path state = dir.resolve("state");
        final Path cursor = state.resolve(PID + ".properties");
        try (final Jvm jvm = inProcess(recorder(stream -> cutting.get() ? cut(stream, cutAt) : stream));
             final Recording recording = new Recording();
             final PrintStream err = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8)) {
            recording.start();
            endChunk();
            endChunk();
            final RecordingInfo info = ManagementFactory.getPlatformMXBean(FlightRecorderMXBean.class)
                    .getRecordings().stream().filter(r -> r.getId() == recording.getId()).findFirst().orElseThrow();
            Snapshots.take(jvm, "full", info, state, file, false, err);
            final byte[] earlierFile = Files.readAllBytes(file);
            final byte[] earlierCursor = Files.readAllBytes(cursor);
            endChunk();
            cutting.set(true);
            assertThrows(IOException.class, () -> Snapshots.take(jvm, "full", info, state, file, true, err));
            assertTrue(cutAt.get() > 0, "no cut around the middle of the first chunk looks whole by its offsets");
            assertArrayEquals(earlierFile, Files.readAllBytes(file), "cut at " + cutAt.get());
            assertArrayEquals(earlierCursor, Files.readAllBytes(cursor), "cut at " + cutAt.get());
        }
    }

    /// `stream`'s first chunk cut at the first place around its middle that passes the offsets check, with every
    /// chunk after it joined behind; the cut goes to `cutAt`. With no such place, the stream as it came.
    private byte[] cut(final byte[] stream, final AtomicInteger cutAt) throws IOException {
        final List<Chunks.Header> headers = Chunks.scan(Files.write(dir.resolve("whole.jfr"), stream)).headers();
        assertTrue(headers.size() >= 3, headers.toString());
        final ByteBuffer header = ByteBuffer.wrap(stream, 0, HEADER_BYTES);
        assertEquals(1, stream[HEADER_BYTES - 1] & 1, "the chunk's integers are not compressed");
        final int second = (int) headers.get(1).offset();
        final long pool = header.getLong(16);
        final long metadata = header.getLong(24);
        for (int at = second / 2 - CUTS_EACH_SIDE; at <= second / 2 + CUTS_EACH_SIDE; at++) {
            final byte[] joined = new byte[at + stream.length - second];
            System.arraycopy(stream, 0, joined, 0, at);
            System.arraycopy(stream, second, joined, at, stream.length - second);
            if (looksLike(joined, pool, 1, second) && looksLike(joined, metadata, 0, second)) {
                cutAt.set(at);
                return joined;
            }
        }
        return stream;
    }

    /// Whether the bytes of `joined` at `position` open an event of `type` that fits in a chunk of `size` bytes:
    /// the check the chunk scan made of the two offsets before it walked the pool chain.
    private static boolean looksLike(final byte[] joined, final long position, final long type, final long size) {
        if (position < HEADER_BYTES || position >= Math.min(size, joined.length)) {
            return false;
        }
        final ByteBuffer buf = ByteBuffer.wrap(joined, (int) position, joined.length - (int) position);
        final long eventSize = leb128(buf);
        return leb128(buf) == type && eventSize > 0 && eventSize <= size - position;
    }

    /// JFR's compressed integer: seven bits per byte, low first, and all eight in a ninth. -1 when cut short.
    private static long leb128(final ByteBuffer buf) {
        long value = 0;
        for (int i = 0; i < 9; i++) {
            if (!buf.hasRemaining()) {
                return -1;
            }
            final int b = buf.get() & 0xff;
            if (i == 8) {
                return value | (long) b << 56;
            }
            value |= (long) (b & 0x7f) << (7 * i);
            if (b < 0x80) {
                return value;
            }
        }
        return value;
    }

    /// What the stand-in's `readStream` hands over, given the whole stream the JVM sent.
    @FunctionalInterface
    private interface Cut {
        byte[] apply(byte[] whole) throws IOException;
    }

    /// The platform recorder, whose streams go through `cut`: read whole, then handed over in one block.
    private static FlightRecorderMXBean recorder(final Cut cut) {
        final FlightRecorderMXBean recorder = ManagementFactory.getPlatformMXBean(FlightRecorderMXBean.class);
        final Set<Long> read = ConcurrentHashMap.newKeySet();
        return (FlightRecorderMXBean) Proxy.newProxyInstance(FlightRecorderMXBean.class.getClassLoader(),
                new Class<?>[] {FlightRecorderMXBean.class}, (_, method, args) -> {
                    if (method.getName().equals("readStream")) {
                        final long id = (long) args[0];
                        if (!read.add(id)) {
                            return null;
                        }
                        final ByteArrayOutputStream stream = new ByteArrayOutputStream();
                        byte[] block;
                        while ((block = recorder.readStream(id)) != null) {
                            stream.write(block);
                        }
                        return cut.apply(stream.toByteArray());
                    }
                    try {
                        return method.invoke(recorder, args);
                    } catch (final InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    /// A connection to this JVM that goes through `recorder` for the flight recorder and closes nothing.
    private static Jvm inProcess(final FlightRecorderMXBean recorder) throws ReflectiveOperationException {
        final JMXConnector connector = (JMXConnector) Proxy.newProxyInstance(JMXConnector.class.getClassLoader(),
                new Class<?>[] {JMXConnector.class}, (_, _, _) -> null);
        final Constructor<Jvm> constructor = Jvm.class.getDeclaredConstructor(String.class, JMXConnector.class,
                MBeanServerConnection.class, FlightRecorderMXBean.class, RuntimeMXBean.class);
        constructor.setAccessible(true);
        return constructor.newInstance(PID, connector, ManagementFactory.getPlatformMBeanServer(), recorder,
                ManagementFactory.getRuntimeMXBean());
    }

    /// Ends the chunk the recorder is writing: a recording that starts or stops while another runs does that.
    private static void endChunk() {
        try (final Recording rotate = new Recording()) {
            rotate.start();
            rotate.stop();
        }
    }
}
