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
import java.nio.channels.AsynchronousFileChannel;
import java.nio.file.OpenOption;
import java.nio.file.Path;

/**
 * Opens asynchronous file channels for mailbox implementations on any file
 * system.
 *
 * <p>Where the file system provider has asynchronous channels (the default
 * one does) this is {@link AsynchronousFileChannel#open}. Where it has not (a
 * zip or in-memory file system, for instance) the channel returned does
 * plain reads and writes on threads of its own and reports to the same
 * completion handlers, so an implementation of
 * {@link Mailbox#openAsyncContent(int)} and
 * {@link Mailbox#openAsyncAppend(java.util.Set, java.time.OffsetDateTime)}
 * can be written once, against {@link AsynchronousFileChannel}, and never has
 * to answer that it cannot stream.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public final class AsyncFileChannels {

    private AsyncFileChannels() {
    }

    /**
     * Opens a file for asynchronous reads and writes.
     *
     * @param path the file
     * @param options how to open it, as for
     *        {@link AsynchronousFileChannel#open(Path, OpenOption...)}
     * @return the channel; never null
     * @throws IOException if the file cannot be opened
     */
    public static AsynchronousFileChannel open(Path path, OpenOption... options)
            throws IOException {
        try {
            return AsynchronousFileChannel.open(path, options);
        } catch (UnsupportedOperationException e) {
            return ThreadedFileChannel.create(path, options);
        }
    }

}
