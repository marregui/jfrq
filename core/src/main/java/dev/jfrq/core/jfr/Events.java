// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.jfr;

import java.time.Duration;
import java.time.Instant;
import jdk.jfr.consumer.RecordedClass;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedStackTrace;
import jdk.jfr.consumer.RecordedThread;

import dev.jfrq.core.model.Interner;
import dev.jfrq.core.model.Interval;
import dev.jfrq.core.model.Stack;
import dev.jfrq.core.model.ThreadRef;

/// Reads the fields of an event, and answers with a fallback where its type lacks one (R43). No method keeps the
/// event.
///
/// The JDK's `getThread`, `getClass`, `getString` and `getStackTrace` look a field up twice, `getValue` once: they are
/// called only for a value that is `null` or of an unexpected type, which keeps their result and their exceptions (P3).
public final class Events {

    private Events() {
    }

    public static long nanos(final Instant instant) {
        return instant.getEpochSecond() * 1_000_000_000L + instant.getNano();
    }

    public static long startNanos(@Transient final RecordedEvent e) {
        return nanos(e.getStartTime());
    }

    public static long endNanos(@Transient final RecordedEvent e) {
        return nanos(e.getEndTime());
    }

    public static Interval interval(@Transient final RecordedEvent e) {
        final long start = startNanos(e);
        final long end = endNanos(e);
        return new Interval(start, Math.max(start, end));
    }

    /// A thread-valued field, or `null`. The event's own thread is [Interner#thread(RecordedEvent)].
    public static ThreadRef thread(@Transient final RecordedEvent e, final int field, final Interner interner) {
        if (!has(e, field, interner)) {
            return null;
        }
        final String name = Fields.nameOf(field);
        final Object v = e.getValue(name);
        return interner.thread(v instanceof RecordedThread t ? t : e.getThread(name));
    }

    /// The event's stack, or the empty one.
    public static Stack stack(@Transient final RecordedEvent e, final Interner interner) {
        if (!has(e, Fields.STACK_TRACE, interner)) {
            return interner.stack(null);
        }
        final Object v = e.getValue(Fields.nameOf(Fields.STACK_TRACE));
        return interner.stack(v instanceof RecordedStackTrace t ? t : e.getStackTrace());
    }

    /// Whether a `jdk.ThreadStart` is native code that attaches its thread (R44). An older JDK's event has no
    /// `parentThread` and cannot tell.
    public static boolean isAttach(@Transient final RecordedEvent e, final ThreadRef parent, final Stack stack,
                                   final Interner interner) {
        return has(e, Fields.PARENT_THREAD, interner) && parent == null && stack.isEmpty();
    }

    /// The JVM name of a class-valued field (`[B`, `java.lang.Object`), or `null`.
    public static String className(@Transient final RecordedEvent e, final int field, final Interner interner) {
        if (!has(e, field, interner)) {
            return null;
        }
        final String name = Fields.nameOf(field);
        final Object v = e.getValue(name);
        return interner.className(v instanceof RecordedClass c ? c : e.getClass(name));
    }

    public static long longOr(@Transient final RecordedEvent e, final int field, final long fallback,
            final Interner interner) {
        return has(e, field, interner) ? e.getLong(Fields.nameOf(field)) : fallback;
    }

    /// A timespan in nanoseconds, whatever unit the file keeps it in (R43).
    public static long durationNanosOr(@Transient final RecordedEvent e, final int field, final long fallback,
            final Interner interner) {
        if (!has(e, field, interner)) {
            return fallback;
        }
        final Duration d = e.getDuration(Fields.nameOf(field));
        if (d.getSeconds() == Long.MIN_VALUE) {
            // How the JDK hands out a timespan that was written without a value.
            return fallback;
        }
        if (d.compareTo(LONGEST_NANOS) >= 0) {
            return Long.MAX_VALUE;
        }
        return d.compareTo(LONGEST_NANOS.negated()) <= 0 ? -Long.MAX_VALUE : d.toNanos();
    }

    private static final Duration LONGEST_NANOS = Duration.ofNanos(Long.MAX_VALUE);

    public static double doubleOr(@Transient final RecordedEvent e, final int field, final double fallback,
            final Interner interner) {
        return has(e, field, interner) ? e.getDouble(Fields.nameOf(field)) : fallback;
    }

    public static boolean booleanOr(@Transient final RecordedEvent e, final int field, final boolean fallback,
            final Interner interner) {
        return has(e, field, interner) ? e.getBoolean(Fields.nameOf(field)) : fallback;
    }

    public static String stringOr(@Transient final RecordedEvent e, final int field, final String fallback,
            final Interner interner) {
        if (!has(e, field, interner)) {
            return fallback;
        }
        final String name = Fields.nameOf(field);
        final Object v = e.getValue(name);
        final String s = v instanceof String str ? str : e.getString(name);
        return s == null ? fallback : s;
    }

    /// Whether the event's type has the field, from a mask kept per type (P3).
    private static boolean has(@Transient final RecordedEvent e, final int field, final Interner interner) {
        return (interner.fields(e) & Fields.bit(field)) != 0;
    }
}
