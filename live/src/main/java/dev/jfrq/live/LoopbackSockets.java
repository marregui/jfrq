// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.live;

import java.io.IOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.rmi.server.RMISocketFactory;

/**
 * Makes every RMI connection this process opens go to the loopback address, whatever host the
 * remote stub names.
 *
 * <p>The local management agent that {@code startLocalManagementAgent} starts in the target
 * exports its stub with the host the target resolved at that moment ({@code
 * java.rmi.server.hostname}, else {@code InetAddress.getLocalHost()}: the LAN address), and the
 * stub never changes for the target's life. After a network change that address is gone, and an
 * RMI client that dials it can never reach the target again, although the target is alive and
 * its attach socket still answers. The agent's server socket listens on every interface and
 * accepts loopback peers ({@code LocalRMIServerSocketFactory}), and it sets no client socket
 * factory, so the RMI runtime dials through {@link RMISocketFactory#getSocketFactory()}.
 * jfrq-live only ever connects to JVMs on this host, so dialling loopback is always right.
 */
final class LoopbackSockets extends RMISocketFactory {

    /**
     * A loopback connect is answered or refused at once; this bounds only an accept queue a
     * frozen target no longer drains. Half the 10 s a sample has, so a connect that hangs is
     * reported as one before the sample's own deadline fires.
     */
    private static final int CONNECT_TIMEOUT_MILLIS = 5_000;

    /**
     * The port of the last connection this factory dialled, -1 before the first. Written by
     * whichever thread RMI dials on, read by {@link Jvm#attach(String)} after a failed connect;
     * every dial of one jfrq-live process goes to the one agent it attached to, so the last
     * port is that agent's whichever thread wrote it.
     */
    private static volatile int lastPort = -1;

    private final RMISocketFactory fallback = RMISocketFactory.getDefaultSocketFactory();

    private LoopbackSockets() {
    }

    /**
     * Installs the factory for this process, once; a factory someone else installed is left in
     * place, since RMI allows only one.
     */
    static synchronized void install() throws IOException {
        if (RMISocketFactory.getSocketFactory() == null) {
            RMISocketFactory.setSocketFactory(new LoopbackSockets());
        }
    }

    /** The port of the last connection dialled through this factory, -1 when none was. */
    static int lastPort() {
        return lastPort;
    }

    /**
     * True when a socket bound to exactly the loopback address and {@code port} is held by
     * someone other than a wildcard listener on that port, the management agent's kind: a dial
     * to loopback then reaches that socket, not the agent.
     *
     * <p>The answer comes from a bind of that address with {@code SO_REUSEADDR}, closed at
     * once, and means something only where the OS lets such a bind share a port with a
     * wildcard listener, as macOS does; there another holder of the exact address is the one
     * thing that makes it fail. Linux refuses the bind because of the agent's own listener,
     * and Windows because Java binds exclusively there, so on those a failed bind proves
     * nothing, and neither lets another process take the address in the first place. Which
     * kind of OS this is, is not guessed from its name: the same bind is first tried over a
     * wildcard listener of this process's own, on a port nobody else holds, and only where
     * that succeeds is the bind on {@code port} asked. False when either bind fails in any
     * other way, since then nothing is proven.
     */
    static boolean heldByAnother(final int port) {
        try (final ServerSocket wildcard = new ServerSocket(0)) {
            if (!bindsLoopback(wildcard.getLocalPort())) {
                return false;
            }
            return !bindsLoopback(port);
        } catch (final IOException e) {
            return false;
        }
    }

    /** Whether the loopback address and {@code port} can be bound now; the socket is closed at once. */
    private static boolean bindsLoopback(final int port) throws IOException {
        try (final ServerSocket probe = new ServerSocket()) {
            probe.setReuseAddress(true);
            probe.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));
            return true;
        } catch (final BindException e) {
            return false;
        }
    }

    @Override
    public Socket createSocket(final String host, final int port) throws IOException {
        lastPort = port;
        final Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), CONNECT_TIMEOUT_MILLIS);
        } catch (final IOException | RuntimeException e) {
            Closing.after(e, socket::close);
            throw new IOException("cannot connect to the JVM's management agent on loopback port " + port
                    + " (its stub names " + host + "): " + e.getMessage(), e);
        }
        return socket;
    }

    @Override
    public ServerSocket createServerSocket(final int port) throws IOException {
        return fallback.createServerSocket(port);
    }
}
