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
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

import java.io.ByteArrayOutputStream;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import org.bluezoo.gumdrop.Gumdrop;
import org.bluezoo.gumdrop.testsupport.TestGumdrop;
import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.auth.Realm;
import org.bluezoo.gumdrop.auth.SaslMechanism;
import org.bluezoo.gumdrop.testsupport.TestGumdrop.QueuedExecutor;
import org.bluezoo.gumdrop.mailbox.Mailbox;
import org.bluezoo.gumdrop.mailbox.MailboxFactory;
import org.bluezoo.gumdrop.mailbox.MailboxStore;
import org.bluezoo.gumdrop.mailbox.maildir.MaildirMailboxFactory;
import org.bluezoo.gumdrop.testsupport.RecordingStubEndpoint;
import org.bluezoo.gumdrop.testsupport.memfs.MemoryFileSystem;

import static org.junit.Assert.*;


/**
 * RFC 4978 COMPRESS: the stream is raw DEFLATE, and a little compressed input
 * may neither hold the event loop nor pile up in memory.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class ImapCompressLimitsTest {

    private static final int COMMANDS = 40000;

    private final QueuedExecutor storage = new QueuedExecutor();
    private org.bluezoo.gumdrop.Gumdrop gumdrop;
    private ImapProtocolHandler handler;
    private RecordingStubEndpoint endpoint;
    private final Deflater client = new Deflater(Deflater.DEFAULT_COMPRESSION, true);
    private final Inflater server = new Inflater(true);
    private final StringBuilder received = new StringBuilder();
    private int answered;

    @Before
    public void setUp() throws Exception {
        MemoryFileSystem mem = MemoryFileSystem.create();
        gumdrop = TestGumdrop.create(storage);
        Path root = mem.getPath("/maildir");
        for (String part : new String[] { "cur", "new", "tmp" }) {
            Files.createDirectories(root.resolve("editor").resolve(part));
        }
        ImapListener listener = new ImapListener();
        listener.realm(new AcceptingRealm("editor", "editor"));
        listener.mailboxFactory(new MaildirMailboxFactory(root));
        listener.allowPlaintextLogin(true);
        handler = new ImapProtocolHandler(listener);
        endpoint = new RecordingStubEndpoint(143);
        endpoint.setSelectorLoop(gumdrop.nextWorkerLoop());
        handler.connected(endpoint);
        for (String command : new String[] { "a LOGIN editor editor", "c COMPRESS DEFLATE" }) {
            handler.receive(ByteBuffer.wrap((command + "\r\n")
                    .getBytes(StandardCharsets.US_ASCII)));
            storage.runAll();
        }
        endpoint.setSendFilter(new RecordingStubEndpoint.SendFilter() {
            @Override
            public byte[] filter(byte[] outbound) {
                read(outbound);
                return new byte[0];
            }
        });
    }

    @After
    public void tearDown() {
        client.end();
        server.end();
        gumdrop.shutdown();
    }

    /** Inflates what the server sent and counts the NOOP replies. */
    private void read(byte[] outbound) {
        server.setInput(outbound);
        byte[] plain = new byte[4096];
        try {
            for (int n = server.inflate(plain); n > 0; n = server.inflate(plain)) {
                received.append(new String(plain, 0, n, StandardCharsets.US_ASCII));
            }
        } catch (DataFormatException e) {
            throw new AssertionError("the reply is not raw DEFLATE: " + e.getMessage());
        }
        for (int end = received.indexOf("\r\n"); end >= 0; end = received.indexOf("\r\n")) {
            if (received.substring(0, end).startsWith("n OK")) {
                answered++;
            }
            received.delete(0, end + 2);
        }
    }

    private void send(String plain) {
        client.setInput(plain.getBytes(StandardCharsets.US_ASCII));
        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        int n;
        do {
            n = client.deflate(chunk, 0, chunk.length, Deflater.SYNC_FLUSH);
            wire.write(chunk, 0, n);
        } while (n == chunk.length);
        handler.receive(ByteBuffer.wrap(wire.toByteArray()));
    }

    private static String noops() {
        StringBuilder sb = new StringBuilder(COMMANDS * 8);
        for (int i = 0; i < COMMANDS; i++) {
            sb.append("n NOOP\r\n");
        }
        return sb.toString();
    }

    private void drain() {
        int turns = 0;
        do {
            storage.runAll();
        } while ((endpoint.fireTimers() > 0 || storage.pendingCount() > 0) && ++turns < 10000);
    }

    @Test(timeout = 30000)
    public void theStreamIsRawDeflate() {
        send("n NOOP\r\n");
        drain();
        assertEquals(1, answered);
    }

    @Test(timeout = 60000)
    public void aLargeExpansionIsWorkedOffOverSeveralTurns() {
        send(noops());
        assertTrue("answered at once: " + answered, answered < 20000);
        drain();
        assertEquals(COMMANDS, answered);
        assertTrue(endpoint.isOpen());
    }

    @Test(timeout = 60000)
    public void inputBehindAWaitingCommandStaysCompressed() {
        send("s STATUS INBOX (MESSAGES)\r\n" + noops());
        assertTrue("held " + handler.heldBytes(), handler.heldBytes() < 64 * 1024);
        assertEquals(0, answered);
        drain();
        assertEquals(COMMANDS, answered);
        assertTrue(endpoint.isOpen());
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
