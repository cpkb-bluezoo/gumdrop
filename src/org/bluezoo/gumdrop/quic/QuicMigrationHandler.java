/*
 * QuicMigrationHandler.java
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

package org.bluezoo.gumdrop.quic;

import java.io.IOException;
import java.net.SocketAddress;

/**
 * Told the outcome of {@link QuicConnection#migrate}. Called on the
 * connection's selector loop.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public interface QuicMigrationHandler {

    /**
     * The new path was validated and the connection now uses it.
     *
     * @param localAddress the local address now sent from
     */
    void migrated(SocketAddress localAddress);

    /**
     * The new path could not be validated; the connection stays where it
     * was, unless it closed.
     *
     * @param cause why
     */
    void migrationFailed(IOException cause);
}
