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
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import org.bluezoo.gumdrop.mailbox.AsyncMessageWriter;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Appending to an mbox file in a real file, a chunk at a time, with the
 * file system's asynchronous channels.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class MboxAsyncAppendIntegrationTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private Path file;
    private MboxMailbox mailbox;

    @Before
    public void setUp() throws IOException {
        file = folder.newFolder().toPath().resolve("in.mbox");
        mailbox = new MboxMailbox(file, "in", false);
    }

    @After
    public void tearDown() throws IOException {
        mailbox.close(false);
    }

    private static void write(AsyncMessageWriter w, String text) throws Exception {
        ByteBuffer src = ByteBuffer.wrap(text.getBytes(StandardCharsets.ISO_8859_1));
        final CountDownLatch done = new CountDownLatch(1);
        final Throwable[] failure = new Throwable[1];
        w.write(src, new CompletionHandler<Integer, ByteBuffer>() {
            @Override public void completed(Integer r, ByteBuffer a) { done.countDown(); }
            @Override public void failed(Throwable t, ByteBuffer a) { failure[0] = t; done.countDown(); }
        });
        assertTrue(done.await(10, TimeUnit.SECONDS));
        assertEquals(null, failure[0]);
    }

    private static long finish(AsyncMessageWriter w) throws Exception {
        final CountDownLatch done = new CountDownLatch(1);
        final long[] uid = {-1};
        final Throwable[] failure = new Throwable[1];
        w.finish(new CompletionHandler<Long, Void>() {
            @Override public void completed(Long r, Void a) { uid[0] = r.longValue(); done.countDown(); }
            @Override public void failed(Throwable t, Void a) { failure[0] = t; done.countDown(); }
        });
        assertTrue(done.await(10, TimeUnit.SECONDS));
        assertEquals(null, failure[0]);
        return uid[0];
    }

    private String content(int number) throws IOException {
        ReadableByteChannel ch = mailbox.getMessageContent(number);
        ByteBuffer buf = ByteBuffer.allocate(1 << 16);
        StringBuilder sb = new StringBuilder();
        while (ch.read(buf) >= 0) {
            buf.flip();
            sb.append(new String(buf.array(), 0, buf.limit(), StandardCharsets.ISO_8859_1));
            buf.clear();
        }
        ch.close();
        return sb.toString();
    }

    @Test
    public void aMessageWrittenInPiecesIsStoredEscapedAndReadBackWhole() throws Exception {
        AsyncMessageWriter w = mailbox.openAsyncAppend(null, null);
        assertNotNull("an mbox file has an asynchronous writer", w);
        // the pieces cut the "From " of the second line, and the header
        write(w, "Subject: s\r\n");
        write(w, "\r\nhello\r\nFr");
        write(w, "om a friend\r\nbye\r\n");
        assertEquals(1L, finish(w));
        assertEquals(1, mailbox.getMessageCount());
        assertEquals("Subject: s\r\n\r\nhello\r\nFrom a friend\r\nbye\r\n", content(1));
        String stored = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
        assertTrue(stored, stored.contains("\r\n>From a friend\r\n"));
    }

    @Test
    public void severalMessagesFollowOnFromEachOther() throws Exception {
        for (int i = 1; i <= 3; i++) {
            AsyncMessageWriter w = mailbox.openAsyncAppend(null, null);
            write(w, "Subject: " + i + "\r\n\r\nFrom me " + i);   // no line end: one is added
            assertEquals((long) i, finish(w));
        }
        assertEquals(3, mailbox.getMessageCount());
        assertEquals("Subject: 2\r\n\r\nFrom me 2\r\n", content(2));
    }

    @Test
    public void anAbortedMessageLeavesTheFileAsItWas() throws Exception {
        AsyncMessageWriter first = mailbox.openAsyncAppend(null, null);
        write(first, "Subject: kept\r\n\r\nbody\r\n");
        finish(first);
        byte[] before = Files.readAllBytes(file);
        AsyncMessageWriter w = mailbox.openAsyncAppend(null, null);
        write(w, "Subject: lost\r\n\r\nbody that is never finished\r\n");
        w.abort();
        assertTrue(java.util.Arrays.equals(before, Files.readAllBytes(file)));
        assertEquals(1, mailbox.getMessageCount());
        // and appending goes on
        AsyncMessageWriter again = mailbox.openAsyncAppend(null, null);
        write(again, "Subject: next\r\n\r\nbody\r\n");
        assertEquals(2L, finish(again));
    }

    @Test
    public void theFileIsTheSameAsTheOneTheBlockingAppendWrites() throws Exception {
        String[] messages = {
            "Subject: a\r\n\r\nFrom me\r\nplain\r\n",
            "Subject: b\r\n\r\nFrom you",
            "Subject: c\r\nFrom: x\r\n\r\n",
            "",
            "Subject: e\r\n\r\nFrom\r\nFrom \r\nFromage\r\n",
        };
        Path other = folder.newFolder().toPath().resolve("blocking.mbox");
        MboxMailbox blocking = new MboxMailbox(other, "blocking", false);
        try {
            for (String message : messages) {
                java.time.OffsetDateTime date = java.time.OffsetDateTime.parse("2025-01-02T03:04:05Z");
                AsyncMessageWriter w = mailbox.openAsyncAppend(null, date);
                for (int i = 0; i < message.length(); i += 3) {
                    write(w, message.substring(i, Math.min(message.length(), i + 3)));
                }
                finish(w);
                blocking.startAppendMessage(null, date);
                blocking.appendMessageContent(ByteBuffer.wrap(message.getBytes(StandardCharsets.ISO_8859_1)));
                blocking.endAppendMessage();
            }
        } finally {
            blocking.close(false);
        }
        assertTrue(java.util.Arrays.equals(Files.readAllBytes(other), Files.readAllBytes(file)));
    }

    @Test
    public void aLargeMessageIsWrittenInManyChunks() throws Exception {
        AsyncMessageWriter w = mailbox.openAsyncAppend(null, null);
        write(w, "Subject: big\r\n\r\n");
        StringBuilder expected = new StringBuilder("Subject: big\r\n\r\n");
        for (int i = 0; i < 2000; i++) {
            String block = (i % 7 == 0 ? "From line " : "line ") + i + "\r\n";
            write(w, block);
            expected.append(block);
        }
        finish(w);
        String all = expected.toString();
        assertEquals(all, content(1));
    }

    /** An abort takes effect at once, even with a write not yet accounted for. */
    @Test(timeout = 30000)
    public void anotherAppendCanStartAsSoonAsOneIsAborted() throws Exception {
        final AsyncMessageWriter first = mailbox.openAsyncAppend(null, null);
        final AsyncMessageWriter[] second = new AsyncMessageWriter[1];
        final Throwable[] refused = new Throwable[1];
        final CountDownLatch done = new CountDownLatch(1);
        // the writer counts a write as finished only after telling its caller,
        // so from here it is still pending
        first.write(ByteBuffer.wrap("Subject: lost\r\n".getBytes(StandardCharsets.US_ASCII)),
                new CompletionHandler<Integer, ByteBuffer>() {
            @Override
            public void completed(Integer r, ByteBuffer a) {
                first.abort();
                try {
                    second[0] = mailbox.openAsyncAppend(null, null);
                } catch (Exception e) {
                    refused[0] = e;
                }
                done.countDown();
            }

            @Override
            public void failed(Throwable t, ByteBuffer a) {
                refused[0] = t;
                done.countDown();
            }
        });
        assertTrue(done.await(10, TimeUnit.SECONDS));
        assertEquals(null, refused[0]);

        write(second[0], "Subject: next\r\n\r\nbody\r\n");
        // the aborted writer tidying up must not free the second one's place
        boolean onlyOne = false;
        try {
            mailbox.openAsyncAppend(null, null);
        } catch (IllegalStateException expected) {
            onlyOne = true;
        }
        assertTrue("two appends open at once", onlyOne);
        assertEquals(1L, finish(second[0]));
        assertEquals("Subject: next\r\n\r\nbody\r\n", content(1));
    }

}
