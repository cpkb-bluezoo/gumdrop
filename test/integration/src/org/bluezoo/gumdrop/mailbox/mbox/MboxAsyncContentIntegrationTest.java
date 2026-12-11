/*
 * MboxMessageDescriptor.java
 * Copyright (C) 2025 Chris Burdess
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

package org.bluezoo.gumdrop.mailbox.mbox;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.CompletionHandler;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import org.bluezoo.gumdrop.mailbox.AsyncMessageContent;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * A message of an mbox file in a real file, read with the file system's
 * asynchronous channels, which complete on other threads.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class MboxAsyncContentIntegrationTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private MboxMailbox mailbox;
    private String expected;

    @Before
    public void setUp() throws IOException {
        StringBuilder body = new StringBuilder();
        StringBuilder plain = new StringBuilder();
        for (int i = 0; i < 20000; i++) {
            body.append(i % 97 == 0 ? ">From line " : "line ").append(i).append("\r\n");
            plain.append(i % 97 == 0 ? "From line " : "line ").append(i).append("\r\n");
        }
        String head = "Subject: big\r\n\r\n";
        Path file = folder.newFolder().toPath().resolve("big.mbox");
        Files.write(file, ("From a@example.com Mon Jan  1 00:00:00 2024\n" + head + body)
                .getBytes(StandardCharsets.ISO_8859_1));
        mailbox = new MboxMailbox(file, "big", true);
        String all = head + plain;
        expected = all.substring(0, all.length() - 2);
    }

    @After
    public void tearDown() throws IOException {
        mailbox.close(false);
    }

    private static String readAt(AsyncMessageContent content, long position, int room) throws Exception {
        ByteBuffer dst = ByteBuffer.allocate(room);
        final int[] result = new int[1];
        final Throwable[] failure = new Throwable[1];
        final CountDownLatch done = new CountDownLatch(1);
        content.read(dst, position, new CompletionHandler<Integer, ByteBuffer>() {
            @Override public void completed(Integer r, ByteBuffer a) {
                result[0] = r.intValue();
                done.countDown();
            }
            @Override public void failed(Throwable t, ByteBuffer a) {
                failure[0] = t;
                done.countDown();
            }
        });
        assertTrue(done.await(10, TimeUnit.SECONDS));
        if (failure[0] != null) {
            throw new IOException(failure[0]);
        }
        return result[0] < 0 ? null
                : new String(dst.array(), 0, result[0], StandardCharsets.ISO_8859_1);
    }

    @Test
    public void theWholeMessageIsReadInOrder() throws Exception {
        AsyncMessageContent content = mailbox.openAsyncContent(1);
        assertEquals((long) expected.length(), content.size());
        StringBuilder sb = new StringBuilder();
        long at = 0;
        String piece;
        while ((piece = readAt(content, at, 40000)) != null) {
            assertTrue("each read is a chunk, not the message", piece.length() <= 40000);
            sb.append(piece);
            at += piece.length();
        }
        content.close();
        assertEquals(expected, sb.toString());
    }

    @Test
    public void readsFromAnywhereGiveTheSameBytes() throws Exception {
        AsyncMessageContent content = mailbox.openAsyncContent(1);
        long[] places = {150000, 7, 229000, 0, 65536, 65535, 32768};
        for (long at : places) {
            String piece = readAt(content, at, 300);
            assertEquals("at " + at, expected.substring((int) at, (int) at + piece.length()), piece);
        }
        content.close();
    }
}
