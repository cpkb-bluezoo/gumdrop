/*
 * ImapFetchBranchTest.java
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

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * STATUS and APPEND on the mailbox the session itself has selected use that
 * mailbox, and do not open it a second time: an mbox mailbox cannot be
 * opened twice, so the second open would wait for the first (this
 * session's own) to be closed, holding a storage thread until it gave up.
 * A literal refused as too large ends the connection when it was sent
 * without waiting, since its data is already on its way.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class ImapSelectedMailboxReuseTest extends ImapSessionHarness {

    @Override
    protected void configureListener(ImapListener l) {
        l.maxLiteralSize(10000);
    }

    @Test(timeout = 30000)
    public void statusOfTheSelectedMailboxDoesNotOpenItAgain() throws Exception {
        selectedInbox();
        int opens = mock.mailboxOpens;
        ok("STATUS INBOX (MESSAGES UIDNEXT UNSEEN)");
        assertSaw("STATUS INBOX (MESSAGES 3 UIDNEXT 4 UNSEEN 2)");
        assertEquals("opened the selected mailbox again", opens, mock.mailboxOpens);
        ok("STATUS inbox (MESSAGES)");
        assertEquals(opens, mock.mailboxOpens);
        // and the selected mailbox is still open and usable
        ok("FETCH 1 (FLAGS)");
        assertSaw("* 1 FETCH (FLAGS (");
    }

    @Test(timeout = 30000)
    public void statusOfAnotherMailboxStillOpensIt() throws Exception {
        selectedInbox();
        ok("CREATE Other");
        int opens = mock.mailboxOpens;
        ok("STATUS Other (MESSAGES)");
        assertSaw("STATUS Other (MESSAGES 0)");
        assertEquals(opens + 1, mock.mailboxOpens);
    }

    @Test(timeout = 30000)
    public void appendToTheSelectedMailboxDoesNotOpenItAgain() throws Exception {
        selectedInbox();
        int opens = mock.mailboxOpens;
        int closes = mock.mailboxCloses;
        appendSimple("INBOX", null, "four");
        assertEquals("opened the selected mailbox again", opens, mock.mailboxOpens);
        assertEquals("closed the selected mailbox", closes, mock.mailboxCloses);
        ok("NOOP");
        assertSaw("* 4 EXISTS");
        ok("FETCH 4 (BODY.PEEK[TEXT])");
        assertSaw("Body of four");
    }

    @Test(timeout = 30000)
    public void anAppendToTheSelectedMailboxThatFailsLeavesItOpen() throws Exception {
        selectedInbox();
        int closes = mock.mailboxCloses;
        mock.appendMode = ImapMockMailboxFactory.AppendMode.WRITE_FAIL;
        send("c1 APPEND INBOX {4+}\r\nabcd\r\n");
        String line = endpoint.awaitLineStartingWith("c1 ");
        assertTrue(line, line.startsWith("c1 NO"));
        assertEquals("closed the selected mailbox", closes, mock.mailboxCloses);
        mock.appendMode = ImapMockMailboxFactory.AppendMode.DELEGATE;
        ok("FETCH 1 (FLAGS)");
    }

    @Test(timeout = 30000)
    public void aTooLargeLiteralSentWithoutWaitingEndsTheConnection() throws Exception {
        selectedInbox();
        send("d1 APPEND INBOX {20000+}\r\n");
        String line = endpoint.awaitLineStartingWith("d1 ");
        assertTrue(line, line.startsWith("d1 NO"));
        assertSaw("BYE");
        assertFalse(endpoint.isOpen());
    }

    @Test(timeout = 30000)
    public void aTooLargeLiteralThatWasWaitedForKeepsTheConnection() throws Exception {
        selectedInbox();
        send("d2 APPEND INBOX {20000}\r\n");
        String line = endpoint.awaitLineStartingWith("d2 ");
        assertTrue(line, line.startsWith("d2 NO"));
        assertTrue(endpoint.isOpen());
        ok("NOOP");
    }

    @Test(timeout = 30000)
    public void chainedLiteralsPastTheBudgetSentWithoutWaitingEndTheConnection() throws Exception {
        selectedInbox();
        send("e1 SEARCH SUBJECT {4000+}\r\n");
        String filler = new String(new char[4000]).replace('\0', 'x');
        send(filler + " SUBJECT {4000+}\r\n" + filler + " SUBJECT {4000+}\r\n");
        String line = endpoint.awaitLineStartingWith("e1 ");
        assertTrue(line, line.startsWith("e1 NO"));
        assertFalse(endpoint.isOpen());
    }
}
