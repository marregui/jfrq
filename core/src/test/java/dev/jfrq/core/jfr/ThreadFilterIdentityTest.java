// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.jfr;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import dev.jfrq.core.model.ThreadRef;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Exercises the cache when IDs and names are reused across distinct thread identities.
class ThreadFilterIdentityTest {

    /// A thread id reused under another name, or by a virtual thread, is judged again; a known identity is not.
    @Test
    void twoLifetimesWithTheSameIdKeepTheirOwnVerdicts() {
        final AtomicInteger decisions = new AtomicInteger();
        final ThreadFilter filter = new ThreadFilter(name -> {
            decisions.incrementAndGet();
            return name.equals("selected");
        });
        assertTrue(filter.passes(new ThreadRef(7, "selected")));
        assertFalse(filter.passes(new ThreadRef(7, "excluded")));
        assertTrue(filter.passes(new ThreadRef(8, "selected")));
        assertTrue(filter.passes(new ThreadRef(8, "selected", true)));
        assertTrue(filter.passes(new ThreadRef(7, "selected")));
        assertFalse(filter.passes(new ThreadRef(7, "excluded")));
        assertEquals(4, decisions.get());
    }
}
