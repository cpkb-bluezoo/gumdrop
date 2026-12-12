/*
 * MaildirMailboxTest.java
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

package org.bluezoo.gumdrop.mailbox.maildir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.CompletionHandler;
import java.nio.channels.ReadableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.bluezoo.gumdrop.mailbox.AsyncMessageContent;
import org.bluezoo.gumdrop.mailbox.AsyncMessageWriter;
import org.bluezoo.gumdrop.mailbox.Flag;
import org.bluezoo.gumdrop.mailbox.Mailbox;
import org.bluezoo.gumdrop.testsupport.memfs.MemoryFileSystem;
import java.util.Collections;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.nio.file.attribute.FileTime;
import org.bluezoo.gumdrop.mailbox.SearchCriteria;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests for {@link MaildirMailbox} on an in-memory file system.
 *
 * <p>An in-memory provider has no asynchronous file channels, which is the
 * same situation as any other file system that lacks them (a zip file
 * system, for instance). The mailbox still streams, through a stand-in
 * channel that does plain reads and writes on threads of its own.
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class MaildirMailboxTest {

    private static final String MESSAGE =
            "From: a@example.com\r\nSubject: hi\r\n\r\nbody\r\n";

    private Path root;
    private MaildirMailboxStore store;
    private Mailbox inbox;

    @Before
    public void setUp() throws IOException {
        MemoryFileSystem mem = MemoryFileSystem.create();
        root = mem.getPath("/mail");
        Files.createDirectories(root);
        store = new MaildirMailboxStore(root);
        store.open("alice");
        inbox = store.openMailbox("INBOX", false);
    }

    @After
    public void tearDown() throws IOException {
        inbox.close(false);
        store.close();
    }

    private void append(String text) throws IOException {
        inbox.startAppendMessage(null, null);
        inbox.appendMessageContent(ByteBuffer.wrap(text.getBytes(StandardCharsets.US_ASCII)));
        inbox.endAppendMessage();
    }

    private static String readAll(ReadableByteChannel in) throws IOException {
        StringBuilder sb = new StringBuilder();
        ByteBuffer buf = ByteBuffer.allocate(64);
        try {
            while (in.read(buf) >= 0) {
                buf.flip();
                sb.append(StandardCharsets.US_ASCII.decode(buf));
                buf.clear();
            }
        } finally {
            in.close();
        }
        return sb.toString();
    }

    @Test
    public void testBlockingAppendAndReadBack() throws IOException {
        append(MESSAGE);
        assertEquals(1, inbox.getMessageCount());
        assertEquals(MESSAGE, readAll(inbox.getMessageContent(1)));
    }

    /** Reads the whole of a message through its asynchronous reader. */
    private static String readAsync(AsyncMessageContent content) throws Exception {
        StringBuilder sb = new StringBuilder();
        long position = 0;
        while (true) {
            final ByteBuffer dst = ByteBuffer.allocate(16);
            final CountDownLatch done = new CountDownLatch(1);
            final int[] n = new int[1];
            content.read(dst, position, new CompletionHandler<Integer, ByteBuffer>() {
                @Override
                public void completed(Integer result, ByteBuffer attachment) {
                    n[0] = result.intValue();
                    done.countDown();
                }

                @Override
                public void failed(Throwable t, ByteBuffer attachment) {
                    n[0] = Integer.MIN_VALUE;
                    done.countDown();
                }
            });
            assertTrue("no completion", done.await(10, TimeUnit.SECONDS));
            assertTrue("read failed", n[0] != Integer.MIN_VALUE);
            if (n[0] < 0) {
                return sb.toString();
            }
            dst.flip();
            sb.append(StandardCharsets.US_ASCII.decode(dst));
            position += n[0];
        }
    }

    /** The outcome of an asynchronous write or finish. */
    private static final class Result<T> implements CompletionHandler<T, Object> {
        final CountDownLatch done = new CountDownLatch(1);
        volatile T value;
        volatile Throwable failure;

        @Override
        public void completed(T result, Object attachment) {
            value = result;
            done.countDown();
        }

        @Override
        public void failed(Throwable t, Object attachment) {
            failure = t;
            done.countDown();
        }

        T await() throws Exception {
            assertTrue("no completion", done.await(10, TimeUnit.SECONDS));
            assertNull("failed: " + failure, failure);
            return value;
        }
    }

    private static void write(AsyncMessageWriter w, String text) throws Exception {
        ByteBuffer src = ByteBuffer.wrap(text.getBytes(StandardCharsets.US_ASCII));
        while (src.hasRemaining()) {
            final Result<Integer> r = new Result<Integer>();
            w.write(src, new CompletionHandler<Integer, ByteBuffer>() {
                @Override
                public void completed(Integer result, ByteBuffer attachment) {
                    r.completed(result, null);
                }

                @Override
                public void failed(Throwable t, ByteBuffer attachment) {
                    r.failed(t, null);
                }
            });
            r.await();
        }
    }

    @Test(timeout = 30000)
    public void testAsyncContentStreamsWithoutAsyncChannels() throws Exception {
        append(MESSAGE);
        AsyncMessageContent content = inbox.openAsyncContent(1);
        assertNotNull("every mailbox streams, whatever its file system", content);
        try {
            assertEquals(MESSAGE.length(), content.size());
            assertEquals(MESSAGE.indexOf("\r\n\r\n") + 4, content.bodyOffset());
            assertEquals(MESSAGE, readAsync(content));
        } finally {
            content.close();
        }
    }

    @Test(timeout = 30000)
    public void testAsyncAppendStreamsWithoutAsyncChannels() throws Exception {
        AsyncMessageWriter w = inbox.openAsyncAppend(
                EnumSet.of(Flag.SEEN), null);
        assertNotNull("every mailbox streams, whatever its file system", w);
        write(w, MESSAGE.substring(0, 10));
        write(w, MESSAGE.substring(10));
        final Result<Long> finished = new Result<Long>();
        w.finish(new CompletionHandler<Long, Void>() {
            @Override
            public void completed(Long result, Void attachment) {
                finished.completed(result, null);
            }

            @Override
            public void failed(Throwable t, Void attachment) {
                finished.failed(t, null);
            }
        });
        assertTrue("a uid", finished.await().longValue() > 0);
        assertEquals(1, inbox.getMessageCount());
        assertTrue(inbox.getFlags(1).contains(Flag.SEEN));
        AsyncMessageContent content = inbox.openAsyncContent(1);
        try {
            assertEquals(MESSAGE, readAsync(content));
        } finally {
            content.close();
        }
        assertNoTempFile();
    }

    @Test(timeout = 30000)
    public void testAbortedAsyncAppendLeavesNoTempFile() throws Exception {
        AsyncMessageWriter w = inbox.openAsyncAppend(null, null);
        write(w, MESSAGE);
        w.abort();
        assertEquals(0, inbox.getMessageCount());
        assertNoTempFile();
    }

    private void assertNoTempFile() throws IOException {
        DirectoryStream<Path> tmp = Files.newDirectoryStream(root.resolve("alice/tmp"));
        try {
            assertTrue("no orphaned temp file", !tmp.iterator().hasNext());
        } finally {
            tmp.close();
        }
    }

    @Test(timeout = 30000)
    public void appendTakesAnEmptySetOfAnyKind() throws IOException {
        inbox.startAppendMessage(Collections.<Flag>emptySet(), null);
        inbox.appendMessageContent(ByteBuffer.wrap(MESSAGE.getBytes(StandardCharsets.US_ASCII)));
        inbox.endAppendMessage();
        assertEquals(1, inbox.getMessageCount());
    }

    @Test(timeout = 30000)
    public void asyncAppendTakesAnEmptySetOfAnyKind() throws IOException {
        inbox.openAsyncAppend(Collections.<Flag>emptySet(), null).abort();
    }

    @Test(timeout = 30000)
    public void replaceFlagsTakesAnEmptySetOfAnyKind() throws IOException {
        append(MESSAGE);
        inbox.setFlags(1, EnumSet.of(Flag.SEEN), true);
        inbox.replaceFlags(1, Collections.<Flag>emptySet());
        assertTrue(inbox.getFlags(1).isEmpty());
    }


    private OffsetDateTime dateOf(int number) throws IOException {
        return ((MaildirMessageDescriptor) inbox.getMessage(number)).getInternalDate();
    }

    private void reopen() throws IOException {
        inbox.close(false);
        inbox = store.openMailbox("INBOX", false);
    }

    @Test(timeout = 30000)
    public void appendKeepsItsInternalDate() throws IOException {
        OffsetDateTime date = OffsetDateTime.of(2001, 3, 4, 5, 6, 7, 0, ZoneOffset.UTC);
        inbox.startAppendMessage(null, date);
        inbox.appendMessageContent(ByteBuffer.wrap(MESSAGE.getBytes(StandardCharsets.US_ASCII)));
        inbox.endAppendMessage();
        assertEquals(date, dateOf(1));
        inbox.setFlags(1, EnumSet.of(Flag.SEEN), true);
        reopen();
        assertEquals(date, dateOf(1));
        assertEquals("[1]", inbox.search(SearchCriteria.on(date.toLocalDate())).toString());
    }

    @Test(timeout = 30000)
    public void deliveredMessageIsDatedByItsFile() throws IOException {
        // named by another program, in seconds, as Maildir has it
        Path file = root.resolve("alice").resolve("cur").resolve("1700000000.M1P1.host:2,");
        Files.write(file, MESSAGE.getBytes(StandardCharsets.US_ASCII));
        OffsetDateTime date = OffsetDateTime.of(2002, 2, 2, 2, 2, 2, 0, ZoneOffset.UTC);
        Files.setLastModifiedTime(file, FileTime.from(date.toInstant()));
        reopen();
        assertEquals(date, dateOf(1));
        assertEquals("[1]", inbox.search(SearchCriteria.on(date.toLocalDate())).toString());
    }

}
