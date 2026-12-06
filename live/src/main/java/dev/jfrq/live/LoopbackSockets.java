// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.live;

import java.io.IOException;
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

    @Override
    public Socket createSocket(final String host, final int port) throws IOException {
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
