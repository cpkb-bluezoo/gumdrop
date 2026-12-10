/*
 * PrivateAddresses.java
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

package org.bluezoo.gumdrop.util;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;

/**
 * Tells which addresses are not on the public internet, for refusing to
 * connect to a destination that someone else has chosen.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public final class PrivateAddresses {

    private PrivateAddresses() {
    }

    /**
     * Whether an address is loopback, link-local, private, shared, multicast
     * or otherwise reserved. An IPv6 address that carries a private IPv4
     * address for translation or tunnelling counts as private.
     *
     * @param address the address
     * @return true if it is not a public unicast address
     */
    public static boolean isPrivate(InetAddress address) {
        if (address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isAnyLocalAddress()
                || address.isMulticastAddress()) {
            return true;
        }
        byte[] raw = address.getAddress();
        if (raw.length == 16) {
            // unique local (RFC 4193)
            if ((raw[0] & 0xfe) == 0xfc) {
                return true;
            }
            // NAT64 (RFC 6052) and 6to4 (RFC 3056)
            if (raw[0] == 0 && raw[1] == 0x64 && raw[2] == (byte) 0xff && raw[3] == (byte) 0x9b) {
                return isPrivate(ipv4(raw, 12));
            }
            return raw[0] == 0x20 && raw[1] == 0x02 && isPrivate(ipv4(raw, 2));
        }
        int a = raw[0] & 0xff;
        int b = raw[1] & 0xff;
        int c = raw[2] & 0xff;
        return a == 0                          // "this network" (RFC 791)
                || a >= 240                    // reserved and broadcast
                || (a == 100 && (b & 0xc0) == 64)      // shared (RFC 6598)
                || (a == 192 && b == 0 && c == 0)      // protocol assignments
                || (a == 198 && (b & 0xfe) == 18);     // benchmarking (RFC 2544)
    }

    private static InetAddress ipv4(byte[] raw, int offset) {
        try {
            return InetAddress.getByAddress(Arrays.copyOfRange(raw, offset, offset + 4));
        } catch (UnknownHostException e) {
            throw new IllegalStateException(e);
        }
    }
}
