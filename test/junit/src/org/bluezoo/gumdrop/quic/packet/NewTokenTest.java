/*
 * NewTokenTest.java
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

package org.bluezoo.gumdrop.quic.packet;

import java.net.InetAddress;

import org.junit.Test;

import org.bluezoo.gumdrop.crypto.CryptoServices;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * The tokens a server issues in NEW_TOKEN frames (RFC 9000 section 8.1.3).
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class NewTokenTest {

    private static final long ISSUED = 1000000L;
    private static final long LIFETIME = 60000L;

    private final CryptoServices crypto = new CryptoServices();
    private final byte[] key = new byte[32];

    private byte[] seal() throws Exception {
        return NewToken.seal(key, InetAddress.getByName("192.0.2.1"), QuicVersion.V1, ISSUED, crypto);
    }

    private boolean valid(byte[] token, String address, QuicVersion version, long now) throws Exception {
        return NewToken.isValid(key, token, InetAddress.getByName(address), version, now, LIFETIME, crypto);
    }

    @Test
    public void validForItsAddressAndVersionUntilItExpires() throws Exception {
        byte[] token = seal();
        assertEquals(2, token[0]);
        assertTrue(valid(token, "192.0.2.1", QuicVersion.V1, ISSUED));
        assertTrue(valid(token, "192.0.2.1", QuicVersion.V1, ISSUED + LIFETIME));
        assertFalse(valid(token, "192.0.2.1", QuicVersion.V1, ISSUED + LIFETIME + 1));
        assertFalse(valid(token, "192.0.2.2", QuicVersion.V1, ISSUED));
        assertFalse(valid(token, "192.0.2.1", QuicVersion.V2, ISSUED));
    }

    @Test
    public void alteredOrForeignTokensAreRefused() throws Exception {
        byte[] token = seal();
        token[token.length - 1] ^= 1;
        assertFalse(valid(token, "192.0.2.1", QuicVersion.V1, ISSUED));
        byte[] retry = RetryToken.seal(key, new byte[8], InetAddress.getByName("192.0.2.1"), ISSUED, crypto);
        assertFalse(valid(retry, "192.0.2.1", QuicVersion.V1, ISSUED));
        assertFalse(valid(new byte[0], "192.0.2.1", QuicVersion.V1, ISSUED));
        assertFalse(RetryToken.isRetryToken(seal()));
        byte[] other = seal();
        key[0] = 1;
        assertFalse(valid(other, "192.0.2.1", QuicVersion.V1, ISSUED));
    }
}
