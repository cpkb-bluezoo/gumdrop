/*
 * InMemoryQuicTokenStoreTest.java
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

import org.junit.Test;

import org.bluezoo.gumdrop.quic.packet.QuicVersion;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

/**
 * The default client token store.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class InMemoryQuicTokenStoreTest {

    private static final QuicVersion[] V1 = { QuicVersion.V1 };
    private static final QuicVersion[] V2 = { QuicVersion.V2 };

    @Test
    public void aTokenIsHandedOutOnceAndForItsVersionOnly() {
        QuicTokenStore store = new InMemoryQuicTokenStore(4);
        store.put("a:443", QuicVersion.V1, new byte[] { 1 });
        store.put("a:443", QuicVersion.V1, new byte[] { 2 });
        assertNull(store.take("a:443", V2));
        assertNull(store.take("b:443", V1));
        assertArrayEquals("the newest is kept", new byte[] { 2 }, store.take("a:443", V1).getBytes());
        assertNull(store.take("a:443", V1));
    }

    @Test
    public void theOldestServerIsForgottenWhenFull() {
        QuicTokenStore store = new InMemoryQuicTokenStore(2);
        store.put("a:443", QuicVersion.V1, new byte[] { 1 });
        store.put("b:443", QuicVersion.V1, new byte[] { 2 });
        store.put("c:443", QuicVersion.V1, new byte[] { 3 });
        assertNull(store.take("a:443", V1));
        assertNotNull(store.take("b:443", V1));
        assertNotNull(store.take("c:443", V1));
    }
}
