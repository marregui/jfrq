// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.model;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import jdk.jfr.consumer.RecordedThread;

/**
 * A thread as JFR identifies it: the Java thread id plus the name JFR recorded for it, in one JVM run.
 * Two events attributed to the same thread compare equal.
 *
 * @param id      the Java thread id, or the OS thread id for threads without a Java identity
 * @param name    the Java thread name, falling back to the OS name, then {@code thread#<id>}
 * @param isVirtual whether it is a virtual thread; an allocation sample on one is weighted by
 *                what its carrier allocated, not by what it did ({@code AllocationCollector})
 * @param run     the JVM run the thread lived in ({@link Interner#run}), 0 in a file of one run: two
 *                JVMs joined in one file ({@code cat a.jfr b.jfr}) each have a thread with id 1 named
 *                {@code main}, and those are two threads
 */
public record ThreadRef(long id, String name, boolean isVirtual, int run) {

    /**
     * Name, then id, then platform before virtual, then run: a total order consistent with {@code equals}.
     * Threads printed in it come out the same on every run over the same file.
     */
    public static final Comparator<ThreadRef> ORDER = Comparator.comparing(ThreadRef::name)
            .thenComparingLong(ThreadRef::id)
            .thenComparing(ThreadRef::isVirtual)
            .thenComparingInt(ThreadRef::run);

    /** A platform thread of a file's first run. */
    public ThreadRef(final long id, final String name) {
        this(id, name, false, 0);
    }

    /** A thread of a file's first run. */
    public ThreadRef(final long id, final String name, final boolean isVirtual) {
        this(id, name, isVirtual, 0);
    }

    /**
     * An unmodifiable copy of {@code threads} that iterates in {@link #ORDER} and is hashed, so
     * {@code contains} stays one probe. {@code Set.copyOf} iterates in an order salted per JVM.
     */
    public static Set<ThreadRef> ordered(final Collection<ThreadRef> threads) {
        final List<ThreadRef> sorted = new ArrayList<>(threads);
        sorted.sort(ORDER);
        return Collections.unmodifiableSet(new LinkedHashSet<>(sorted));
    }

    /** The thread {@code t} denotes in JVM run {@code run}, or {@code null}. */
    public static ThreadRef of(final RecordedThread t, final int run) {
        if (t == null) {
            return null;
        }
        final long id = t.getJavaThreadId() > 0 ? t.getJavaThreadId() : t.getOSThreadId();
        String name = t.getJavaName();
        if (name == null || name.isEmpty()) {
            name = t.getOSName();
        }
        if (name == null || name.isEmpty()) {
            name = "thread#" + id;
        }
        return new ThreadRef(id, name, t.isVirtual(), run);
    }

    @Override
    @SuppressWarnings("NullableProblems") // Record.toString() carries an external @NotNull; this never returns null
    public String toString() {
        return name;
    }
}
