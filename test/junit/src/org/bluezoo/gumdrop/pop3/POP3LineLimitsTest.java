/*
 * POP3LineLimitsTest.java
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
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * How long a POP3 line may be, what may be in it, and what is logged of it.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class POP3LineLimitsTest {

    private Pop3ProtocolHandler handler;
    private POP3AuthFlowsTest.TimerEndpoint endpoint;
    private POP3ProtocolHandlerTest.TestPOP3Listener listener;

    @Before
    public void setUp() {
        listener = new POP3ProtocolHandlerTest.TestPOP3Listener();
        listener.realm(new POP3AuthFlowsTest.CapableRealm());
        listener.mailboxFactory(new POP3ProtocolHandlerTest.StubMailboxFactory());
        endpoint = new POP3AuthFlowsTest.TimerEndpoint();
        handler = new Pop3ProtocolHandler(listener);
        handler.connected(endpoint);
    }

    private void send(String text) {
        ByteBuffer data = ByteBuffer.wrap(text.getBytes(StandardCharsets.US_ASCII));
        // as the transport does, offer what the handler left unread again
        while (data.hasRemaining()) {
            int before = data.remaining();
            handler.receive(data);
            if (data.remaining() == before) {
                break;
            }
        }
    }

    private String last() {
        List<String> all = endpoint.getResponses();
        return all.get(all.size() - 1);
    }

    private static String repeat(char c, int n) {
        StringBuilder sb = new StringBuilder(n);
        for (int i = 0; i < n; i++) {
            sb.append(c);
        }
        return sb.toString();
    }

    @Test
    public void anOrdinaryCommandIsStillLimited() {
        send("USER " + repeat('a', 600) + "\r\n");
        assertTrue(last(), last().startsWith("-ERR"));
        send("USER bob\r\n");
        assertTrue(last(), last().startsWith("+OK"));
    }

    @Test
    public void aLongInitialResponseIsAccepted() {
        send("AUTH OAUTHBEARER " + repeat('A', 3000) + "\r\n");
        assertFalse(last(), last().contains("too long"));
    }

    @Test
    public void aLongReplyToAChallengeIsAccepted() {
        send("AUTH PLAIN\r\n");
        assertTrue(last(), last().startsWith("+"));
        send(repeat('A', 3000) + "\r\n");
        assertFalse(last(), last().contains("too long"));
    }

    @Test
    public void anOverlongReplyEndsTheExchange() {
        send("AUTH PLAIN\r\n");
        send(repeat('A', 20000) + "\r\n");
        assertTrue(last(), last().startsWith("-ERR"));
        send("USER bob\r\n");
        assertTrue("a command again, not more of the exchange: " + last(), last().startsWith("+OK"));
    }

    @Test
    public void aBareLineFeedIsNotEchoedBack() {
        send("NOPE\nX\r\n");
        for (String line : endpoint.getResponses()) {
            assertFalse(line, line.indexOf('\n') >= 0 || line.indexOf('\r') >= 0);
        }
        assertTrue(last(), last().startsWith("-ERR"));
    }

    @Test
    public void secretsAreNotLogged() {
        final List<String> logged = new ArrayList<String>();
        Logger logger = Logger.getLogger(Pop3ProtocolHandler.class.getName());
        Level before = logger.getLevel();
        Handler capture = new Handler() {
            @Override public void publish(LogRecord r) {
                logged.add(r.getMessage() + " " + java.util.Arrays.toString(r.getParameters()));
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        capture.setLevel(Level.ALL);
        logger.setLevel(Level.ALL);
        logger.addHandler(capture);
        try {
            send("USER bob\r\n");
            send("PASS hunter2\r\n");
            send("AUTH PLAIN QUJDREVGRw==\r\n");
        } finally {
            logger.removeHandler(capture);
            logger.setLevel(before);
        }
        assertFalse(logged.toString(), logged.toString().contains("hunter2"));
        assertFalse(logged.toString(), logged.toString().contains("QUJDREVGRw"));
    }
}
