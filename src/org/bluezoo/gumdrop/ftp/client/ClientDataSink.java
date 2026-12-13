/*
 * ClientDataSink.java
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

package org.bluezoo.gumdrop.ftp.client;

import java.nio.ByteBuffer;

/**
 * Sink for uploading file content over an FTP data connection (STOR/APPE).
 * RFC 959 section 4.1.3.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see StorReplyHandler#handleReadyToSend
 */
public interface ClientDataSink {

    /**
     * Writes a chunk of file content to the data connection. The data is
     * consumed, and copied: the buffer is the caller's again on return.
     * Any amount may be written, but what has not yet been sent is held in
     * memory, so a large file is better written a piece at a time, each
     * piece after {@link #onWriteReady}.
     *
     * @param data the content to write
     */
    void write(ByteBuffer data);

    /**
     * Asks to be told, once, when everything written so far has been sent.
     * The callback runs on the connection's thread. A second request
     * replaces the first; it is not run if the transfer fails.
     *
     * @param callback what to run
     */
    void onWriteReady(Runnable callback);

    /**
     * Signals that all content has been written. Closes the data
     * connection; the transfer completes once the server's final reply
     * (226) also arrives.
     */
    void finish();

}
