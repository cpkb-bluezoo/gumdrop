/*
 * QuicEngineGroup.java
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

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.bluezoo.gumdrop.quic.cid.ConnectionIdKey;

/**
 * The server engines sharing one address, each with its own socket and
 * selector loop. The system chooses a socket for each datagram by its
 * addresses, so a connection whose peer changes address may be reached
 * through another engine's socket: this records which engine has each
 * connection ID, so that the datagram can be passed to it.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
final class QuicEngineGroup {

    private final ConcurrentMap<ConnectionIdKey, QuicEngine> owners =
            new ConcurrentHashMap<ConnectionIdKey, QuicEngine>();

    void register(ConnectionIdKey connectionId, QuicEngine owner) {
        owners.put(connectionId, owner);
    }

    void unregister(ConnectionIdKey connectionId, QuicEngine owner) {
        owners.remove(connectionId, owner);
    }

    QuicEngine ownerOf(ConnectionIdKey connectionId) {
        return owners.get(connectionId);
    }

    int size() {
        return owners.size();
    }
}
