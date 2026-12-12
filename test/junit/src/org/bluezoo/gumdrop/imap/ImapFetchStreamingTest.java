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
 * A FETCH answers from as little of the message as the item needs, and
 * never holds a large message in memory just to give its header.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class ImapFetchStreamingTest extends ImapSessionHarness {

    private static final int BODY_BYTES = 3 * 1024 * 1024;

    private String bigMessage() {
        StringBuilder sb = new StringBuilder();
        sb.append("From: alice@example.com\r\nTo: bob@example.com\r\n");
        sb.append("Subject: big\r\nMessage-ID: <big@t>\r\n\r\n");
        String line = "0123456789012345678901234567890123456789012345678901234567890123456789012345678\r\n";
        while (sb.length() < BODY_BYTES) {
            sb.append(line);
        }
        return sb.toString();
    }

    private void bigInbox() throws Exception {
        login();
        appendRaw("INBOX", null, bigMessage());
        ok("SELECT INBOX");
    }

    @Test(timeout = 60000)
    public void aHeaderFetchDoesNotReadTheBody() throws Exception {
        bigInbox();
        mock.contentBytesRead = 0;
        ok("FETCH 1 (RFC822.HEADER)");
        assertSaw("RFC822.HEADER {");
        assertSaw("Subject: big");
        assertTrue("read " + mock.contentBytesRead + " bytes to answer a header",
                mock.contentBytesRead < 256 * 1024);
    }

    @Test(timeout = 60000)
    public void aHeaderAndABodyInOneFetchAreBothAnswered() throws Exception {
        bigInbox();
        ok("FETCH 1 (BODY.PEEK[HEADER] BODY.PEEK[TEXT]<0.20>)");
        String text = rawText();
        assertTrue(text, text.contains("BODY[HEADER] {"));
        assertTrue(text, text.contains("Subject: big"));
        assertTrue(text, text.contains("BODY[TEXT]<0> {20}"));
    }

    @Test(timeout = 60000)
    public void twoStreamedLiteralsInOneFetchAreBothAnswered() throws Exception {
        selectedInbox();
        mock.asyncMode = ImapMockMailboxFactory.AsyncMode.STREAMED;
        ok("FETCH 1 (BODY.PEEK[HEADER] BODY.PEEK[TEXT])");
        String text = rawText();
        assertTrue(text, text.contains("BODY[HEADER] {"));
        assertTrue(text, text.contains("Subject: one"));
        assertTrue(text, text.contains("BODY[TEXT] {13}"));
        assertTrue(text, text.contains("Body of one"));
        ok("FETCH 1 (RFC822.HEADER BODY.PEEK[TEXT])");
        text = rawText();
        assertTrue(text, text.contains("Subject: one"));
        assertTrue(text, text.contains("Body of one"));
    }

    @Test(timeout = 60000)
    public void aPartialFetchReadsOnlyThatPart() throws Exception {
        bigInbox();
        mock.contentBytesRead = 0;
        ok("FETCH 1 (BODY.PEEK[TEXT]<0.20>)");
        assertSaw("BODY[TEXT]<0> {20}");
        assertTrue("read " + mock.contentBytesRead + " bytes to give 20",
                mock.contentBytesRead < 256 * 1024);
    }

    @Test(timeout = 60000)
    public void aFarPartialFetchSkipsWithoutHoldingTheMessage() throws Exception {
        bigInbox();
        ok("FETCH 1 (BODY.PEEK[TEXT]<3000000.16>)");
        assertSaw("BODY[TEXT]<3000000> {16}");
    }

    @Test(timeout = 60000)
    public void literalsInAnyOrderAreSentWhole() throws Exception {
        bigInbox();
        ok("FETCH 1 (BODY.PEEK[TEXT] BODY.PEEK[HEADER])");
        String text = rawText();
        int t = text.indexOf("BODY[TEXT] {");
        int h = text.indexOf("BODY[HEADER] {");
        assertTrue(text.length() > 0 && t >= 0 && h > t);
        int open = text.indexOf('{', t);
        int close = text.indexOf('}', open);
        long len = Long.parseLong(text.substring(open + 1, close));
        assertEquals((long) bigMessage().length() - bigMessage().indexOf("\r\n\r\n") - 4, len);
        // the text literal is exactly len bytes, then the header follows
        int start = close + 3;
        assertEquals(" BODY[HEADER] {", text.substring(start + (int) len, start + (int) len + 15));
        assertTrue(text, text.contains("Subject: big"));
    }

    @Test(timeout = 60000)
    public void aMessageWithNoBlankLineIsStillAnswered() throws Exception {
        login();
        appendRaw("INBOX", null, "Subject: no body\r\nTo: x@y\r\n");
        ok("SELECT INBOX");
        ok("FETCH 1 (BODY.PEEK[TEXT] BODY.PEEK[HEADER])");
        assertSaw("BODY[TEXT] {0}");
        assertSaw("Subject: no body");
    }
}
