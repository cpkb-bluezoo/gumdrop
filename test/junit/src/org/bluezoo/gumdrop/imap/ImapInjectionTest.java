/*
 * ImapDeflateLayerTest.java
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

import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Tests that text from a stored message or a client cannot add lines of its
 * own to what the server sends, and that secrets are not written to the log.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class ImapInjectionTest extends ImapSessionHarness {

    /** Asserts that every CR is followed by LF and every LF follows a CR. */
    private static void assertWellFramed(String raw) {
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\r') {
                assertTrue("bare CR at " + i + " in:\n" + raw,
                        i + 1 < raw.length() && raw.charAt(i + 1) == '\n');
            } else if (c == '\n') {
                assertTrue("bare LF at " + i + " in:\n" + raw,
                        i > 0 && raw.charAt(i - 1) == '\r');
            }
        }
    }

    private int mark;

    /** Starts looking at what the server sends from now on. */
    private void mark() {
        mark = rawText().length();
    }

    /** What the server has sent since {@link #mark()}. */
    private String sent() {
        return rawText().substring(mark);
    }

    /** The lines the server sent since the mark, as the client would split them. */
    private List<String> sentLines() {
        List<String> lines = new ArrayList<String>();
        for (String line : sent().split("\r\n")) {
            lines.add(line);
        }
        return lines;
    }

    @Test(timeout = 30000)
    public void anEnvelopeCannotForgeResponses() throws Exception {
        selectedInbox();
        ImapMockDescriptor desc = new ImapMockDescriptor();
        desc.envelope = new ImapMockDescriptor.Env();
        desc.envelope.subject = "hello\r\n* 99 EXPUNGE\r\nand\nmore\rstill";
        desc.envelope.messageId = "<a\r\n* 98 EXPUNGE@x>";
        mock.descriptors.put(Integer.valueOf(1), desc);
        ok("FETCH 1 (ENVELOPE)");
        mark = 0;
        assertWellFramed(sent());
        for (String line : sentLines()) {
            assertFalse(line, line.startsWith("* 99 EXPUNGE"));
            assertFalse(line, line.startsWith("* 98 EXPUNGE"));
        }
    }

    @Test(timeout = 30000)
    public void aCommandNameWithALineFeedIsNotEchoed() throws Exception {
        login();
        mark();
        send("t1 FOO\nBAR\r\n");
        assertWellFramed(sent());
        assertEquals(sent(), 1, sentLines().size());
    }

    @Test(timeout = 30000)
    public void aTagWithAControlCharacterIsRefused() throws Exception {
        login();
        mark();
        send("a\nb NOOP\r\n");
        assertWellFramed(sent());
        assertEquals(sent(), 1, sentLines().size());
        assertTrue(sent(), sent().startsWith("* BAD"));
        mark();
        send("c\rd NOOP\r\n");
        assertWellFramed(sent());
        assertTrue(sent(), sent().startsWith("* BAD"));
        mark();
        send("ok1 NOOP\r\n");
        assertTrue(sent(), sent().startsWith("ok1 OK"));
    }

    @Test(timeout = 30000)
    public void secretsAreNotLogged() throws Exception {
        final List<String> logged = new ArrayList<String>();
        Logger logger = Logger.getLogger(ImapProtocolHandler.class.getName());
        Level before = logger.getLevel();
        Handler capture = new Handler() {
            @Override public void publish(LogRecord r) {
                logged.add(r.getMessage() + " "
                        + java.util.Arrays.toString(r.getParameters()));
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        capture.setLevel(Level.ALL);
        logger.setLevel(Level.ALL);
        logger.addHandler(capture);
        endpoint.setSecure(true);
        try {
            send("a1 LOGIN editor hunter2\r\n");
            send("a2 LOGIN \"editor\" \"hunter3\"\r\n");
            send("a3 AUTHENTICATE PLAIN AGVkaXRvcgBodW50ZXI0\r\n");
            send("a4 AUTHENTICATE LOGIN\r\n");
            send("aHVudGVyNQ==\r\n");
            send("aHVudGVyNg==\r\n");
            send("a5 NOOP\r\n");
        } finally {
            logger.removeHandler(capture);
            logger.setLevel(before);
        }
        boolean sawCommand = false;
        for (String entry : logged) {
            assertFalse(entry, entry.contains("hunter"));
            assertFalse(entry, entry.contains("AGVkaXRvcgBodW50ZXI0"));
            assertFalse(entry, entry.contains("aHVudGVyNQ=="));
            assertFalse(entry, entry.contains("aHVudGVyNg=="));
            if (entry.contains("a5 NOOP")) {
                sawCommand = true;
            }
        }
        assertTrue("other commands are still logged: " + logged, sawCommand);
    }
}
