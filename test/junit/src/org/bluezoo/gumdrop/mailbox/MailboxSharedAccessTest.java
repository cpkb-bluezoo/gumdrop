/*
 * MailboxSharedAccessTest.java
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

package org.bluezoo.gumdrop.mailbox;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;

import org.bluezoo.gumdrop.mailbox.maildir.MaildirMailboxFactory;
import org.bluezoo.gumdrop.mailbox.mbox.MboxMailboxFactory;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Several views of one mailbox at once: delivery is never shut out, a view
 * changes only when it applies a change, and a reservation keeps others from
 * removing messages.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class MailboxSharedAccessTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private final List<MailboxStore> stores = new ArrayList<MailboxStore>();
    private final List<MailboxChange> heard = new ArrayList<MailboxChange>();
    private MailboxFactory factory;

    private void use(boolean mbox) throws IOException {
        factory = mbox ? new MboxMailboxFactory(folder.newFolder("mbox").toPath())
                : new MaildirMailboxFactory(folder.newFolder("maildir").toPath());
        store().addListener(new MailboxListener() {
            @Override
            public void mailboxChanged(MailboxChange change) {
                heard.add(change);
            }
        });
    }

    @After
    public void tearDown() throws IOException {
        for (MailboxStore store : stores) {
            store.close();
        }
    }

    private MailboxStore store() throws IOException {
        MailboxStore store = factory.createStore();
        store.open("editor");
        stores.add(store);
        return store;
    }

    private Mailbox inbox() throws IOException {
        return store().openMailbox("INBOX", false);
    }

    @SuppressWarnings("deprecation")
    private static void append(Mailbox box, String subject) throws IOException {
        box.startAppendMessage(null, null);
        box.appendMessageContent(ByteBuffer.wrap(("Subject: " + subject + "\r\n\r\nbody "
                + subject + "\r\n").getBytes(StandardCharsets.US_ASCII)));
        box.endAppendMessage();
    }

    private void deliver(String subject) throws IOException {
        Mailbox box = inbox();
        append(box, subject);
        box.close(false);
    }

    @SuppressWarnings("deprecation")
    private static String read(Mailbox box, int number) throws IOException {
        ReadableByteChannel channel = box.getMessageContent(number);
        ByteBuffer buffer = ByteBuffer.allocate(4096);
        while (channel.read(buffer) > 0) {
            // to the end
        }
        channel.close();
        return new String(buffer.array(), 0, buffer.position(), StandardCharsets.US_ASCII);
    }

    private void apply(Mailbox box) throws IOException {
        for (MailboxChange change : new ArrayList<MailboxChange>(heard)) {
            box.apply(change);
        }
    }

    private void expunge(Mailbox box, int number) throws IOException {
        box.deleteMessage(number);
        box.expunge();
    }

    private void deliveryWhileOpen() throws IOException {
        deliver("one");
        Mailbox view = inbox();
        deliver("two");
        assertEquals("not until it is applied", 1, view.getMessageCount());
        apply(view);
        assertEquals(2, view.getMessageCount());
        assertTrue(read(view, 2).contains("body two"));
        view.close(false);
    }

    private void removalElsewhere() throws IOException {
        deliver("one");
        deliver("same");
        deliver("same");
        deliver("four");
        Mailbox view = inbox();
        long third = view.getUid(3);
        Mailbox other = inbox();
        expunge(other, 2);
        other.close(false);
        assertEquals("numbers hold still", 4, view.getMessageCount());
        assertTrue(read(view, 4).contains("body four"));
        apply(view);
        assertEquals(3, view.getMessageCount());
        assertEquals("the twin that stayed", third, view.getUid(2));
        assertTrue(read(view, 3).contains("body four"));
        view.close(false);
    }

    private void expungeKeepsUnseenDelivery() throws IOException {
        deliver("one");
        Mailbox view = inbox();
        deliver("two");
        view.deleteMessage(1);
        view.close(true);
        Mailbox after = inbox();
        assertEquals(1, after.getMessageCount());
        assertTrue(read(after, 1).contains("body two"));
        after.close(false);
    }

    private void reservation() throws IOException {
        deliver("one");
        Mailbox holder = inbox();
        Mailbox other = inbox();
        assertTrue(holder.reserveRemoval());
        assertFalse(other.reserveRemoval());
        deliver("two");
        try {
            expunge(other, 1);
            fail("removal is reserved");
        } catch (MailboxInUseException expected) {
            // nothing was removed
        }
        other.close(false);
        Mailbox check = inbox();
        assertEquals(2, check.getMessageCount());
        check.close(false);
        expunge(holder, 1);
        holder.close(false);
        Mailbox next = inbox();
        assertTrue("given up on close", next.reserveRemoval());
        expunge(next, 1);
        next.close(false);
    }

    private void reservedMailboxIsNotMovedAway() throws IOException {
        store().createMailbox("Box");
        Mailbox holder = store().openMailbox("Box", false);
        assertTrue(holder.reserveRemoval());
        try {
            store().renameMailbox("Box", "Elsewhere");
            fail("removal is reserved");
        } catch (MailboxInUseException expected) {
            // the messages stay put
        }
        try {
            store().deleteMailbox("Box");
            fail("removal is reserved");
        } catch (MailboxInUseException expected) {
            // likewise
        }
        holder.close(false);
        store().renameMailbox("Box", "Elsewhere");
    }

    @Test(timeout = 30000)
    public void mboxTakesDeliveryWhileOpen() throws IOException {
        use(true);
        deliveryWhileOpen();
    }

    @Test(timeout = 30000)
    public void maildirTakesDeliveryWhileOpen() throws IOException {
        use(false);
        deliveryWhileOpen();
    }

    @Test(timeout = 30000)
    public void mboxViewHoldsStillUntilToldOfARemoval() throws IOException {
        use(true);
        removalElsewhere();
    }

    @Test(timeout = 30000)
    public void mboxExpungeKeepsADeliveryItNeverSaw() throws IOException {
        use(true);
        expungeKeepsUnseenDelivery();
    }

    @Test(timeout = 30000)
    public void mboxReservesRemoval() throws IOException {
        use(true);
        reservation();
    }

    @Test(timeout = 30000)
    public void maildirReservesRemoval() throws IOException {
        use(false);
        reservation();
    }

    @Test(timeout = 30000)
    public void mboxKeepsAReservedMailbox() throws IOException {
        use(true);
        reservedMailboxIsNotMovedAway();
    }

    @Test(timeout = 30000)
    public void maildirKeepsAReservedMailbox() throws IOException {
        use(false);
        reservedMailboxIsNotMovedAway();
    }

    private Mailbox flaggedElsewhere() throws IOException {
        use(false);
        deliver("one");
        deliver("two");
        Mailbox view = inbox();
        Mailbox other = inbox();
        other.setFlags(1, EnumSet.of(Flag.FLAGGED), true);
        other.close(false);
        return view;
    }

    @Test(timeout = 30000)
    public void maildirMessageRenamedByAnotherViewIsStillRead() throws IOException {
        Mailbox view = flaggedElsewhere();
        assertTrue(read(view, 1).contains("body one"));
        view.close(false);
    }

    @Test(timeout = 30000)
    public void maildirMessageRenamedByAnotherViewIsStillRemoved() throws IOException {
        Mailbox view = flaggedElsewhere();
        view.deleteMessage(1);
        view.close(true);
        Mailbox after = inbox();
        assertEquals(1, after.getMessageCount());
        assertTrue(read(after, 1).contains("body two"));
        after.close(false);
    }

    @Test(timeout = 30000)
    public void mboxRemovesJustTheMessagesNamed() throws IOException {
        use(true);
        deliver("one");
        deliver("two");
        deliver("three");
        Mailbox view = inbox();
        view.deleteMessage(1);
        assertEquals("[2]", view.expungeMessages(Collections.singletonList(2)).toString());
        assertTrue("marked, not named, so kept", view.isDeleted(1));
        view.close(false);
        Mailbox after = inbox();
        assertEquals(2, after.getMessageCount());
        assertTrue(read(after, 1).contains("body one"));
        assertTrue(read(after, 2).contains("body three"));
        after.close(false);
    }

    @Test(timeout = 30000)
    public void mboxMailboxIdFollowsARename() throws IOException {
        use(true);
        MailboxStore store = store();
        store.createMailbox("Old");
        Mailbox box = store.openMailbox("Old", false);
        String id = box.getMailboxId();
        box.close(false);
        store.renameMailbox("Old", "New");
        box = store.openMailbox("New", false);
        assertEquals(id, box.getMailboxId());
        box.close(false);
        store.createMailbox("Old");
        box = store.openMailbox("Old", false);
        assertFalse("a new mailbox under the old name", id.equals(box.getMailboxId()));
        box.close(false);
    }


    @Test(timeout = 30000)
    public void mboxFlagsAreKeptAndSearched() throws IOException {
        use(true);
        deliver("one");
        deliver("two");
        Mailbox box = inbox();
        assertTrue(box.getFlags(1).isEmpty());
        box.setFlags(1, EnumSet.of(Flag.SEEN, Flag.FLAGGED), true);
        box.setFlags(1, EnumSet.of(Flag.FLAGGED), false);
        box.replaceFlags(2, EnumSet.of(Flag.ANSWERED, Flag.DRAFT, Flag.RECENT));
        assertEquals("[1]", box.search(new FlagCriteria(Flag.SEEN)).toString());
        box.close(false);
        Mailbox again = inbox();
        assertEquals(EnumSet.of(Flag.SEEN), again.getFlags(1));
        assertEquals(EnumSet.of(Flag.ANSWERED, Flag.DRAFT), again.getFlags(2));
        assertEquals("[2]", again.search(new FlagCriteria(Flag.DRAFT)).toString());
        again.close(false);
    }

    @Test(timeout = 30000)
    public void mboxFlagsSetElsewhereArriveWhenApplied() throws IOException {
        use(true);
        deliver("one");
        Mailbox view = inbox();
        Mailbox other = inbox();
        other.setFlags(1, EnumSet.of(Flag.SEEN), true);
        assertTrue(view.getFlags(1).isEmpty());
        read(view, 1);
        assertTrue("not before it is applied", view.getFlags(1).isEmpty());
        MailboxChange change = heard.get(heard.size() - 1);
        assertEquals(MailboxChange.Type.FLAGS_CHANGED, change.getType());
        assertTrue(view.apply(change));
        assertEquals(EnumSet.of(Flag.SEEN), view.getFlags(1));
        assertFalse(view.apply(change));
        assertFalse("its own change", other.apply(change));
        view.setFlags(1, EnumSet.of(Flag.FLAGGED), true);
        assertEquals(EnumSet.of(Flag.SEEN, Flag.FLAGGED), view.getFlags(1));
        view.close(false);
        other.close(false);
    }

    @Test(timeout = 30000)
    public void mboxExpungeRemovesMessagesFlaggedDeleted() throws IOException {
        use(true);
        deliver("one");
        deliver("two");
        deliver("three");
        Mailbox box = inbox();
        box.setFlags(2, EnumSet.of(Flag.DELETED), true);
        box.setFlags(3, EnumSet.of(Flag.SEEN), true);
        assertEquals("[2]", box.expunge().toString());
        assertEquals(EnumSet.of(Flag.SEEN), box.getFlags(2));
        box.close(false);
        Mailbox again = inbox();
        assertEquals(2, again.getMessageCount());
        assertEquals(EnumSet.of(Flag.SEEN), again.getFlags(2));
        again.close(false);
    }

    @Test(timeout = 30000)
    public void mboxAppendKeepsItsFlags() throws IOException {
        use(true);
        Mailbox box = inbox();
        box.startAppendMessage(EnumSet.of(Flag.SEEN), null);
        box.appendMessageContent(ByteBuffer.wrap(
                "Subject: x\r\n\r\nbody\r\n".getBytes(StandardCharsets.US_ASCII)));
        box.endAppendMessage();
        assertEquals(EnumSet.of(Flag.SEEN), box.getFlags(1));
        box.close(false);
        Mailbox again = inbox();
        assertEquals(EnumSet.of(Flag.SEEN), again.getFlags(1));
        again.close(false);
    }

    @Test(timeout = 30000)
    public void mboxUidListWithoutFlagsKeepsItsUids() throws IOException {
        use(true);
        deliver("one");
        deliver("two");
        Mailbox box = inbox();
        long validity = box.getUidValidity();
        box.expungeMessages(Collections.singletonList(1));
        long uid = box.getUid(1);
        box.close(false);
        Path list = null;
        DirectoryStream<Path> users = Files.newDirectoryStream(folder.getRoot().toPath()
                .resolve("mbox"));
        for (Path user : users) {
            if (Files.exists(user.resolve("INBOX.mbox.uidlist"))) {
                list = user.resolve("INBOX.mbox.uidlist");
            }
        }
        users.close();
        String text = new String(Files.readAllBytes(list), StandardCharsets.US_ASCII);
        Files.write(list, text.replace("uidlist v2", "uidlist v1")
                .getBytes(StandardCharsets.US_ASCII));
        Mailbox again = inbox();
        assertEquals(validity, again.getUidValidity());
        assertEquals(uid, again.getUid(1));
        again.close(false);
    }


    private static OffsetDateTime dateOf(Mailbox box, int number) throws IOException {
        MessageDescriptor message = box.getMessage(number);
        assertTrue("IMAP cannot read a date", message instanceof ImapMessageDescriptor);
        return ((ImapMessageDescriptor) message).getInternalDate();
    }

    private Path userInbox() throws IOException {
        Mailbox box = inbox();
        box.close(false);
        Path found = null;
        DirectoryStream<Path> users = Files.newDirectoryStream(folder.getRoot().toPath()
                .resolve("mbox"));
        for (Path user : users) {
            if (Files.exists(user.resolve("INBOX.mbox"))) {
                found = user.resolve("INBOX.mbox");
            }
        }
        users.close();
        return found;
    }

    @Test(timeout = 30000)
    public void mboxExpungeKeepsDatesAndFromLines() throws IOException {
        use(true);
        String kept = "From bob@example.org Fri Jan  2 11:00:00 2004\n"
                + "Subject: two\n\n>From here\n\n";
        Path file = userInbox();
        Files.write(file, ("From alice@example.org Thu Jan  1 10:00:00 2004\n"
                + "Subject: one\n\nbody\n\n" + kept).getBytes(StandardCharsets.US_ASCII));
        OffsetDateTime date = OffsetDateTime.of(2004, 1, 2, 11, 0, 0, 0, ZoneOffset.UTC);
        Mailbox box = inbox();
        assertEquals(date, dateOf(box, 2));
        expunge(box, 1);
        assertEquals(date, dateOf(box, 1));
        box.close(false);
        assertEquals(kept, new String(Files.readAllBytes(file), StandardCharsets.US_ASCII));
        Mailbox again = inbox();
        assertEquals(date, dateOf(again, 1));
        again.close(false);
    }

    @Test(timeout = 30000)
    public void mboxAppendKeepsItsDate() throws IOException {
        use(true);
        OffsetDateTime date = OffsetDateTime.of(2001, 3, 4, 5, 6, 7, 0, ZoneOffset.ofHours(2));
        Mailbox box = inbox();
        box.startAppendMessage(null, date);
        for (String chunk : new String[] { "Subject: x\r\n\r\nFr", "om me\r\nend" }) {
            box.appendMessageContent(ByteBuffer.wrap(chunk.getBytes(StandardCharsets.US_ASCII)));
        }
        box.endAppendMessage();
        assertEquals(date, dateOf(box, 1));
        box.close(false);
        Mailbox again = inbox();
        assertEquals(date, dateOf(again, 1));
        assertTrue(read(again, 1).endsWith("\r\nFrom me\r\nend\r\n"));
        again.close(false);
    }

}
