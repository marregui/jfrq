// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.alloc;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import dev.jfrq.core.alloc.AllocationReport.SiteRow;
import dev.jfrq.core.model.SiteKey;
import dev.jfrq.core.model.Stack;
import dev.jfrq.core.util.TestOnly;

/// How allocation changed between two recordings, in bytes per second, as they need not be equally long (R28).
/// `CONTRACT.md` beside this file specifies it; `R28` is its rule R28.
public record AllocationDiff(AllocationReport baseline, AllocationReport current) {

    public List<String> warnings() {
        if (!baseline.hasDroppedVirtual() && !current.hasDroppedVirtual()) {
            return List.of();
        }
        return List.of(AllocationReport.virtualWarning(
                "baseline " + baseline.virtualCounts() + "; current " + current.virtualCounts()));
    }

    public Delta<String> total() {
        return new Delta<>("total", baseline.rate(), current.rate());
    }

    public List<Delta<String>> threads(final int top) {
        return compare(baseline.byThread(), current.byThread(), top);
    }

    public List<Delta<String>> classes(final int top) {
        return compare(baseline.byClass(), current.byClass(), top);
    }

    @TestOnly
    public List<Delta<Stack>> sitesByStack(final int top) {
        return compare(baseline.bySite(), current.bySite(), top);
    }

    /// Matched by name, as a line that moved gives the same site another stack (R29).
    public List<Delta<Site>> sites(final SiteKey key, final int top) {
        final Map<String, SiteRow> before = baseline.fold(key);
        final Map<String, SiteRow> after = current.fold(key);
        return compare(bytesOf(before), bytesOf(after), top).stream()
                .map(d -> new Delta<>(site(d.key(), before.get(d.key()), after.get(d.key())), d.beforeRate(),
                        d.afterRate()))
                .toList();
    }

    <K> List<Delta<K>> compare(final Map<K, Long> before, final Map<K, Long> after, final int top) {
        final Comparator<Delta<K>> byChange = Comparator.comparingDouble(d -> Math.abs(d.delta()));
        return Stream.concat(before.keySet().stream(), after.keySet().stream())
                .distinct()
                .map(key -> new Delta<>(key, baseline.rate(before.getOrDefault(key, 0L)),
                        current.rate(after.getOrDefault(key, 0L))))
                .sorted(byChange.reversed().thenComparing(d -> d.key().toString()))
                .limit(top)
                .toList();
    }

    private static Map<String, Long> bytesOf(final Map<String, SiteRow> rows) {
        final Map<String, Long> bytes = HashMap.newHashMap(rows.size());
        rows.forEach((label, row) -> bytes.put(label, row.bytes()));
        return bytes;
    }

    /// Either side is `null` where it lacks the site, never both.
    private static Site site(final String label, final SiteRow before, final SiteRow after) {
        return new Site(label, (after == null ? before : after).stack(), before == null ? 0 : before.samples(),
                after == null ? 0 : after.samples());
    }

    /// One key's bytes per second on both sides.
    public record Delta<K>(K key, double beforeRate, double afterRate) {

        public double delta() {
            return afterRate - beforeRate;
        }

        /// Infinite for a key the baseline lacks (R31).
        public double ratio() {
            if (beforeRate == 0) {
                return afterRate == 0 ? 0 : Double.POSITIVE_INFINITY;
            }
            return delta() / beforeRate;
        }
    }

    public record Site(String label, Stack stack, long beforeSamples, long afterSamples) {
    }
}
