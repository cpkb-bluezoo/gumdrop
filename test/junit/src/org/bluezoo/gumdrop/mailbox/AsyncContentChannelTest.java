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

package org.bluezoo.gumdrop.mailbox;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.CompletionHandler;
import java.nio.channels.ReadableByteChannel;
import java.nio.charset.StandardCharsets;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * {@link AsyncContentChannel}: a blocking channel over asynchronous content,
 * for readers that pull their input on a storage thread.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class AsyncContentChannelTest {

    private static final String TEXT = "0123456789abcdef";

    /** Content that completes each read on a thread of its own, after a count of reads. */
    private static final class Content implements AsyncMessageContent {
        final byte[] data = TEXT.getBytes(StandardCharsets.US_ASCII);
        volatile boolean closed;
        volatile IOException fail;
        volatile boolean never;
        int reads;

        @Override
        public long size() {
            return data.length;
        }

        @Override
        public long bodyOffset() {
            return -1;
        }

        @Override
        public synchronized void read(final ByteBuffer dst, final long position,
                final CompletionHandler<Integer, ByteBuffer> handler) {
            reads++;
            if (never) {
                return;
            }
            new Thread() {
                @Override
                public void run() {
                    if (fail != null) {
                        handler.failed(fail, dst);
                        return;
                    }
                    if (position >= data.length) {
                        handler.completed(Integer.valueOf(-1), dst);
                        return;
                    }
                    int n = (int) Math.min(dst.remaining(), data.length - position);
                    dst.put(data, (int) position, n);
                    handler.completed(Integer.valueOf(n), dst);
                }
            }.start();
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private static String drain(ReadableByteChannel in, int room) throws IOException {
        StringBuilder sb = new StringBuilder();
        ByteBuffer buf = ByteBuffer.allocate(room);
        while (in.read(buf) >= 0) {
            buf.flip();
            sb.append(StandardCharsets.US_ASCII.decode(buf));
            buf.clear();
        }
        return sb.toString();
    }

    @Test(timeout = 30000)
    public void readsEveryByteInOrderWhateverTheBufferSize() throws IOException {
        for (int room = 1; room <= 20; room++) {
            AsyncContentChannel in = new AsyncContentChannel(new Content(), Long.MAX_VALUE);
            assertEquals("buffer " + room, TEXT, drain(in, room));
        }
    }

    @Test(timeout = 30000)
    public void stopsAtTheLimitWhereverItFallsInABuffer() throws IOException {
        for (int limit = 0; limit <= TEXT.length(); limit++) {
            for (int room = 1; room <= 6; room++) {
                AsyncContentChannel in = new AsyncContentChannel(new Content(), limit);
                assertEquals("limit " + limit + " buffer " + room,
                        TEXT.substring(0, limit), drain(in, room));
            }
        }
    }

    @Test(timeout = 30000)
    public void fillsABufferThatDoesNotStartAtZero() throws IOException {
        AsyncContentChannel in = new AsyncContentChannel(new Content(), 5);
        ByteBuffer buf = ByteBuffer.allocate(10);
        buf.put((byte) '>').put((byte) '>');
        assertEquals(5, in.read(buf));
        assertEquals(7, buf.position());
        assertEquals(">>01234", new String(buf.array(), 0, 7, StandardCharsets.US_ASCII));
        assertEquals(-1, in.read(buf));
    }

    @Test(timeout = 30000)
    public void anEmptyBufferIsReadAsZeroWithoutAsking() throws IOException {
        Content c = new Content();
        AsyncContentChannel in = new AsyncContentChannel(c, Long.MAX_VALUE);
        assertEquals(0, in.read(ByteBuffer.allocate(0)));
        assertEquals(0, c.reads);
    }

    @Test(timeout = 30000)
    public void aFailedReadIsAnIoException() {
        Content c = new Content();
        c.fail = new IOException("disk gone");
        AsyncContentChannel in = new AsyncContentChannel(c, Long.MAX_VALUE);
        try {
            in.read(ByteBuffer.allocate(4));
            fail("the read failed");
        } catch (IOException e) {
            assertEquals("disk gone", e.getMessage());
        }
    }

    @Test(timeout = 30000)
    public void closingClosesTheContentOnceAndStopsReads() throws IOException {
        Content c = new Content();
        AsyncContentChannel in = new AsyncContentChannel(c, Long.MAX_VALUE);
        assertTrue(in.isOpen());
        in.close();
        in.close();
        assertTrue(c.closed);
        assertFalse(in.isOpen());
        try {
            in.read(ByteBuffer.allocate(4));
            fail("closed");
        } catch (ClosedChannelException expected) {
            // as for any channel
        }
    }

    @Test(timeout = 30000)
    public void aWaitingReadCanBeInterrupted() throws Exception {
        final Content c = new Content();
        c.never = true;
        final AsyncContentChannel in = new AsyncContentChannel(c, Long.MAX_VALUE);
        final Throwable[] outcome = new Throwable[1];
        Thread reader = new Thread() {
            @Override
            public void run() {
                try {
                    in.read(ByteBuffer.allocate(4));
                } catch (Throwable t) {
                    outcome[0] = t;
                }
            }
        };
        reader.start();
        while (c.reads == 0) {
            Thread.yield();
        }
        reader.interrupt();
        reader.join(10000);
        assertFalse(reader.isAlive());
        assertTrue(String.valueOf(outcome[0]), outcome[0] instanceof InterruptedIOException);
    }

    @Test(timeout = 30000)
    public void asChannelIsTheWholeContentFromTheStart() throws IOException {
        Content c = new Content();
        ReadableByteChannel in = c.asChannel();
        assertEquals(TEXT, drain(in, 5));
        in.close();
        assertTrue(c.closed);
    }
}
