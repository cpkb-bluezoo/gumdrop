/*
 * FtpDataServer.java
 * Copyright (C) 2025 Chris Burdess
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

package org.bluezoo.gumdrop.ftp;

import org.bluezoo.gumdrop.AcceptSelectorLoop;

import java.io.IOException;
import java.nio.channels.SocketChannel;

/**
 * Accepts FTP data connections on a given port for passive mode
 * (RFC 959 section 4.1.2 PASV / RFC 2428 section 3 EPSV).
 *
 * <p>Created by the FTP control connection on demand when the client
 * issues PASV or EPSV.  Not configurable as a standalone server.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
class FtpDataServer implements AcceptSelectorLoop.RawAcceptHandler {

    final FtpControlConnection controlConnection;
    final int requestedPort;
    final FtpDataConnectionCoordinator coordinator;
    private int actualPort = -1;
    private FtpDataTransport.PassiveListener listener;

    FtpDataServer(FtpControlConnection controlConnection, int port, FtpDataConnectionCoordinator coordinator) {
        this.controlConnection = controlConnection;
        this.requestedPort = port;
        this.coordinator = coordinator;
    }

    /**
     * Gets the actual port being used (may differ from requested if 0 was requested).
     */
    public int getActualPort() {
        return actualPort;
    }

    /**
     * Called after binding to capture the actual port.
     */
    public void notifyBound(FtpDataTransport.PassiveListener bound) {
        this.listener = bound;
        actualPort = bound.port();
    }

    /**
     * Called by AcceptSelectorLoop when a client connects to the passive data port.
     */
    @Override
    public void accepted(SocketChannel sc) throws IOException {
        // Only one data connection is ever expected per PASV/EPSV session
        // (RFC 959 section 4.1.2) - close the listening socket (and free
        // its ephemeral port) as soon as that connection arrives, rather
        // than holding it open until the next PASV/EPSV or session close
        // (issue #145). coordinator.cleanup() calling stop() again later
        // is a harmless no-op once the listener is already released.
        if (!coordinator.isFromControlClient(sc)) {
            // someone else got to the announced port first: refuse it and
            // keep listening for the client, whose transfer would
            // otherwise find no listener and fail
            try {
                sc.close();
            } catch (IOException e) {
                // nothing more can be done with it
            }
            return;
        }
        stop();
        FtpDataConnection dataConnection = new FtpDataConnection(sc, coordinator);
        coordinator.acceptDataConnection(dataConnection);
    }

    /**
     * Stops the data server and closes its channel.
     */
    public void stop() {
        if (listener != null) {
            listener.close();
            listener = null;
        }
    }
}
