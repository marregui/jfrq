// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.model;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/// Checks line distinctions without losing the configured site-selection rule.
class SiteKeyLinesTest {

    /// `--lines` splits one app method by line, keeps a frame with no line under its plain name, and names the
    /// frame below with its line too.
    @Test
    void twoAppLinesSplitWhileFramesWithNoLineKeepTheirName() {
        final SiteKey method = SiteKey.inPackages(List.of("com.app"));
        final SiteKey line = method.withLines();
        final Stack first = stack(31);
        final Stack second = stack(48);
        final Stack unknown = stack(-1);

        assertEquals("com.app.Handler.read", method.of(first));
        assertEquals(method.of(first), method.of(second));
        assertEquals("com.app.Handler.read:31", line.of(first));
        assertEquals("com.app.Handler.read:48", line.of(second));
        assertEquals("com.app.Handler.read", line.of(unknown));
        assertEquals("org.lib.Codec.read:17", line.below(first, line.frameIndex(first)));
    }

    private static Stack stack(final int line) {
        return new Stack(List.of(new Frame("org.lib.Codec", "read", 17, "JIT compiled"),
                new Frame("com.app.Handler", "read", line, "JIT compiled")), false);
    }
}
