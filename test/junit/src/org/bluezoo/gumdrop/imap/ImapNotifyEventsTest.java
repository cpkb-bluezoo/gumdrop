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
 * RFC 5465 NOTIFY driven by the store's change events: nothing polls, only
 * the mailbox that changed is looked at, and that off the event loop.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class ImapNotifyEventsTest {

    private MemoryFileSystem mem;
    private Gumdrop gumdrop;
    private QueuedExecutor storage;
    private ImapListener listener;
    private ImapProtocolHandler handler;
    private RecordingStubEndpoint endpoint;
    private int tagCounter;
    private int opens;
    private int lists;
    private MailboxFactory direct;

    @Before
    public void setUp() throws Exception {
        mem = MemoryFileSystem.create();
        storage = new QueuedExecutor();
        gumdrop = TestGumdrop.create(storage);
        Path mailRoot = mem.getPath("/maildir");
        Path userDir = mailRoot.resolve("editor");
        Files.createDirectories(userDir.resolve("cur"));
        Files.createDirectories(userDir.resolve("new"));
        Files.createDirectories(userDir.resolve("tmp"));
        listener = new ImapListener();
        listener.realm(new AcceptingRealm("editor", "editor"));
        direct = new MaildirMailboxFactory(mailRoot);
        listener.mailboxFactory(counting(direct));
        listener.allowPlaintextLogin(true);
        handler = new ImapProtocolHandler(listener);
        endpoint = new RecordingStubEndpoint(143);
        endpoint.setSelectorLoop(gumdrop.nextWorkerLoop());
        handler.connected(endpoint);
        ok("LOGIN editor editor");
        ok("CREATE Alpha");
        ok("CREATE Beta");
        ok("CREATE Gamma");
        ok("ENABLE NOTIFY");
    }

    @After
    public void tearDown() throws Exception {
        if (gumdrop != null && gumdrop.isStarted()) {
            gumdrop.shutdown();
        }
    }

    private MailboxFactory counting(final MailboxFactory factory) {
        return new MailboxFactory() {
            @Override
            public MailboxStore createStore() {
                final MailboxStore store = factory.createStore();
                InvocationHandler h = new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args)
                            throws Throwable {
                        if ("openMailbox".equals(method.getName())) {
                            opens++;
                        } else if ("listMailboxes".equals(method.getName())) {
                            lists++;
                        }
                        try {
                            return method.invoke(store, args);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    }
                };
                return (MailboxStore) Proxy.newProxyInstance(MailboxStore.class.getClassLoader(),
                        new Class<?>[] {MailboxStore.class}, h);
            }
        };
    }

    private void send(String data) {
        handler.receive(ByteBuffer.wrap(data.getBytes(StandardCharsets.UTF_8)));
    }

    private void ok(String command) {
        tagCounter++;
        String tag = "t" + tagCounter;
        endpoint.clearResponses();
        send(tag + " " + command + "\r\n");
        storage.runAll();
        String line = endpoint.findLineStartingWith(tag + " ");
        assertNotNull(command, line);
        assertTrue(command + " -> " + line, line.contains(" OK"));
    }

    /** Delivers a message behind the session's back, as another program would. */
    @SuppressWarnings("deprecation")
    private void append(String name) throws Exception {
        MailboxStore store = direct.createStore();
        store.open("editor");
        Mailbox mailbox = store.openMailbox(name, false);
        mailbox.startAppendMessage(null, null);
        mailbox.appendMessageContent(ByteBuffer.wrap(
                "Subject: x\r\n\r\nBody\r\n".getBytes(StandardCharsets.US_ASCII)));
        mailbox.endAppendMessage();
        mailbox.close(false);
        store.close();
    }

    private static final String SET_PERSONAL =
            "NOTIFY SET (personal (MessageNew MessageExpunge))";

    private void watching(String command) {
        ok(command);
        endpoint.clearResponses();
        opens = 0;
        lists = 0;
    }

    private MailboxStore elsewhere() throws Exception {
        MailboxStore store = direct.createStore();
        store.open("editor");
        return store;
    }

    @Test(timeout = 30000)
    public void nothingIsPolled() {
        watching(SET_PERSONAL);
        assertEquals(0, endpoint.fireTimers());
        assertEquals(0, storage.pendingCount());
    }

    @Test(timeout = 30000)
    public void aDeliveryIsReportedByOpeningOnlyThatMailbox() throws Exception {
        watching(SET_PERSONAL);
        append("Beta");
        assertEquals("nothing opened on the loop", 0, opens);
        storage.runAll();
        assertNotNull(endpoint.findLineContaining("STATUS Beta (MESSAGES 1"));
        assertEquals(1, opens);
        assertEquals(0, lists);
    }

    @Test(timeout = 30000)
    public void deliveriesWaitingTogetherAreOneLook() throws Exception {
        watching(SET_PERSONAL);
        append("Beta");
        append("Beta");
        append("Beta");
        storage.runAll();
        assertNotNull(endpoint.findLineContaining("STATUS Beta (MESSAGES 3"));
        assertTrue("opened " + opens, opens <= 2);
    }

    @Test(timeout = 30000)
    public void aMailboxTheFilterDoesNotNameIsNotReported() throws Exception {
        watching("NOTIFY SET (mailboxes (Alpha) (MessageNew MessageExpunge))");
        append("Beta");
        storage.runAll();
        assertNull(endpoint.findLineContaining("STATUS"));
        assertEquals(0, opens);
    }

    @Test(timeout = 30000)
    public void theSelectedMailboxIsReportedWithoutIdle() throws Exception {
        ok("SELECT INBOX");
        watching("NOTIFY SET (selected (MessageNew MessageExpunge))");
        append("INBOX");
        storage.runAll();
        assertNotNull(endpoint.findLineStartingWith("* 1 EXISTS"));
    }

    @Test(timeout = 30000)
    public void mailboxesCreatedRenamedAndDeletedAreListed() throws Exception {
        watching("NOTIFY SET (personal (MailboxName))");
        MailboxStore store = elsewhere();
        store.createMailbox("Delta");
        storage.runAll();
        assertNotNull(endpoint.findLineStartingWith("* LIST () \"/\" Delta"));
        store.renameMailbox("Delta", "Epsilon");
        storage.runAll();
        String renamed = endpoint.findLineContaining("OLDNAME");
        assertNotNull(renamed);
        assertTrue(renamed, renamed.contains("Epsilon") && renamed.contains("Delta"));
        store.deleteMailbox("Epsilon");
        storage.runAll();
        assertNotNull(endpoint.findLineStartingWith("* LIST (\\NonExistent) \"/\" Epsilon"));
    }

    @Test(timeout = 30000)
    public void subscriptionChangesAreListed() throws Exception {
        watching("NOTIFY SET (personal (SubscriptionChange))");
        MailboxStore store = elsewhere();
        store.subscribe("Alpha");
        storage.runAll();
        assertNotNull(endpoint.findLineStartingWith("* LIST (\\Subscribed) \"/\" Alpha"));
        endpoint.clearResponses();
        store.unsubscribe("Alpha");
        storage.runAll();
        assertNotNull(endpoint.findLineStartingWith("* LIST () \"/\" Alpha"));
    }

    @Test(timeout = 30000)
    public void nothingIsReportedAfterNotifyNoneOrDisconnect() throws Exception {
        watching(SET_PERSONAL);
        append("Beta");
        handler.disconnected();
        storage.runAll();
        assertNull(endpoint.findLineContaining("STATUS"));
    }

    @Test(timeout = 30000)
    public void theNotifyCommandLooksAtTheMailboxesOffTheEventLoop() {
        opens = 0;
        lists = 0;
        endpoint.clearResponses();
        send("n1 NOTIFY SET STATUS (personal (MessageNew MessageExpunge))\r\n");
        assertEquals(0, opens);
        assertEquals(0, lists);
        assertNull(endpoint.findLineStartingWith("n1 "));
        storage.runAll();
        assertNotNull(endpoint.findLineContaining("STATUS Alpha"));
        assertNotNull(endpoint.findLineStartingWith("n1 OK"));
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
