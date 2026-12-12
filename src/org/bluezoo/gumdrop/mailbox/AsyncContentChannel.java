/*
 * BufferedAsyncMessageContent.java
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
import java.util.concurrent.CountDownLatch;

/**
 * A blocking channel over asynchronous message content, for the few readers
 * that cannot be driven by completions (a parser that pulls its input) and
 * run on a storage thread, where waiting is allowed.
 *
 * <p>Each read asks the content for the next bytes and waits for them, so no
 * more than the caller's buffer is held. Closing the channel closes the
 * content.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see AsyncMessageContent#asChannel()
 */
final class AsyncContentChannel implements ReadableByteChannel {

    /** One read, and the thread waiting for it. */
    private static final class Wait implements CompletionHandler<Integer, ByteBuffer> {
        private final CountDownLatch done = new CountDownLatch(1);
        private int count;
        private Throwable failure;

        @Override
        public void completed(Integer result, ByteBuffer attachment) {
            count = result.intValue();
            done.countDown();
        }

        @Override
        public void failed(Throwable t, ByteBuffer attachment) {
            failure = t;
            done.countDown();
        }
    }

    private final AsyncMessageContent content;
    private final long limit;
    private long position;
    private boolean open = true;

    /**
     * @param content the content to read, from its start
     * @param limit the offset at which to report the end, or
     *        {@code Long.MAX_VALUE} to read it all
     */
    AsyncContentChannel(AsyncMessageContent content, long limit) {
        this.content = content;
        this.limit = limit;
    }

    @Override
    public int read(ByteBuffer dst) throws IOException {
        if (!open) {
            throw new ClosedChannelException();
        }
        if (!dst.hasRemaining()) {
            return 0;
        }
        if (position >= limit) {
            return -1;
        }
        int room = dst.remaining();
        if (limit - position < room) {
            // the buffer is the caller's: ask for no more than the end
            ByteBuffer part = dst.duplicate();
            part.limit(dst.position() + (int) (limit - position));
            int n = readOnce(part);
            if (n > 0) {
                dst.position(part.position());
            }
            return n;
        }
        return readOnce(dst);
    }

    private int readOnce(ByteBuffer dst) throws IOException {
        Wait wait = new Wait();
        content.read(dst, position, wait);
        try {
            wait.done.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted reading a message");
        }
        if (wait.failure != null) {
            if (wait.failure instanceof IOException) {
                throw (IOException) wait.failure;
            }
            throw new IOException(wait.failure);
        }
        if (wait.count > 0) {
            position += wait.count;
        }
        return wait.count;
    }

    @Override
    public boolean isOpen() {
        return open;
    }

    @Override
    public void close() throws IOException {
        if (open) {
            open = false;
            content.close();
        }
    }

}
