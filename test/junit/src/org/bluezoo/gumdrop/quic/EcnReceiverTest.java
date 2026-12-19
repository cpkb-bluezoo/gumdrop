/*
 * EcnReceiverTest.java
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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.StandardProtocolFamily;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;

import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

/**
 * Reading the ECN codepoint of received datagrams, over real sockets. It
 * needs Linux and {@code --enable-native-access}, and is skipped without.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class EcnReceiverTest {

    @Before
    public void setUp() {
        Assume.assumeTrue("Linux", "Linux".equals(System.getProperty("os.name")));
        Assume.assumeTrue("native access", EcnReceiverTest.class.getModule().isNativeAccessEnabled());
    }

    private static DatagramChannel bound(StandardProtocolFamily family, String address) throws IOException {
        DatagramChannel channel = family == null ? DatagramChannel.open() : DatagramChannel.open(family);
        channel.bind(address == null ? null : new InetSocketAddress(address, 0));
        channel.configureBlocking(false);
        return channel;
    }

    // Sends a datagram with each codepoint in turn and reads them back.
    private void roundTrip(DatagramChannel rx, StandardProtocolFamily sending, String to) throws Exception {
        EcnReceiver receiver = EcnReceiver.open(rx);
        assertNotNull(receiver);
        int port = ((InetSocketAddress) rx.getLocalAddress()).getPort();
        try (DatagramChannel tx = bound(sending, to); Selector selector = Selector.open()) {
            rx.register(selector, SelectionKey.OP_READ);
            ByteBuffer buffer = ByteBuffer.allocate(2000);
            assertNull("nothing waiting", receiver.receive(buffer));
            for (int ecn = 0; ecn < 4; ecn++) {
                tx.setOption(StandardSocketOptions.IP_TOS, Integer.valueOf(ecn));
                tx.send(ByteBuffer.wrap(new byte[] {(byte) ecn, 7, 7}), new InetSocketAddress(to, port));
                assertTrue(selector.select(5000) > 0);
                selector.selectedKeys().clear();
                buffer.clear();
                InetSocketAddress source = receiver.receive(buffer);
                assertEquals(((InetSocketAddress) tx.getLocalAddress()).getPort(), source.getPort());
                assertEquals(InetAddress.getByName(to), source.getAddress());
                assertEquals(3, buffer.position());
                assertEquals(ecn, buffer.get(0));
                assertEquals(ecn, receiver.getEcn());
            }
        }
        receiver.release();
        assertNull("released", receiver.receive(ByteBuffer.allocate(10)));
    }

    @Test
    public void ipv4() throws Exception {
        try (DatagramChannel rx = bound(StandardProtocolFamily.INET, "127.0.0.1")) {
            roundTrip(rx, StandardProtocolFamily.INET, "127.0.0.1");
        }
    }

    @Test
    public void ipv6() throws Exception {
        try (DatagramChannel rx = bound(StandardProtocolFamily.INET6, "::1")) {
            roundTrip(rx, StandardProtocolFamily.INET6, "::1");
        }
    }

    @Test
    public void ipv4ToAWildcardDualStackSocket() throws Exception {
        try (DatagramChannel rx = bound(null, null)) {
            roundTrip(rx, StandardProtocolFamily.INET, "127.0.0.1");
        }
    }

    // two sockets share a port number on different addresses
    @Test
    public void theRightSocketIsFound() throws Exception {
        try (DatagramChannel first = bound(StandardProtocolFamily.INET, "127.0.0.1");
                DatagramChannel rx = DatagramChannel.open(StandardProtocolFamily.INET)) {
            int port = ((InetSocketAddress) first.getLocalAddress()).getPort();
            rx.bind(new InetSocketAddress("127.0.0.2", port));
            rx.configureBlocking(false);
            roundTrip(rx, StandardProtocolFamily.INET, "127.0.0.2");
        }
    }
}
