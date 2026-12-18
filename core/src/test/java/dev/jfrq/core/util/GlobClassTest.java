// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Selectors for thread or class names with brackets and escapes.
class GlobClassTest {

    /// A leading closing bracket is a member even after the negation marker.
    @Test
    void aLeadingClosingBracketCanBeExcluded() {
        final Glob glob = Glob.of("worker-[!]]");
        assertTrue(glob.test("worker-q"));
        assertFalse(glob.test("worker-]"));
        assertFalse(glob.test("worker-qq"));
    }

    /// A backslash can escape the upper endpoint of a character range.
    @Test
    void anEscapedRangeEndpointStillClosesTheRange() {
        final Glob glob = Glob.of("pool-[a-\\c]");
        assertTrue(glob.test("pool-a"));
        assertTrue(glob.test("pool-b"));
        assertTrue(glob.test("pool-c"));
        assertFalse(glob.test("pool-d"));
        assertFalse(glob.test("pool-\\"));
    }

    /// The class parser consumes the escape before looking for a range.
    @Test
    void anEscapedLowerEndpointStillOpensTheRange() {
        final Glob glob = Glob.of("pool-[\\a-c]");
        assertTrue(glob.test("pool-b"));
        assertFalse(glob.test("pool-\\"));
        assertFalse(glob.test("pool-d"));
    }
}
