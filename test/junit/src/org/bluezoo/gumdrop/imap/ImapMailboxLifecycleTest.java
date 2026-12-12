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
import org.bluezoo.gumdrop.mailbox.maildir.MaildirMailboxFactory;
import org.bluezoo.gumdrop.testsupport.RecordingStubEndpoint;
import org.bluezoo.gumdrop.testsupport.TestGumdrop;
import org.bluezoo.gumdrop.testsupport.memfs.MemoryFileSystem;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * What becomes of a mailbox or store that is still being opened, or is in
 * use, when the client goes away or runs commands one on top of another. The
 * storage work is held back and run by the test, so each ordering is exact.
 * Every handle opened must be closed, and none closed twice.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class ImapMailboxLifecycleTest {

    private MemoryFileSystem mem;
    private Path userDir;
    private Gumdrop gumdrop;
    private TestGumdrop.QueuedExecutor work;
    private ImapMockMailboxFactory mock;
    private ImapProtocolHandler handler;
    private RecordingStubEndpoint endpoint;
    // what the endpoint was asked to run on its loop
    private final List<Runnable> onLoop = new ArrayList<Runnable>();

    @Before
    public void setUp() throws Exception {
        mem = MemoryFileSystem.create();
        work = new TestGumdrop.QueuedExecutor();
        gumdrop = TestGumdrop.create(work);
        Path mailRoot = mem.getPath("/maildir");
        userDir = mailRoot.resolve("editor");
        Files.createDirectories(userDir.resolve("cur"));
        Files.createDirectories(userDir.resolve("new"));
        Files.createDirectories(userDir.resolve("tmp"));
        mock = new ImapMockMailboxFactory(new MaildirMailboxFactory(mailRoot));
        ImapListener listener = new ImapListener();
        listener.realm(new IMAPSessionCoverageTest.AcceptingRealm(
                "editor", "editor"));
        listener.mailboxFactory(mock);
        listener.allowPlaintextLogin(true);
        handler = new ImapProtocolHandler(listener);
        endpoint = new RecordingStubEndpoint(143) {
            @Override
            public void execute(Runnable task) {
                onLoop.add(task);
            }
        };
        endpoint.setSelectorLoop(gumdrop.nextWorkerLoop());
        handler.connected(endpoint);
    }

    @After
    public void tearDown() throws Exception {
        if (gumdrop != null && gumdrop.isStarted()) {
            gumdrop.shutdown();
        }
    }

    private void send(String data) {
        handler.receive(ByteBuffer.wrap(data.getBytes(StandardCharsets.US_ASCII)));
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

    private void login() {
        send("a1 LOGIN editor editor\r\n");
        settle();
    }

    /** Runs work until a store has been created, stopping before the loop is told. */
    private void untilStoreCreated() {
        while (mock.storeOpens == 0 && (work.runOne() || !onLoop.isEmpty())) {
            if (mock.storeOpens == 0) {
                while (!onLoop.isEmpty()) {
                    onLoop.remove(0).run();
                }
            }
        }
        assertTrue("a store has been created", mock.storeOpens > 0);
    }

    /** Runs work until a mailbox has been opened, stopping before the loop is told. */
    private void untilMailboxOpened() {
        while (mock.mailboxOpens == 0 && (work.runOne() || !onLoop.isEmpty())) {
            if (mock.mailboxOpens == 0) {
                while (!onLoop.isEmpty()) {
                    onLoop.remove(0).run();
                }
            }
        }
        assertTrue("a mailbox has been opened", mock.mailboxOpens > 0);
    }

    private void assertNothingLeaked() {
        assertEquals("every store opened is closed once",
                mock.storeOpens, mock.storeCloses);
        assertEquals("every mailbox opened is closed once",
                mock.mailboxOpens, mock.mailboxCloses);
    }

    @Test(timeout = 20000)
    public void aStoreOpenedAfterTheClientLeftIsClosed() throws Exception {
        send("a1 LOGIN editor editor\r\n");
        untilStoreCreated();
        handler.disconnected();
        settle();
        assertNothingLeaked();
        assertEquals("no tagged reply to a client that has gone", null,
                endpoint.findLineStartingWith("a1 OK"));
    }

    @Test(timeout = 20000)
    public void aMailboxSelectedAfterTheClientLeftIsClosed() throws Exception {
        login();
        send("a2 SELECT INBOX\r\n");
        untilMailboxOpened();
        handler.disconnected();
        settle();
        assertNothingLeaked();
    }

    @Test(timeout = 20000)
    public void pipelinedLoginsDoNotLeakAStore() throws Exception {
        send("a1 LOGIN editor editor\r\na2 LOGIN editor editor\r\n");
        settle();
        handler.disconnected();
        settle();
        assertNothingLeaked();
    }

    @Test(timeout = 20000)
    public void pipelinedSelectsDoNotLeakAMailbox() throws Exception {
        login();
        send("a2 SELECT INBOX\r\na3 SELECT INBOX\r\n");
        settle();
        handler.disconnected();
        settle();
        assertNothingLeaked();
    }

    @Test(timeout = 20000)
    public void anAppendMailboxOpenedAfterTheClientLeftIsClosed() throws Exception {
        login();
        send("a2 APPEND INBOX {100+}\r\n");
        untilMailboxOpened();
        handler.disconnected();
        settle();
        assertNothingLeaked();
    }

    @Test(timeout = 20000)
    public void anAppendLeftHalfWrittenIsAbortedWhenTheClientLeaves() throws Exception {
        login();
        mock.appendMode = ImapMockMailboxFactory.AppendMode.STREAM;
        send("a2 APPEND INBOX {100+}\r\nSubject: half\r\n");
        settle();
        assertTrue("the append has a writer open", mock.lastWriter != null);
        assertEquals("not yet aborted", false, mock.lastWriter.aborted);
        handler.disconnected();
        settle();
        assertNothingLeaked();
        assertTrue("the writer is aborted", mock.lastWriter.aborted);
    }

    @Test(timeout = 20000)
    public void anAppendWhoseWriteFailedClosesItsMailbox() throws Exception {
        login();
        mock.appendMode = ImapMockMailboxFactory.AppendMode.WRITE_FAIL;
        // part of the literal arrives, and is written (and fails), before
        // the rest does
        send("a2 APPEND INBOX {100+}\r\nSubject: half\r\n");
        settle();
        StringBuilder rest = new StringBuilder();
        for (int i = 0; i < 100 - "Subject: half\r\n".length(); i++) {
            rest.append('x');
        }
        send(rest + "\r\n");
        settle();
        assertTrue("the append is refused: " + endpoint.getResponses(),
                endpoint.findLineStartingWith("a2 NO") != null);
        assertEquals("the mailbox the append opened is closed",
                mock.mailboxOpens, mock.mailboxCloses);
        assertTrue("the writer is aborted", mock.lastWriter.aborted);
    }
}
