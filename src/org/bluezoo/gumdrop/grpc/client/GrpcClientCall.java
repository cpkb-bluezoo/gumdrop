/*
 * GrpcClientCall.java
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

package org.bluezoo.gumdrop.grpc.client;

/**
 * A gRPC call in progress, as returned by {@link GrpcClient#call}.
 *
 * <p>This is the client's whole handle on a call. A call that streams its
 * request sends the messages through it. A deadline and metadata will be
 * further methods of this interface.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public interface GrpcClientCall {

    /**
     * Cancels the call. The request stream is reset, so the server is told
     * the client is no longer interested; nothing further is delivered to the
     * response handler. Has no effect on a call that has finished.
     */
    void cancel();

    /**
     * Sends a request message on a call that was started without one, for an
     * RPC that streams its requests. The message is framed and sent as the
     * connection has room for it. One message at a time is held: another is
     * refused until this one has gone, so wait while {@link #isReady()} is
     * {@code false}. Does nothing if the call has ended.
     *
     * @param message the serialised request message
     * @throws IllegalStateException if the request has been ended already,
     *         with {@link #halfClose()} or by the call having been made with
     *         its one request message, or if the previous message is still
     *         being sent
     */
    void send(java.nio.ByteBuffer message);

    /**
     * Whether {@link #send} will accept a message now.
     *
     * @return false while a message is still being sent, and once the request
     *         has ended
     */
    boolean isReady();

    /**
     * Registers a one-shot callback for when the previous message has gone and
     * the connection has room. Replaces any callback pending. Does nothing
     * once the request has ended.
     *
     * @param callback the callback, run on the connection's thread
     */
    void onReady(Runnable callback);

    /**
     * Ends the request stream (half-close): the client will send no more
     * messages, but the response continues. Does nothing if it has been
     * ended already.
     */
    void halfClose();

    /**
     * Stops response messages being delivered until
     * {@link #resumeResponses()}, so that a server sending faster than the
     * handler can work is slowed. What has already been read is still
     * delivered.
     */
    void pauseResponses();

    /** Resumes delivery of response messages after {@link #pauseResponses()}. */
    void resumeResponses();
}
