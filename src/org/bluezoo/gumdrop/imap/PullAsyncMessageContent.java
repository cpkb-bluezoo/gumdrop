/*
 * CoveredRanges.java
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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.CompletionHandler;
import java.nio.channels.ReadableByteChannel;
import java.util.concurrent.Callable;

import org.bluezoo.gumdrop.StorageExecutor;
import org.bluezoo.gumdrop.mailbox.AsyncMessageContent;
import org.bluezoo.gumdrop.mailbox.Mailbox;
import org.bluezoo.gumdrop.mailbox.MessageDescriptor;

/**
 * Message content for a mailbox that has no asynchronous channels, read a
 * chunk at a time from its pull channel on a storage thread, so a FETCH
 * sends the message without holding it in memory.
 *
 * <p>Reads are asked for in order, as the response is written, so the one
 * channel is read straight on. A read behind the channel's position starts
 * the channel again. At most one read is in flight at a time.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
final class PullAsyncMessageContent implements AsyncMessageContent {

    /** Runs blocking reads off the event loop and reports back on it. */
    interface Submitter {
        <T> void submit(Callable<T> operation, StorageExecutor.Callback<T> callback);
    }

    /** The most header read to find where the body starts. */
    static final int MAX_HEADER_BYTES = 4 * 1024 * 1024;

    private final Mailbox mailbox;
    private final int messageNumber;
    private final long size;
    private final long bodyOffset;
    private final Submitter submitter;
    private ReadableByteChannel channel;
    private long channelPosition;
    private boolean closed;

    private PullAsyncMessageContent(Mailbox mailbox, int messageNumber,
            long size, long bodyOffset, Submitter submitter) {
        this.mailbox = mailbox;
        this.messageNumber = messageNumber;
        this.size = size;
        this.bodyOffset = bodyOffset;
        this.submitter = submitter;
    }

    /**
     * Opens the content of a message, reading as far as the end of its
     * header to find where the body starts. Blocks: call it from a storage
     * thread.
     *
     * @param mailbox the mailbox
     * @param messageNumber the message
     * @param submitter how later reads are run off the event loop
     * @return the content
     * @throws IOException if the message cannot be read
     */
    static PullAsyncMessageContent open(Mailbox mailbox, int messageNumber,
            Submitter submitter) throws IOException {
        MessageDescriptor desc = mailbox.getMessage(messageNumber);
        long size = (desc != null) ? desc.getSize() : -1;
        long offset = -1;
        try (ReadableByteChannel ch = mailbox.getMessageContent(messageNumber)) {
            byte[] header = readHeader(ch, MAX_HEADER_BYTES);
            if (header != null && endsWithBlankLine(header)) {
                offset = header.length;
            }
        } catch (HeaderTooLarge e) {
            offset = -1;
        }
        return new PullAsyncMessageContent(mailbox, messageNumber, size, offset,
                submitter);
    }

    /** The header was longer than the caller allows. */
    static final class HeaderTooLarge extends IOException {
        private static final long serialVersionUID = 1L;

        HeaderTooLarge() {
            super("message header too large");
        }
    }

    /**
     * Reads a message up to and including the blank line that ends its
     * header, or to its end if it has none, and no further.
     *
     * @param channel the message content
     * @param cap the most header to read
     * @return the header bytes
     * @throws IOException on a read failure, or HeaderTooLarge when the
     *         header is longer than the cap
     */
    static byte[] readHeader(ReadableByteChannel channel, int cap)
            throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
        ByteBuffer buf = ByteBuffer.allocate(8192);
        int state = 1; // 1 at the start of a line, 2 after a CR there
        while (channel.read(buf) != -1) {
            buf.flip();
            while (buf.hasRemaining()) {
                byte b = buf.get();
                out.write(b);
                if (b == '\n') {
                    if (state == 1 || state == 2) {
                        return out.toByteArray();
                    }
                    state = 1;
                } else if (b == '\r' && state == 1) {
                    state = 2;
                } else {
                    state = 0;
                }
                if (out.size() > cap) {
                    throw new HeaderTooLarge();
                }
            }
            buf.clear();
        }
        return out.toByteArray();
    }

    /** True if bytes read by readHeader stopped at a blank line. */
    static boolean endsWithBlankLine(byte[] header) {
        int n = header.length;
        if (n >= 2 && header[n - 1] == '\n' && header[n - 2] == '\n') {
            return true;
        }
        return n >= 4 && header[n - 1] == '\n' && header[n - 2] == '\r'
                && header[n - 3] == '\n' && header[n - 4] == '\r';
    }

    @Override
    public long size() {
        return size;
    }

    @Override
    public long bodyOffset() {
        return bodyOffset;
    }

    @Override
    public void read(final ByteBuffer dst, final long position,
            final CompletionHandler<Integer, ByteBuffer> handler) {
        submitter.submit(new Callable<Integer>() {
            @Override
            public Integer call() throws IOException {
                return Integer.valueOf(readAt(dst, position));
            }
        }, new StorageExecutor.Callback<Integer>() {
            @Override
            public void completed(Integer result) {
                handler.completed(result, dst);
            }

            @Override
            public void failed(Throwable error) {
                handler.failed(error, dst);
            }
        });
    }

    private synchronized int readAt(ByteBuffer dst, long position)
            throws IOException {
        if (closed) {
            throw new IOException("content closed");
        }
        if (channel == null || position < channelPosition) {
            if (channel != null) {
                channel.close();
            }
            channel = mailbox.getMessageContent(messageNumber);
            channelPosition = 0;
        }
        if (channelPosition < position) {
            ByteBuffer skip = ByteBuffer.allocate(8192);
            while (channelPosition < position) {
                skip.clear();
                skip.limit((int) Math.min(skip.capacity(), position - channelPosition));
                int n = channel.read(skip);
                if (n < 0) {
                    return -1;
                }
                channelPosition += n;
            }
        }
        int n = channel.read(dst);
        if (n > 0) {
            channelPosition += n;
        }
        return n;
    }

    @Override
    public synchronized void close() throws IOException {
        closed = true;
        if (channel != null) {
            ReadableByteChannel c = channel;
            channel = null;
            c.close();
        }
    }
}
