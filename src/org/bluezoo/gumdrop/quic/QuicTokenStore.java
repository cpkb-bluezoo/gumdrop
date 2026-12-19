/*
 * QuicTokenStore.java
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

import org.bluezoo.gumdrop.quic.packet.QuicVersion;

/**
 * Where a client keeps the address validation tokens servers send it in
 * NEW_TOKEN frames, for its next connection to each (RFC 9000 section
 * 8.1.3). A token is handed out once: presenting one twice would let an
 * observer link the two connections.
 *
 * <p>Implementations are called from more than one thread.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public interface QuicTokenStore {

    /** A stored token and the QUIC version of the connection it came from. */
    final class Token {

        private final QuicVersion version;
        private final byte[] bytes;

        /**
         * Creates a token.
         *
         * @param version the version of the connection that received it
         * @param bytes the token
         */
        public Token(QuicVersion version, byte[] bytes) {
            this.version = version;
            this.bytes = bytes.clone();
        }

        /**
         * Returns the only version the token may be used with.
         *
         * @return the version
         */
        public QuicVersion getVersion() {
            return version;
        }

        /**
         * Returns the token itself.
         *
         * @return the token bytes
         */
        public byte[] getBytes() {
            return bytes.clone();
        }
    }

    /**
     * Keeps a token.
     *
     * @param server the server it came from, as {@code host:port}
     * @param version the version of the connection it arrived on
     * @param token the token
     */
    void put(String server, QuicVersion version, byte[] token);

    /**
     * Removes and returns a token for a server.
     *
     * @param server the server, as {@code host:port}
     * @param versions the versions the next connection may start in
     * @return a token issued in one of those versions, or null
     */
    Token take(String server, QuicVersion[] versions);
}
