/*
 * ResponseBodyWriter.java
 * Copyright (C) 2025, 2026 Chris Burdess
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

package org.bluezoo.gumdrop.http.server;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Queue;

/**
 * Writes buffers to a response as it has room for them, holding what it has
 * not yet taken.
 *
 * <p>{@link HttpResponse#bodyContent} may take only part of a buffer. A handler
 * that already holds its data gives it to one of these, and ends the message
 * from {@link #whenDrained}. A handler that produces data as it goes should
 * use {@link HttpResponse#onWritable} itself and produce no more than is
 * taken. Use one writer for a response, on the connection's thread; while it
 * holds data the response's {@code onWritable} callback is its own.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class ResponseBodyWriter {

    private final HttpResponse response;
    private final Queue<ByteBuffer> unsent = new ArrayDeque<ByteBuffer>();
    private final Runnable resume = new Runnable() {
        @Override
        public void run() {
            waiting = false;
            send();
        }
    };
    private Runnable drained;
    private boolean waiting;
    // readable from any thread
    private volatile long pending;

    /**
     * @param response the response to write to
     */
    public ResponseBodyWriter(HttpResponse response) {
        this.response = response;
    }

    /**
     * Writes a buffer, after any already held. The buffer belongs to this
     * writer until it has drained.
     *
     * @param data the body data
     */
    public void write(ByteBuffer data) {
        unsent.add(data);
        pending += data.remaining();
        if (!waiting) {
            send();
        }
    }

    /**
     * Runs a task once everything written has been taken: now, if it already
     * has been. A second task replaces the first.
     *
     * @param task what to run
     */
    public void whenDrained(Runnable task) {
        if (unsent.isEmpty()) {
            task.run();
        } else {
            drained = task;
        }
    }

    /**
     * May be called from any thread.
     *
     * @return the number of bytes held, not yet taken by the response
     */
    public long pendingBytes() {
        return pending;
    }

    /**
     * Discards what is held, for a response that has failed, and runs the
     * task that was waiting for it to drain.
     */
    public void abort() {
        unsent.clear();
        pending = 0;
        waiting = false;
        send();
    }

    private void send() {
        ByteBuffer next = unsent.peek();
        while (next != null) {
            int before = next.remaining();
            response.bodyContent(next);
            pending -= before - next.remaining();
            if (next.hasRemaining()) {
                waiting = true;
                response.onWritable(resume);
                return;
            }
            unsent.remove();
            next = unsent.peek();
        }
        if (drained != null) {
            Runnable task = drained;
            drained = null;
            task.run();
        }
    }
}
