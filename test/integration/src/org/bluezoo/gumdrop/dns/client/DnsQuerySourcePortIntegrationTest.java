/*
 * DoQListenerStopIntegrationTest.java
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

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertTrue;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

import org.bluezoo.gumdrop.Gumdrop;

/**
 * RFC 5452 section 9.2: each query leaves from its own source port, so an
 * off-path forger has the port to guess as well as the query ID.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class DnsQuerySourcePortIntegrationTest {

    @Test
    public void eachQueryUsesItsOwnSourcePort() throws Exception {
        Gumdrop gumdrop = Gumdrop.boot();
        DatagramSocket server = new DatagramSocket(0, InetAddress.getLoopbackAddress());
        server.setSoTimeout(5000);
        UdpDnsClientTransport transport = new UdpDnsClientTransport();
        final LinkedBlockingQueue<byte[]> received = new LinkedBlockingQueue<byte[]>();
        try {
            transport.open(InetAddress.getLoopbackAddress(), server.getLocalPort(),
                    gumdrop.nextWorkerLoop(), new DnsClientTransportHandler() {
                        @Override
                        public void onReceive(ByteBuffer data) {
                            byte[] copy = new byte[data.remaining()];
                            data.get(copy);
                            received.add(copy);
                        }

                        @Override
                        public void onError(Exception cause) {
                        }
                    });
            Set<Integer> ports = new HashSet<Integer>();
            for (int id = 1; id <= 4; id++) {
                byte[] query = {0, (byte) id, 0, 0};
                transport.send(ByteBuffer.wrap(query));
                DatagramPacket packet = new DatagramPacket(new byte[64], 64);
                server.receive(packet);
                ports.add(Integer.valueOf(packet.getPort()));
                server.send(new DatagramPacket(query, query.length, packet.getSocketAddress()));
                assertArrayEquals(query, received.poll(5, TimeUnit.SECONDS));
            }
            assertTrue("one port for all queries", ports.size() > 1);
        } finally {
            transport.close();
            server.close();
            gumdrop.shutdown();
            gumdrop.join();
        }
    }
}
