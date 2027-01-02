// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.jfr;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

import dev.jfrq.core.coll.Nulls;

/// The chunks of a recording, read from their headers without the parser (R1). The JDK parser stops silently at a
/// damaged chunk and waits for ever at an unfinished one, so both are found here first. `CONTRACT.md` has the rules.
///
/// @param headers the chunks, in file order
/// @param damaged the stretches that are no chunk, in file order
public record Chunks(List<Header> headers, List<Damage> damaged) {

    /// The size of a chunk header since JFR 2.0 (JDK 9).
    static final int HEADER_SIZE = 68;
    private static final int MAGIC = ('F' << 24) | ('L' << 16) | ('R' << 8);
    private static final int MAJOR = 2;
    /// The event type ids of a chunk's metadata and constant pool events.
    private static final long METADATA = 0;
    private static final long CONSTANT_POOL = 1;
    /// The bit of the header's last byte that says that numbers in events are LEB128.
    private static final int COMPRESSED_INTS = 1;
    /// An event's size and type, compressed: at most nine bytes each.
    private static final int EVENT_HEADER_MAX = 18;
    /// A pool event's size, type, start, duration and delta: at most nine bytes each.
    private static final int POOL_HEADER_MAX = 5 * 9;
    /// The smallest pool event the JDK parser reads: those five numbers, the flush byte and the pool count.
    private static final int POOL_EVENT_MIN = 7;
    private static final int SCAN_BLOCK = 64 * 1024;

    /// One chunk.
    ///
    /// @param offset where its header starts in the file
    /// @param size its declared size; 0 before the first flush
    /// @param durationNanos its length as of the last flush; 0 before the first
    /// @param fileState 0 once the JVM has closed it, else the number of flushes so far
    public record Header(long offset, long size, long startNanos, long durationNanos, int fileState) {
        public long endNanos() {
            return startNanos + durationNanos;
        }

        /// Unfinished (R4). Every flush rewrites size and duration, so a state that is not 0 is enough.
        public boolean isInProgress() {
            return fileState != 0 || size == 0 || durationNanos == 0;
        }
    }

    /// A stretch of the file that is no readable chunk (R8).
    ///
    /// @param startNanos the start its header declares, or [Nulls#LONG_NULL] (R10)
    /// @param durationNanos the duration its header declares, or 0
    public record Damage(long offset, long length, long startNanos, long durationNanos) {
        public long end() {
            return offset + length;
        }

        /// Whether it starts with a header that declares a time (R10).
        public boolean hasHeader() {
            return startNanos != Nulls.LONG_NULL;
        }
    }

    public Chunks {
        headers = List.copyOf(headers);
        damaged = List.copyOf(damaged);
    }

    public static Chunks scan(final Path file) throws IOException {
        try (final FileChannel ch = FileChannel.open(file)) {
            return scan(file, ch, ch.size());
        }
    }

    /// [#scan(Path)] of an open file, over its first `length` bytes (R11).
    static Chunks scan(final Path file, final FileChannel ch, final long length) throws IOException {
        if (length < HEADER_SIZE) {
            throw new IOException("not a Flight Recorder file: " + file + " is only " + length + " bytes");
        }
        try {
            return scanStretches(file, ch, length);
        } catch (final EOFException e) {
            throw new IOException(file + " became shorter while it was read", e);
        }
    }

    private static Chunks scanStretches(final Path file, final FileChannel ch, final long length) throws IOException {
        final List<Header> headers = new ArrayList<>();
        final List<Damage> damaged = new ArrayList<>();
        final ByteBuffer buf = ByteBuffer.allocate(HEADER_SIZE);
        long offset = 0;
        while (offset < length) {
            if (length - offset < HEADER_SIZE) {
                damaged.add(new Damage(offset, length - offset, Nulls.LONG_NULL, 0));
                break;
            }
            readFully(ch, buf, offset);
            if (buf.getInt(0) != MAGIC) {
                if (offset == 0) {
                    throw new IOException("not a Flight Recorder file: " + file);
                }
                final long next = nextChunk(ch, offset + 1, length, length);
                damaged.add(new Damage(offset, next - offset, Nulls.LONG_NULL, 0));
                offset = next;
                continue;
            }
            final int major = buf.getShort(4);
            if (major != MAJOR) {
                throw new IOException("unsupported Flight Recorder file version " + major + "." + buf.getShort(6)
                        + " in " + file + " (JDK 9 or later writes version 2)");
            }
            final Header header = header(buf, offset);
            if (header.isInProgress()) {
                // Nothing behind it can be trusted, and the JDK parser would wait for it to finish (R4).
                headers.add(header);
                break;
            }
            if (!isIntact(ch, buf, header, length)) {
                final long next = nextChunk(ch, offset + 1, length, length);
                final boolean timed = hasValidSpan(header);
                damaged.add(new Damage(offset, next - offset, timed ? header.startNanos() : Nulls.LONG_NULL,
                        timed ? header.durationNanos() : 0));
                offset = next;
                continue;
            }
            // A chunk cut inside its last pool keeps everything isIntact reads; only a chunk that starts
            // before its declared end gives the cut away (R7).
            final long end = offset + header.size();
            final long inner = end == length || startsWithMagic(ch, buf, end, length) ? end
                    : nextChunk(ch, offset + 1, end, length);
            if (inner < end) {
                damaged.add(new Damage(offset, inner - offset, header.startNanos(), header.durationNanos()));
                offset = inner;
                continue;
            }
            headers.add(header);
            offset = end;
        }
        return new Chunks(headers, damaged);
    }

    private static void readFully(final FileChannel ch, final ByteBuffer buf, final long offset) throws IOException {
        readFully(ch, buf, offset, buf.capacity());
    }

    /// Fills `buf` with the `count` bytes at `offset`. The caller asks only for bytes the file had when the scan began,
    /// so an end before them means that it has shrunk (R11).
    private static void readFully(final FileChannel ch, final ByteBuffer buf, final long offset, final long count)
            throws IOException {
        buf.clear();
        buf.limit((int) count);
        while (buf.hasRemaining()) {
            if (ch.read(buf, offset + buf.position()) < 0) {
                throw new EOFException();
            }
        }
        buf.flip();
    }

    private static boolean startsWithMagic(final FileChannel ch, final ByteBuffer buf, final long at, final long length)
            throws IOException {
        if (length - at < Integer.BYTES) {
            return false;
        }
        readFully(ch, buf, at, Integer.BYTES);
        return buf.getInt(0) == MAGIC;
    }

    private static Header header(final ByteBuffer buf, final long offset) {
        return new Header(offset, buf.getLong(8), buf.getLong(32), buf.getLong(40), buf.get(64) & 0xff);
    }

    /// Whether a finished chunk is what its header says (R5). A chunk cut short with another file behind it has the
    /// right size by accident and mostly the wrong bytes at these places.
    private static boolean isIntact(final FileChannel ch, final ByteBuffer headerBuf, final Header h, final long length)
            throws IOException {
        // The size is compared with what is left, so that a huge one cannot overflow.
        if (h.size() < HEADER_SIZE || h.size() > length - h.offset() || !hasValidSpan(h)) {
            return false;
        }
        final boolean compressed = (headerBuf.get(HEADER_SIZE - 1) & COMPRESSED_INTS) != 0;
        return isPoolChain(ch, h, headerBuf.getLong(16), compressed)
                && isMetadata(ch, h, headerBuf.getLong(24), compressed);
    }

    /// A duration above 0, and an end that fits a `long` (R5).
    private static boolean hasValidSpan(final Header h) {
        return h.durationNanos() > 0 && h.startNanos() <= Long.MAX_VALUE - h.durationNanos();
    }

    /// Whether the pools chain back from `last`, as the JDK parser walks them (R6). The first pool need not be the
    /// first event: JDK 11 writes it when it first needs one.
    private static boolean isPoolChain(final FileChannel ch, final Header h, final long last,
            final boolean compressed) throws IOException {
        final ByteBuffer buf = ByteBuffer.allocate(POOL_HEADER_MAX);
        long position = last;
        long end = h.size();
        // Each step ends before the one it came from, so a chain that loops leaves the range.
        while (position >= HEADER_SIZE && position < end) {
            readFully(ch, buf, h.offset() + position, Math.min(POOL_HEADER_MAX, end - position));
            final long size = number(buf, compressed);
            final long type = number(buf, compressed);
            number(buf, compressed); // start
            number(buf, compressed); // duration
            final long delta = number(buf, compressed);
            if (type != CONSTANT_POOL || size < POOL_EVENT_MIN || size > end - position) {
                return false;
            }
            if (delta == 0) {
                return true;
            }
            end = position;
            position += delta;
        }
        return false;
    }

    /// One number of a pool event; -1 when cut short.
    private static long number(final ByteBuffer buf, final boolean compressed) {
        if (compressed) {
            return leb128(buf);
        }
        return buf.remaining() >= 8 ? buf.getLong() : -1;
    }

    /// Whether the event at `position` is metadata that ends inside the chunk (R5).
    private static boolean isMetadata(final FileChannel ch, final Header h, final long position,
            final boolean compressed) throws IOException {
        if (position < HEADER_SIZE || position >= h.size()) {
            return false;
        }
        final ByteBuffer buf = ByteBuffer.allocate(EVENT_HEADER_MAX);
        readFully(ch, buf, h.offset() + position, Math.min(EVENT_HEADER_MAX, h.size() - position));
        final long size;
        final long type;
        if (compressed) {
            size = leb128(buf);
            type = leb128(buf);
        } else {
            size = buf.remaining() >= 4 ? buf.getInt() : -1;
            type = buf.remaining() >= 8 ? buf.getLong() : -1;
        }
        return type == METADATA && size > 0 && size <= h.size() - position;
    }

    /// Seven bits per byte, low first, and all eight in a ninth; -1 when cut short.
    private static long leb128(final ByteBuffer buf) {
        long value = 0;
        for (int i = 0; i < 9; i++) {
            if (!buf.hasRemaining()) {
                return -1;
            }
            final int b = buf.get() & 0xff;
            if (i == 8) {
                return value | ((long) b << 56);
            }
            value |= (long) (b & 0x7f) << (7 * i);
            if ((b & 0x80) == 0) {
                return value;
            }
        }
        return value;
    }

    /// The first place from `from` to before `until` where a finished, intact chunk starts, or `until` or more without
    /// one (R8). The magic alone proves nothing: every flush leaves a copy of the header in the chunk.
    private static long nextChunk(final FileChannel ch, final long from, final long until, final long length)
            throws IOException {
        final ByteBuffer block = ByteBuffer.allocate(SCAN_BLOCK);
        final ByteBuffer candidate = ByteBuffer.allocate(HEADER_SIZE);
        long base = from;
        while (base < until && length - base >= HEADER_SIZE) {
            readFully(ch, block, base, Math.min(SCAN_BLOCK, length - base));
            // Stop three bytes short so a magic that straddles two blocks is found in the second.
            final int last = (int) Math.min(block.limit() - 4, until - base - 1);
            for (int i = 0; i <= last; i++) {
                if (block.getInt(i) != MAGIC) {
                    continue;
                }
                final long at = base + i;
                if (length - at < HEADER_SIZE) {
                    return length;
                }
                readFully(ch, candidate, at);
                if (candidate.getShort(4) != MAJOR) {
                    continue;
                }
                final Header h = header(candidate, at);
                if (!h.isInProgress() && isIntact(ch, candidate, h, length)) {
                    return at;
                }
            }
            base += Math.max(1, last + 1);
        }
        return until;
    }

    /// Whether some of the file is no readable chunk (R12).
    public boolean isTruncated() {
        return !damaged.isEmpty();
    }

    /// Whether the JDK parser, which stops at the first damage, reaches every chunk (R13).
    public boolean readableInPlace() {
        return damaged.isEmpty() || headers.isEmpty() || damaged.getFirst().offset() > headers.getLast().offset();
    }

    /// Writes the finished chunks, and nothing else, to `target` (R14).
    public void copyComplete(final Path file, final Path target) throws IOException {
        try (final FileChannel in = FileChannel.open(file);
             final FileChannel out = FileChannel.open(target, StandardOpenOption.WRITE,
                     StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.CREATE)) {
            for (final Header h : headers) {
                if (h.isInProgress()) {
                    continue;
                }
                long done = 0;
                while (done < h.size()) {
                    final long n = in.transferTo(h.offset() + done, h.size() - done, out);
                    if (n <= 0) {
                        throw new IOException("could not copy the chunk at byte " + h.offset() + " of " + file);
                    }
                    done += n;
                }
            }
        }
    }

    public int count() {
        return headers.size();
    }

    /// The earliest start, or 0 without chunks (R12).
    public long startNanos() {
        long start = Long.MAX_VALUE;
        for (final Header h : headers) {
            start = Math.min(start, h.startNanos());
        }
        return start == Long.MAX_VALUE ? 0 : start;
    }

    /// The latest end, or 0 without chunks; an unfinished chunk's is as of its last flush (R12).
    public long endNanos() {
        long end = Long.MIN_VALUE;
        for (final Header h : headers) {
            end = Math.max(end, h.endNanos());
        }
        return end == Long.MIN_VALUE ? 0 : end;
    }

    /// Whether the last chunk is unfinished (R4, R12).
    public boolean isInProgress() {
        return !headers.isEmpty() && headers.getLast().isInProgress();
    }

    /// How many chunks are finished (R12).
    public int complete() {
        int n = 0;
        for (final Header h : headers) {
            if (!h.isInProgress()) {
                n++;
            }
        }
        return n;
    }
}
