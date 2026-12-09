/*
 * ConnectionLimitTest.java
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

import java.io.IOException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.channels.SocketChannel;

import org.bluezoo.gumdrop.http.server.Http2Listener;
import org.bluezoo.gumdrop.testsupport.TestGumdrop;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * The cap on the connections a listener holds open at once.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class ConnectionLimitTest {

    private static final SocketAddress PEER = new InetSocketAddress("127.0.0.1", 50000);

    @Test
    public void listenersAreLimitedByDefault() {
        Http2Listener listener = new Http2Listener();
        assertEquals(10000, listener.getMaxConnections());
        for (int i = 0; i < 10000; i++) {
            assertTrue(listener.acceptConnection(PEER));
            listener.connectionOpened(PEER);
        }
        assertFalse(listener.acceptConnection(PEER));
        listener.connectionClosed(PEER);
        assertTrue(listener.acceptConnection(PEER));
    }

    /** A connection that could not be set up no longer counts. */
    @Test
    public void failedSetUpIsReleased() throws Exception {
        TcpListener listener = new Http2Listener() {
            @Override
            public TcpEndpoint newEndpoint(SocketChannel channel, SelectorLoop loop)
                    throws IOException {
                throw new IOException("cannot set up");
            }
        };
        Gumdrop gumdrop = TestGumdrop.create();
        gumdrop.start();
        try {
            Method accept = AcceptSelectorLoop.class.getDeclaredMethod("acceptListener",
                    TcpListener.class, SocketChannel.class, SocketAddress.class);
            accept.setAccessible(true);
            SocketChannel channel = SocketChannel.open();
            accept.invoke(new AcceptSelectorLoop(gumdrop), listener, channel, PEER);
            assertFalse(channel.isOpen());
            assertEquals(0, listener.getActiveConnectionCount());
        } finally {
            gumdrop.shutdown();
        }
    }
}
