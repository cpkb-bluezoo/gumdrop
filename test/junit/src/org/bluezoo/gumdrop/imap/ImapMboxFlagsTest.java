/*
 * ImapMboxFlagsTest.java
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
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with gumdrop.
 * If not, see <http://www.gnu.org/licenses/>.
 */

package org.bluezoo.gumdrop.imap;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import org.bluezoo.gumdrop.mailbox.mbox.MboxMailboxFactory;
import org.bluezoo.gumdrop.testsupport.RecordingStubEndpoint;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Flags and expunge on an mbox mailbox, as an IMAP client sees them.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class ImapMboxFlagsTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private ImapListener listener;
    private ImapProtocolHandler handler;
    private RecordingStubEndpoint endpoint;
    private int tags;

    private void connect() throws Exception {
        handler = new ImapProtocolHandler(listener);
        endpoint = new RecordingStubEndpoint(143);
        handler.connected(endpoint);
        command("LOGIN editor editor");
    }

    private void send(String data) {
        handler.receive(ByteBuffer.wrap(data.getBytes(StandardCharsets.US_ASCII)));
    }

    /** Sends a command, which must succeed. */
    private void command(String command) throws Exception {
        String tag = "t" + (++tags);
        endpoint.clearResponses();
        send(tag + " " + command + "\r\n");
        String line = endpoint.awaitLineStartingWith(tag + " ");
        assertTrue(command + " -> " + line, line.startsWith(tag + " OK"));
    }

    private void append(String subject) throws Exception {
        String message = "Subject: " + subject + "\r\n\r\nbody\r\n";
        command("APPEND INBOX {" + message.length() + "+}\r\n" + message);
    }

    private String line(String text) {
        return endpoint.findLineContaining(text);
    }

    @Test(timeout = 30000)
    public void storedFlagsAreKeptAndDeletedMessagesExpunged() throws Exception {
        listener = new ImapListener();
        listener.realm(new IMAPScriptedHandlerTest.AcceptingRealm("editor", "editor"));
        listener.mailboxFactory(new MboxMailboxFactory(folder.getRoot().toPath()));
        listener.allowPlaintextLogin(true);
        connect();
        append("one");
        append("two");
        append("three");

        command("SELECT INBOX");
        command("STORE 1 +FLAGS (\\Flagged)");
        assertNotNull(line("\\Flagged"));
        command("STORE 2 +FLAGS (\\Deleted)");
        command("SEARCH DELETED");
        assertNotNull(line("* SEARCH 2"));
        command("EXPUNGE");
        assertNotNull(line("* 2 EXPUNGE"));
        command("LOGOUT");

        connect();
        command("SELECT INBOX");
        assertNotNull(line("* 2 EXISTS"));
        command("FETCH 1:* (FLAGS BODY.PEEK[HEADER.FIELDS (SUBJECT)])");
        assertNotNull(line("Subject: one"));
        assertNotNull(line("Subject: three"));
        assertNull(line("Subject: two"));
        assertNotNull(line("\\Flagged"));
        assertNull(line("\\Deleted"));
    }
}
