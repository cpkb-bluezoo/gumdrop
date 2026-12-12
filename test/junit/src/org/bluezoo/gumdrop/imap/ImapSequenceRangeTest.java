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
 * RFC 9051 section 9: a message sequence number past the end of the mailbox
 * is an error, answered BAD, and not read as the last message. A range ending
 * in {@code *} is not an error, since {@code *} is the last message. UIDs
 * that do not exist are not an error.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class ImapSequenceRangeTest extends ImapSessionHarness {

    private void expectBad(String command) throws Exception {
        tagCounter++;
        String tag = "t" + tagCounter;
        endpoint.clearResponses();
        send(tag + " " + command + "\r\n");
        String line = endpoint.awaitLineStartingWith(tag + " ");
        assertTrue(command + " -> " + line, line.startsWith(tag + " BAD"));
        assertNotSaw(" FETCH (");
    }

    @Test(timeout = 30000)
    public void aNumberPastTheEndIsBad() throws Exception {
        selectedInbox();
        expectBad("FETCH 4 (FLAGS)");
        expectBad("FETCH 1:5 (FLAGS)");
        expectBad("FETCH 9,1 (FLAGS)");
    }

    @Test(timeout = 30000)
    public void storeCopyAndMoveToo() throws Exception {
        selectedInbox();
        ok("CREATE Other");
        expectBad("STORE 9 +FLAGS (\\Deleted)");
        expectBad("COPY 7 Other");
        expectBad("MOVE 7 Other");
        ok("FETCH 1:3 (FLAGS)");
        assertNotSaw("\\Deleted");
        ok("STATUS Other (MESSAGES)");
        assertSaw("STATUS Other (MESSAGES 0)");
    }

    @Test(timeout = 30000)
    public void aRangeEndingInTheLastMessageIsNotAnError() throws Exception {
        selectedInbox();
        ok("FETCH 3:* (FLAGS)");
        assertSaw("* 3 FETCH (FLAGS");
        ok("FETCH 4:* (FLAGS)");
        assertSaw("* 3 FETCH (FLAGS");
        ok("FETCH * (FLAGS)");
        assertSaw("* 3 FETCH (FLAGS");
        ok("FETCH 1:3 (FLAGS)");
        assertSaw("* 1 FETCH (FLAGS");
    }

    @Test(timeout = 30000)
    public void uidsThatDoNotExistAreNotAnError() throws Exception {
        selectedInbox();
        ok("UID FETCH 99 (FLAGS)");
        assertNotSaw(" FETCH (");
        ok("UID FETCH 2:99 (UID)");
        assertSaw("UID 3");
    }
}
