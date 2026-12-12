/*
 * ImapDeflateLayerTest.java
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

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import org.bluezoo.gumdrop.Gumdrop;
import org.bluezoo.gumdrop.tls.TlsConfig;
import org.bluezoo.gumdrop.testsupport.TestCertificates;
import org.bluezoo.gumdrop.mailbox.maildir.MaildirMailboxFactory;
import org.bluezoo.gumdrop.testsupport.RecordingStubEndpoint;
import org.bluezoo.gumdrop.testsupport.TestGumdrop;
import org.bluezoo.gumdrop.testsupport.memfs.MemoryFileSystem;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * How many guesses a connection gets, and in what order commands run while
 * one is being checked. The realm's answers are held back and released by
 * the test, so a pipelined batch can be seen to wait for each answer.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class ImapLoginThrottlingTest {

    private MemoryFileSystem mem;
    private Gumdrop gumdrop;
    private TestGumdrop.QueuedExecutor work;
    private ImapListener listener;
    private ImapProtocolHandler handler;
    private RecordingStubEndpoint endpoint;
    private final List<Runnable> onLoop = new ArrayList<Runnable>();
    private HoldingRealm realm;

    /**
     * A realm that answers a password check only when the test says so, as a
     * realm backed by a database or another service does.
     */
    private static final class HoldingRealm
            extends IMAPSessionCoverageTest.AcceptingRealm {
        private final List<Runnable> held = new ArrayList<Runnable>();
        int checks;

        HoldingRealm() {
            super("editor", "editor");
        }

        @Override
        public void passwordMatch(final String username, final String password,
                final org.bluezoo.gumdrop.auth.RealmCallback<Boolean> callback) {
            checks++;
            held.add(new Runnable() {
                @Override
                public void run() {
                    callback.completed(Boolean.valueOf(
                            passwordMatch(username, password)));
                }
            });
        }

        int pending() {
            return held.size();
        }

        boolean releaseOne() {
            if (held.isEmpty()) {
                return false;
            }
            held.remove(0).run();
            return true;
        }
    }

    @Before
    public void setUp() throws Exception {
        mem = MemoryFileSystem.create();
        work = new TestGumdrop.QueuedExecutor();
        gumdrop = TestGumdrop.create(work);
        Path mailRoot = mem.getPath("/maildir");
        Path userDir = mailRoot.resolve("editor");
        Files.createDirectories(userDir.resolve("cur"));
        Files.createDirectories(userDir.resolve("new"));
        Files.createDirectories(userDir.resolve("tmp"));
        listener = new ImapListener();
        realm = new HoldingRealm();
        listener.realm(realm);
        listener.mailboxFactory(new MaildirMailboxFactory(mailRoot));
        listener.allowPlaintextLogin(true);
    }

    private void connect() {
        connect(false);
    }

    private void connect(boolean secure) {
        handler = new ImapProtocolHandler(listener);
        endpoint = new RecordingStubEndpoint(143) {
            @Override
            public void execute(Runnable task) {
                onLoop.add(task);
            }
        };
        endpoint.setSecure(secure);
        endpoint.setSelectorLoop(gumdrop.nextWorkerLoop());
        handler.connected(endpoint);
    }

    @After
    public void tearDown() throws Exception {
        if (gumdrop != null && gumdrop.isStarted()) {
            gumdrop.shutdown();
        }
    }

    /** What the handler left unconsumed, which the transport offers again. */
    private ByteBuffer leftover;

    private void send(String data) {
        ByteBuffer fresh = ByteBuffer.wrap(data.getBytes(StandardCharsets.US_ASCII));
        ByteBuffer in = fresh;
        if (leftover != null) {
            in = ByteBuffer.allocate(leftover.remaining() + fresh.remaining());
            in.put(leftover);
            in.put(fresh);
            in.flip();
            leftover = null;
        }
        handler.receive(in);
        if (in.hasRemaining()) {
            leftover = in;
        }
    }

    /** Runs all storage work and loop tasks until none is left. */
    private void settle() {
        boolean progress;
        do {
            progress = false;
            while (work.runOne()) {
                progress = true;
            }
            while (!onLoop.isEmpty()) {
                onLoop.remove(0).run();
                progress = true;
            }
        } while (progress);
    }

    /** As {@link #settle()}, answering each held password check in turn. */
    private void settleAnswering() {
        do {
            settle();
        } while (realm.releaseOne());
    }

    private int count(String fragment) {
        int n = 0;
        List<String> lines = endpoint.getResponses();
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).contains(fragment)) {
                n++;
            }
        }
        return n;
    }

    private static String wrongLogins(int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            sb.append("g").append(i).append(" LOGIN editor wrong").append(i)
                    .append("\r\n");
        }
        return sb.toString();
    }

    @Test(timeout = 20000)
    public void pipelinedGuessesWaitForEachAnswer() throws Exception {
        listener.maxLoginAttempts(0);
        connect();
        send(wrongLogins(20));
        settle();
        assertEquals("only the first guess is being checked", 1, realm.pending());
        settleAnswering();
        assertEquals("every guess is still answered, in turn", 20,
                count("[AUTHENTICATIONFAILED]"));
        assertEquals("and was checked once", 20, realm.checks);
    }

    @Test(timeout = 20000)
    public void aLockoutHoldsAgainstGuessesAlreadySent() throws Exception {
        listener.maxLoginAttempts(0);
        listener.maxAuthFailures(3);
        connect();
        send(wrongLogins(10));
        settleAnswering();
        assertEquals("three guesses are checked", 3,
                count("[AUTHENTICATIONFAILED]"));
        assertEquals("the rest meet the lockout", 7, count("[UNAVAILABLE]"));
    }

    @Test(timeout = 20000)
    public void aConnectionIsClosedAfterTooManyFailedLogins() throws Exception {
        listener.maxLoginAttempts(3);
        connect();
        send(wrongLogins(10));
        settleAnswering();
        assertEquals("only the allowed guesses are answered", 3,
                count("[AUTHENTICATIONFAILED]"));
        assertNotNull("the client is told why",
                endpoint.findLineStartingWith("* BYE"));
        assertFalse("and the connection is closed", endpoint.isOpen());
    }

    @Test(timeout = 20000)
    public void theDefaultLimitIsFive() throws Exception {
        connect();
        send(wrongLogins(10));
        settleAnswering();
        assertEquals(5, count("[AUTHENTICATIONFAILED]"));
        assertFalse(endpoint.isOpen());
    }

    @Test(timeout = 20000)
    public void zeroMeansNoLimit() throws Exception {
        listener.maxLoginAttempts(0);
        connect();
        for (int i = 0; i < 12; i++) {
            send("g" + i + " LOGIN editor wrong\r\n");
            settleAnswering();
        }
        assertEquals(12, count("[AUTHENTICATIONFAILED]"));
        assertTrue(endpoint.isOpen());
    }

    @Test(timeout = 20000)
    public void failedSaslAttemptsCountToo() throws Exception {
        listener.maxLoginAttempts(2);
        connect(true);
        for (int i = 0; i < 3 && endpoint.isOpen(); i++) {
            // base64 of "\0editor\0wrong"
            send("s" + i + " AUTHENTICATE PLAIN AGVkaXRvcgB3cm9uZw==\r\n");
            settleAnswering();
        }
        assertEquals(2, count("[AUTHENTICATIONFAILED]"));
        assertFalse(endpoint.isOpen());
    }

    @Test(timeout = 20000)
    public void commandsBehindALoginRunAfterItInOrder() throws Exception {
        connect();
        send("a1 LOGIN editor editor\r\na2 SELECT INBOX\r\na3 NOOP\r\n");
        settleAnswering();
        String l1 = endpoint.findLineStartingWith("a1 ");
        String l2 = endpoint.findLineStartingWith("a2 ");
        String l3 = endpoint.findLineStartingWith("a3 ");
        assertNotNull(endpoint.getResponses().toString(), l1);
        assertTrue(l1, l1.contains(" OK"));
        assertNotNull(endpoint.getResponses().toString(), l2);
        assertTrue("SELECT found the store the login opened: " + l2,
                l2.contains(" OK"));
        assertNotNull(l3);
        assertTrue(l3, l3.contains(" OK"));
        List<String> lines = endpoint.getResponses();
        assertTrue("replies come in the order of the commands",
                lines.indexOf(l1) < lines.indexOf(l2)
                && lines.indexOf(l2) < lines.indexOf(l3));
    }

    @Test(timeout = 20000)
    public void aCommandSplitBehindALoginIsNotLost() throws Exception {
        connect();
        send("a1 LOGIN editor editor\r\na2 NO");
        send("OP\r\n");
        settleAnswering();
        String l2 = endpoint.findLineStartingWith("a2 ");
        assertNotNull(endpoint.getResponses().toString(), l2);
        assertTrue(l2, l2.contains(" OK"));
    }

    @Test(timeout = 20000)
    public void aTooLongLineOutsideAnExchangeIsRecoveredFrom() throws Exception {
        listener.maxLineLength(64);
        connect(true);
        StringBuilder longLine = new StringBuilder("a1 NOOP ");
        for (int i = 0; i < 300; i++) {
            longLine.append('A');
        }
        send(longLine + "\r\n");
        settleAnswering();
        send("a2 NOOP\r\n");
        settleAnswering();
        String noop = endpoint.findLineStartingWith("a2 ");
        assertNotNull(endpoint.getResponses().toString(), noop);
        assertTrue(noop, noop.contains(" OK"));
    }

    @Test(timeout = 20000)
    public void whatFollowsStartTlsInTheClearIsNotRunWhenItWasHeldBack()
            throws Exception {
        listener.tls(TlsConfig.credentials(TestCertificates.ec256().credentials()));
        connect();
        // the first guess holds the rest back; once answered, the held
        // STARTTLS runs and the command that came after it in the clear
        // must be dropped, not run as if TLS had protected it
        send("g0 LOGIN editor wrong\r\na1 STARTTLS\r\na2 LOGIN editor editor\r\n");
        settleAnswering();
        assertNotNull(endpoint.getResponses().toString(),
                endpoint.findLineStartingWith("a1 OK"));
        assertEquals("nothing sent in the clear after STARTTLS is run",
                null, endpoint.findLineStartingWith("a2 "));
        assertEquals("and it is not checked against the realm", 1, realm.checks);
    }

    @Test(timeout = 20000)
    public void aTooLongFirstWordIsRecoveredFrom() throws Exception {
        listener.maxLineLength(64);
        connect(true);
        StringBuilder longLine = new StringBuilder();
        for (int i = 0; i < 300; i++) {
            longLine.append('A');
        }
        send(longLine + "\r\n");
        settleAnswering();
        send("a2 NOOP\r\n");
        settleAnswering();
        String noop = endpoint.findLineStartingWith("a2 ");
        assertNotNull(endpoint.getResponses().toString(), noop);
        assertTrue(noop, noop.contains(" OK"));
    }

    @Test(timeout = 20000)
    public void aTooLongLineEndsASaslExchange() throws Exception {
        listener.maxLineLength(64);
        connect(true);
        send("a1 AUTHENTICATE LOGIN\r\n");
        settleAnswering();
        StringBuilder longLine = new StringBuilder();
        for (int i = 0; i < 300; i++) {
            longLine.append('A');
        }
        send(longLine + "\r\n");
        settleAnswering();
        String reply = endpoint.findLineStartingWith("a1 ");
        assertNotNull("the exchange is answered under its own tag: "
                + endpoint.getResponses(), reply);
        assertTrue(reply, reply.contains(" BAD") || reply.contains(" NO"));
        send("a2 NOOP\r\n");
        settleAnswering();
        String noop = endpoint.findLineStartingWith("a2 ");
        assertNotNull(endpoint.getResponses().toString(), noop);
        assertTrue("the next line is a command again: " + noop,
                noop.contains(" OK"));
    }
}
