/*
 * SocksRelay.java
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

import java.nio.ByteBuffer;
import java.util.ResourceBundle;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.bluezoo.gumdrop.Endpoint;

/**
 * Bidirectional byte relay between a SOCKS client endpoint and an
 * upstream destination endpoint.
 *
 * <p>This relay implements the data forwarding phase after a successful
 * SOCKS CONNECT: once the server replies with success (RFC 1928 section 4),
 * the proxy begins relaying data between client and upstream.
 *
 * <p>Both endpoints must be on the same SelectorLoop thread
 * (SelectorLoop affinity). This ensures the relay operates as a
 * simple in-thread data shuttle with no cross-thread synchronization.
 *
 * <p>The relay propagates transport-level backpressure in each direction
 * independently. After a chunk is handed to one side, reading from the
 * other side is paused with {@link Endpoint#pauseRead()} until the
 * destination's output buffer has drained (signalled by its one-shot
 * {@link Endpoint#onWriteReady(Runnable)} callback), when reading resumes.
 * At most one chunk per direction is therefore buffered in the relay's
 * destination, however much the source sends, and TCP flow control
 * propagates the stall to the sending peer. Pausing and resuming happen
 * on the connection's own selector loop; the pause is requested before the
 * data is sent so a drain signalled during the send cannot be lost, and the
 * callbacks are cleared when the relay closes.
 *
 * <p>An idle timeout closes the relay if no data flows in either
 * direction within the configured duration.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see <a href="https://datatracker.ietf.org/doc/html/rfc1928">RFC 1928 section 4</a>
 */
class SocksRelay {

    private static final Logger LOGGER =
            Logger.getLogger(SocksRelay.class.getName());
    private static final ResourceBundle L10N =
            ResourceBundle.getBundle("org.bluezoo.gumdrop.socks.L10N");

    private final Endpoint clientEndpoint;
    private final org.bluezoo.gumdrop.socks.server.SocksServer server;
    private final SocksServerMetrics metrics;
    private final long idleTimeoutMs;

    private Endpoint upstreamEndpoint;
    private boolean clientDisconnected;
    private boolean upstreamDisconnected;
    private boolean closed;
    private long relayStartTimeMillis;


    // Backpressure: track whether each direction is paused
    private boolean clientReadPaused;
    private boolean upstreamReadPaused;

    SocksRelay(Endpoint clientEndpoint,
               org.bluezoo.gumdrop.socks.server.SocksServer server,
               SocksServerMetrics metrics, long idleTimeoutMs) {
        this.clientEndpoint = clientEndpoint;
        this.server = server;
        this.metrics = metrics;
        this.idleTimeoutMs = idleTimeoutMs;
    }

    /**
     * Called when the upstream connection is established.
     */
    void upstreamConnected(Endpoint upstream) {
        this.upstreamEndpoint = upstream;
        this.relayStartTimeMillis = System.currentTimeMillis();
        if (metrics != null) {
            metrics.relayOpened();
        }
        // from here the connection is a relay, with the relay's idle
        // timeout in place of the listener's; both directions count
        clientEndpoint.setIdleTimeout(idleTimeoutMs, new Endpoint.IdleHandler() {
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
                        LOGGER.fine(L10N.getString("log.relay_idle_timeout"));
                    }
                    closeRelay();
                }
            }
        });
    }

    /**
     * Called when data is received from the client.
     */
    void clientData(ByteBuffer data) {
        if (closed || upstreamEndpoint == null || !upstreamEndpoint.isOpen()) {
            return;
        }
        int bytes = data.remaining();
        if (bytes > 0) {
            // Pause before sending: the drain callback then always follows.
            clientReadPaused = true;
            clientEndpoint.pauseRead();
            upstreamEndpoint.onWriteReady(new Runnable() {
                @Override
                public void run() {
                    if (clientReadPaused && !closed) {
                        clientReadPaused = false;
                        clientEndpoint.resumeRead();
                    }
                }
            });
        }
        upstreamEndpoint.send(data);
        if (metrics != null && bytes > 0) {
            metrics.bytesRelayed(bytes, "upstream");
        }
    }

    /**
     * Called when data is received from the upstream.
     */
    void upstreamData(ByteBuffer data) {
        if (closed || !clientEndpoint.isOpen()) {
            return;
        }
        int bytes = data.remaining();
        if (bytes > 0) {
            // Pause before sending: the drain callback then always follows.
            upstreamReadPaused = true;
            upstreamEndpoint.pauseRead();
            clientEndpoint.onWriteReady(new Runnable() {
                @Override
                public void run() {
                    if (upstreamReadPaused && !closed) {
                        upstreamReadPaused = false;
                        upstreamEndpoint.resumeRead();
                    }
                }
            });
        }
        clientEndpoint.send(data);
        if (metrics != null && bytes > 0) {
            metrics.bytesRelayed(bytes, "downstream");
        }
    }

    /**
     * Gives up a relay whose upstream never connected: releases its slot and
     * leaves the client open, for the caller to send its reply.
     */
    void abandon() {
        if (!closed) {
            closed = true;
            server.releaseRelay();
        }
    }

    /**
     * Called when the client disconnects.
     */
    void clientDisconnected() {
        clientDisconnected = true;
        closeRelay();
    }

    /**
     * Called when the upstream disconnects.
     */
    void upstreamDisconnected() {
        upstreamDisconnected = true;
        closeRelay();
    }

    private void closeRelay() {
        if (closed) {
            return;
        }
        closed = true;
        clientReadPaused = false;
        upstreamReadPaused = false;
        clientEndpoint.onWriteReady(null);
        if (upstreamEndpoint != null) {
            upstreamEndpoint.onWriteReady(null);
        }
        if (metrics != null && relayStartTimeMillis > 0) {
            double durationMs = (double) (System.currentTimeMillis()
                    - relayStartTimeMillis);
            metrics.relayClosed(durationMs);
        }
        if (!clientDisconnected && clientEndpoint.isOpen()) {
            clientEndpoint.close();
        }
        if (!upstreamDisconnected && upstreamEndpoint != null
                && upstreamEndpoint.isOpen()) {
            upstreamEndpoint.close();
        }
        server.releaseRelay();
        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(L10N.getString("log.relay_closed"));
        }
    }

}
