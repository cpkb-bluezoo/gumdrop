/*
 * POP3ClientReplyEdgeTest.java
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


package org.bluezoo.gumdrop.pop3.client;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * What {@link Pop3ClientProtocolHandler} does with a server that sends too
 * much, or garbage, and with caller text that would add commands.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class POP3ClientHostileServerTest {

    private Pop3ClientProtocolHandler handler;
    private POP3ClientProtocolHandlerTest.RecordingGreetingHandler greeting;
    private POP3ClientProtocolHandlerTest.StubEndpoint endpoint;

    @Before
    public void setUp() {
        greeting = new POP3ClientProtocolHandlerTest.RecordingGreetingHandler();
        handler = new Pop3ClientProtocolHandler(greeting);
        endpoint = new POP3ClientProtocolHandlerTest.StubEndpoint();
        handler.connected(endpoint);
        receive("+OK ready\r\n");
    }

    private void receive(String text) {
        handler.receive(ByteBuffer.wrap(text.getBytes(StandardCharsets.US_ASCII)));
    }

    private static String repeat(char c, int n) {
        StringBuilder sb = new StringBuilder(n);
        for (int i = 0; i < n; i++) {
            sb.append(c);
        }
        return sb.toString();
    }

    @Test
    public void aUsernameCannotAddACommand() {
        int before = endpoint.getSentCommands().size();
        greeting.authState.user("alice\r\nDELE 1", new POP3ClientProtocolHandlerTest.RecordingUserHandler());
        assertEquals(endpoint.getSentCommands().toString(), before, endpoint.getSentCommands().size());
        assertTrue(greeting.errorReceived);
    }

    @Test
    public void aMechanismNameCannotAddACommand() {
        int before = endpoint.getSentCommands().size();
        greeting.authState.auth("PLAIN\nQUIT", null, new POP3ClientProtocolHandlerTest.RecordingAuthHandler());
        assertEquals(before, endpoint.getSentCommands().size());
    }

    @Test
    public void anEndlessStatusLineClosesTheConnection() {
        greeting.authState.user("alice", new POP3ClientProtocolHandlerTest.RecordingUserHandler());
        for (int i = 0; i < 100 && endpoint.isOpen(); i++) {
            receive("+OK " + repeat('x', 4096));
        }
        assertFalse(endpoint.isOpen());
    }

    @Test
    public void anEndlessCapabilityListClosesTheConnection() {
        POP3ClientProtocolHandlerTest.RecordingCapaHandler capa =
                new POP3ClientProtocolHandlerTest.RecordingCapaHandler();
        greeting.authState.capa(capa);
        receive("+OK\r\n");
        for (int i = 0; i < 20000 && endpoint.isOpen(); i++) {
            receive("X-" + i + "\r\n");
        }
        assertFalse(endpoint.isOpen());
    }

    @Test
    public void aBadChallengeIsAnsweredWithACancel() {
        POP3ClientProtocolHandlerTest.RecordingAuthHandler auth =
                new POP3ClientProtocolHandlerTest.RecordingAuthHandler();
        greeting.authState.auth("PLAIN", null, auth);
        receive("+ !!!not base64!!!\r\n");
        assertTrue(auth.authFailed);
        assertEquals("*", endpoint.getSentCommands().get(endpoint.getSentCommands().size() - 1));
    }
}
