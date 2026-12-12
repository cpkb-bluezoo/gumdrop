/*
 * POP3MaildropLockTest.java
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

import static org.junit.Assert.assertTrue;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.bluezoo.gumdrop.mailbox.maildir.MaildirMailboxFactory;
import org.bluezoo.gumdrop.testsupport.RecordingStubEndpoint;
import org.bluezoo.gumdrop.testsupport.memfs.MemoryFileSystem;
import org.junit.Test;

/**
 * RFC 1939 section 4: one POP3 session at a time has a maildrop.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class POP3MaildropLockTest {

    private static String login(Pop3ProtocolHandler handler, RecordingStubEndpoint endpoint) {
        handler.connected(endpoint);
        send(handler, "USER testuser");
        send(handler, "PASS testpass");
        List<String> all = endpoint.getResponses();
        return all.get(all.size() - 1);
    }

    private static void send(Pop3ProtocolHandler handler, String command) {
        handler.receive(ByteBuffer.wrap((command + "\r\n").getBytes(StandardCharsets.US_ASCII)));
    }

    @Test(timeout = 30000)
    public void aSecondSessionIsRefusedUntilTheFirstEnds() throws Exception {
        MemoryFileSystem mem = MemoryFileSystem.create();
        Path root = mem.getPath("/mail");
        Path user = root.resolve("testuser");
        Files.createDirectories(user.resolve("cur"));
        Files.createDirectories(user.resolve("new"));
        Files.createDirectories(user.resolve("tmp"));
        POP3ProtocolHandlerTest.TestPOP3Listener listener =
                new POP3ProtocolHandlerTest.TestPOP3Listener();
        POP3AuthFlowsTest.CapableRealm realm = new POP3AuthFlowsTest.CapableRealm();
        listener.realm(realm);
        listener.mailboxFactory(new MaildirMailboxFactory(root));

        Pop3ProtocolHandler first = new Pop3ProtocolHandler(listener);
        String reply = login(first, new RecordingStubEndpoint(110));
        assertTrue(reply, reply.startsWith("+OK"));
        reply = login(new Pop3ProtocolHandler(listener), new RecordingStubEndpoint(110));
        assertTrue(reply, reply.startsWith("-ERR [IN-USE]"));
        send(first, "QUIT");
        reply = login(new Pop3ProtocolHandler(listener), new RecordingStubEndpoint(110));
        assertTrue(reply, reply.startsWith("+OK"));
    }
}
