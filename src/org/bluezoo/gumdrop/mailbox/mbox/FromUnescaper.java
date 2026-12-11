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

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * Turns the stored form of an mbox message back into the message: each
 * {@code >From } at the start of a line in the body becomes {@code From }.
 * Headers are left as they are, and the body starts after the first blank
 * line.
 *
 * <p>This is a push transform. Bytes go in as they are read, in chunks of any
 * size, and the result is written to a buffer the caller provides, so a
 * message is never held whole. The header/body boundary and a
 * {@code >From } cut by the end of a chunk are carried over to the next
 * {@link #receive}. At the end of the message {@link #finish} writes out
 * what is still held.
 *
 * <p>Output never exceeds input, and the same bytes come out however they
 * are split.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
final class FromUnescaper {

    private static final byte[] ESCAPED = ">From ".getBytes(StandardCharsets.US_ASCII);
    private static final byte LF = '\n';
    private static final byte CR = '\r';

    // header: 0 nothing pending, 1 after a line feed, 2 after a line feed and a carriage return
    private int headerState;
    private boolean inBody;
    private boolean atLineStart = true;
    // how much of ">From " has been seen at the start of a line, and is held back
    private int held;

    // output that did not fit, to go out first the next time (at most the held bytes and one more)
    private final byte[] pending = new byte[ESCAPED.length + 1];
    private int pendingFrom;
    private int pendingTo;

    private long produced;
    private long bodyStart = -1;

    /**
     * Reads from {@code in} and writes to {@code out} until the input is used
     * up or the output is full. Call again with more input, or more room.
     *
     * @param in the stored bytes
     * @param out where the message bytes go
     */
    void receive(ByteBuffer in, ByteBuffer out) {
        while (true) {
            drain(out);
            if (pendingFrom < pendingTo || !in.hasRemaining() || !out.hasRemaining()) {
                return;
            }
            byte b = in.get();
            if (!inBody) {
                header(b, out);
            } else {
                body(b, out);
            }
        }
    }

    /**
     * Writes out what is held back, at the end of the message.
     *
     * @param out where the message bytes go
     * @return true when everything has been written; false if the output
     *         filled first and this must be called again
     */
    boolean finish(ByteBuffer out) {
        if (held > 0) {
            for (int i = 0; i < held; i++) {
                emit(ESCAPED[i], out);
            }
            held = 0;
        }
        drain(out);
        return pendingFrom == pendingTo;
    }

    /** The number of bytes of the message produced so far, counting any not yet written. */
    long produced() {
        return produced;
    }

    /** Where the body starts in the message, or -1 if the blank line has not been seen. */
    long bodyStart() {
        return bodyStart;
    }

    private void header(byte b, ByteBuffer out) {
        emit(b, out);
        boolean end = false;
        if (headerState == 0) {
            headerState = b == LF ? 1 : 0;
        } else if (headerState == 1) {
            if (b == LF) {
                end = true;
            } else {
                headerState = b == CR ? 2 : 0;
            }
        } else {
            if (b == LF) {
                end = true;
            } else {
                headerState = 0;
            }
        }
        if (end) {
            inBody = true;
            bodyStart = produced;
            atLineStart = true;
        }
    }

    private void body(byte b, ByteBuffer out) {
        if (held > 0) {
            if (b == ESCAPED[held]) {
                held++;
                if (held == ESCAPED.length) {
                    // the whole of ">From ": drop the angle bracket
                    for (int i = 1; i < ESCAPED.length; i++) {
                        emit(ESCAPED[i], out);
                    }
                    held = 0;
                    atLineStart = false;
                }
                return;
            }
            // it was not an escaped line after all
            for (int i = 0; i < held; i++) {
                emit(ESCAPED[i], out);
            }
            held = 0;
            atLineStart = false;
        }
        if (atLineStart && b == ESCAPED[0]) {
            held = 1;
            return;
        }
        emit(b, out);
        atLineStart = b == LF;
    }

    private void emit(byte b, ByteBuffer out) {
        produced++;
        if (pendingFrom == pendingTo && out.hasRemaining()) {
            out.put(b);
        } else {
            pending[pendingTo++] = b;
        }
    }

    private void drain(ByteBuffer out) {
        while (pendingFrom < pendingTo && out.hasRemaining()) {
            out.put(pending[pendingFrom++]);
        }
        if (pendingFrom == pendingTo) {
            pendingFrom = 0;
            pendingTo = 0;
        }
    }
}
