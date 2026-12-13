/*
 * HttpRequestChannel.java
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

package org.bluezoo.gumdrop.telemetry.otlp;

import java.util.Queue;
import java.util.ArrayDeque;
import org.bluezoo.gumdrop.http.client.HttpRequest;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.WritableByteChannel;

/**
 * A {@link WritableByteChannel} that writes to an {@link HttpRequest} body.
 *
 * <p>This allows protobuf serializers to stream directly to an HTTP request,
 * enabling true streaming for HTTP/2 or chunked HTTP/1.1 transfers.
 *
 * <p>Usage:
 * <pre>
 * HttpRequest request = client.post("/v1/traces", handler);
 * request.header("Content-Type", "application/x-protobuf");
 * request.header("Transfer-Encoding", "chunked");
 *
 * HttpRequestChannel channel = new HttpRequestChannel(request);
 * traceSerializer.serialize(trace, channel);
 * channel.close();  // Calls endMessage()
 * </pre>
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
class HttpRequestChannel implements WritableByteChannel {

    private final HttpRequest request;
    private boolean open;

    private final Queue<ByteBuffer> unsent = new ArrayDeque<ByteBuffer>();
    private final Runnable resume = new Runnable() {
        @Override
        public void run() {
            send();
        }
    };
    private boolean waiting;
    /**
     * Creates a channel that writes to the given HTTP request.
     *
     * <p>The request's fields must already have been set.
     *
     * @param request the HTTP request
     */
    HttpRequestChannel(HttpRequest request) {
        this.request = request;
        this.open = true;
    }

    /**
     * Takes all of {@code src}. What the request has no room for yet is held
     * here and sent as room is found.
     */
    @Override
    public synchronized int write(ByteBuffer src) throws IOException {
        if (!open) {
            throw new ClosedChannelException();
        }
        int remaining = src.remaining();
        if (remaining == 0) {
            return 0;
        }
        ByteBuffer copy = ByteBuffer.allocate(remaining);
        copy.put(src);
        copy.flip();
        unsent.add(copy);
        if (!waiting) {
            send();
        }
        return remaining;
    }

    @Override
    public boolean isOpen() {
        return open;
    }

    /** Ends the request, once everything written has been sent. */
    @Override
    public synchronized void close() throws IOException {
        if (open) {
            open = false;
            if (!waiting) {
                send();
            }
        }
    }

    // sends until there is no more room, then waits to be told there is
    private synchronized void send() {
        waiting = false;
        ByteBuffer next = unsent.peek();
        while (next != null) {
            request.bodyContent(next);
            if (next.hasRemaining()) {
                waiting = true;
                request.onWritable(resume);
                return;
            }
            unsent.remove();
            next = unsent.peek();
        }
        if (!open) {
            request.endMessage();
        }
    }
}
