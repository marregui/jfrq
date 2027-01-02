// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.live;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import jdk.management.jfr.FlightRecorderMXBean;
import jdk.management.jfr.RecordingInfo;

import dev.jfrq.core.util.Durations;

/**
 * One snapshot of a window of a running recording, the way {@code jcmd JFR.dump} does it:
 * clone the recording and stop the clone, which seals the chunk being written so the
 * newest events are in a finished chunk; stream the clone's chunks that overlap the
 * window into a file; close the clone. The recording itself is not touched.
 *
 * <p>Nothing is left behind, even when the snapshot is cut short: a shutdown hook, in place from
 * before the clone exists until it is closed, closes it and removes the partial file on
 * Ctrl-C or {@code SIGTERM}. A stopped clone left in the JVM would pin its chunks on disk
 * until the JVM exits. A snapshot already moved into place that has not committed to its count is
 * undone by the hook as well: the earlier file at its name goes back, so a stopped snapshot replaces
 * nothing. The hook waits for the JVM at most {@link Cleanup#HOOK_TIMEOUT}: a
 * JVM that does not answer (stopped with {@code SIGSTOP}, hung) cannot keep this process
 * from exiting, and the clone it keeps is named on standard error.
 *
 * @param file  where the snapshot was written
 * @param bytes its size
 * @param stop  when the clone was stopped: the exact end of the last chunk in the file,
 *              and the point the next delta continues from
 */
public record Snapshot(Path file, long bytes, Instant stop) {

    /**
     * JMX moves the file in blocks. The JDK keeps a closed stream, and its one-block buffer, in
     * the target for 400 minutes (docs/LIVE.md §7), so the block is what each snapshot leaves behind.
     * One snapshot per size of a 20–27 MB recording of a live JVM, on an Apple M2 Max laptop with
     * JDK 25 (Temurin 25+36): 1 MiB 0.24 s, 128 KiB 0.26 s, 64 KiB 0.31 s. The spread between runs
     * is unmeasured, so the 20 ms between 1 MiB and 128 KiB may be noise; the median and spread of
     * repeated snapshots per size would settle it.
     */
    private static final int BLOCK_SIZE = 1 << 17;

    /**
     * @param pid     the target's pid, for the line that names a clone the JVM would not close
     * @param replace whether an existing {@code file} is replaced; when not, the snapshot fails
     *                rather than overwrite it
     * @throws IOException when the window holds no data, or the file cannot be written; a
     *                     partial temporary file is removed and an existing target is left alone
     */
    public static Snapshot take(final FlightRecorderMXBean fr, final String pid, final long recordingId,
            final Window window, final Path file, final boolean replace) throws IOException {
        return take(fr, pid, recordingId, window, file, replace, _ -> {
        }, new Jvm.Gate(), _ -> {
        }, System.err);
    }

    /** What a snapshot must pass, read from its temporary file, before it is moved to its target. */
    @FunctionalInterface
    interface Verify {
        /** @throws IOException the snapshot is refused: the temporary file is removed and the target left as it was */
        void verify(Path temporary) throws IOException;
    }

    /** What makes a snapshot count once it is in place: the cursor moved past it. */
    @FunctionalInterface
    interface Count {
        /** @throws IOException the snapshot does not count: the earlier file at its name is put back */
        void count(Snapshot snapshot) throws IOException;
    }

    /**
     * {@link #take(FlightRecorderMXBean, String, long, Window, Path, boolean)}, with the snapshot
     * refused before it replaces anything when {@code verify} throws, and counted by {@code count}
     * once it is in place. Until {@code count} returns, an earlier file at {@code file} is kept
     * under a sibling name: when {@code count} fails, or the process is stopped before
     * {@code gate} is committed, the earlier file is put back (or, with none, the new one is
     * removed), so a snapshot that does not count replaces nothing. Once counted, the kept file is
     * removed, and a failure to remove it is a warning on {@code err}.
     */
    static Snapshot take(final FlightRecorderMXBean fr, final String pid, final long recordingId,
            final Window window, final Path file, final boolean replace, final Verify verify, final Jvm.Gate gate,
            final Count count, final PrintStream err) throws IOException {
        final Cleanup cleanup = new Cleanup(fr, pid, gate);
        final Thread hook = new Thread(cleanup, "jfrq-live snapshot cleanup");
        // Before the clone exists, so there is no moment a clone is in the JVM with nothing to
        // close it; a JVM already shutting down refuses the hook, and nothing has been acquired.
        Runtime.getRuntime().addShutdownHook(hook);
        Snapshot snapshot = null;
        Throwable failure = null;
        try {
            // In flight from here: a stop now waits for the JVM's answer and closes what it made.
            cleanup.cloning(recordingId);
            final long clone;
            try {
                clone = fr.cloneRecording(recordingId, true);
            } catch (final RuntimeException | Error e) {
                cleanup.cloneFailed();
                throw e;
            }
            cleanup.cloned(clone);
            snapshot = write(fr, cleanup, clone, window, file, replace, verify);
            count.count(snapshot);
            cleanup.counted(err);
        } catch (final IOException | RuntimeException | Error e) {
            // Put back while the hook is still in place, so a stop now cannot leave the new file instead.
            failure = cleanup.undo(e);
        }
        try {
            Runtime.getRuntime().removeShutdownHook(hook);
        } catch (final IllegalStateException _) {
            // The JVM is already shutting down and the hook is running: it cleans up too.
        }
        throwIfAny(cleanup.close(failure));
        return snapshot;
    }

    /** Throws {@code failure}, one of the kinds {@link Cleanup} collects, unless it is {@code null}. */
    private static void throwIfAny(final Throwable failure) throws IOException {
        if (failure instanceof final IOException e) {
            throw e;
        }
        if (failure instanceof final RuntimeException e) {
            throw e;
        }
        if (failure instanceof final Error e) {
            throw e;
        }
    }

    private static Snapshot write(final FlightRecorderMXBean fr, final Cleanup cleanup, final long clone,
            final Window window, final Path file, final boolean replace, final Verify verify) throws IOException {
        final Instant stop = stopTime(fr, clone);
        final Map<String, String> options = new HashMap<>();
        options.put("blockSize", Integer.toString(BLOCK_SIZE));
        if (window.begin() != null) {
            options.put("startTime", window.begin().toString());
        }
        if (window.end() != null) {
            // The JVM keeps a chunk that starts at or before endTime. The end is a stop instant in
            // milliseconds, and the chunk the JVM started at that stop starts at it exactly when the
            // stop fell on a millisecond; each chunk starts in a millisecond of its own
            // (MetadataRepository.setOutput), so one nanosecond earlier keeps every chunk sealed by
            // that stop and drops the one begun by it.
            options.put("endTime", window.end().minusNanos(1).toString());
        }
        final long stream;
        try {
            stream = fr.openStream(clone, options);
        } catch (final IOException e) {
            // "No recording data available": no chunk overlaps the window.
            throw new IOException("the recording holds no data in the window " + Snapshots.describe(window)
                    + " (" + e.getMessage() + ")", e);
        }
        cleanup.stream(stream);
        final Path temporary = cleanup.temporary(file);
        long bytes = 0;
        // Opened without CREATE: if the shutdown hook removed the file in between, the snapshot
        // fails here instead of bringing it back for nobody to remove.
        try (final OutputStream out = Files.newOutputStream(temporary, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            byte[] block;
            while ((block = fr.readStream(stream)) != null) {
                out.write(block);
                bytes += block.length;
            }
        }
        verify.verify(temporary);
        // The stream and the clone are closed before the snapshot replaces anything: a close that
        // fails leaves an earlier file at that name as it was.
        throwIfAny(cleanup.release(null));
        cleanup.place(temporary, file, replace);
        return new Snapshot(file, bytes, stop);
    }

    /** Renames {@code from} to {@code to} in one step where the filesystem supports it. */
    private static void rename(final Path from, final Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (final AtomicMoveNotSupportedException _) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static Instant stopTime(final FlightRecorderMXBean fr, final long clone) throws IOException {
        for (final RecordingInfo r : fr.getRecordings()) {
            if (r.getId() == clone) {
                return Instant.ofEpochMilli(r.getStopTime());
            }
        }
        throw new IOException("the JVM lost the recording clone " + clone + " before it could be read");
    }

    /**
     * What a snapshot leaves behind until it is done: the clone, its stream, the partial file, and,
     * once the snapshot is in place until it counts, the earlier file kept beside it.
     * Closed by whichever comes first: the snapshot finishing, or the shutdown hook when the
     * process is told to stop mid-snapshot; each resource is detached under the lock and freed
     * outside it (G-4.4), so the hook never waits on a thread that is itself waiting for the
     * JVM. Only the local renames that move the snapshot into place run under the lock. Every step
     * is attempted; the first failure is the one reported and the rest are suppressed into it,
     * unless a later one is an {@link Error} ({@link Closing#chain}, G-4.3).
     * A resource acquired after the cleanup was closed is still registered, so the next
     * {@link #close} frees it, and the acquisition fails.
     */
    static final class Cleanup implements Runnable {

        /** How long the shutdown hook waits for the JVM to close the clone before it gives up. */
        static final Duration HOOK_TIMEOUT = Duration.ofSeconds(5);

        private final FlightRecorderMXBean fr;
        private final String pid;
        /** Abandoned by the shutdown hook, which then undoes a snapshot in place; committed by the snapshot's count. */
        private final Jvm.Gate gate;
        private long clone = -1;
        private long cloneId = -1;
        private boolean closed;
        /** A clone exists whose close has not returned yet: what the shutdown hook waits for. */
        private boolean pending;
        /** The clone request has been sent and not answered: the JVM may be making one right now. */
        private boolean cloning;
        private long source = -1;
        private long stream = -1;
        private Path temporary;
        /** The snapshot moved to its target and not yet counted or undone; {@code null} otherwise. */
        private Path placed;
        /**
         * The earlier file at {@link #placed}'s name, kept until the snapshot counts; {@code null} when there was none.
         */
        private Path kept;

        Cleanup(final FlightRecorderMXBean fr, final String pid, final Jvm.Gate gate) {
            this.fr = fr;
            this.pid = pid;
            this.gate = gate;
        }

        synchronized void cloning(final long recordingId) {
            source = recordingId;
            cloning = true;
        }

        synchronized void cloneFailed() {
            cloning = false;
            notifyAll();
        }

        /**
         * Registers the clone even when the snapshot was interrupted while the JVM made it, so
         * the {@link #close} that follows frees it; the acquisition then fails.
         */
        synchronized void cloned(final long id) throws IOException {
            clone = id;
            cloneId = id;
            pending = true;
            cloning = false;
            notifyAll();
            interrupted();
        }

        synchronized void stream(final long id) throws IOException {
            stream = id;
            interrupted();
        }

        /** A sibling temporary file makes an interrupted snapshot unable to damage {@code target}. */
        synchronized Path temporary(final Path target) throws IOException {
            interrupted();
            temporary = sibling(target, ".part");
            return temporary;
        }

        /** A new empty hidden file beside {@code target}, named for it, ending in {@code suffix}. */
        private static Path sibling(final Path target, final String suffix) throws IOException {
            final Path absolute = target.toAbsolutePath();
            final Path parent = absolute.getParent();
            final Path name = absolute.getFileName();
            if (parent == null || name == null) {
                throw new IOException("cannot create a temporary snapshot next to " + target);
            }
            return Files.createTempFile(parent, "." + name + ".", suffix);
        }

        /**
         * Moves the finished snapshot {@code part} to {@code target}, which must not be a directory. With
         * {@code replace}, an earlier file at {@code target} is first renamed to a sibling it is kept
         * under until the snapshot counts ({@link #counted}) or is undone ({@link #undo}). Each step is one rename
         * within the target's directory, so none leaves half a file; under the lock, so the shutdown hook
         * finds the snapshot either not moved yet or in place.
         */
        synchronized void place(final Path part, final Path target, final boolean replace) throws IOException {
            interrupted();
            // Never renamed away to make room: Windows lets a directory replace the file kept beside it,
            // and the kept entry is removed once the snapshot counts.
            if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("the snapshot was not written: " + target + " is a directory: name a file");
            }
            if (!replace) {
                // Not atomic with the check, but the name is this process's own millisecond stamp.
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("the snapshot was not written: " + target + " already exists");
                }
                Files.move(part, target);
                placed = target;
                return;
            }
            // The entry itself, a link whose target is absent included, is what an undo puts back.
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                final Path keep = sibling(target, ".keep");
                try {
                    rename(target, keep);
                } catch (final IOException | RuntimeException | Error e) {
                    Closing.after(e, () -> Files.deleteIfExists(keep));
                    throw e;
                }
                // From here the earlier file is at keep, and an undo puts it back whatever fails next.
                placed = target;
                kept = keep;
            }
            rename(part, target);
            placed = target;
        }

        /**
         * The snapshot in place counts: the earlier file kept beside it is removed. A failure to
         * remove it is a warning on {@code err}, never a failed snapshot: the snapshot and its cursor are
         * already good.
         *
         * @throws IOException the shutdown hook undid the snapshot first
         */
        void counted(final PrintStream err) throws IOException {
            final Path k;
            synchronized (this) {
                if (placed == null) {
                    throw new IOException("the snapshot was interrupted");
                }
                k = kept;
                placed = null;
                kept = null;
                notifyAll();
            }
            if (k != null) {
                try {
                    Files.deleteIfExists(k);
                } catch (final IOException | RuntimeException e) {
                    Live.line(err, "jfrq-live: warning: the earlier file kept at " + k + " was not removed: "
                            + Live.failure(e));
                }
            }
        }

        /**
         * Undoes a snapshot in place that does not count, after {@code primary} (or {@code null} for
         * the shutdown hook): the earlier file goes back to its name, or, with none, the new file
         * is removed. Returns the failure to report: {@code primary}, or, when that step fails,
         * one that names the paths involved, so the user can put the earlier file back by hand.
         */
        Throwable undo(final Throwable primary) {
            final Path p;
            final Path k;
            synchronized (this) {
                p = placed;
                k = kept;
                placed = null;
                kept = null;
                notifyAll();
            }
            if (p == null) {
                return primary;
            }
            try {
                if (k == null) {
                    Files.deleteIfExists(p);
                } else {
                    rename(k, p);
                }
                return primary;
            } catch (final IOException | RuntimeException e) {
                if (primary instanceof Error) {
                    return Closing.chain(primary, e);
                }
                final String what = primary == null ? "the snapshot was stopped"
                        : "the snapshot does not count (" + Live.failure(primary) + ")";
                final IOException failed = new IOException(k == null
                        ? what + ", and its file " + p + " could not be removed: " + Live.failure(e)
                        : what + ", and the earlier file could not be put back at " + p + "; it is kept at " + k
                                + ": " + Live.failure(e), primary);
                failed.addSuppressed(e);
                return failed;
            } catch (final Error e) {
                return Closing.chain(primary, e);
            }
        }

        private void interrupted() throws IOException {
            if (closed) {
                throw new IOException("the snapshot was interrupted");
            }
        }

        /** The shutdown hook: the process is exiting, so there is nobody to report a failure to. */
        @Override
        public void run() {
            abandon(System.err, HOOK_TIMEOUT);
        }

        /**
         * Closes everything without letting the JVM hold the process: the partial file is
         * removed and a snapshot in place short of its count undone on this thread, the JMX calls
         * run on a daemon thread, and after {@code timeout} without the clone closed the clone is
         * named on {@code err} so the user can close it, as is the earlier file of a snapshot still
         * moving its cursor.
         */
        void abandon(final PrintStream err, final Duration timeout) {
            final Path part;
            synchronized (this) {
                closed = true;
                part = temporary;
                temporary = null;
            }
            if (part != null) {
                try {
                    Files.deleteIfExists(part);
                } catch (final IOException _) {
                    // The process is exiting; the file is a hidden .part beside the target.
                }
            }
            // A snapshot in place that has not committed to its count never will now: the earlier file
            // goes back. One that has committed is moving its cursor, and is waited for below.
            if (gate.abandon()) {
                final Throwable failed = undo(null);
                if (failed != null) {
                    err.print("jfrq-live: " + Live.failure(failed) + "\n");
                    err.flush();
                }
            }
            Thread.ofPlatform().daemon().name("jfrq-live clone close").start(() -> close(null));
            final long deadline = System.nanoTime() + timeout.toNanos();
            synchronized (this) {
                long left = deadline - System.nanoTime();
                while ((pending || cloning || placed != null) && left > 0) {
                    try {
                        wait(TimeUnit.NANOSECONDS.toMillis(left) + 1);
                    } catch (final InterruptedException _) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    left = deadline - System.nanoTime();
                }
                if (cloning) {
                    err.print("jfrq-live: JVM " + pid + " did not answer the clone request in " + Durations.format(timeout)
                            + "; a clone of recording " + source + " may be left in it: 'jfrq-live " + pid
                            + " status' lists it and 'jfrq-live " + pid + " stop --recording ID' closes it\n");
                    err.flush();
                } else if (pending) {
                    err.print("jfrq-live: JVM " + pid + " did not answer in " + Durations.format(timeout)
                            + "; the snapshot's recording clone " + cloneId + " is still in it: 'jfrq-live " + pid
                            + " stop --recording " + cloneId + "' closes it\n");
                    err.flush();
                }
                if (placed != null) {
                    err.print("jfrq-live: the snapshot " + placed + " was still moving its cursor after "
                            + Durations.format(timeout) + (kept == null ? "" : "; the earlier file is kept at " + kept)
                            + "\n");
                    err.flush();
                }
            }
        }

        Throwable close(final Throwable primary) {
            final Path t;
            synchronized (this) {
                closed = true;
                t = temporary;
                temporary = null;
            }
            Throwable failure = primary;
            if (t != null) {
                try {
                    // After a successful snapshot it has been moved already, and this does nothing.
                    Files.deleteIfExists(t);
                } catch (final IOException | RuntimeException | Error e) {
                    failure = Closing.chain(failure, e);
                }
            }
            return release(failure);
        }

        /**
         * Closes the stream and the clone, each at most once, and keeps the partial file: what a
         * snapshot does before it moves the file into place, and what {@link #close} finishes with.
         */
        Throwable release(final Throwable primary) {
            final long s;
            final long c;
            synchronized (this) {
                s = stream;
                stream = -1;
                c = clone;
                clone = -1;
            }
            Throwable failure = primary;
            if (s >= 0) {
                try {
                    fr.closeStream(s);
                } catch (final IOException | RuntimeException | Error e) {
                    failure = Closing.chain(failure, e);
                }
            }
            if (c >= 0) {
                try {
                    fr.closeRecording(c);
                } catch (final IOException | RuntimeException | Error e) {
                    failure = Closing.chain(failure, e);
                } finally {
                    synchronized (this) {
                        pending = false;
                        notifyAll();
                    }
                }
            }
            return failure;
        }

    }
}
