// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.jfr;

import java.time.Instant;

import org.junit.jupiter.api.Test;

import dev.jfrq.core.model.Interval;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Bound spellings and arithmetic that can otherwise move an answer to the wrong part of the recording.
class WindowBoundsTest {

    private static final long START_NANOS = Events.nanos(Instant.parse("2026-09-22T15:15:00Z"));
    private static final Interval FILE = Interval.ofDuration(START_NANOS, 1_000_000_000L);

    /// Unitless signed zero names the file edge, with the sign selecting which edge.
    @Test
    void signedZerosCanSelectBothFileEdges() {
        assertEquals(FILE, new Window(Window.bound("+0"), Window.bound("-0")).resolve(FILE, "recording.jfr"));
    }

    /// An offset beyond the timestamp range stays after the recording instead of wrapping before its start.
    @Test
    void aLargePositiveOffsetCannotWrapIntoTheRecording() {
        final Window.Bound far = Window.bound("+8000000000s");
        assertThrows(Window.Outside.class, () -> new Window(far, null).resolve(FILE, "recording.jfr"));
        assertEquals(FILE, new Window(null, far).resolve(FILE, "recording.jfr"));
    }

    /// A pair of valid absolute times in order is eligible for a live snapshot.
    @Test
    void increasingAbsoluteBoundsDoNotFailPreflight() {
        final Window window = new Window(Window.bound("2026-09-22T15:15:00Z"),
                Window.bound("2026-09-22T15:15:01Z"));
        assertFalse(window.missesEveryFile());
    }

    /// Equal absolute bounds inside the representable range can select no time in any recording.
    @Test
    void equalAbsoluteBoundsFailPreflight() {
        final Window.Bound at = Window.bound("2026-09-22T15:15:00Z");
        assertTrue(new Window(at, at).missesEveryFile());
    }
}
