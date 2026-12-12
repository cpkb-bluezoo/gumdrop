/*
 * RecordingStubEndpoint.java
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

package org.bluezoo.gumdrop.testsupport;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;

import org.bluezoo.gumdrop.mailbox.AsyncMessageContent;
import org.bluezoo.gumdrop.mailbox.AsyncMessageWriter;
import org.bluezoo.gumdrop.mailbox.BufferedAsyncMessageContent;

/**
 * What a small stand-in {@code Mailbox} needs to meet the streaming contract
 * without a file behind it: content served from the bytes its blocking
 * channel gives, and a refusal of messages for one that takes none.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public final class StubMailboxes {

    private StubMailboxes() {
    }

    /**
     * Content for the message a stand-in's blocking channel reads, held in
     * memory (a stand-in's messages are small). Closes the channel.
     *
     * @param channel the message as the stand-in gives it
     * @return the content, readable asynchronously
     * @throws IOException if the channel cannot be read
     */
    public static AsyncMessageContent contentOf(ReadableByteChannel channel)
            throws IOException {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteBuffer buf = ByteBuffer.allocate(4096);
            while (channel.read(buf) >= 0) {
                buf.flip();
                out.write(buf.array(), 0, buf.limit());
                buf.clear();
            }
            return new BufferedAsyncMessageContent(out.toByteArray());
        } finally {
            channel.close();
        }
    }

    /**
     * For a stand-in that takes no messages.
     *
     * @return never
     * @throws IOException always
     */
    public static AsyncMessageWriter noAppend() throws IOException {
        throw new IOException("this mailbox takes no messages");
    }

}
