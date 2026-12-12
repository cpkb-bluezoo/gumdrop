/*
 * IMAPNotifyDeliveryTest.java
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

package org.bluezoo.gumdrop.imap;

import org.bluezoo.gumdrop.auth.SynchronousRealm;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import org.bluezoo.gumdrop.Gumdrop;
import org.bluezoo.gumdrop.testsupport.TestGumdrop;
import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.auth.Realm;
import org.bluezoo.gumdrop.auth.SaslMechanism;
import org.bluezoo.gumdrop.mailbox.Flag;
import org.bluezoo.gumdrop.mailbox.Mailbox;
import org.bluezoo.gumdrop.mailbox.MailboxFactory;
import org.bluezoo.gumdrop.mailbox.MailboxStore;
import org.bluezoo.gumdrop.mailbox.maildir.MaildirMailboxFactory;
import org.bluezoo.gumdrop.testsupport.RecordingStubEndpoint;
import org.bluezoo.gumdrop.testsupport.memfs.MemoryFileSystem;

import static org.junit.Assert.*;

/**
 * The selected mailbox hears of changes other sessions make, as they make
 * them: IDLE reports them with no timer running, and other commands report
 * them when the protocol allows.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class ImapSelectedMailboxEventsTest {

    private MemoryFileSystem mem;
    private Gumdrop gumdrop;
    private ImapProtocolHandler handler;
    private RecordingStubEndpoint endpoint;
    private MailboxFactory factory;
    private int tagCounter;

    @Before
    public void setUp() throws Exception {
        mem = MemoryFileSystem.create();
        gumdrop = TestGumdrop.create();
        Path mailRoot = mem.getPath("/maildir");
        Path userDir = mailRoot.resolve("editor");
        Files.createDirectories(userDir.resolve("cur"));
        Files.createDirectories(userDir.resolve("new"));
        Files.createDirectories(userDir.resolve("tmp"));
        factory = new MaildirMailboxFactory(mailRoot);
        ImapListener listener = new ImapListener();
        listener.realm(new AcceptingRealm("editor", "editor"));
        listener.mailboxFactory(factory);
        listener.allowPlaintextLogin(true);
        handler = new ImapProtocolHandler(listener);
        endpoint = new RecordingStubEndpoint(143);
        endpoint.setSelectorLoop(gumdrop.nextWorkerLoop());
        handler.connected(endpoint);
        ok("LOGIN editor editor");
        deliver("INBOX", "first");
        ok("SELECT INBOX");
        endpoint.clearResponses();
    }

    @After
    public void tearDown() throws Exception {
        if (gumdrop != null && gumdrop.isStarted()) {
            gumdrop.shutdown();
        }
    }

    private void send(String data) {
        handler.receive(ByteBuffer.wrap(data.getBytes(StandardCharsets.UTF_8)));
    }

    private void ok(String command) throws Exception {
        tagCounter++;
        String tag = "t" + tagCounter;
        endpoint.clearResponses();
        send(tag + " " + command + "\r\n");
        String line = endpoint.awaitLineStartingWith(tag + " ");
        assertTrue(command + " -> " + line, line.contains(" OK"));
    }

    private void idle() throws Exception {
        endpoint.clearResponses();
        send("idle IDLE\r\n");
        endpoint.awaitLineStartingWith("+");
    }

    private void done() throws Exception {
        send("DONE\r\n");
        endpoint.awaitLineStartingWith("idle OK");
    }

    /** Another session's store, delivering a message. */
    @SuppressWarnings("deprecation")
    private void deliver(String name, String subject) throws Exception {
        MailboxStore store = factory.createStore();
        store.open("editor");
        Mailbox mailbox = store.openMailbox(name, false);
        mailbox.startAppendMessage(EnumSet.noneOf(Flag.class), null);
        mailbox.appendMessageContent(ByteBuffer.wrap(("Subject: " + subject
                + "\r\n\r\nBody of " + subject + "\r\n").getBytes(StandardCharsets.US_ASCII)));
        mailbox.endAppendMessage();
        mailbox.close(false);
        store.close();
    }

    private interface Change {
        void apply(Mailbox mailbox) throws Exception;
    }

    private void elsewhere(Change change, boolean expunge) throws Exception {
        MailboxStore store = factory.createStore();
        store.open("editor");
        Mailbox mailbox = store.openMailbox("INBOX", false);
        change.apply(mailbox);
        mailbox.close(expunge);
        store.close();
    }

    private void flagElsewhere(final Flag flag, boolean expunge) throws Exception {
        elsewhere(new Change() {
            @Override
            public void apply(Mailbox mailbox) throws Exception {
                mailbox.setFlags(1, EnumSet.of(flag), true);
            }
        }, expunge);
    }

    @Test(timeout = 30000)
    public void idleReportsNewMailAsItArrivesWithNoTimer() throws Exception {
        idle();
        assertEquals("no timer to poll with", 0, endpoint.fireTimers());
        deliver("INBOX", "second");
        assertNotNull(endpoint.findLineStartingWith("* 2 EXISTS"));
        done();
        ok("FETCH 2 (BODY.PEEK[])");
        assertNotNull(endpoint.findLineContaining("Body of second"));
    }

    @Test(timeout = 30000)
    public void idleReportsAnExpungeAsItHappens() throws Exception {
        idle();
        flagElsewhere(Flag.DELETED, true);
        assertNotNull(endpoint.findLineStartingWith("* 1 EXPUNGE"));
        done();
    }

    @Test(timeout = 30000)
    public void idleReportsAFlagChangeAndTheMessageCanStillBeRead() throws Exception {
        idle();
        flagElsewhere(Flag.FLAGGED, false);
        String line = endpoint.findLineStartingWith("* 1 FETCH");
        assertNotNull(line);
        assertTrue(line, line.contains("\\Flagged"));
        done();
        ok("FETCH 1 (BODY.PEEK[])");
        assertNotNull(endpoint.findLineContaining("Body of first"));
    }

    @Test(timeout = 30000)
    public void changesMadeBetweenCommandsWaitForOneThatMayReportThem() throws Exception {
        deliver("INBOX", "second");
        assertNull("nothing unasked outside IDLE", endpoint.findLineContaining("EXISTS"));
        ok("FETCH 1 (FLAGS)");
        assertNull(endpoint.findLineContaining("EXISTS"));
        ok("NOOP");
        assertNotNull(endpoint.findLineStartingWith("* 2 EXISTS"));
        ok("NOOP");
        assertNull("told once", endpoint.findLineContaining("EXISTS"));
    }

    @Test(timeout = 30000)
    public void changesAlreadyWaitingAreReportedWhenIdleBegins() throws Exception {
        deliver("INBOX", "second");
        idle();
        assertNotNull(endpoint.findLineStartingWith("* 2 EXISTS"));
        done();
    }

    @Test(timeout = 30000)
    public void theSessionsOwnChangesAreNotReportedTwice() throws Exception {
        ok("STORE 1 +FLAGS (\\Flagged)");
        ok("NOOP");
        assertNull(endpoint.findLineContaining("FETCH"));
        assertNull(endpoint.findLineContaining("EXISTS"));
    }

    @Test(timeout = 30000)
    public void changesToAnotherMailboxSayNothingAboutThisOne() throws Exception {
        ok("CREATE Other");
        idle();
        deliver("Other", "elsewhere");
        assertNull(endpoint.findLineContaining("EXISTS"));
        done();
    }

    @Test(timeout = 30000)
    public void removalReservedElsewhereIsAnsweredAsInUse() throws Exception {
        MailboxStore store = factory.createStore();
        store.open("editor");
        Mailbox held = store.openMailbox("INBOX", false);
        assertTrue(held.reserveRemoval());
        ok("CREATE Other");
        ok("STORE 1 +FLAGS (\\Deleted)");
        endpoint.clearResponses();
        send("e1 EXPUNGE\r\n");
        String line = endpoint.awaitLineStartingWith("e1 ");
        assertTrue(line, line.startsWith("e1 NO [INUSE]"));
        endpoint.clearResponses();
        send("m1 MOVE 1 Other\r\n");
        line = endpoint.awaitLineStartingWith("m1 ");
        assertTrue(line, line.startsWith("m1 NO"));
        ok("STATUS Other (MESSAGES)");
        assertNotNull("no copy left behind", endpoint.findLineContaining("MESSAGES 0"));
        // closing succeeds, leaving the message for later
        ok("CLOSE");
        assertEquals(1, held.getMessageCount());
        held.close(false);
        store.close();
    }

    private static final class AcceptingRealm implements SynchronousRealm {
        private final String user;
        private final String pass;
        private static final Set<SaslMechanism> SUPPORTED =
                Collections.unmodifiableSet(
                        EnumSet.of(SaslMechanism.PLAIN, SaslMechanism.LOGIN));

        AcceptingRealm(String user, String pass) {
            this.user = user;
            this.pass = pass;
        }


        @Override
        public Set<SaslMechanism> getSupportedSASLMechanisms() {
            return SUPPORTED;
        }

        @Override
        public boolean passwordMatch(String username, String password) {
            return user.equals(username) && pass.equals(password);
        }

        @Override
        public String getDigestHA1(String username, String realmName) {
            return null;
        }


        @Override
        public boolean isUserInRole(String username, String role) {
            return false;
        }
    }
}
