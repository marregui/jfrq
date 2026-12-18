// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.locks;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import jdk.jfr.Event;
import jdk.jfr.Name;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.jfrq.core.jfr.EventKinds;
import dev.jfrq.core.jfr.Events;
import dev.jfrq.core.jfr.RecordingInfo;
import dev.jfrq.core.model.Interval;
import dev.jfrq.core.stalls.IdleMatcher;

import static org.junit.jupiter.api.Assertions.assertEquals;

/// The lock cache can encounter a reused object address within a single recording.
class ContentionCollectorKeysTest {

    private static final long ADDRESS = 42;

    @TempDir
    static Path directory;

    private static Path file;
    private static List<RecordedEvent> events;

    @BeforeAll
    static void record() throws IOException {
        file = directory.resolve("locks.jfr");
        try (Recording recording = new Recording()) {
            recording.enable(LockEvent.class).withoutStackTrace();
            recording.start();
            emit(String.class);
            emit(Integer.class);
            recording.stop();
            recording.dump(file);
        }
        events = RecordingFile.readAllEvents(file);
        assertEquals(2, events.size());
    }

    /// One address reused by another class yields a separate row for each class.
    @Test
    void theSameAddressCanBelongToDifferentClasses() {
        final List<ContentionReport.LockStats> rows = read(events.getLast(), EventKinds.JAVA_MONITOR_ENTER);
        assertEquals(Set.of(
                new Wait.LockKey(String.class.getName(), ADDRESS, Wait.Kind.MONITOR_ENTER),
                new Wait.LockKey(Integer.class.getName(), ADDRESS, Wait.Kind.MONITOR_ENTER)),
                Set.copyOf(rows.stream().map(ContentionReport.LockStats::lock).toList()));
        assertEquals(List.of(1, 1), rows.stream().map(ContentionReport.LockStats::count).toList());
    }

    /// A park and a monitor enter at the same address and class are distinct kinds of waits.
    @Test
    void theSameAddressCanCarryAWaitOfAnotherKind() {
        final List<ContentionReport.LockStats> rows = read(events.getFirst(), EventKinds.THREAD_PARK);
        assertEquals(Set.of(
                new Wait.LockKey(String.class.getName(), ADDRESS, Wait.Kind.MONITOR_ENTER),
                new Wait.LockKey(String.class.getName(), ADDRESS, Wait.Kind.PARK)),
                Set.copyOf(rows.stream().map(ContentionReport.LockStats::lock).toList()));
        assertEquals(List.of(1, 1), rows.stream().map(ContentionReport.LockStats::count).toList());
    }

    private static List<ContentionReport.LockStats> read(final RecordedEvent second, final int kind) {
        final ContentionCollector collector = new ContentionCollector(0, _ -> true, IdleMatcher.none());
        final RecordedEvent first = events.getFirst();
        collector.accept(first, EventKinds.JAVA_MONITOR_ENTER);
        collector.accept(second, kind);
        collector.finish(new RecordingInfo(file, new Interval(Events.startNanos(first), Events.endNanos(second)), 1,
                Map.of(), Map.of(), Set.of(), List.of()));
        return collector.report().locks(10);
    }

    private static void emit(final Class<?> type) {
        final LockEvent event = new LockEvent();
        event.address = ADDRESS;
        event.monitorClass = type;
        event.parkedClass = type;
        event.begin();
        final long startNanos = System.nanoTime();
        // Keep the synthetic wait measurable even with a coarse JFR clock.
        while (System.nanoTime() - startNanos < 1_000_000L) {
            Thread.onSpinWait();
        }
        event.end();
        event.commit();
    }

    @Name("jfrq.test.LockKey")
    static final class LockEvent extends Event {
        long address;
        Class<?> monitorClass;
        Class<?> parkedClass;
    }
}
