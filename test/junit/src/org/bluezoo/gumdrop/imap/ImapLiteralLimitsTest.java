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
 * Literals in a command are held in memory while the command is read, so
 * the size a command may carry in them is bounded as a whole, and kept
 * small until the client has logged in.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class ImapLiteralLimitsTest extends ImapSessionHarness {

    @Override
    protected void configureListener(ImapListener l) {
        l.maxLiteralSize(10000);
    }

    private String filler(int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            sb.append('x');
        }
        return sb.toString();
    }

    @Test(timeout = 30000)
    public void aLiteralBeforeLoginIsHeldToASmallLimit() throws Exception {
        send("a1 LOGIN {9000}\r\n");
        String line = endpoint.awaitLineStartingWith("a1 ");
        assertTrue(line, line.startsWith("a1 NO"));
        assertNotSaw("+ ");
    }

    @Test(timeout = 30000)
    public void aSmallLiteralBeforeLoginStillWorks() throws Exception {
        send("a1 LOGIN {6}\r\n");
        endpoint.awaitLineStartingWith("+ ");
        send("editor {6}\r\n");
        endpoint.awaitLineStartingWith("+ ");
        send("editor\r\n");
        String line = endpoint.awaitLineStartingWith("a1 ");
        assertTrue(line, line.startsWith("a1 OK"));
    }

    @Test(timeout = 30000)
    public void literalsChainedInOneCommandAreBoundedTogether() throws Exception {
        selectedInbox();
        send("b1 SEARCH SUBJECT {6000}\r\n");
        endpoint.awaitLineStartingWith("+ ");
        send(filler(6000) + " SUBJECT {6000}\r\n");
        String line = endpoint.awaitLineStartingWith("b1 ");
        assertTrue(line, line.startsWith("b1 NO"));
        assertTrue(line, line.contains("exceeds"));
    }

    @Test(timeout = 30000)
    public void literalsThatFitTogetherAreAccepted() throws Exception {
        selectedInbox();
        send("b2 SEARCH SUBJECT {4000}\r\n");
        endpoint.awaitLineStartingWith("+ ");
        send(filler(4000) + " SUBJECT {4000}\r\n");
        endpoint.awaitLineStartingWith("+ ");
        send(filler(4000) + "\r\n");
        String line = endpoint.awaitLineStartingWith("b2 ");
        assertTrue(line, line.startsWith("b2 OK"));
    }
}
