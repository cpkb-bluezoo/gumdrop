/*
 * InMemoryQuicTokenStore.java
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

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

import org.bluezoo.gumdrop.quic.packet.QuicVersion;

/**
 * A token store held in memory, keeping the newest token of each of a
 * bounded number of servers. When it is full the server heard from longest
 * ago is forgotten. Its contents are lost with the process.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public final class InMemoryQuicTokenStore implements QuicTokenStore {

    private final int maxServers;
    private final Map<String, Token> tokens = new LinkedHashMap<String, Token>();

    /**
     * Creates a store.
     *
     * @param maxServers how many servers to keep a token for
     */
    public InMemoryQuicTokenStore(int maxServers) {
        this.maxServers = maxServers;
    }

    @Override
    public synchronized void put(String server, QuicVersion version, byte[] token) {
        // removed first, so that it becomes the newest
        tokens.remove(server);
        tokens.put(server, new Token(version, token));
        if (tokens.size() > maxServers) {
            Iterator<String> oldest = tokens.keySet().iterator();
            oldest.next();
            oldest.remove();
        }
    }

    @Override
    public synchronized Token take(String server, QuicVersion[] versions) {
        Token token = tokens.get(server);
        if (token == null) {
            return null;
        }
        for (int i = 0; i < versions.length; i++) {
            if (versions[i] == token.getVersion()) {
                tokens.remove(server);
                return token;
            }
        }
        return null;
    }
}
