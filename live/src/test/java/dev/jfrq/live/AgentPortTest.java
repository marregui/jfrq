// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.live;

import java.io.IOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// jfrq-live against the test JVM while a socket of the test's own holds the loopback address on its management
/// agent's port, as another process can on macOS. jfrq-live runs in a child JVM: one in this JVM would reuse the RMI
/// connection an earlier attach left open to the agent, and never dial the held port.
class AgentPortTest {

    private static final String PID = Long.toString(ProcessHandle.current().pid());
    /// A child JVM's start and one attach take a few seconds; this only bounds a hung one.
    private static final long CHILD_TIMEOUT_SECONDS = 60;

    @TempDir
    Path dir;

    /// Held: the attach fails with exit 1 and a message naming the port. Released: the next attach succeeds. On an
    /// OS that refuses the bind (Linux, Windows) no process can take the port, and the check says none did.
    @Test
    void aPortHeldOnLoopbackIsNamedAndTheAttachAfterItsReleaseSucceeds() throws Exception {
        final int port;
        try (final Jvm _ = Jvm.attach(PID)) {
            // The dial of an attach that succeeded went to the agent.
            port = LoopbackSockets.lastPort();
        }
        assertTrue(port > 0, "port " + port);
        final Thread squatter;
        try (final ServerSocket squat = new ServerSocket()) {
            squat.setReuseAddress(true);
            try {
                squat.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));
            } catch (final BindException _) {
                // No process can take the port here, so the check must not claim one did.
                assertFalse(LoopbackSockets.heldByAnother(port));
                System.out.println("AgentPortTest: " + System.getProperty("os.name")
                        + " refuses a loopback bind over the agent's wildcard listener on port " + port);
                return;
            }
            // Every connection is accepted and closed at once, so the dialler's handshake fails instead of waiting;
            // the thread ends when the socket closes.
            squatter = Thread.ofVirtual().name("agent-port-test squatter").start(() -> {
                while (true) {
                    try (final Socket _ = squat.accept()) {
                        // Closed unanswered.
                    } catch (final IOException _) {
                        return;
                    }
                }
            });
            assertTrue(LoopbackSockets.heldByAnother(port));
            System.out.println("AgentPortTest: " + System.getProperty("os.name") + " lets the test hold loopback port "
                    + port + " beside the agent's wildcard listener");
            final LiveTest.Run held = live("held");
            assertEquals(1, held.status(), held.err());
            // A line of its own: a slow attach may print its notice first.
            assertTrue(held.err().lines().anyMatch(("jfrq-live: cannot connect to JVM " + PID + "'s management"
                    + " agent: another process answers on its loopback port [port=" + port + "]")::equals),
                    held.err());
        }
        assertTrue(squatter.join(Duration.ofSeconds(CHILD_TIMEOUT_SECONDS)), "the squatter ended");
        assertFalse(LoopbackSockets.heldByAnother(port));
        final LiveTest.Run released = live("released");
        assertEquals(0, released.status(), released.err());
        assertTrue(released.out().contains("JVM        " + PID), released.out());
    }

    /// Runs `jfrq-live <this pid> status` in a child JVM on this test's class path, its output in files named
    /// `name`.
    private LiveTest.Run live(final String name) throws IOException, InterruptedException {
        final Path out = dir.resolve(name + ".out");
        final Path err = dir.resolve(name + ".err");
        final Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), Live.class.getName(), PID, "status", "--state",
                dir.toString()).redirectOutput(out.toFile()).redirectError(err.toFile()).start();
        if (!p.waitFor(CHILD_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new AssertionError("jfrq-live did not finish in " + CHILD_TIMEOUT_SECONDS + " s");
        }
        return new LiveTest.Run(p.exitValue(), Files.readString(out, StandardCharsets.UTF_8),
                Files.readString(err, StandardCharsets.UTF_8));
    }
}
