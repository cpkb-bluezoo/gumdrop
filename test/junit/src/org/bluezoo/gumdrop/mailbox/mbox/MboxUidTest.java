/*
 * MboxUidTest.java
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

package org.bluezoo.gumdrop.mailbox.mbox;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;

import org.bluezoo.gumdrop.mailbox.MailboxStore;
import org.bluezoo.gumdrop.mailbox.SearchCriteria;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * IMAP UIDs in an mbox mailbox stay with their messages, although the file
 * itself records none.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class MboxUidTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private Path file;

    @Before
    public void setUp() throws IOException {
        File root = folder.newFolder("mail");
        file = root.toPath().resolve("box.mbox");
        Files.createFile(file);
    }

    private MboxMailbox open() throws IOException {
        return new MboxMailbox(file, "box", false);
    }

    @SuppressWarnings("deprecation")
    private static long append(MboxMailbox box, String subject) throws IOException {
        box.startAppendMessage(null, null);
        box.appendMessageContent(ByteBuffer.wrap(("Subject: " + subject + "\r\n\r\nbody\r\n")
                .getBytes(StandardCharsets.US_ASCII)));
        return box.endAppendMessage();
    }

    private void fill(String... subjects) throws IOException {
        MboxMailbox box = open();
        for (String subject : subjects) {
            append(box, subject);
        }
        box.close(false);
    }

    private static void assertUids(MboxMailbox box, long... expected) throws IOException {
        long[] uids = new long[box.getMessageCount()];
        for (int i = 0; i < uids.length; i++) {
            uids[i] = box.getUid(i + 1);
        }
        assertEquals(Arrays.toString(expected), Arrays.toString(uids));
    }

    private void expunge(int messageNumber) throws IOException {
        MboxMailbox box = open();
        box.deleteMessage(messageNumber);
        box.close(true);
    }

    @Test(timeout = 30000)
    public void expungeLeavesTheOthersTheirUidsAndNeverReusesOne() throws IOException {
        fill("a", "b", "c");
        expunge(3);
        expunge(1);
        MboxMailbox box = open();
        assertUids(box, 2);
        assertEquals(4, box.getUidNext());
        assertEquals(4, append(box, "d"));
        assertUids(box, 2, 4);
        box.close(false);
    }

    @Test(timeout = 30000)
    public void uidValidityIsItsOwnAndLasts() throws IOException {
        MboxMailbox box = open();
        long validity = box.getUidValidity();
        // not the constant that positional UIDs were handed out under
        assertNotEquals(1L, validity);
        box.close(false);
        box = open();
        assertEquals(validity, box.getUidValidity());
        box.close(false);
    }

    @Test(timeout = 30000)
    public void identicalMessagesKeepSeparateUids() throws IOException {
        fill("same", "other", "same");
        expunge(1);
        MboxMailbox box = open();
        assertUids(box, 2, 3);
        assertEquals("POP3 UIDL is still the content's hash", 64, box.getUniqueId(2).length());
        box.close(false);
    }

    @Test(timeout = 30000)
    public void mailDeliveredByAnotherProgramGetsANewUid() throws IOException {
        fill("a", "b");
        expunge(1);
        Files.write(file, ("From x@y Thu Jan  1 00:00:00 1970\r\nSubject: z\r\n\r\nz\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII), StandardOpenOption.APPEND);
        MboxMailbox box = open();
        assertUids(box, 2, 3);
        box.close(false);
    }

    @Test(timeout = 30000)
    public void searchByUidFindsTheSameMessageAfterAnExpunge() throws IOException {
        fill("a", "b", "c");
        expunge(1);
        MboxMailbox box = open();
        List<Integer> found = box.search(SearchCriteria.uidRange(3, 3));
        assertEquals("[2]", found.toString());
        box.close(false);
    }

    @Test(timeout = 30000)
    public void renameKeepsUidsAndARecreatedNameStartsAfresh() throws IOException {
        MboxMailboxFactory factory = new MboxMailboxFactory(folder.newFolder("store").toPath());
        MailboxStore store = factory.createStore();
        store.open("editor");
        store.createMailbox("Old");
        MboxMailbox box = (MboxMailbox) store.openMailbox("Old", false);
        append(box, "a");
        append(box, "b");
        box.deleteMessage(1);
        box.close(true);
        box = (MboxMailbox) store.openMailbox("Old", false);
        long validity = box.getUidValidity();
        box.close(false);
        store.renameMailbox("Old", "New");
        box = (MboxMailbox) store.openMailbox("New", false);
        assertEquals(validity, box.getUidValidity());
        assertUids(box, 2);
        box.close(false);
        store.createMailbox("Old");
        box = (MboxMailbox) store.openMailbox("Old", false);
        assertEquals(1, box.getUidNext());
        box.close(false);
        store.close();
    }
}
