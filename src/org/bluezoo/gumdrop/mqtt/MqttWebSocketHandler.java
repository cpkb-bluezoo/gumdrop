/*
 * MqttWebSocketHandler.java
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

package org.bluezoo.gumdrop.mqtt;

import java.util.Queue;
import java.util.ArrayDeque;
import java.io.IOException;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.ResourceBundle;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.TimerHandle;
import org.bluezoo.gumdrop.telemetry.TelemetryConfig;
import org.bluezoo.gumdrop.telemetry.Trace;
import org.bluezoo.gumdrop.websocket.WebSocketEventHandler;
import org.bluezoo.gumdrop.websocket.WebSocketSession;
import org.bluezoo.gumdrop.mqtt.server.SubscriptionManager;
import org.bluezoo.gumdrop.mqtt.server.WillManager;
import org.bluezoo.gumdrop.mqtt.store.MqttMessageStore;
import org.bluezoo.gumdrop.telemetry.EventLogger;

/**
 * Bridges MQTT over WebSocket (RFC 6455 subprotocol "mqtt").
 *
 * <p>Implements {@link WebSocketEventHandler} to receive WebSocket
 * binary frames and feeds them into an {@link MqttProtocolHandler}.
 * Outbound MQTT packets are sent as WebSocket binary messages via a
 * {@link WebSocketEndpointAdapter} that presents the {@link Endpoint}
 * interface to the protocol handler.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class MqttWebSocketHandler implements WebSocketEventHandler {

    private static final Logger LOGGER =
            Logger.getLogger(MqttWebSocketHandler.class.getName());

    private EventLogger events() {
        return (listener != null && listener.getTelemetryConfig() != null ? listener.getTelemetryConfig() : new TelemetryConfig()).getLogger(MqttWebSocketHandler.class, L10N);
    }
    private static final ResourceBundle L10N =
            ResourceBundle.getBundle("org.bluezoo.gumdrop.mqtt.L10N");

    private final MqttListener listener;
    private final SubscriptionManager subscriptionManager;
    private final WillManager willManager;
    private final MqttMessageStore messageStore;

    private MqttProtocolHandler protocolHandler;
    private WebSocketEndpointAdapter endpointAdapter;

    public MqttWebSocketHandler(MqttListener listener,
                                SubscriptionManager subscriptionManager,
                                WillManager willManager,
                                MqttMessageStore messageStore) {
        this.listener = listener;
        this.subscriptionManager = subscriptionManager;
        this.willManager = willManager;
        this.messageStore = messageStore;
    }

    @Override
    public void opened(WebSocketSession session) {
        endpointAdapter = new WebSocketEndpointAdapter(session);
        TelemetryConfig telemetryConfig = listener.getTelemetryConfig();
        if (telemetryConfig != null) {
            endpointAdapter.setTelemetryConfig(telemetryConfig);
        }
        protocolHandler = new MqttProtocolHandler(
                listener, subscriptionManager, willManager, messageStore);
        protocolHandler.connected(endpointAdapter);
    }

    @Override
    public void textMessageReceived(WebSocketSession session, String message) {
        // MQTT-over-WebSocket uses binary frames per the spec
        events().warn("log.ws_unexpected_text").emit();
    }

    @Override
    public void binaryMessageReceived(WebSocketSession session, ByteBuffer data) {
        if (protocolHandler != null) {
            endpointAdapter.restartIdleTimer();
            protocolHandler.receive(data);
        }
    }

    @Override
    public void closed(int code, String reason) {
        if (protocolHandler != null) {
            endpointAdapter.setIdleTimeout(0L, null);
            protocolHandler.disconnected();
        }
    }

    @Override
    public void error(Throwable cause) {
        events().warn("log.ws_error").thrown(cause).emit();
        if (protocolHandler != null) {
            protocolHandler.error(cause instanceof Exception
                    ? (Exception) cause
                    : new Exception(cause));
        }
    }

    /**
     * Adapts a {@link WebSocketSession} to the {@link Endpoint} interface
     * so that {@link MqttProtocolHandler} can send data without knowing
     * the underlying transport.
     */
    static class WebSocketEndpointAdapter implements Endpoint {

        private final WebSocketSession session;
        private volatile boolean open = true;
        private TelemetryConfig telemetryConfig;
        private Trace trace;
        private final AtomicInteger queued = new AtomicInteger();
        // what the session was not ready for, in order; used on its thread
        private final Queue<ByteBuffer> unsent = new ArrayDeque<ByteBuffer>();
        private final AtomicInteger held = new AtomicInteger();
        private boolean awaitingReady;
        private boolean closeRequested;
        private Runnable writeReady;
        private final Runnable drain = new Runnable() {
            @Override
            public void run() {
                drain();
            }
        };
        private long idleTimeoutMs;
        private Endpoint.IdleHandler idleHandler;
        private TimerHandle idleTimer;

        WebSocketEndpointAdapter(WebSocketSession session) {
            this.session = session;
        }

        void setTelemetryConfig(TelemetryConfig config) {
            this.telemetryConfig = config;
        }

        @Override
        public void send(ByteBuffer data) {
            SelectorLoop loop = session.getSelectorLoop();
            if (loop == null) {
                if (!unsent.isEmpty() || !session.isReady()) {
                    // the caller reuses its buffer
                    final ByteBuffer kept = ByteBuffer.allocate(data.remaining());
                    kept.put(data).flip();
                    write(kept);
                    return;
                }
                write(data);
                return;
            }
            // A publish may come from another connection's loop, and the
            // session's extensions (compression) must be used by one thread.
            // The caller reuses its buffer, so take a copy.
            final ByteBuffer copy = ByteBuffer.allocate(data.remaining());
            copy.put(data).flip();
            queued.addAndGet(copy.remaining());
            loop.invokeLater(new Runnable() {
                @Override
                public void run() {
                    queued.addAndGet(-copy.limit());
                    write(copy);
                }
            });
        }

        @Override
        public int pendingWriteBytes() {
            // what waits for the loop, and what the session has yet to write
            return queued.get() + held.get() + session.pendingWriteBytes();
        }

        // sends now if the session is ready, or keeps the buffer until it is
        private void write(ByteBuffer data) {
            if (unsent.isEmpty() && session.isReady()) {
                transmit(data);
                return;
            }
            held.addAndGet(data.remaining());
            unsent.add(data);
            awaitReady();
        }

        private void awaitReady() {
            if (!awaitingReady) {
                awaitingReady = true;
                session.onReady(drain);
            }
        }

        private void drain() {
            awaitingReady = false;
            while (!unsent.isEmpty() && open && session.isOpen() && session.isReady()) {
                ByteBuffer next = unsent.remove();
                held.addAndGet(-next.remaining());
                transmit(next);
            }
            if (!unsent.isEmpty() && open && session.isOpen()) {
                awaitReady();
                return;
            }
            unsent.clear();
            held.set(0);
            if (closeRequested) {
                closeSession();
            } else if (writeReady != null) {
                Runnable callback = writeReady;
                writeReady = null;
                callback.run();
            }
        }

        private void closeSession() {
            try {
                session.close();
            } catch (IOException e) {
                LOGGER.log(Level.FINE, L10N.getString("log.ws_close_error"), e);
            }
        }

        private void transmit(ByteBuffer data) {
            try {
                session.sendBinary(data);
            } catch (IOException e) {
                LOGGER.log(Level.WARNING, L10N.getString("log.ws_send_error"), e);
                open = false;
            }
        }

        @Override
        public boolean isOpen() {
            return open;
        }

        @Override
        public boolean isClosing() {
            return !open;
        }

        @Override
        public void close() {
            // behind whatever is still waiting to be sent
            execute(new Runnable() {
                @Override
                public void run() {
                    if (unsent.isEmpty()) {
                        open = false;
                        closeSession();
                    } else {
                        closeRequested = true;
                    }
                }
            });
        }

        @Override
        public SocketAddress getLocalAddress() {
            return null; // Not available through WebSocket API
        }

        @Override
        public SocketAddress getRemoteAddress() {
            return session.getRemoteAddress();
        }

        @Override
        public boolean isSecure() {
            return session.isSecure(); // TLS belongs to the HTTP layer
        }

        @Override
        public SecurityInfo getSecurityInfo() {
            return session.getSecurityInfo();
        }

        @Override
        public void startTLS() {
            throw new UnsupportedOperationException(
                    "TLS is managed at the HTTP/WebSocket layer");
        }

        @Override
        public void pauseRead() {
            // Flow control not available through WebSocket
        }

        @Override
        public void resumeRead() {
            // Flow control not available through WebSocket
        }

        @Override
        public void onWriteReady(Runnable callback) {
            if (callback == null) {
                writeReady = null;
            } else if (unsent.isEmpty()) {
                callback.run();
            } else {
                writeReady = callback;
            }
        }

        @Override
        public SelectorLoop getSelectorLoop() {
            return session.getSelectorLoop();
        }

        @Override
        public void execute(Runnable task) {
            SelectorLoop loop = session.getSelectorLoop();
            if (loop == null) {
                task.run();
            } else {
                loop.invokeLater(task);
            }
        }

        @Override
        public TimerHandle scheduleTimer(long delayMs, Runnable callback) {
            return session.scheduleTimer(delayMs, callback);
        }

        @Override
        public void setIdleTimeout(long timeoutMs, Endpoint.IdleHandler handler) {
            this.idleTimeoutMs = timeoutMs;
            this.idleHandler = handler;
            restartIdleTimer();
        }

        /** Starts the wait again: something has been heard from the peer. */
        void restartIdleTimer() {
            if (idleTimer != null) {
                idleTimer.cancel();
                idleTimer = null;
            }
            if (idleTimeoutMs > 0 && idleHandler != null) {
                idleTimer = session.scheduleTimer(idleTimeoutMs, new Runnable() {
                    @Override
                    public void run() {
                        if (open) {
                            idleHandler.idleExpired();
                        }
                    }
                });
            }
        }

        @Override
        public Trace getTrace() {
            return trace;
        }

        @Override
        public void setTrace(Trace trace) {
            this.trace = trace;
        }

        @Override
        public synchronized TelemetryConfig getTelemetryConfig() {
            if (telemetryConfig == null) {
                telemetryConfig = new TelemetryConfig();
            }
            return telemetryConfig;
        }
    }
}
