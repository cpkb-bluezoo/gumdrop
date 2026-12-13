/*
 * DnsBuiltinServerNamesTest.java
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

package org.bluezoo.gumdrop.dns.client;

import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.bluezoo.gumdrop.http.HttpClient;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

/**
 * The built-in public servers are connected to by address but must be
 * asked for by name: some refuse a TLS handshake that names none.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class DnsBuiltinServerNamesTest {

    @Test
    public void everyBuiltInServerCarriesItsProvidersName() throws Exception {
        DnsResolver resolver = new DnsResolver();
        resolver.addWellKnownPublicFallbacks();
        Field field = DnsResolver.class.getDeclaredField("servers");
        field.setAccessible(true);
        List<String> names = new ArrayList<String>();
        for (Object server : (List<?>) field.get(resolver)) {
            // no lookup: the name travels with the address
            names.add(((InetSocketAddress) server).getHostString());
        }
        String[] providers = { "dns.quad9.net", "unfiltered.adguard-dns.com",
                "one.one.one.one", "dns.google" };
        List<String> expected = new ArrayList<String>();
        for (int round = 0; round < 2; round++) {
            for (String provider : providers) {
                expected.addAll(Arrays.asList(provider, provider)); // IPv6, IPv4
            }
        }
        assertEquals(expected, names);
    }

    @Test
    public void anHttpClientGivenANamedAddressUsesTheName() throws Exception {
        java.net.InetAddress named = java.net.InetAddress.getByAddress("dns.example",
                new byte[] { 9, 9, 9, 9 });
        Field host = HttpClient.class.getDeclaredField("host");
        host.setAccessible(true);
        assertEquals("dns.example", host.get(new HttpClient(named, 443)));
        assertEquals("dns.example", host.get(new HttpClient().host(named)));
        // loopback comes with a name of its own, which is not the caller's
        java.net.InetAddress loopback = java.net.InetAddress.getByAddress("localhost",
                new byte[] { 127, 0, 0, 1 });
        assertEquals("127.0.0.1", host.get(new HttpClient(loopback, 443)));
        assertEquals("127.0.0.1", host.get(new HttpClient().host(loopback)));
    }

}
