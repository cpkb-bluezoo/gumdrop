/*
 * TlsServerNameTest.java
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

package org.bluezoo.gumdrop;

import java.net.InetAddress;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

/**
 * The name a TLS client asks for when it connects to an address.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class TlsServerNameTest {

    private static final byte[] ADDRESS = { 9, 9, 9, 9 };

    @Test
    public void aNamedAddressIsAskedForByName() throws Exception {
        InetAddress named = InetAddress.getByAddress("dns.example", ADDRESS);
        assertEquals("dns.example", TcpTransportFactory.tlsServerNameFor(named, null));
        assertEquals("other.example",
                TcpTransportFactory.tlsServerNameFor(named, "other.example"));
    }

    @Test
    public void aBareAddressIsAskedForAsItIs() throws Exception {
        assertEquals("9.9.9.9", TcpTransportFactory.tlsServerNameFor(
                InetAddress.getByAddress(ADDRESS), null));
    }

}
