/*
 * SocksBindRelay.java
 * Copyright (C) 2026 Chris Burdess
 *
 * This file is part of gumdrop, a multipurpose Java server.
 * For more information please visit https://www.nongnu.org/gumdrop/
 *
 * gumdrop is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * gumdrop is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with gumdrop.  If not, see <http://www.gnu.org/licenses/>.
 */

package org.bluezoo.gumdrop.socks;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.channels.SocketChannel;
import java.text.MessageFormat;
import java.util.List;
import java.util.ResourceBundle;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.bluezoo.gumdrop.AcceptSelectorLoop;
import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.Gumdrop;

/**
 * Manages a single SOCKS BIND session (RFC 1928 section 4, SOCKS4 CD=2).
 *
 * <p>BIND is a two-reply command: the server binds a listening port
 * and sends the first reply with BND.ADDR:BND.PORT, then waits for
 * an incoming TCP connection. When a connection arrives, the server
 * sends a second reply and begins bidirectional data relay.
 *
 * <p>This class implements {@link AcceptSelectorLoop.RawAcceptHandler}
 * to receive the accepted connection. Since {@code accepted()} runs
 * on the AcceptSelectorLoop thread, all state mutations are bounced
 * to the control connection's SelectorLoop via
 * {@link Endpoint#execute(Runnable)}.
 *
 * <p>The {@code ServerSocketChannel} is single-use: it accepts
 * exactly one connection, then is closed.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see <a href="https://datatracker.ietf.org/doc/html/rfc1928#section-4">
 *      RFC 1928 section 4</a>
 */
class SocksBindRelay implements AcceptSelectorLoop.RawAcceptHandler {

    private static final Logger LOGGER =
            Logger.getLogger(SocksBindRelay.class.getName());
    private static final ResourceBundle L10N =
            ResourceBundle.getBundle("org.bluezoo.gumdrop.socks.L10N");

    /**
     * Callback interface for notifying the protocol handler of
     * BIND events. All methods are called on the control connection's
     * SelectorLoop thread.
     */
    interface Callback {
        void bindAccepted(SocketChannel sc,
                          InetSocketAddress peerAddress);

        void bindFailed(byte replyCode);
    }

    private final SocksTransport transport;
    private final Endpoint controlEndpoint;
    private final org.bluezoo.gumdrop.socks.server.SocksServer server;
    private final long idleTimeoutMs;
    private final InetAddress expectedPeerAddress;
    private final Callback callback;

    private SocksTransport.BindListener listener;
    private boolean closed;
    // when the request named its peer, the addresses of that name
    private List<InetAddress> expectedPeers;

    /**
     * Creates a new BIND relay.
     *
     * @param controlEndpoint the TCP control connection endpoint
     * @param server the SOCKS server
     * @param idleTimeoutMs idle timeout for waiting for the
     *        incoming connection
     * @param expectedPeerAddress expected peer IP from the BIND
     *        request's DST.ADDR, or null if any peer is accepted
     * @param callback the protocol handler callback
     */
    SocksBindRelay(Endpoint controlEndpoint,
                   org.bluezoo.gumdrop.socks.server.SocksServer server,
                   long idleTimeoutMs,
                   InetAddress expectedPeerAddress,
                   Callback callback) {
        this(new SocketSocksTransport(), controlEndpoint, server,
                idleTimeoutMs, expectedPeerAddress, callback);
    }

    /**
     * Creates a BIND relay over the given transport (a test seam: tests
     * pass a mock that binds no socket).
     */
    SocksBindRelay(SocksTransport transport, Endpoint controlEndpoint,
                   org.bluezoo.gumdrop.socks.server.SocksServer server,
                   long idleTimeoutMs,
                   InetAddress expectedPeerAddress,
                   Callback callback) {
        this.transport = transport;
        this.controlEndpoint = controlEndpoint;
        this.server = server;
        this.idleTimeoutMs = idleTimeoutMs;
        this.expectedPeerAddress = expectedPeerAddress;
        this.callback = callback;
    }

    /** Accepts a connection only from one of these addresses. */
    void expectPeers(List<InetAddress> peers) {
        this.expectedPeers = peers;
    }

    /**
     * Binds a listening port and registers with the
     * AcceptSelectorLoop.
     *
     * @return the bound address (BND.ADDR:BND.PORT for Reply 1)
     * @throws IOException if the server socket cannot be bound
     */
    InetSocketAddress start() throws IOException {
        listener = transport.listenBind(
                controlEndpoint.getSelectorLoop().getGumdrop(), this);
        InetSocketAddress boundAddress = listener.address();

        startIdleTimer();

        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(MessageFormat.format(
                    L10N.getString("log.bind_listening"),
                    boundAddress.getPort()));
        }

        return boundAddress;
    }

    /**
     * Called by AcceptSelectorLoop when an incoming connection
     * arrives on the bound port.
     *
     * <p>This method runs on the AcceptSelectorLoop thread.
     * It reconfigures the channel to non-blocking and bounces
     * to the control SelectorLoop for all state mutations.
     */
    @Override
    public void accepted(SocketChannel sc) throws IOException {
        sc.configureBlocking(false);

        final InetSocketAddress peerAddress =
                (InetSocketAddress) sc.getRemoteAddress();
        final SocketChannel accepted = sc;

        controlEndpoint.execute(new Runnable() {
            @Override
            public void run() {
                if (closed) {
                    try {
                        accepted.close();
                    } catch (IOException e) {
                        // ignore
                    }
                    return;
                }

                closeServerChannel();
                cancelIdleTimer();

                // RFC 1928 section 4: validate incoming peer IP
                boolean wrongPeer = expectedPeers != null
                        ? !expectedPeers.contains(peerAddress.getAddress())
                        : expectedPeerAddress != null
                                && !expectedPeerAddress.isAnyLocalAddress()
                                && !peerAddress.getAddress().equals(expectedPeerAddress);
                if (wrongPeer) {
                    if (LOGGER.isLoggable(Level.FINE)) {
                        LOGGER.fine(MessageFormat.format(
                                L10N.getString(
                                        "log.bind_peer_rejected"),
                                peerAddress.getAddress(),
                                expectedPeers != null
                                        ? expectedPeers : expectedPeerAddress));
                    }
                    try {
                        accepted.close();
                    } catch (IOException e) {
                        // ignore
                    }
                    callback.bindFailed(
                            SocksConstants.SOCKS5_REPLY_NOT_ALLOWED);
                    return;
                }

                // Apply destination policy to the connecting peer regardless
                // of whether an expected peer address was specified.
                if (!server.isDestinationAllowed(peerAddress.getAddress())) {
                    if (LOGGER.isLoggable(Level.FINE)) {
                        LOGGER.fine(MessageFormat.format(
                                L10N.getString("log.bind_peer_rejected"),
                                peerAddress.getAddress(),
                                "(blocked by destination policy)"));
                    }
                    try {
                        accepted.close();
                    } catch (IOException e) {
                        // ignore
                    }
                    callback.bindFailed(
                            SocksConstants.SOCKS5_REPLY_NOT_ALLOWED);
                    return;
                }

                if (LOGGER.isLoggable(Level.FINE)) {
                    LOGGER.fine(MessageFormat.format(
                            L10N.getString("log.bind_accepted"),
                            peerAddress.getAddress()
                                    .getHostAddress(),
                            peerAddress.getPort()));
                }

                callback.bindAccepted(accepted, peerAddress);
            }
        });
    }

    /**
     * Closes the server channel and cancels the idle timer.
     * Called when the TCP control connection closes before
     * an incoming connection arrives.
     */
    void close() {
        if (closed) {
            return;
        }
        closed = true;
        cancelIdleTimer();
        closeServerChannel();
        server.releaseRelay();

        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(L10N.getString("log.bind_closed"));
        }
    }

    /**
     * Passes the relay slot on to the relay of the accepted connection,
     * which releases it from now on.
     */
    void handOver() {
        closed = true;
    }

    private void closeServerChannel() {
        if (listener != null) {
            listener.close();
        }
    }

    // The wait for the peer to connect is the connection's idle timeout: the
    // control connection is quiet until it has
    private void startIdleTimer() {
        controlEndpoint.setIdleTimeout(idleTimeoutMs, new Endpoint.IdleHandler() {
            @Override
            public boolean isBusy() {
                return false;
            }

            @Override
            public boolean countsWrites() {
                return true;
            }

            @Override
            public void idleExpired() {
                if (!closed) {
                    if (LOGGER.isLoggable(Level.FINE)) {
                        LOGGER.fine(L10N.getString("log.bind_timeout"));
                    }
                    closeServerChannel();
                    callback.bindFailed(SocksConstants.SOCKS5_REPLY_TTL_EXPIRED);
                }
            }
        });
    }

    // The relay that takes over sets the timeout it needs
    private void cancelIdleTimer() {
        controlEndpoint.setIdleTimeout(0L, null);
    }


}
