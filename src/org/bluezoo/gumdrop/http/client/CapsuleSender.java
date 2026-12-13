/*
 * H2ConnectUdpResponseHandler.java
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

package org.bluezoo.gumdrop.http.client;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ResourceBundle;

/**
 * Writes capsules (RFC 9297) to a request. A capsule must go whole once any
 * of it has been taken, so the rest of a partly taken one is kept until the
 * request has room. A datagram that would have to wait is dropped instead,
 * as a datagram may be; a control capsule waits, one at a time.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
final class CapsuleSender {

    private static final ResourceBundle L10N =
            ResourceBundle.getBundle("org.bluezoo.gumdrop.http.client.L10N");

    private final HttpRequest request;
    private final Runnable resume = new Runnable() {
        @Override
        public void run() {
            send();
        }
    };
    private ByteBuffer current;   // partly taken
    private ByteBuffer control;   // a control capsule waiting its turn
    private boolean closing;

    CapsuleSender(HttpRequest request) {
        this.request = request;
    }

    synchronized void datagram(ByteBuffer capsule) {
        if (current != null || closing) {
            return;
        }
        int length = capsule.remaining();
        request.bodyContent(capsule);
        if (capsule.hasRemaining() && capsule.remaining() < length) {
            current = capsule;
            request.onWritable(resume);
        }
    }

    synchronized void control(ByteBuffer capsule) throws IOException {
        if (closing || control != null) {
            throw new IOException(L10N.getString("err.capsule_not_sent"));
        }
        if (current != null) {
            control = capsule;
            return;
        }
        current = capsule;
        send();
    }

    /** Ends the request once nothing is waiting to go. */
    synchronized void close() {
        closing = true;
        if (current == null) {
            request.endMessage();
        }
    }

    private synchronized void send() {
        while (current != null) {
            request.bodyContent(current);
            if (current.hasRemaining()) {
                request.onWritable(resume);
                return;
            }
            current = control;
            control = null;
        }
        if (closing) {
            request.endMessage();
        }
    }
}
