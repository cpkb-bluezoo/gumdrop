/*
 * POP3MailboxLifecycleTest.java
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

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import org.bluezoo.gumdrop.Gumdrop;
import org.bluezoo.gumdrop.testsupport.RecordingStubEndpoint;
import org.bluezoo.gumdrop.testsupport.TestGumdrop;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * What becomes of a mailbox that is still being opened when the client goes
 * away. The storage work is held back and run by the test.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class POP3MailboxLifecycleTest {

    private Gumdrop gumdrop;
    private TestGumdrop.QueuedExecutor work;
    private POP3ProtocolHandlerTest.StubMailboxFactory factory;
    private Pop3ProtocolHandler handler;
    private RecordingStubEndpoint endpoint;
    // what the endpoint was asked to run on its loop
    private final java.util.List<Runnable> onLoop = new java.util.ArrayList<Runnable>();

    @Before
    public void setUp() throws Exception {
        work = new TestGumdrop.QueuedExecutor();
        gumdrop = TestGumdrop.create(work);
        factory = new POP3ProtocolHandlerTest.StubMailboxFactory();
        POP3ProtocolHandlerTest.TestPOP3Listener listener =
                new POP3ProtocolHandlerTest.TestPOP3Listener();
        listener.realm(new POP3ProtocolHandlerTest.StubRealm());
        listener.mailboxFactory(factory);
        handler = new Pop3ProtocolHandler(listener);
        endpoint = new RecordingStubEndpoint(110) {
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

    private void send(String command) {
        handler.receive(ByteBuffer.wrap((command + "\r\n").getBytes(StandardCharsets.US_ASCII)));
    }

    @Test(timeout = 20000)
    public void aMailboxOpenedAfterTheClientLeftIsClosed() throws Exception {
        send("USER testuser");
        send("PASS testpass");
        // storage work and the loop's answers to it, up to the point where the
        // mailbox has been opened but the loop has not yet been told
        while (factory.lastMailbox == null && (work.runOne() || !onLoop.isEmpty())) {
            if (factory.lastMailbox == null) {
                while (!onLoop.isEmpty()) {
                    onLoop.remove(0).run();
                }
            }
        }
        assertNotNull("the mailbox has been opened", factory.lastMailbox);
        handler.disconnected();
        while (!onLoop.isEmpty()) {
            onLoop.remove(0).run();
        }
        work.runAll();
        while (!onLoop.isEmpty()) {
            onLoop.remove(0).run();
        }
        assertTrue("the store is closed", factory.lastStore.closed);
        assertNotNull(factory.lastMailbox);
        assertTrue("the mailbox is closed", factory.lastMailbox.closed);
        assertEquals("no greeting of success to a client that has gone", false,
                endpoint.findLineStartingWith("+OK Mailbox") != null);
    }
}
