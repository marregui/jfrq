// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.live;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Of a call's commit and its caller's abandon, whichever comes first wins and the other is refused: in either order,
/// and when the two race.
class JvmGateTest {

    /// Rounds of the race, each started from one barrier: enough for both orders to occur on a multi-core machine.
    private static final int ROUNDS = 1_000;

    /// A commit refuses the abandon after it, and stays committed.
    @Test
    void aCommitRefusesTheAbandonAfterIt() {
        final Jvm.Gate gate = new Jvm.Gate();
        assertTrue(gate.commit());
        assertFalse(gate.abandon());
        assertTrue(gate.commit());
    }

    /// An abandon refuses the commit after it, and stays abandoned.
    @Test
    void anAbandonRefusesTheCommitAfterIt() {
        final Jvm.Gate gate = new Jvm.Gate();
        assertTrue(gate.abandon());
        assertFalse(gate.commit());
        assertTrue(gate.abandon());
    }

    /// A commit and an abandon from two threads released together: exactly one of them wins, every round.
    @Test
    void aCommitAndAnAbandonRacingHaveOneWinner() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            final Jvm.Gate gate = new Jvm.Gate();
            final CyclicBarrier start = new CyclicBarrier(2);
            final CountDownLatch done = new CountDownLatch(2);
            final AtomicBoolean committed = new AtomicBoolean();
            final AtomicBoolean abandoned = new AtomicBoolean();
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            race("test gate commit", () -> committed.set(gate.commit()), start, done, failure);
            race("test gate abandon", () -> abandoned.set(gate.abandon()), start, done, failure);
            assertTrue(done.await(1, TimeUnit.MINUTES), "round " + round);
            assertNull(failure.get(), "round " + round);
            assertNotEquals(committed.get(), abandoned.get(), "round " + round);
        }
    }

    /// Runs `side` on a named virtual thread once `start` lets both sides go, then counts down `done`; what it throws
    /// goes to `failure`.
    private static void race(final String name, final Runnable side, final CyclicBarrier start,
            final CountDownLatch done, final AtomicReference<Throwable> failure) {
        Thread.ofVirtual().name(name).start(() -> {
            try {
                start.await(1, TimeUnit.MINUTES);
                side.run();
            } catch (final Exception e) {
                failure.compareAndSet(null, e);
            } finally {
                done.countDown();
            }
        });
    }
}
