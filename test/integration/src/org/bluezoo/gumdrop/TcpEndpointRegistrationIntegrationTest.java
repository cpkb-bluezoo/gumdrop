/*
 * SelectorLoopShutdownIntegrationTest.java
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

import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * What happens to an endpoint that is told to close, or has output waiting,
 * before its loop has registered it with the selector. A server endpoint is
 * connected (so its handler can act) a moment before it is registered, and a
 * close asked for in that moment must not be lost.
 *
 * <p>Integration test: real selector-loop thread and a loopback TCP pair.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class TcpEndpointRegistrationIntegrationTest {

    private static final long HANG_GUARD_MS = 15000L;

    private ServerSocketChannel server;
    private SocketChannel peer;
    private SocketChannel accepted;
    private SelectorLoop loop;

    @Before
    public void setUp() throws Exception {
        server = ServerSocketChannel.open();
        server.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        peer = SocketChannel.open(server.getLocalAddress());
        accepted = server.accept();
        accepted.configureBlocking(false);
        loop = new SelectorLoop(91);
        loop.start();
    }

    @After
    public void tearDown() throws Exception {
        loop.shutdownNow();
        loop.awaitQuiesce(HANG_GUARD_MS);
        peer.close();
        accepted.close();
        server.close();
    }

    private static final class Quiet implements ProtocolHandler {
        final CountDownLatch disconnected = new CountDownLatch(1);

        @Override
        public void receive(ByteBuffer data) {
        }

        @Override
        public void connected(Endpoint endpoint) {
        }

        @Override
        public void securityEstablished(SecurityInfo info) {
        }

        @Override
        public void disconnected() {
            disconnected.countDown();
        }

        @Override
        public void error(Exception cause) {
        }
    }

    /** The far end sees the connection end: a read returns -1 (or fails, as it does for a reset). */
    private CountDownLatch peerSeesTheEnd() {
        final CountDownLatch ended = new CountDownLatch(1);
        Thread reader = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    ByteBuffer buf = ByteBuffer.allocate(16);
                    while (peer.read(buf) >= 0) {
                        buf.clear();
                    }
                } catch (IOException e) {
                    // a reset also ends it
                }
                ended.countDown();
            }
        }, "peer-reader");
        reader.setDaemon(true);
        reader.start();
        return ended;
    }

    @Test
    public void aCloseAskedForBeforeRegistrationStillClosesTheConnection() throws Exception {
        Quiet handler = new Quiet();
        TcpEndpoint endpoint = new TcpEndpoint(handler);
        endpoint.setChannel(accepted);
        endpoint.setSelectorLoop(loop);
        endpoint.init();
        CountDownLatch ended = peerSeesTheEnd();

        // as the handler of a just-connected server endpoint may do, before the
        // loop has given the endpoint its selector key
        endpoint.close();
        loop.register(accepted, endpoint);

        assertTrue("the connection was never closed", ended.await(HANG_GUARD_MS, TimeUnit.MILLISECONDS));
        assertTrue("the handler was never told", handler.disconnected.await(HANG_GUARD_MS, TimeUnit.MILLISECONDS));
    }
}
