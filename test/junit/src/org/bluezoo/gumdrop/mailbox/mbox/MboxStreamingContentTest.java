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
import java.nio.channels.ReadableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import org.bluezoo.gumdrop.mailbox.AsyncMessageContent;
import org.bluezoo.gumdrop.testsupport.memfs.MemoryFileSystem;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * A message of an mbox file is read in pieces, not loaded whole, and the
 * pieces join up to the same message.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class MboxStreamingContentTest {

    private Path mboxFile;
    private MboxMailbox mailbox;
    private String body;

    @Before
    public void setUp() throws IOException {
        Path dir = MemoryFileSystem.create().getPath("/mbox");
        Files.createDirectories(dir);
        mboxFile = dir.resolve("big.mbox");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 20000; i++) {
            // an escaped line now and then, one of them across a chunk boundary
            sb.append(i % 97 == 0 ? ">From line " : "line ").append(i).append("\r\n");
        }
        body = sb.toString();
        String mbox = "From a@example.com Mon Jan  1 00:00:00 2024\n"
                + "Subject: big\r\nFrom: a@example.com\r\n\r\n" + body;
        Files.write(mboxFile, mbox.getBytes(StandardCharsets.ISO_8859_1));
        mailbox = new MboxMailbox(mboxFile, "big", true);
    }

    @After
    public void tearDown() throws IOException {
        mailbox.close(false);
    }

    private static String drain(ReadableByteChannel ch, int room, int[] firstRead) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(room);
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        int n;
        while ((n = ch.read(buf)) >= 0) {
            if (first && firstRead != null) {
                firstRead[0] = n;
            }
            first = false;
            buf.flip();
            sb.append(new String(buf.array(), 0, buf.limit(), StandardCharsets.ISO_8859_1));
            buf.clear();
        }
        ch.close();
        return sb.toString();
    }

    private String expected() {
        // the line break that ends the message in the file is not part of it
        String all = "Subject: big\r\nFrom: a@example.com\r\n\r\n" + body.replace(">From ", "From ");
        return all.substring(0, all.length() - 2);
    }

    @Test
    public void aBigMessageIsReadInBoundedPieces() throws IOException {
        int[] first = new int[1];
        String got = drain(mailbox.getMessageContent(1), 1 << 20, first);
        assertTrue("the first read held " + first[0] + " bytes", first[0] <= 64 * 1024);
        assertEquals(expected(), got);
    }

    @Test
    public void theSameMessageWhateverTheSizeOfTheReads() throws IOException {
        String want = expected();
        assertEquals(want, drain(mailbox.getMessageContent(1), 1, null));
        assertEquals(want, drain(mailbox.getMessageContent(1), 7, null));
        assertEquals(want, drain(mailbox.getMessageContent(1), 4096, null));
    }

    @Test
    public void theTopIsTheHeaderAndTheFirstLines() throws IOException {
        String head = "Subject: big\r\nFrom: a@example.com\r\n\r\n";
        String top = drain(mailbox.getMessageTop(1, 3), 100, null);
        assertEquals(head + "line 0\r\n".replace("line 0", "From line 0") + "line 1\r\nline 2\r\n", top);
        assertEquals(head, drain(mailbox.getMessageTop(1, 0), 100, null));
        assertEquals((long) top.length(), mailbox.getMessageTopEndOffset(1, 3));
    }

    @Test
    public void theSizeIsTheSizeOfTheMessageAsItIsRead() throws IOException {
        assertEquals((long) expected().length(),
                (long) drain(mailbox.getMessageContent(1), 4096, null).length());
    }

    private static String readAt(AsyncMessageContent content, long position, int room) throws IOException {
        ByteBuffer dst = ByteBuffer.allocate(room);
        final int[] result = new int[1];
        final Throwable[] failure = new Throwable[1];
        final CountDownLatch done = new CountDownLatch(1);
        content.read(dst, position, new CompletionHandler<Integer, ByteBuffer>() {
            @Override public void completed(Integer r, ByteBuffer a) { result[0] = r.intValue(); done.countDown(); }
            @Override public void failed(Throwable t, ByteBuffer a) { failure[0] = t; done.countDown(); }
        });
        try {
            if (!done.await(10, TimeUnit.SECONDS)) {
                throw new IOException("no completion");
            }
        } catch (InterruptedException e) {
            throw new IOException(e);
        }
        if (failure[0] != null) {
            throw new IOException(failure[0]);
        }
        if (result[0] < 0) {
            return null;
        }
        return new String(dst.array(), 0, result[0], StandardCharsets.ISO_8859_1);
    }

    @Test
    public void anAsyncReaderGivesTheSameMessageInOrder() throws IOException {
        String want = expected();
        AsyncMessageContent content = mailbox.openAsyncContent(1);
        assertEquals((long) want.length(), content.size());
        assertEquals((long) "Subject: big\r\nFrom: a@example.com\r\n\r\n".length(), content.bodyOffset());
        StringBuilder sb = new StringBuilder();
        long at = 0;
        String piece;
        while ((piece = readAt(content, at, 1000)) != null) {
            assertTrue(piece.length() > 0);
            sb.append(piece);
            at += piece.length();
        }
        content.close();
        assertEquals(want, sb.toString());
    }

    @Test
    public void anAsyncReaderCanBeReadFromAnywhere() throws IOException {
        String want = expected();
        AsyncMessageContent content = mailbox.openAsyncContent(1);
        long[] places = {100000, 5, 229000, 0, 65536, 65535, 32768, 229950};
        for (long at : places) {
            String piece = readAt(content, at, 500);
            String expect = want.substring((int) at, (int) Math.min(want.length(), at + piece.length()));
            assertEquals("at " + at, expect, piece);
            assertTrue(piece.length() > 0);
        }
        assertEquals(null, readAt(content, want.length(), 10));
        content.close();
    }
}
