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
import java.util.List;

import org.bluezoo.gumdrop.http.HttpStatus;
import org.bluezoo.gumdrop.http.Capsule;
import org.bluezoo.gumdrop.http.CapsuleParser;
import org.bluezoo.gumdrop.http.HttpDatagramContext;

/**
 * RFC 9298 -- bridges a generic HTTP/2 Extended CONNECT response ({@link
 * HttpResponseHandler}) to a {@link ConnectUdpEventHandler}/{@link
 * ConnectUdpSession} pair.
 *
 * <p>Unlike the h3 client (which has its own dedicated {@code
 * H3ClientStream}), h2 responses already route generically through
 * {@link HttpResponseHandler} -- a {@code 200} to an Extended CONNECT is
 * indistinguishable, at that layer, from a {@code 200} to any other
 * request. This class is what makes it CONNECT-UDP-shaped: {@link
 * #endHeaders} signals acceptance (called as soon as the server's
 * header section has arrived, i.e. exactly when the
 * tunnel is accepted -- see {@code H2WebSocketResponseHandler}'s own
 * documentation for why HTTP/2 can signal this eagerly, unlike HTTP/3),
 * and {@link #bodyContent} parses each DATA frame's bytes as
 * Capsule Protocol capsules (RFC 9297 section 3.2) instead of a plain
 * response body, delivering {@link Capsule#TYPE_DATAGRAM} payloads (RFC
 * 9298 section 5) as UDP payloads. Direct client-side mirror of {@code
 * org.bluezoo.gumdrop.websocket.client.H2WebSocketResponseHandler}.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see ConnectUdpClient
 * @see <a href="https://www.rfc-editor.org/rfc/rfc9298">RFC 9298</a>
 */
class H2ConnectUdpResponseHandler extends DefaultHttpResponseHandler {

    private HttpRequest request;
    private final ConnectUdpEventHandler eventHandler;
    private final CapsuleParser capsuleParser = new CapsuleParser();

    private boolean opened;
    private boolean failed;

    /**
     * For a handler created before its request is: the request, which the
     * handler writes the tunnel to, is supplied with {@link #bindRequest}.
     */
    H2ConnectUdpResponseHandler(ConnectUdpEventHandler eventHandler) {
        this.eventHandler = eventHandler;
    }

    /** Supplies the request this handler is receiving the response to. */
    void bindRequest(HttpRequest request) {
        this.request = request;
    }

    H2ConnectUdpResponseHandler(HttpRequest request, ConnectUdpEventHandler eventHandler) {
        this.request = request;
        this.eventHandler = eventHandler;
    }

    @Override
    public void status(int code) {
        HttpStatus status = HttpStatus.fromCode(code);
        if (status.isSuccess()) {
            return;
        }
        failed = true;
        eventHandler.error(new IOException(
                "CONNECT-UDP request failed: " + status));
    }

    @Override
    public void endHeaders() {
        if (failed) {
            return;
        }
        opened = true;
        eventHandler.opened(new H2ClientConnectUdpSession(request));
    }

    @Override
    public void bodyContent(ByteBuffer data) {
        if (!opened) {
            return;
        }
        List<Capsule> capsules;
        try {
            capsules = capsuleParser.push(data);
        } catch (CapsuleParser.CapsuleException e) {
            eventHandler.error(e);
            return;
        }
        for (int i = 0; i < capsules.size(); i++) {
            Capsule capsule = capsules.get(i);
            if (capsule.getType() != Capsule.TYPE_DATAGRAM) {
                continue;
            }
            HttpDatagramContext decoded = HttpDatagramContext.decode(ByteBuffer.wrap(capsule.getValue()));
            if (decoded != null && decoded.getContextId() == HttpDatagramContext.REGISTERED_CONTEXT_ID) {
                eventHandler.datagramReceived(decoded.getPayload());
            }
        }
    }

    @Override
    public void endMessage() {
        if (opened) {
            eventHandler.closed();
        }
    }

    @Override
    public void failed(Exception ex) {
        if (!failed) {
            failed = true;
            eventHandler.error(ex);
        }
    }

    /**
     * The {@link ConnectUdpSession} handed to the application -- kept
     * separate from {@link H2ConnectUdpResponseHandler} itself; see
     * {@code org.bluezoo.gumdrop.http.h3.H3ClientConnectUdpResponseHandler}'s
     * own documentation for why.
     */
    private static class H2ClientConnectUdpSession implements ConnectUdpSession {

        private final HttpRequest request;
        private final RequestBodyWriter body;

        H2ClientConnectUdpSession(HttpRequest request) {
            this.request = request;
            this.body = new RequestBodyWriter(request);
        }

        @Override
        public void sendDatagram(ByteBuffer payload) throws IOException {
            ByteBuffer contextEncoded =
                    HttpDatagramContext.encode(HttpDatagramContext.REGISTERED_CONTEXT_ID, payload);
            byte[] contextBytes = new byte[contextEncoded.remaining()];
            contextEncoded.get(contextBytes);
            byte[] capsuleBytes = Capsule.datagram(contextBytes).encode();
            body.write(ByteBuffer.wrap(capsuleBytes));
        }

        @Override
        public void close() {
            body.whenDrained(new Runnable() {
                @Override
                public void run() {
                    request.endMessage();
                }
            });
        }
    }
}
