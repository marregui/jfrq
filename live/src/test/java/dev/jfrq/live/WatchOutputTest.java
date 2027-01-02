// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.live;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.jfrq.cli.Args;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// A watch reports incomplete output through its CLI status.
class WatchOutputTest {

    @TempDir
    Path dir;

    /// An unwritable summary fails the otherwise successful watch and leaves its existing snapshot and samples.
    @Test
    void aDirectoryInPlaceOfTheSummaryFailsTheWatch() throws Exception {
        final String pid = Long.toString(ProcessHandle.current().pid());
        final String recording = "watch-output-" + System.nanoTime();
        final Path state = dir.resolve("state");
        final Path output = dir.resolve("watch");
        final Args args = Args.parse(new String[] {"--recording", recording, "--out", output.toString(),
            "--state", state.toString(), "--every", "1s", "--for", "1s"},
                Set.of("recording", "out", "state", "every", "for"), Set.of());
        final Watch.Plan plan = Live.plan(pid, args, List.of());
        // The output directory was empty at preflight. A path conflict now prevents only the summary write.
        final Path summary = Files.createDirectories(output.resolve("summary.txt"));
        final LiveTest.Run start = LiveTest.run(pid, "start", "--name", recording);
        assertEquals(0, start.status(), start.err());
        try {
            final ByteArrayOutputStream outputBytes = new ByteArrayOutputStream();
            final ByteArrayOutputStream errorBytes = new ByteArrayOutputStream();
            try (final PrintStream out = new PrintStream(outputBytes, true, StandardCharsets.UTF_8);
                 final PrintStream err = new PrintStream(errorBytes, true, StandardCharsets.UTF_8)) {
                final int status = new Watch(plan, out, err).run();
                final String errors = errorBytes.toString(StandardCharsets.UTF_8);
                assertEquals(1, status, outputBytes.toString(StandardCharsets.UTF_8) + errors);
                assertTrue(errors.contains("the summary could not be written"), errors);
            }
            assertTrue(Files.isDirectory(summary));
            assertTrue(Files.size(output.resolve("samples.tsv")) > 0);
            try (final Stream<Path> files = Files.list(output)) {
                final List<Path> snapshots = files.filter(path -> path.toString().endsWith(".jfr")).toList();
                assertEquals(1, snapshots.size());
                assertTrue(Files.size(snapshots.getFirst()) > 0);
            }
        } finally {
            final LiveTest.Run stop = LiveTest.run(pid, "stop", "--recording", recording);
            assertEquals(0, stop.status(), stop.err());
        }
    }
}
