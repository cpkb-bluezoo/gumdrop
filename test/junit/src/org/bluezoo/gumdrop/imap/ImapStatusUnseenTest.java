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

/**
 * STATUS reports the number of messages without \\Seen, as it was asked.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class ImapStatusUnseenTest extends ImapSessionHarness {

    @Test(timeout = 30000)
    public void unseenCountsTheMessagesNotYetSeen() throws Exception {
        selectedInbox(); // one (unseen), two (\\Seen), three (unseen)
        ok("STATUS INBOX (MESSAGES UNSEEN)");
        assertSaw("STATUS INBOX (MESSAGES 3 UNSEEN 2)");
    }

    @Test(timeout = 30000)
    public void unseenFollowsFlagChanges() throws Exception {
        selectedInbox();
        ok("STORE 1 +FLAGS (\\Seen)");
        ok("STATUS INBOX (UNSEEN)");
        assertSaw("STATUS INBOX (UNSEEN 1)");
        ok("STORE 1:3 +FLAGS (\\Seen)");
        ok("STATUS INBOX (UNSEEN)");
        assertSaw("STATUS INBOX (UNSEEN 0)");
    }
}
