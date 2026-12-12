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

import java.util.Arrays;

import org.junit.Test;

/**
 * Messages that another session removed are reported as expunged even when
 * others were added since the last poll, so the client's sequence numbers
 * stay right, and new messages are reported with the count the client holds
 * after those expunges.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class ImapExpungeReportTest extends ImapSessionHarness {

    private void poll() throws Exception {
        ok("NOOP");
    }

    @Test(timeout = 30000)
    public void aRemovalWithAnAdditionIsStillReported() throws Exception {
        selectedInbox(); // unique ids 1, 2, 3
        mock.uidsOverride = Arrays.asList("2", "3", "4");
        poll();
        assertSaw("* 1 EXPUNGE");
        assertSaw("* 3 EXISTS");
    }

    @Test(timeout = 30000)
    public void aRemovalInTheMiddleWithTwoAdditions() throws Exception {
        selectedInbox();
        mock.uidsOverride = Arrays.asList("1", "3", "4", "5");
        poll();
        assertSaw("* 2 EXPUNGE");
        assertSaw("* 4 EXISTS");
    }

    @Test(timeout = 30000)
    public void severalRemovalsAreReportedFromTheEnd() throws Exception {
        selectedInbox();
        mock.uidsOverride = Arrays.asList("2", "7");
        poll();
        String text = transcript();
        int third = text.indexOf("* 3 EXPUNGE");
        int first = text.indexOf("* 1 EXPUNGE");
        org.junit.Assert.assertTrue(text, third >= 0 && first > third);
        assertSaw("* 2 EXISTS");
    }

    @Test(timeout = 30000)
    public void anAdditionAloneIsJustExists() throws Exception {
        selectedInbox();
        mock.uidsOverride = Arrays.asList("1", "2", "3", "4");
        poll();
        assertNotSaw("EXPUNGE");
        assertSaw("* 4 EXISTS");
    }

    @Test(timeout = 30000)
    public void aRemovalAloneIsReportedAsExpunge() throws Exception {
        selectedInbox();
        mock.uidsOverride = Arrays.asList("1", "3");
        poll();
        assertSaw("* 2 EXPUNGE");
        assertNotSaw("* 3 EXISTS");
    }

    @Test(timeout = 30000)
    public void nothingChangedSaysNothing() throws Exception {
        selectedInbox();
        poll();
        assertNotSaw("EXPUNGE");
        assertNotSaw("EXISTS");
    }
}
