// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.jfr;

/// What every report prints where an event leaves a field empty, so that a filter matches it in any of them.
public final class Absent {

    /// What a park without a `parkedClass` waits on.
    public static final String NO_BLOCKER = "(no blocker object)";

    /// Where an event without a stack is attributed.
    public static final String NO_STACK = "(no stack)";

    /// Whom an event without a thread is attributed to.
    public static final String NO_THREAD = "(no thread)";

    private Absent() {
    }
}
