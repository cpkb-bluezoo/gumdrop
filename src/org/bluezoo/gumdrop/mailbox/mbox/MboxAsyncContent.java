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
import java.nio.channels.AsynchronousFileChannel;
import java.nio.channels.CompletionHandler;
import java.nio.channels.FileChannel;

import org.bluezoo.gumdrop.mailbox.AsyncMessageContent;

/**
 * One message of an mbox file for an event-driven reader: the file is read
 * with asynchronous positional reads, a chunk at a time, and each chunk is
 * run through {@link FromLineTransform} as it arrives. Nothing blocks the
 * caller's thread and no more than a chunk is held, whatever the size of the
 * message.
 *
 * <p>The unescaped text has no index, so the reader keeps a cursor: reads that
 * follow on from each other, as a transfer does, cost only what they read. A
 * read from earlier than the cursor starts again from the top of the
 * message, and one from further on skips what lies between. Reads must not
 * overlap.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
final class MboxAsyncContent implements AsyncMessageContent {

    private final AsynchronousFileChannel file;
    private final FileChannel sync;
    private final long start;
    private final long end;
    private final long size;
    private final long bodyOffset;
    private final int chunk;

    // the cursor
    private FromLineTransform unescaper = FromLineTransform.unescaping();
    private ByteBuffer raw;
    private long next;
    private long position;
    private boolean finished;

    /**
     * @param file the mbox file, open for reading, or null if the file system has
     *        no asynchronous channels
     * @param sync the mbox file for plain reads, used when there is no {@code file};
     *        it is the mailbox's, and is not closed here
     * @param start where the message starts in it
     * @param end where it ends
     * @param size the size of the message once unescaped
     * @param bodyOffset where the body starts in the unescaped message, or -1
     * @param chunk how much to read from the file at once
     */
    MboxAsyncContent(AsynchronousFileChannel file, FileChannel sync, long start, long end,
            long size, long bodyOffset, int chunk) {
        this.file = file;
        this.sync = sync;
        this.start = start;
        this.end = end;
        this.size = size;
        this.bodyOffset = bodyOffset;
        this.chunk = chunk;
        rewind();
    }

    private void rewind() {
        unescaper = FromLineTransform.unescaping();
        raw = ByteBuffer.allocate(chunk);
        raw.limit(0);
        next = start;
        position = 0;
        finished = false;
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
    public synchronized void read(ByteBuffer dst, long at, CompletionHandler<Integer, ByteBuffer> handler) {
        if (at < 0 || at >= size) {
            handler.completed(Integer.valueOf(-1), dst);
            return;
        }
        if (at < position) {
            rewind();
        }
        pump(dst, at - position, handler);
    }

    /**
     * Produces output until there is some for the reader, first throwing away
     * {@code skip} bytes, and reading the file as needed.
     */
    private synchronized void pump(final ByteBuffer dst, long skip,
            final CompletionHandler<Integer, ByteBuffer> handler) {
        ByteBuffer scratch = null;
        while (true) {
            ByteBuffer target = dst;
            if (skip > 0) {
                if (scratch == null) {
                    scratch = ByteBuffer.allocate(8192);
                }
                scratch.clear();
                scratch.limit((int) Math.min(scratch.capacity(), skip));
                target = scratch;
            }
            int before = target.position();
            unescaper.receive(raw, target);
            int n = target.position() - before;
            if (n == 0 && !raw.hasRemaining() && next >= end && !finished) {
                finished = true;
                unescaper.finish(target);
                n = target.position() - before;
            }
            if (n > 0) {
                position += n;
                if (target == dst) {
                    handler.completed(Integer.valueOf(n), dst);
                    return;
                }
                skip -= n;
                continue;
            }
            if (raw.hasRemaining()) {
                continue;
            }
            if (next >= end) {
                handler.completed(Integer.valueOf(-1), dst);
                return;
            }
            if (file == null) {
                // no asynchronous channels here: a plain read, in the loop so that a
                // long skip does not nest
                raw.clear();
                raw.limit((int) Math.min(raw.capacity(), end - next));
                try {
                    int got = sync.read(raw, next);
                    if (got <= 0) {
                        raw.limit(0);
                        next = end;
                    } else {
                        next += got;
                        raw.flip();
                    }
                } catch (IOException | RuntimeException e) {
                    handler.failed(e, dst);
                    return;
                }
                continue;
            }
            refill(dst, skip, handler);
            return;
        }
    }

    /** Starts the next read of the file; the work goes on from its completion. */
    private void refill(final ByteBuffer dst, final long skip,
            final CompletionHandler<Integer, ByteBuffer> handler) {
        raw.clear();
        raw.limit((int) Math.min(raw.capacity(), end - next));
        try {
            file.read(raw, next, null, new CompletionHandler<Integer, Void>() {
                @Override
                public void completed(Integer result, Void attachment) {
                    synchronized (MboxAsyncContent.this) {
                        if (result == null || result.intValue() <= 0) {
                            raw.limit(0);
                            next = end; // the file is shorter than it was
                        } else {
                            next += result.intValue();
                            raw.flip();
                        }
                        pump(dst, skip, handler);
                    }
                }

                @Override
                public void failed(Throwable error, Void attachment) {
                    handler.failed(error, dst);
                }
            });
        } catch (RuntimeException e) {
            handler.failed(e, dst);
        }
    }

    @Override
    public void close() throws IOException {
        if (file != null) {
            file.close();
        }
    }
}
