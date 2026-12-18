// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.jfr;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import dev.jfrq.core.model.Interval;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/// What a whole read counts outside the span its headers state, and the note that says so.
class OutsideSpanTest {

    private static final long MS = 1_000_000L;

    private static OutsideSpan.Counter counter() {
        return new OutsideSpan.Counter(new RecordingInfo(Path.of("a.jfr"), new Interval(100 * MS, 200 * MS), 1,
                Map.of(), Map.of(), Set.of(), List.of()));
    }

    /// An event wholly before the start counts all its time before it, one past the end its time after it, one
    /// across both edges each part, and one inside nothing.
    @Test
    void countsTheTimeAtEachEdge() {
        final OutsideSpan.Counter c = counter();
        c.add(new Interval(90 * MS, 97 * MS));
        c.add(new Interval(150 * MS, 160 * MS));
        c.add(new Interval(190 * MS, 300 * MS));
        c.add(new Interval(250 * MS, 260 * MS));
        c.add(new Interval(99 * MS, 201 * MS));
        assertEquals(new OutsideSpan(2, 8 * MS, 3, 111 * MS), c.done());
    }

    /// Nothing outside is `NONE`, with no note; so is an event that only touches an edge.
    @Test
    void nothingOutsideIsNone() {
        final OutsideSpan.Counter c = counter();
        c.add(new Interval(100 * MS, 200 * MS));
        c.add(new Interval(50 * MS, 50 * MS));
        assertSame(OutsideSpan.NONE, c.done());
        assertEquals("", OutsideSpan.NONE.note("wait"));
    }

    /// The note names the edge or edges, with the count and the time at each.
    @Test
    void theNoteNamesEachEdge() {
        assertEquals("2 waits run 239 ms past the end the file states; that time is counted",
                new OutsideSpan(0, 0, 2, 239 * MS).note("wait"));
        assertEquals("1 operation lies 3.00 ms before the start the file states; that time is counted",
                new OutsideSpan(1, 3 * MS, 0, 0).note("operation"));
        assertEquals("2 stalls lie 4.00 ms before the start and 1 stall runs 1.50 s past the end the file states;"
                + " that time is counted", new OutsideSpan(2, 4 * MS, 1, 1_500 * MS).note("stall"));
    }
}
