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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;

import org.bluezoo.gumdrop.mailbox.Flag;
import org.bluezoo.gumdrop.mailbox.Mailbox;
import org.bluezoo.gumdrop.mailbox.MailboxFactory;
import org.bluezoo.gumdrop.mailbox.MailboxStore;
import org.bluezoo.gumdrop.mailbox.mbox.MboxMailboxFactory;
import org.bluezoo.gumdrop.mailbox.maildir.MaildirMailboxFactory;
import org.bluezoo.gumdrop.testsupport.RecordingStubEndpoint;
import org.bluezoo.gumdrop.testsupport.memfs.MemoryFileSystem;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * RFC 1939 section 4: one POP3 session at a time has a maildrop.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class POP3MaildropLockTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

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

    @Test(timeout = 30000)
    public void quitRemovesOnlyWhatThisSessionDeletedFromMaildir() throws Exception {
        MemoryFileSystem mem = MemoryFileSystem.create();
        Path root = mem.getPath("/mail");
        Files.createDirectories(root);
        quitRemovesOnlyItsOwnDeletions(new MaildirMailboxFactory(root));
    }

    @Test(timeout = 30000)
    public void quitRemovesOnlyWhatThisSessionDeletedFromMbox() throws Exception {
        quitRemovesOnlyItsOwnDeletions(new MboxMailboxFactory(folder.getRoot().toPath()));
    }

    @SuppressWarnings("deprecation")
    private void quitRemovesOnlyItsOwnDeletions(MailboxFactory factory) throws Exception {
        MailboxStore store = factory.createStore();
        store.open("testuser");
        Mailbox box = store.openMailbox("INBOX", false);
        for (int i = 1; i <= 4; i++) {
            box.startAppendMessage(null, null);
            box.appendMessageContent(ByteBuffer.wrap(("Subject: " + i + "\r\n\r\nbody\r\n")
                    .getBytes(StandardCharsets.US_ASCII)));
            box.endAppendMessage();
        }
        // flagged by an IMAP client, but not expunged
        box.setFlags(2, EnumSet.of(Flag.DELETED), true);
        box.close(false);

        POP3ProtocolHandlerTest.TestPOP3Listener listener =
                new POP3ProtocolHandlerTest.TestPOP3Listener();
        listener.realm(new POP3AuthFlowsTest.CapableRealm());
        listener.mailboxFactory(factory);
        Pop3ProtocolHandler handler = new Pop3ProtocolHandler(listener);
        String reply = login(handler, new RecordingStubEndpoint(110));
        assertTrue(reply, reply.startsWith("+OK"));
        send(handler, "DELE 1");
        send(handler, "DELE 4");
        send(handler, "QUIT");

        box = store.openMailbox("INBOX", false);
        assertEquals(2, box.getMessageCount());
        assertTrue(box.getFlags(1).contains(Flag.DELETED));
        assertTrue(box.getFlags(2).isEmpty());
        box.close(false);
        store.close();
    }

}
