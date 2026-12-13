/*
 * TcpDnsClientTransportCloseTest.java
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

import static org.junit.Assert.assertTrue;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

import org.bluezoo.gumdrop.Gumdrop;

/**
 * A connection the server closes leaves the transport reporting that it is
 * closed, so that the resolver opens another.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class TcpDnsClientTransportCloseTest {

    @Test
    public void aTransportWhoseServerClosedSaysSo() throws Exception {
        Gumdrop gumdrop = Gumdrop.boot();
        ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        TcpDnsClientTransport transport = new TcpDnsClientTransport();
        try {
            final CountDownLatch closed = new CountDownLatch(1);
            server.setSoTimeout(5000);
            transport.open(server.getInetAddress(), server.getLocalPort(), gumdrop.nextWorkerLoop(),
                    new DnsClientTransportHandler() {
                        @Override
                        public void onReceive(ByteBuffer data) {
                        }

                        @Override
                        public void onError(Exception cause) {
                        }

                        @Override
                        public void onClosed() {
                            closed.countDown();
                        }
                    });
            Socket accepted = server.accept();
            accepted.close();
            assertTrue("the close is reported", closed.await(5, TimeUnit.SECONDS));
            assertTrue(transport.isClosed());
        } finally {
            transport.close();
            server.close();
            gumdrop.shutdown();
        }
    }

}
