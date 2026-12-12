/*
 * MaildirMailboxTest.java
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

package org.bluezoo.gumdrop.mailbox;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.CompletionHandler;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import org.bluezoo.gumdrop.mailbox.maildir.MaildirMailboxFactory;
import org.bluezoo.gumdrop.mailbox.mbox.MboxMailboxFactory;

import static org.junit.Assert.*;

/**
 * The stores tell their listeners of what they change, so that nothing has to
 * look for changes: one store of a factory makes them and a listener on
 * another hears of them.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class MailboxChangeEventsTest {

    private static final String MESSAGE = "Subject: x\r\n\r\nBody\r\n";

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    /** Keeps what it is told. */
    private static final class Heard implements MailboxListener {
        final List<MailboxChange> changes = new ArrayList<MailboxChange>();

        @Override
        public synchronized void mailboxChanged(MailboxChange change) {
            changes.add(change);
        }

        synchronized MailboxChange only(MailboxChange.Type type) {
            assertEquals(changes.toString(), 1, changes.size());
            MailboxChange change = changes.remove(0);
            assertEquals(type, change.getType());
            return change;
        }

        synchronized void nothing() {
            assertTrue(changes.toString(), changes.isEmpty());
        }
    }

    private MailboxFactory maildir() throws IOException {
        Path root = folder.newFolder("maildir").toPath();
        for (String user : new String[] {"ann", "bob"}) {
            for (String sub : new String[] {"cur", "new", "tmp"}) {
                Files.createDirectories(root.resolve(user).resolve(sub));
            }
        }
        return new MaildirMailboxFactory(root);
    }

    private MailboxFactory mbox() throws IOException {
        return new MboxMailboxFactory(folder.newFolder("mbox").toPath());
    }

    private static MailboxStore open(MailboxFactory factory, String user) throws IOException {
        MailboxStore store = factory.createStore();
        store.open(user);
        return store;
    }

    private static ByteBuffer message() {
        return ByteBuffer.wrap(MESSAGE.getBytes(StandardCharsets.US_ASCII));
    }

    @SuppressWarnings("deprecation")
    private static void appendBlocking(Mailbox mailbox) throws IOException {
        mailbox.startAppendMessage(EnumSet.noneOf(Flag.class), null);
        mailbox.appendMessageContent(message());
        mailbox.endAppendMessage();
    }

    private static void appendAsync(Mailbox mailbox) throws Exception {
        final AsyncMessageWriter writer = mailbox.openAsyncAppend(null, null);
        final CountDownLatch written = new CountDownLatch(1);
        writer.write(message(), new CompletionHandler<Integer, ByteBuffer>() {
            @Override
            public void completed(Integer n, ByteBuffer src) {
                written.countDown();
            }

            @Override
            public void failed(Throwable t, ByteBuffer src) {
                written.countDown();
            }
        });
        assertTrue(written.await(20, TimeUnit.SECONDS));
        final CountDownLatch finished = new CountDownLatch(1);
        final Throwable[] failure = new Throwable[1];
        writer.finish(new CompletionHandler<Long, Void>() {
            @Override
            public void completed(Long uid, Void v) {
                finished.countDown();
            }

            @Override
            public void failed(Throwable t, Void v) {
                failure[0] = t;
                finished.countDown();
            }
        });
        assertTrue(finished.await(20, TimeUnit.SECONDS));
        assertNull(failure[0]);
    }

    /** Appends both ways and expunges, which every backend does. */
    private void addAndExpunge(MailboxFactory factory) throws Exception {
        MailboxStore watching = open(factory, "ann");
        Heard heard = new Heard();
        watching.addListener(heard);

        MailboxStore other = open(factory, "ann");
        Mailbox inbox = other.openMailbox("INBOX", false);
        appendBlocking(inbox);
        MailboxChange added = heard.only(MailboxChange.Type.MESSAGE_ADDED);
        assertEquals("INBOX", added.getMailboxName());
        assertEquals(inbox.getUniqueId(1), added.getUniqueId());

        appendAsync(inbox);
        assertEquals(inbox.getUniqueId(2),
                heard.only(MailboxChange.Type.MESSAGE_ADDED).getUniqueId());

        String first = inbox.getUniqueId(1);
        inbox.deleteMessage(1);
        heard.nothing();
        inbox.close(true);
        assertEquals(first,
                heard.only(MailboxChange.Type.MESSAGE_EXPUNGED).getUniqueId());
    }

    private void mailboxesAndSubscriptions(MailboxFactory factory) throws Exception {
        MailboxStore watching = open(factory, "ann");
        Heard heard = new Heard();
        watching.addListener(heard);
        MailboxStore other = open(factory, "ann");

        other.createMailbox("Work");
        assertEquals("Work",
                heard.only(MailboxChange.Type.MAILBOX_CREATED).getMailboxName());
        other.subscribe("Work");
        assertEquals("Work", heard.only(MailboxChange.Type.SUBSCRIBED).getMailboxName());
        other.unsubscribe("Work");
        assertEquals("Work", heard.only(MailboxChange.Type.UNSUBSCRIBED).getMailboxName());
        other.renameMailbox("Work", "Play");
        MailboxChange renamed = heard.only(MailboxChange.Type.MAILBOX_RENAMED);
        assertEquals("Work", renamed.getMailboxName());
        assertEquals("Play", renamed.getNewName());
        other.deleteMailbox("Play");
        assertEquals("Play",
                heard.only(MailboxChange.Type.MAILBOX_DELETED).getMailboxName());
    }

    @Test(timeout = 60000)
    public void maildirTellsOfMessagesAddedAndExpunged() throws Exception {
        addAndExpunge(maildir());
    }

    @Test(timeout = 60000)
    public void mboxTellsOfMessagesAddedAndExpunged() throws Exception {
        addAndExpunge(mbox());
    }

    @Test
    public void maildirTellsOfMailboxesAndSubscriptions() throws Exception {
        mailboxesAndSubscriptions(maildir());
    }

    @Test
    public void mboxTellsOfMailboxesAndSubscriptions() throws Exception {
        mailboxesAndSubscriptions(mbox());
    }

    @Test
    public void maildirTellsOfFlagChangesAndOnlyOfRealOnes() throws Exception {
        MailboxFactory factory = maildir();
        MailboxStore watching = open(factory, "ann");
        Mailbox inbox = open(factory, "ann").openMailbox("INBOX", false);
        appendBlocking(inbox);
        Heard heard = new Heard();
        watching.addListener(heard);

        inbox.setFlags(1, EnumSet.of(Flag.SEEN), true);
        MailboxChange change = heard.only(MailboxChange.Type.FLAGS_CHANGED);
        assertEquals(inbox.getUniqueId(1), change.getUniqueId());
        assertEquals(EnumSet.of(Flag.SEEN), change.getFlags());
        inbox.setFlags(1, EnumSet.of(Flag.SEEN), true);
        inbox.replaceFlags(1, EnumSet.of(Flag.SEEN));
        heard.nothing();
        inbox.replaceFlags(1, EnumSet.of(Flag.FLAGGED));
        assertEquals(EnumSet.of(Flag.FLAGGED),
                heard.only(MailboxChange.Type.FLAGS_CHANGED).getFlags());
    }

    @Test
    public void aListenerHearsOnlyItsOwnUsersMail() throws Exception {
        MailboxFactory factory = maildir();
        Heard bob = new Heard();
        open(factory, "bob").addListener(bob);
        open(factory, "ann").createMailbox("Private");
        bob.nothing();
    }

    @Test
    public void aRemovedListenerAndAClosedStoreHearNothing() throws Exception {
        MailboxFactory factory = maildir();
        MailboxStore removed = open(factory, "ann");
        Heard one = new Heard();
        removed.addListener(one);
        removed.removeListener(one);
        removed.removeListener(one);
        MailboxStore closed = open(factory, "ann");
        Heard two = new Heard();
        closed.addListener(two);
        closed.close();
        open(factory, "ann").createMailbox("Work");
        one.nothing();
        two.nothing();
    }

    @Test
    public void aListenerThatThrowsHarmsNeitherTheChangeNorTheOthers() throws Exception {
        MailboxFactory factory = maildir();
        MailboxStore store = open(factory, "ann");
        store.addListener(new MailboxListener() {
            @Override
            public void mailboxChanged(MailboxChange change) {
                throw new IllegalStateException("broken listener");
            }
        });
        Heard heard = new Heard();
        store.addListener(heard);
        store.createMailbox("Work");
        heard.only(MailboxChange.Type.MAILBOX_CREATED);
        assertTrue(store.listMailboxes("", "*").contains("Work"));
    }

    @Test(expected = IOException.class)
    public void aStoreThatIsNotOpenTakesNoListener() throws Exception {
        maildir().createStore().addListener(new Heard());
    }

}
