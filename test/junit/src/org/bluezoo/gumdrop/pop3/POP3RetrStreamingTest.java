/*
 * POP3RetrStreamingTest.java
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


package org.bluezoo.gumdrop.pop3;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * A message being sent is not interrupted by the next command.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class POP3RetrStreamingTest {

    /** An endpoint that holds the write callback, so a transfer stays in flight. */
    private static final class Slow extends POP3ProtocolHandlerTest.StubEndpoint {
        Runnable pending;
        boolean paused;

        @Override public void pauseRead() { paused = true; }
        @Override public void resumeRead() { paused = false; }
        @Override public void onWriteReady(Runnable callback) {
            pending = callback;
        }
    }

    private Pop3ProtocolHandler handler;
    private Slow endpoint;

    @Before
    public void setUp() {
        POP3ProtocolHandlerTest.TestPOP3Listener listener = new POP3ProtocolHandlerTest.TestPOP3Listener();
        listener.realm(new POP3ProtocolHandlerTest.StubRealm());
        listener.mailboxFactory(new POP3ProtocolHandlerTest.StubMailboxFactory());
        endpoint = new Slow();
        handler = new Pop3ProtocolHandler(listener);
        handler.connected(endpoint);
        send("USER testuser\r\n");
        send("PASS testpass\r\n");
        endpoint.sentData.clear();
    }

    private void send(String text) {
        handler.receive(ByteBuffer.wrap(text.getBytes(StandardCharsets.US_ASCII)));
    }

    @Test
    public void readingStopsWhileAMessageIsBeingSent() {
        send("RETR 1\r\n");
        assertNotNull("the transfer is in flight", endpoint.pending);
        assertTrue("a pipelined command must wait for the message to end", endpoint.paused);
        // the transfer finishes: reading goes on
        while (endpoint.pending != null) {
            Runnable next = endpoint.pending;
            endpoint.pending = null;
            next.run();
        }
        assertFalse(endpoint.paused);
        assertEquals(".", endpoint.getResponses().get(endpoint.getResponses().size() - 1));
    }
}
