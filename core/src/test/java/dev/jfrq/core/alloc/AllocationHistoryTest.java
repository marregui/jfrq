// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.alloc;

import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import dev.jfrq.core.model.ThreadRef;
import dev.jfrq.core.util.Glob;

import static org.junit.jupiter.api.Assertions.assertEquals;

/// Bounded retention of possible carrier history must preserve the allocation estimate.
class AllocationHistoryTest {

    /// Once the 256 candidates are full, a later oversized weight must still be found and removed.
    @Test
    void aLateCarrierWeightDisplacesAnOrdinaryCandidate() {
        final ThreadRef carrier = new ThreadRef(1, "carrier");
        final ThreadRef virtual = new ThreadRef(2, "virtual", true);
        final AllocationCollector collector = new AllocationCollector(Glob.any(), Optional.empty());
        final long second = AllocationTest.S;
        collector.counter(carrier, second, 10_000);
        collector.counter(carrier, 9 * second, 10_512);
        collector.sample(virtual, 2 * second, 1, "[B", AllocationTest.SITE_A);
        for (int weight = 1; weight <= 256; weight++) {
            collector.sample(virtual, 3 * second + weight, weight, "[B", AllocationTest.SITE_A);
        }
        collector.sample(virtual, 4 * second, 900_000_000L, "[J", AllocationTest.SITE_B);
        collector.sample(virtual, 5 * second, 1, "[B", AllocationTest.SITE_A);
        collector.finish(AllocationTest.info("carrier.jfr", 10));

        final AllocationReport report = collector.report();
        assertEquals(new AllocationReport.Dropped(1, 900_000_000L), report.carrierHistory());
        assertEquals(257, report.samples());
        assertEquals(32_897, report.totalBytes());
        assertEquals(Map.of("[B", 32_897L), report.byClass());
        assertEquals(Map.of(AllocationTest.SITE_A, 32_897L), report.bySite());
    }

    /// Equal readings extend the comparison interval at both ends, even when delivered out of order.
    @Test
    void equalReadingsKeepTheEarliestAndLatestCounterTimes() {
        final ThreadRef thread = new ThreadRef(1, "worker");
        final AllocationCollector collector = new AllocationCollector(Glob.any(), Optional.empty());
        final long second = AllocationTest.S;
        collector.counter(thread, 3 * second, 1000);
        collector.counter(thread, 7 * second, 1500);
        collector.counter(thread, second, 1000);
        collector.counter(thread, 9 * second, 1500);
        collector.sample(thread, 0, 1000, "[B", AllocationTest.SITE_A);
        collector.sample(thread, second, 80, "[B", AllocationTest.SITE_A);
        collector.sample(thread, 5 * second, 120, "[B", AllocationTest.SITE_A);
        collector.sample(thread, 9 * second, 300, "[B", AllocationTest.SITE_A);
        collector.sample(thread, 9 * second + 1, 200, "[B", AllocationTest.SITE_A);
        collector.finish(AllocationTest.info("counters.jfr", 10));

        final AllocationReport report = collector.report();
        assertEquals(700, report.totalBytes());
        assertEquals(500, report.countedBytes());
        assertEquals(500, report.estimatedOnCountedThreads());
    }
}
