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
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.channels.ReadableByteChannel;

/**
 * The text of one message of an mbox file, read from the file a chunk at a
 * time and turned back into the message as it goes (see
 * {@link FromLineTransform}), so that memory in use does not depend on the size
 * of the message.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
final class MboxContentChannel implements ReadableByteChannel {

    /** How much of the file is read at once. */
    static final int CHUNK = 32768;

    private final FileChannel file;
    private final long end;
    private final long limit;
    private final ByteBuffer raw;
    private final FromLineTransform unescaper = FromLineTransform.unescaping();
    private long next;
    private long delivered;
    private boolean finished;
    private boolean open = true;

    /**
     * @param file the mbox file
     * @param start where the message starts in it
     * @param end where the message ends
     * @param limit how many bytes of the message to give, or Long.MAX_VALUE for all
     * @param chunk how much to read from the file at once
     */
    MboxContentChannel(FileChannel file, long start, long end, long limit, int chunk) {
        this.file = file;
        this.next = start;
        this.end = end;
        this.limit = limit;
        this.raw = ByteBuffer.allocate(chunk);
        raw.limit(0);
    }

    @Override
    public int read(ByteBuffer dst) throws IOException {
        if (!open) {
            throw new ClosedChannelException();
        }
        long room = Math.min(dst.remaining(), limit - delivered);
        if (room <= 0) {
            return dst.hasRemaining() ? -1 : 0;
        }
        int oldLimit = dst.limit();
        int start = dst.position();
        dst.limit(start + (int) room);
        try {
            while (true) {
                unescaper.receive(raw, dst);
                if (dst.position() > start) {
                    break;
                }
                if (raw.hasRemaining()) {
                    continue; // output full is the only way here, and then something was written
                }
                if (next >= end) {
                    if (!finished) {
                        finished = true;
                        unescaper.finish(dst);
                        if (dst.position() > start) {
                            break;
                        }
                    }
                    return -1;
                }
                raw.clear();
                raw.limit((int) Math.min(raw.capacity(), end - next));
                int n = file.read(raw, next);
                if (n <= 0) {
                    raw.limit(0);
                    next = end; // the file is shorter than it was
                    continue;
                }
                next += n;
                raw.flip();
            }
        } finally {
            dst.limit(oldLimit);
        }
        int n = dst.position() - start;
        delivered += n;
        return n;
    }

    /** Where the body starts in the message, once the blank line has been read, else -1. */
    long bodyStart() {
        return unescaper.bodyStart();
    }

    /**
     * Reads a message through once, without keeping it, to find its size and
     * where the body starts and where the first {@code bodyLines} lines of the
     * body end.
     *
     * @param file the mbox file
     * @param start where the message starts in it
     * @param end where the message ends
     * @param bodyLines how many lines of the body the top is to hold
     * @return the size, the start of the body (or -1), and the end of the top
     */
    static long[] measure(FileChannel file, long start, long end, int bodyLines) throws IOException {
        MboxContentChannel in = new MboxContentChannel(file, start, end, Long.MAX_VALUE, CHUNK);
        ByteBuffer buf = ByteBuffer.allocate(8192);
        long position = 0;
        long topEnd = -1;
        int lines = 0;
        while (in.read(buf) >= 0) {
            buf.flip();
            long bodyStart = in.bodyStart();
            for (int i = 0; i < buf.limit(); i++) {
                long at = position + i;
                if (topEnd < 0 && bodyLines > 0 && bodyStart >= 0 && at >= bodyStart
                        && buf.get(i) == '\n') {
                    lines++;
                    if (lines == bodyLines) {
                        topEnd = at + 1;
                    }
                }
            }
            position += buf.limit();
            buf.clear();
        }
        long bodyStart = in.bodyStart();
        if (topEnd < 0) {
            // no body lines asked for, or fewer than asked: the header, or the whole
            topEnd = (bodyLines > 0 || bodyStart < 0) ? position : bodyStart;
        }
        return new long[] {position, bodyStart, topEnd};
    }

    @Override
    public boolean isOpen() {
        return open;
    }

    @Override
    public void close() {
        open = false;
    }
}
