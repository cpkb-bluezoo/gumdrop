/*
 * WebSocketClientProtocolHandler.java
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

package org.bluezoo.gumdrop.websocket.client;

import java.util.ArrayDeque;
import java.util.concurrent.atomic.AtomicInteger;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.ResourceBundle;
import java.util.logging.Logger;

import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.http.HttpMessageHandler;
import org.bluezoo.gumdrop.http.HttpStatus;
import org.bluezoo.gumdrop.http.client.AltSvcListener;
import org.bluezoo.gumdrop.http.client.DefaultHttpResponseHandler;
import org.bluezoo.gumdrop.http.client.HttpClientHandler;
import org.bluezoo.gumdrop.http.client.HttpClientProtocolHandler;
import org.bluezoo.gumdrop.websocket.WebSocketConnection;
import org.bluezoo.gumdrop.websocket.WebSocketEventHandler;
import org.bluezoo.gumdrop.websocket.WebSocketExtension;
import org.bluezoo.gumdrop.websocket.WebSocketHandshake;
import org.bluezoo.gumdrop.websocket.WebSocketSession;
import org.bluezoo.gumdrop.telemetry.EventLogger;
import org.bluezoo.gumdrop.telemetry.TelemetryConfig;

/**
 * Protocol handler for WebSocket client connections (RFC 6455 section 4.1).
 *
 * <p>Extends {@link HttpClientProtocolHandler} to add WebSocket upgrade
 * handling. Before the upgrade, HTTP parsing proceeds normally. Once a
 * 101 Switching Protocols response is received and validated (section 4.1 step 5),
 * this handler switches to WebSocket mode (section 5) and routes all subsequent
 * data to the {@link WebSocketConnection}.
 *
 * <p>This class is not intended to be used directly. Use
 * {@link WebSocketClient} instead.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see <a href="https://tools.ietf.org/html/rfc6455">RFC 6455: The WebSocket Protocol</a>
 * @see WebSocketClient
 * @see HttpClientProtocolHandler
 */
class WebSocketClientProtocolHandler extends HttpClientProtocolHandler {

    private static final Logger LOGGER =
            Logger.getLogger(WebSocketClientProtocolHandler.class.getName());

    private EventLogger events() {
        return (endpoint != null ? endpoint.getTelemetryConfig() : new TelemetryConfig()).getLogger(WebSocketClientProtocolHandler.class, L10N);
    }
    private static final ResourceBundle L10N =
            ResourceBundle.getBundle("org.bluezoo.gumdrop.websocket.L10N");

    private final WebSocketEventHandler eventHandler;

    private String websocketKey;
    private List<WebSocketExtension> requestedExtensions = Collections.emptyList();
    private volatile boolean webSocketMode;
    private ClientWebSocketConnection webSocketConnection;

    // What the 101 response being switched on said, as the events delivered
    // by protocolSwitchEvents(): the values handleProtocolSwitch() validates
    private String switchUpgrade;
    private String switchConnection;
    private String switchAccept;
    private String switchExtensions;

    /**
     * Creates a WebSocket client protocol handler.
     *
     * @param clientHandler the HTTP client handler for connection lifecycle
     * @param eventHandler the WebSocket event handler for application events
     * @param host the target host
     * @param port the target port
     * @param secure whether this is a secure (TLS) connection
     */
    WebSocketClientProtocolHandler(HttpClientHandler clientHandler,
                                   WebSocketEventHandler eventHandler,
                                   String host, int port,
                                   boolean secure) {
        super(clientHandler, host, port, secure);
        this.eventHandler = eventHandler;
    }

    /**
     * Sets the Sec-WebSocket-Key that was sent in the upgrade request.
     * This is needed to validate the server's Sec-WebSocket-Accept response.
     *
     * @param key the key sent in the upgrade request
     */
    void setWebSocketKey(String key) {
        this.websocketKey = key;
    }

    /**
     * RFC 6455 section 9 - sets the extensions that were offered in the request.
     * Used to match against the server's accepted extensions in the response.
     *
     * @param extensions the requested extensions
     */
    void setRequestedExtensions(List<WebSocketExtension> extensions) {
        this.requestedExtensions = extensions != null ? extensions : Collections.emptyList();
    }

    /**
     * Exposes the inherited Alt-Svc listener hook to {@link WebSocketClient},
     * in the same package but not a subclass of
     * {@link HttpClientProtocolHandler}. An override cannot narrow the
     * inherited method's access, so this stays {@code protected} -- callers
     * in this package (like {@link WebSocketClient}) can still reach it.
     *
     * @param listener the listener, or null to disable
     */
    @Override
    public void setAltSvcListener(AltSvcListener listener) {
        super.setAltSvcListener(listener);
    }

    /**
     * Returns the active WebSocket connection, or null if the upgrade
     * has not yet completed.
     *
     * @return the WebSocket connection
     */
    WebSocketConnection getWebSocketConnection() {
        return webSocketConnection;
    }

    /**
     * Keeps the fields of the 101 response that RFC 6455 section 4.1 step 5
     * validates, and the extensions the server accepted.
     */
    @Override
    protected HttpMessageHandler protocolSwitchEvents() {
        switchUpgrade = null;
        switchConnection = null;
        switchAccept = null;
        switchExtensions = null;
        return new DefaultHttpResponseHandler() {
            @Override
            public void header(String name, ByteBuffer value) {
                byte[] octets = new byte[value.remaining()];
                value.duplicate().get(octets);
                String text = new String(octets, StandardCharsets.ISO_8859_1).trim();
                if ("upgrade".equalsIgnoreCase(name)) {
                    switchUpgrade = combine(switchUpgrade, text);
                } else if ("connection".equalsIgnoreCase(name)) {
                    switchConnection = combine(switchConnection, text);
                } else if ("sec-websocket-accept".equalsIgnoreCase(name)) {
                    if (switchAccept == null) {
                        switchAccept = text;
                    }
                } else if ("sec-websocket-extensions".equalsIgnoreCase(name)) {
                    if (switchExtensions == null) {
                        switchExtensions = text;
                    }
                }
            }
        };
    }

    private static String combine(String existing, String value) {
        return existing == null ? value : existing + ", " + value;
    }

    /** RFC 6455 section 4.1 - validates the server's 101 response and switches to WebSocket mode. */
    @Override
    protected boolean handleProtocolSwitch(HttpStatus status) {
        if (websocketKey == null) {
            return false;
        }

        if (!WebSocketHandshake.validateUpgradeResponse(websocketKey,
                switchUpgrade, switchConnection, switchAccept)) {
            events().warn("warn.upgrade_response_validation_failed").emit();
            eventHandler.error(new IOException("Invalid WebSocket upgrade response"));
            return false;
        }

        LOGGER.fine(L10N.getString("fine.upgrade_accepted"));

        // RFC 6455 section 9 - negotiate extensions from server response
        List<WebSocketExtension> activeExtensions = negotiateResponseExtensions();

        webSocketConnection = new ClientWebSocketConnection(eventHandler);
        webSocketConnection.setClientMode(true);
        webSocketConnection.setTransport(new ClientWebSocketTransport());
        if (!activeExtensions.isEmpty()) {
            webSocketConnection.setExtensions(activeExtensions);
        }

        webSocketMode = true;

        // Clean up HTTP state
        currentStream = null;
        parseState = ParseState.IDLE;

        // Any WebSocket bytes that followed the upgrade response in the
        // same buffer are re-dispatched to receive() by the HTTP layer
        // once this hook returns.

        webSocketConnection.notifyConnectionOpen();

        return true;
    }

    /**
     * Tells the base class's {@code receive()} loop to stop once
     * {@link #handleProtocolSwitch} has switched to WebSocket mode
     * mid-call, since that method already drained the remainder of
     * {@code currentReceiveBuffer} itself.
     */
    @Override
    protected boolean isExternallyHandled() {
        return webSocketMode;
    }

    /** RFC 6455 section 5 - routes data to WebSocket frame processing after upgrade. */
    @Override
    public void receive(ByteBuffer data) {
        if (webSocketMode) {
            try {
                webSocketConnection.processIncomingData(data);
            } catch (IOException e) {
                events().warn("warn.websocket_data_error").thrown(e).emit();
                eventHandler.error(e);
            }
            return;
        }
        super.receive(data);
    }

    @Override
    public void disconnected() {
        if (webSocketMode && webSocketConnection != null) {
            webSocketConnection.notifyTransportClosed(1001, "Transport closed");
            return;
        }
        super.disconnected();
    }

    /**
     * RFC 6455 section 9.1 - processes the server's Sec-WebSocket-Extensions
     * response and activates matching extensions from our offer list.
     */
    private List<WebSocketExtension> negotiateResponseExtensions() {
        return WebSocketHandshake.reconcileExtensions(switchExtensions, requestedExtensions);
    }

    // -------------------------------------------------------------------------
    // WebSocket transport bridge
    // -------------------------------------------------------------------------

    /**
     * Transport implementation that sends WebSocket frames through the
     * underlying TCP endpoint.
     */
    private class ClientWebSocketTransport
            implements WebSocketConnection.WebSocketTransport {

        // no more messages are accepted while this much is waiting
        private static final int SEND_WINDOW = 256 * 1024;
        // handed to the connection's thread and not yet given to the endpoint
        private final AtomicInteger inFlight = new AtomicInteger();
        // the rest is used on the connection's thread only: frames not yet
        // wholly written, and what is waiting on them
        private final ArrayDeque<ByteBuffer> frames = new ArrayDeque<ByteBuffer>();
        private Runnable readyCallback;
        private boolean closePending;

        private final Runnable writeMore = new Runnable() {
            @Override
            public void run() {
                writeFrames();
            }
        };

        @Override
        public boolean isReady() {
            Endpoint ep = endpoint;
            return ep != null && inFlight.get() + ep.pendingWriteBytes() < SEND_WINDOW;
        }

        @Override
        public void onReady(final Runnable callback) {
            final Endpoint ep = endpoint;
            if (ep == null) {
                return;
            }
            ep.execute(new Runnable() {
                @Override
                public void run() {
                    readyCallback = callback;
                    if (!frames.isEmpty()) {
                        return;     // run once they are written
                    }
                    if (ep.pendingWriteBytes() > 0) {
                        ep.onWriteReady(writeMore);
                    } else {
                        ep.scheduleTimer(0L, writeMore);
                    }
                }
            });
        }

        @Override
        public void sendFrame(ByteBuffer frameData) throws IOException {
            final Endpoint ep = endpoint;
            if (ep == null) {
                throw new IOException("Endpoint not available");
            }
            // Application threads may call WebSocketSession.sendText() etc;
            // the I/O must run on the connection's own selector loop.
            final ByteBuffer frame = frameData;
            inFlight.addAndGet(frame.remaining());
            ep.execute(new Runnable() {
                @Override
                public void run() {
                    frames.add(frame);
                    if (frames.size() == 1) {
                        writeFrames();
                    }
                }
            });
        }

        // gives the endpoint as much as it has room for, keeping the rest
        private void writeFrames() {
            Endpoint ep = endpoint;
            if (ep == null || !ep.isOpen()) {
                frames.clear();
                return;
            }
            while (!frames.isEmpty()) {
                ByteBuffer frame = frames.peek();
                int n = Math.min(frame.remaining(), SEND_WINDOW - ep.pendingWriteBytes());
                if (n <= 0) {
                    ep.onWriteReady(writeMore);
                    return;
                }
                ByteBuffer piece = frame.duplicate();
                piece.limit(piece.position() + n);
                frame.position(frame.position() + n);
                inFlight.addAndGet(-n);
                ep.send(piece);
                if (!frame.hasRemaining()) {
                    frames.poll();
                }
            }
            if (closePending) {
                ep.close();
            } else if (readyCallback != null) {
                if (isReady()) {
                    Runnable callback = readyCallback;
                    readyCallback = null;
                    callback.run();
                } else {
                    ep.onWriteReady(writeMore);
                }
            }
        }

        @Override
        public void pauseRead() {
            final Endpoint ep = endpoint;
            if (ep != null) {
                ep.execute(new Runnable() {
                    @Override
                    public void run() {
                        ep.pauseRead();
                    }
                });
            }
        }

        @Override
        public void resumeRead() {
            final Endpoint ep = endpoint;
            if (ep != null) {
                ep.execute(new Runnable() {
                    @Override
                    public void run() {
                        ep.resumeRead();
                    }
                });
            }
        }

        @Override
        public void close(boolean normalClose) throws IOException {
            final Endpoint ep = endpoint;
            if (ep != null) {
                ep.execute(new Runnable() {
                    @Override
                    public void run() {
                        if (frames.isEmpty()) {
                            ep.close();
                        } else {
                            closePending = true;
                        }
                    }
                });
            }
        }
    }

    // -------------------------------------------------------------------------
    // Inner WebSocket connection and session
    // -------------------------------------------------------------------------

    /**
     * Concrete WebSocket connection that delegates events to a
     * {@link WebSocketEventHandler}.
     */
    private static class ClientWebSocketConnection extends WebSocketConnection {

        private final WebSocketEventHandler handler;
        private final ClientWebSocketSession session;

        ClientWebSocketConnection(WebSocketEventHandler handler) {
            this.handler = handler;
            this.session = new ClientWebSocketSession(this);
        }

        @Override
        protected void opened() {
            handler.opened(session);
        }

        @Override
        protected void textMessageReceived(String message) {
            handler.textMessageReceived(session, message);
        }

        @Override
        protected void binaryMessageReceived(ByteBuffer data) {
            handler.binaryMessageReceived(session, data);
        }

        @Override
        protected void closed(int code, String reason) {
            handler.closed(code, reason);
        }

        @Override
        protected void error(Throwable cause) {
            handler.error(cause);
        }

        /**
         * Notifies the connection that the transport has been closed
         * without a close frame exchange (abnormal close).
         */
        void notifyTransportClosed(int code, String reason) {
            if (isOpen()) {
                abnormalClose(code, reason);
            }
        }
    }

    /**
     * Session implementation that wraps a {@link ClientWebSocketConnection}
     * to expose the {@link WebSocketSession} interface.
     */
    private static class ClientWebSocketSession implements WebSocketSession {

        private final ClientWebSocketConnection connection;

        ClientWebSocketSession(ClientWebSocketConnection connection) {
            this.connection = connection;
        }

        @Override
        public void sendText(String message) throws IOException {
            connection.sendText(message);
        }

        @Override
        public void sendBinary(ByteBuffer data) throws IOException {
            connection.sendBinary(data);
        }

        @Override
        public void sendPing(ByteBuffer payload) throws IOException {
            connection.sendPing(payload);
        }

        @Override
        public void close() throws IOException {
            connection.close();
        }

        @Override
        public void close(int code, String reason) throws IOException {
            connection.close(code, reason);
        }

        @Override
        public boolean isOpen() {
            return connection.isOpen();
        }

        @Override
        public boolean isReady() {
            return connection.isReady();
        }

        @Override
        public void pauseMessages() {
            connection.pauseMessages();
        }

        @Override
        public void resumeMessages() {
            connection.resumeMessages();
        }

        @Override
        public void onReady(Runnable callback) {
            connection.onReady(callback);
        }

        @Override
        public void setMaxMessageSize(long maxBytes) {
            connection.setMaxMessageSize(maxBytes);
        }

        @Override
        public java.security.Principal getPrincipal() {
            return null;
        }
    }
}
