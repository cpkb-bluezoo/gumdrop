/*
 * WebSocketEventHandler.java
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

package org.bluezoo.gumdrop.websocket;

import java.nio.ByteBuffer;

/**
 * Handler for WebSocket lifecycle events (RFC 6455).
 *
 * <p>Implement this interface to receive WebSocket events. When used with
 * {@link org.bluezoo.gumdrop.websocket.server.WebSocketRequestHandler},
 * implement its {@code ConnectionHandlerFactory} to return instances of
 * this handler. Alternatively, an HTTP request handler can upgrade
 * manually via
 * {@link org.bluezoo.gumdrop.http.server.HttpResponse#upgradeToWebSocket}.
 *
 * <p>Example usage:
 * <pre>{@code
 * HttpServer server = HttpServer.compose()
 *         .listener(new Http2Listener().port(8080))
 *         .streamHandler(WebSocketRequestHandler.builder()
 *                 .onConnect(new WebSocketRequestHandler.ConnectionHandlerFactory() {
 *                     public WebSocketEventHandler create(String requestPath,
 *                                                         WebSocketRequestHandler.UpgradeRequest request) {
 *                         return new DefaultWebSocketEventHandler() {
 *                             @Override
 *                             public void textMessageReceived(WebSocketSession session,
 *                                                             String message) {
 *                                 session.sendText("Echo: " + message);
 *                             }
 *                         };
 *                     }
 *                 })
 *                 .build())
 *         .server();
 * }</pre>
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see <a href="https://tools.ietf.org/html/rfc6455">RFC 6455: The WebSocket Protocol</a>
 * @see WebSocketSession
 * @see DefaultWebSocketEventHandler
 * @see org.bluezoo.gumdrop.websocket.server.WebSocketRequestHandler
 */
public interface WebSocketEventHandler {

    /**
     * Called when the WebSocket connection is established.
     *
     * <p>This is called after the 101 Switching Protocols response has been
     * sent and the connection is ready for bidirectional communication.
     *
     * @param session the session for sending messages
     */
    void opened(WebSocketSession session);

    /**
     * Called when a text message is received from the peer.
     *
     * @param session the session for sending replies
     * @param message the received text message
     */
    void textMessageReceived(WebSocketSession session, String message);

    /**
     * Called when a binary message is received from the peer.
     *
     * @param session the session for sending replies
     * @param data the received binary data
     */
    void binaryMessageReceived(WebSocketSession session, ByteBuffer data);

    /**
     * RFC 6455 section 7.4 - called when the WebSocket connection is closed.
     *
     * <p>This is called after the closing handshake is complete.
     * The session is no longer usable after this method returns.
     *
     * @param code the close code (RFC 6455 section 7.4.1)
     * @param reason the close reason (may be null or empty)
     */
    void closed(int code, String reason);

    /**
     * Called when an error occurs on the WebSocket connection.
     *
     * @param cause the error that occurred
     */
    void error(Throwable cause);

}
