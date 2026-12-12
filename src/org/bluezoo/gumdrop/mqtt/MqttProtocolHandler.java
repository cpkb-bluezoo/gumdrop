/*
 * MqttProtocolHandler.java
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

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;
import java.nio.charset.StandardCharsets;
import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.Map;
import java.util.ResourceBundle;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.ProtocolHandler;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.TimerHandle;
import org.bluezoo.gumdrop.auth.Realm;
import org.bluezoo.gumdrop.auth.RealmCallback;
import org.bluezoo.gumdrop.telemetry.Span;
import org.bluezoo.gumdrop.telemetry.SpanKind;
import org.bluezoo.gumdrop.telemetry.TelemetryConfig;
import org.bluezoo.gumdrop.telemetry.Trace;
import org.bluezoo.gumdrop.mqtt.server.QoSManager;
import org.bluezoo.gumdrop.mqtt.server.RetainedMessageStore;
import org.bluezoo.gumdrop.mqtt.server.SubscriptionManager;
import org.bluezoo.gumdrop.mqtt.server.WillManager;
import org.bluezoo.gumdrop.mqtt.codec.*;
import org.bluezoo.gumdrop.mqtt.server.*;
import org.bluezoo.gumdrop.mqtt.store.MqttMessageContent;
import org.bluezoo.gumdrop.mqtt.store.MqttMessageStore;
import org.bluezoo.gumdrop.mqtt.store.MqttMessageWriter;
import org.bluezoo.gumdrop.telemetry.EventLogger;

/**
 * Server-side MQTT protocol handler.
 *
 * <p>Implements {@link ProtocolHandler} to receive raw bytes from the
 * transport and {@link MqttEventHandler} to process decoded events.
 * Manages the MQTT connection state machine and delegates to the
 * broker components for message routing.
 *
 * <p>PUBLISH messages arrive as streaming events ({@code startPublish},
 * {@code publishData}, {@code endPublish}). The handler writes payload
 * chunks to an {@link MqttMessageWriter} obtained from the
 * {@link MqttMessageStore} and processes the committed
 * {@link MqttMessageContent} on {@code endPublish}.
 *
 * <p>Application-level decisions (connect authorization, publish/subscribe
 * ACLs) follow the async continuation-passing pattern used throughout
 * Gumdrop: handler methods receive a state interface and call back into
 * it when the decision is ready.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public final class MqttProtocolHandler implements ProtocolHandler, MqttEventHandler {

    private static final Logger LOGGER =
            Logger.getLogger(MqttProtocolHandler.class.getName());

    private EventLogger events() {
        return (endpoint != null ? endpoint.getTelemetryConfig() : new TelemetryConfig()).getLogger(MqttProtocolHandler.class, L10N);
    }
    static final ResourceBundle L10N =
            ResourceBundle.getBundle("org.bluezoo.gumdrop.mqtt.L10N");

    private static final long CONNECT_TIMEOUT_MS = 30_000;
    private static final String LOG_CONNECTION_ERROR = "log.connection_error";

    enum State {
        AWAITING_CONNECT,
        AWAITING_CONNECT_AUTH,
        CONNECTED,
        DISCONNECTING
    }

    private static final int STREAM_CHUNK_SIZE = 8192;

    private final MqttListener listener;
    private final MqttFrameParser parser;
    private final SubscriptionManager subscriptionManager;
    private final WillManager willManager;
    private final MqttMessageStore messageStore;

    private Endpoint endpoint;
    private MqttSession session;
    private MqttVersion version = MqttVersion.V3_1_1;
    private State state = State.AWAITING_CONNECT;
    private boolean cleanDisconnect;
    private boolean connectionLost;

    // Application-level handlers (optional)
    private ConnectHandler connectHandler;
    private PublishHandler publishHandler;
    private SubscribeHandler subscribeHandler;

    // Timers
    private TimerHandle connectTimer;
    // MQTT 3.1.1 section 3.1.2.10: the server closes a connection that sends
    // nothing for 1.5 times the keep-alive. It is the client who must be
    // heard from, so what is sent to it does not count.
    private final Endpoint.IdleHandler keepAliveHandler = new Endpoint.IdleHandler() {
        @Override
        public boolean isBusy() {
            return false;
        }

        @Override
        public boolean countsWrites() {
            return false;
        }

        @Override
        public void idleExpired() {
            keepAliveExpired();
        }
    };

    // Streaming PUBLISH accumulation
    private int pubQoS;
    private boolean pubRetain;
    private String pubTopicName;
    private int pubPacketId;
    private MqttMessageWriter pubWriter;

    // SAX-style SUBSCRIBE accumulation
    private SubscribeTransaction subscribeTx;

    // SAX-style UNSUBSCRIBE accumulation
    private int unsubPacketId;

    // Telemetry
    private Span sessionSpan;
    private Span authenticatedSpan;
    private long connectionTimeMillis;

    public MqttProtocolHandler(MqttListener listener,
                               SubscriptionManager subscriptionManager,
                               WillManager willManager,
                               MqttMessageStore messageStore) {
        this.listener = listener;
        this.subscriptionManager = subscriptionManager;
        this.willManager = willManager;
        this.messageStore = messageStore;
        this.parser = new MqttFrameParser(this);
    }

    public void setConnectHandler(ConnectHandler handler) {
        this.connectHandler = handler;
    }

    // ===================================================================
    // ProtocolHandler lifecycle
    // ===================================================================

    @Override
    public void connected(Endpoint endpoint) {
        this.endpoint = endpoint;
        this.connectionTimeMillis = System.currentTimeMillis();
        if (listener.getMaxPacketSize() > 0) {
            parser.setMaxPacketSize(listener.getMaxPacketSize());
        }
        initConnectionTrace();
        startSessionSpan();
        MqttServerMetrics metrics = getServerMetrics();
        if (metrics != null) {
            metrics.connectionOpened();
        }
        connectTimer = endpoint.scheduleTimer(CONNECT_TIMEOUT_MS, new Runnable() {
            @Override
            public void run() {
                if (state == State.AWAITING_CONNECT ||
                        state == State.AWAITING_CONNECT_AUTH) {
                    LOGGER.fine(L10N.getString("log.connect_timeout"));
                    closeConnection();
                }
            }
        });
    }

    @Override
    public void receive(ByteBuffer data) {
        if (session != null && superseded()) {
            return; // closing: what it still sends is not the client's session
        }
        parser.receive(data);
    }

    @Override
    public void disconnected() {
        cancelTimers();
        connectionLost = true;
        boolean keptSession = session != null && !session.isCleanSession() && !superseded();
        if (session != null && !cleanDisconnect && !superseded()) {
            WillManager.WillMessage will = willManager.remove(session.getClientId());
            if (will != null) {
                publishWillMessage(will);
            }
            if (session.isCleanSession()) {
                subscriptionManager.removeClient(session.getClientId());
            } else {
                session.setEndpoint(null);
            }
        }
        if (keptSession) {
            subscriptionManager.sessionOffline(session.getClientId());
        }
        if (cleanDisconnect) {
            endSessionSpan(null);
        } else {
            endSessionSpanError("connection lost");
        }
        MqttServerMetrics metrics = getServerMetrics();
        if (metrics != null) {
            long elapsed = System.currentTimeMillis() - connectionTimeMillis;
            double durationMs = elapsed;
            metrics.connectionClosed(durationMs);
        }
        if (connectHandler != null) {
            connectHandler.disconnected();
        }
    }

    @Override
    public void securityEstablished(SecurityInfo info) {
        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(MessageFormat.format(
                    L10N.getString("log.tls_established"), info));
        }
    }

    @Override
    public void error(Exception cause) {
        events().warn("log.connection_error").thrown(cause).emit();
        endSessionSpanError(cause.getMessage());
        Trace trace = endpoint.getTrace();
        if (trace != null) {
            trace.recordException(cause);
        }
        closeConnection();
    }

    // ===================================================================
    // MqttEventHandler - event dispatch
    // ===================================================================

    @Override
    public void connect(ConnectPacket packet) {
        if (state != State.AWAITING_CONNECT) {
            protocolViolation(MessageFormat.format(
                    L10N.getString("err.connect_wrong_state"), state));
            return;
        }
        // The connect timer stays armed until the connect decision is
        // made (completeConnect or an explicit rejection), so an
        // asynchronous ConnectHandler that never answers is timed out

        version = packet.getVersion();
        parser.setVersion(version);

        if (packet.isWillFlag() && !isTopicName(packet.getWillTopic())) {
            protocolViolation(L10N.getString("err.malformed_topic"));
            return;
        }

        MqttProperties offered = packet.getProperties();
        if (version == MqttVersion.V5_0 && offered != null) {
            Integer receiveMax = offered.getIntegerProperty(MqttProperties.RECEIVE_MAXIMUM);
            if (receiveMax != null && receiveMax.intValue() == 0) {
                protocolViolation(L10N.getString("err.receive_maximum_zero"));
                return;
            }
        }

        String clientId = packet.getClientId();
        if (clientId == null || clientId.isEmpty()) {
            if (packet.isCleanSession()) {
                clientId = UUID.randomUUID().toString();
            } else {
                sendConnAck(false, CONNACK_IDENTIFIER_REJECTED);
                closeConnection();
                return;
            }
        }

        Realm realm = listener.getRealm();
        if (realm != null) {
            MqttServerMetrics metrics = getServerMetrics();
            if (metrics != null) {
                metrics.authAttempt();
            }
            if (listener.isAuthLockedOut(endpoint.getRemoteAddress())) {
                sendConnAck(false, CONNACK_NOT_AUTHORIZED);
                closeConnection();
                return;
            }
            String username = packet.getUsername();
            byte[] password = packet.getPassword();
            if (username == null || password == null) {
                rejectCredentials();
                return;
            }
            // The realm answers without blocking this loop. The connect
            // timer stays armed meanwhile, and the state refuses any other
            // packet until the answer arrives.
            state = State.AWAITING_CONNECT_AUTH;
            final ConnectPacket connectPacket = packet;
            final String connectClientId = clientId;
            realm.forSelectorLoop(endpoint.getSelectorLoop()).passwordMatch(
                    username, new String(password, StandardCharsets.UTF_8),
                    new RealmCallback<Boolean>() {
                @Override
                public void completed(Boolean matched) {
                    if (matched == null || !matched.booleanValue()) {
                        rejectCredentials();
                        return;
                    }
                    MqttServerMetrics m = getServerMetrics();
                    if (m != null) {
                        m.authSuccess();
                    }
                    authenticated(connectPacket, connectClientId);
                }

                @Override
                public void failed(Throwable cause) {
                    events().warn("log.connection_error").thrown(cause).emit();
                    rejectCredentials();
                }
            });
            return;
        }
        authenticated(packet, clientId);
    }

    /** CONNACK with a bad user name or password, then close. */
    private void rejectCredentials() {
        listener.recordAuthFailure(endpoint.getRemoteAddress(), null);
        MqttServerMetrics metrics = getServerMetrics();
        if (metrics != null) {
            metrics.authFailure();
        }
        sendConnAck(false, CONNACK_BAD_USERNAME_PASSWORD);
        closeConnection();
    }

    /** Authentication (if any) is done: offers the connection to the ConnectHandler. */
    private void authenticated(ConnectPacket packet, String clientId) {
        if (connectHandler != null) {
            state = State.AWAITING_CONNECT_AUTH;
            connectHandler.handleConnect(new ConnectStateImpl(packet, clientId),
                    packet, endpoint);
            return;
        }

        completeConnect(packet, clientId);
    }

    private void completeConnect(ConnectPacket packet, String clientId) {
        cancelTimer(connectTimer);
        connectTimer = null;
        boolean sessionPresent = false;
        MqttSession existing = subscriptionManager.getSession(clientId);
        if (existing != null) {
            // A session, with its subscriptions, belongs to the user that
            // made it: naming its identifier must not give it to another
            if (!Objects.equals(existing.getUsername(), packet.getUsername())) {
                state = State.DISCONNECTING;
                sendConnAck(false, CONNACK_NOT_AUTHORIZED);
                closeConnection();
                return;
            }
            // MQTT 3.1.1 section 3.1.4: the older connection is disconnected,
            // which sends its will
            WillManager.WillMessage oldWill = willManager.remove(clientId);
            if (existing.isConnected()) {
                Endpoint oldEndpoint = existing.getEndpoint();
                if (oldEndpoint != null) {
                    oldEndpoint.close();
                }
            }
            if (packet.isCleanSession() || existing.isCleanSession()) {
                subscriptionManager.removeClient(clientId);
            } else {
                sessionPresent = true;
            }
            if (oldWill != null) {
                publishWillMessage(oldWill);
            }
        }

        session = new MqttSession(clientId, version, packet.isCleanSession());
        session.setEndpoint(endpoint);
        // A client that asks for no keep-alive (0) gets the listener's default
        int keepAlive = packet.getKeepAlive();
        boolean serverKeepAlive = false;
        if (keepAlive <= 0 && listener.getDefaultKeepAlive() > 0) {
            keepAlive = listener.getDefaultKeepAlive();
            serverKeepAlive = true;
        }
        session.setKeepAlive(keepAlive);
        session.setUsername(packet.getUsername());
        MqttProperties offered = packet.getProperties();
        if (version == MqttVersion.V5_0 && offered != null) {
            Integer receiveMax = offered.getIntegerProperty(MqttProperties.RECEIVE_MAXIMUM);
            if (receiveMax != null) {
                session.getQoSManager().setReceiveMaximum(receiveMax.intValue());
            }
        }
        subscriptionManager.registerSession(session);

        if (packet.isWillFlag()) {
            acceptWill(packet, clientId);
        }

        int receiveMaximum = listener.getMaxInflightMessages();
        if (version == MqttVersion.V5_0 && (serverKeepAlive || receiveMaximum > 0)) {
            MqttProperties acceptedProperties = new MqttProperties();
            if (serverKeepAlive) {
                // MQTT 5 section 3.2.2.3.14: the keep-alive the client must honour
                acceptedProperties.setIntegerProperty(
                        MqttProperties.SERVER_KEEP_ALIVE, keepAlive);
            }
            if (receiveMaximum > 0 && receiveMaximum <= 65535) {
                // section 3.2.2.3.3
                acceptedProperties.setIntegerProperty(
                        MqttProperties.RECEIVE_MAXIMUM, receiveMaximum);
            }
            sendPacket(MqttPacketEncoder.encodeConnAck(
                    sessionPresent, CONNACK_ACCEPTED, acceptedProperties, version));
        } else {
            sendConnAck(sessionPresent, CONNACK_ACCEPTED);
        }
        state = State.CONNECTED;

        addSessionAttribute("mqtt.client_id", clientId);
        addSessionAttribute("mqtt.version", version.toString());
        addSessionAttribute("mqtt.clean_session", packet.isCleanSession());
        addSessionEvent("CONNECTED");

        if (packet.getUsername() != null) {
            startAuthenticatedSpan(packet.getUsername());
        }

        // none at all for a keep-alive of zero, where the listener has no
        // default to give; otherwise 1.5 times it
        endpoint.setIdleTimeout(keepAlive > 0 ? (long) (keepAlive * 1500) : 0L,
                keepAliveHandler);

        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(MessageFormat.format(
                    L10N.getString("log.client_connected"), clientId));
        }
    }

    /**
     * Keeps the will the client gave, if it may publish it. It is asked now,
     * as a publish would be, because when the will is due there is no
     * connection left to ask for.
     */
    private void acceptWill(ConnectPacket packet, final String clientId) {
        final String topic = packet.getWillTopic();
        final QoS qos = packet.getWillQoS() != null
                ? packet.getWillQoS() : QoS.AT_MOST_ONCE;
        final boolean retain = packet.isWillRetain();
        final MqttMessageContent content;
        try {
            MqttMessageWriter writer = messageStore.createWriter();
            byte[] willPayload = packet.getWillPayload();
            if (willPayload != null && willPayload.length > 0) {
                writer.write(ByteBuffer.wrap(willPayload));
            }
            content = writer.commit();
        } catch (IOException e) {
            events().warn("log.connection_error").thrown(e).emit();
            return;
        }
        if (publishHandler == null) {
            willManager.set(clientId, topic, content, qos, retain);
            return;
        }
        final MqttSession owner = session;
        publishHandler.authorizePublish(new PublishState() {

            private boolean resolved;

            @Override
            public void allowPublish() {
                if (resolved) {
                    return;
                }
                resolved = true;
                if (cleanDisconnect) {
                    content.release();
                } else if (connectionLost
                        || subscriptionManager.getSession(clientId) != owner) {
                    // it fell due while the answer was awaited
                    routePublish(topic, content, qos, retain);
                } else {
                    willManager.set(clientId, topic, content, qos, retain);
                }
            }

            @Override
            public void rejectPublish() {
                if (!resolved) {
                    resolved = true;
                    content.release();
                }
            }
        }, clientId, topic, qos.getValue(), retain);
    }

    /** Whether a newer connection now holds this client's identifier. */
    private boolean superseded() {
        MqttSession current = subscriptionManager.getSession(session.getClientId());
        return current != null && current != session;
    }

    @Override
    public void connAck(boolean sessionPresent, int returnCode,
                        MqttProperties properties) {
        // Server-side: not expected
    }

    // -- PUBLISH streaming ----------------------------------------------

    @Override
    public void startPublish(boolean dup, int qos, boolean retain,
                             String topicName, int packetId,
                             MqttProperties properties, int payloadLength) {
        if (state != State.CONNECTED) {
            protocolViolation(MessageFormat.format(
                    L10N.getString("err.publish_wrong_state"), state));
            return;
        }

        if (qos > 2 || !isTopicName(topicName)) {
            protocolViolation(L10N.getString("err.malformed_topic"));
            return;
        }

        pubQoS = qos;
        pubRetain = retain;
        pubTopicName = topicName;
        pubPacketId = packetId;
        pubWriter = messageStore.createWriter();
    }

    @Override
    public void publishData(ByteBuffer data) {
        if (pubWriter != null) {
            try {
                pubWriter.write(data);
            } catch (IOException e) {
                events().warn("log.connection_error").thrown(e).emit();
                try {
                    pubWriter.discard();
                } catch (IOException ignored) {
                    // Best-effort discard; already handling a write error
                }
                pubWriter = null;
            }
        }
    }

    @Override
    public void endPublish() {
        if (pubWriter == null) {
            return;
        }

        MqttMessageContent content;
        try {
            content = pubWriter.commit();
        } catch (IOException e) {
            events().warn("log.connection_error").thrown(e).emit();
            return;
        } finally {
            pubWriter = null;
        }

        addSessionEvent("PUBLISH");
        MqttServerMetrics metrics = getServerMetrics();
        if (metrics != null) {
            metrics.publishReceived(content.size(), pubQoS);
        }

        if (publishHandler != null) {
            publishHandler.authorizePublish(
                    new PublishStateImpl(pubTopicName, pubQoS, pubRetain,
                            pubPacketId, content),
                    session.getClientId(), pubTopicName, pubQoS, pubRetain);
            return;
        }

        completePublish(pubTopicName, pubQoS, pubRetain, pubPacketId, content);
    }

    private void completePublish(String topicName, int qos, boolean retain,
                                 int packetId, MqttMessageContent content) {
        QoS qosEnum = QoS.fromValue(qos);
        switch (qosEnum) {
            case AT_MOST_ONCE:
                break;
            case AT_LEAST_ONCE:
                sendPacket(MqttPacketEncoder.encodePubAck(
                        packetId, 0, MqttProperties.EMPTY, version));
                break;
            case EXACTLY_ONCE: {
                QoSManager qosManager = session.getQoSManager();
                if (qosManager.isInboundQoS2Tracked(packetId)) {
                    content.release();
                    sendPacket(MqttPacketEncoder.encodePubRec(
                            packetId, 0, MqttProperties.EMPTY, version));
                    return;
                }
                int maxInflight = listener.getMaxInflightMessages();
                if (maxInflight > 0 && qosManager.inboundCount() >= maxInflight) {
                    content.release();
                    protocolViolation(L10N.getString("err.too_many_unreleased"));
                    return;
                }
                QoSManager.InFlightMessage inFlight =
                        new QoSManager.InFlightMessage(
                                packetId, topicName, content,
                                QoS.EXACTLY_ONCE);
                qosManager.trackInboundQoS2(inFlight);
                sendPacket(MqttPacketEncoder.encodePubRec(
                        packetId, 0, MqttProperties.EMPTY, version));
                return;
            }
        }

        routePublish(topicName, content, qosEnum, retain);
    }

    private void rejectPublish(int qos, int packetId) {
        if (qos == QoS.AT_LEAST_ONCE.getValue()) {
            int reasonCode = version == MqttVersion.V5_0 ? 0x87 : 0;
            sendPacket(MqttPacketEncoder.encodePubAck(
                    packetId, reasonCode, MqttProperties.EMPTY, version));
        }
    }

    // -- QoS acknowledgments --------------------------------------------

    @Override
    public void pubAck(int packetId, int reasonCode,
                       MqttProperties properties) {
        if (state != State.CONNECTED) {
            return;
        }
        if (session != null) {
            session.getQoSManager().completeQoS1Outbound(packetId);
            sendPending();
        }
    }

    @Override
    public void pubRec(int packetId, int reasonCode,
                       MqttProperties properties) {
        if (state != State.CONNECTED) {
            return;
        }
        if (session != null) {
            if (reasonCode >= 0x80) {
                // MQTT 5 section 4.3.3: refused, so the exchange ends here
                session.getQoSManager().completePubComp(packetId);
                sendPending();
                return;
            }
            session.getQoSManager().receivedPubRec(packetId);
            sendPacket(MqttPacketEncoder.encodePubRel(
                    packetId, 0, MqttProperties.EMPTY, version));
        }
    }

    @Override
    public void pubRel(int packetId, int reasonCode,
                       MqttProperties properties) {
        if (state != State.CONNECTED) {
            return;
        }
        if (session != null) {
            QoSManager.InFlightMessage msg =
                    session.getQoSManager().receivedPubRel(packetId);
            if (msg != null) {
                routePublish(msg.getTopic(), msg.getContent(),
                        msg.getQoS(), false);
            }
            sendPacket(MqttPacketEncoder.encodePubComp(
                    packetId, 0, MqttProperties.EMPTY, version));
        }
    }

    @Override
    public void pubComp(int packetId, int reasonCode,
                        MqttProperties properties) {
        if (state != State.CONNECTED) {
            return;
        }
        if (session != null) {
            session.getQoSManager().completePubComp(packetId);
            sendPending();
        }
    }

    // -- SUBSCRIBE (SAX-style) ------------------------------------------

    @Override
    public void startSubscribe(int packetId, MqttProperties properties) {
        if (state != State.CONNECTED) {
            protocolViolation(MessageFormat.format(
                    L10N.getString("err.subscribe_wrong_state"), state));
            return;
        }
        addSessionEvent("SUBSCRIBE");
        MqttServerMetrics metrics = getServerMetrics();
        if (metrics != null) {
            metrics.subscribeReceived();
        }
        subscribeTx = new SubscribeTransaction(packetId);
    }

    @Override
    public void subscribeFilter(String topicFilter, int qos) {
        if (subscribeTx == null) {
            return;
        }
        subscribeTx.addFilter(topicFilter, qos);
    }

    @Override
    public void endSubscribe() {
        if (subscribeTx == null) {
            return;
        }
        subscribeTx.end();
        subscribeTx = null;
    }

    @Override
    public void subAck(int packetId, MqttProperties properties,
                       int[] returnCodes) {
        // Server-side: not expected
    }

    // -- UNSUBSCRIBE (SAX-style) ----------------------------------------

    @Override
    public void startUnsubscribe(int packetId, MqttProperties properties) {
        if (state != State.CONNECTED) {
            protocolViolation(MessageFormat.format(
                    L10N.getString("err.unsubscribe_wrong_state"), state));
            return;
        }
        addSessionEvent("UNSUBSCRIBE");
        MqttServerMetrics metrics = getServerMetrics();
        if (metrics != null) {
            metrics.unsubscribeReceived();
        }
        unsubPacketId = packetId;
    }

    @Override
    public void unsubscribeFilter(String topicFilter) {
        if (session != null) {
            subscriptionManager.unsubscribe(session.getClientId(), topicFilter);
        }
    }

    @Override
    public void endUnsubscribe() {
        sendPacket(MqttPacketEncoder.encodeUnsubAck(
                unsubPacketId, new int[0], MqttProperties.EMPTY, version));
    }

    @Override
    public void unsubAck(int packetId, MqttProperties properties,
                         int[] reasonCodes) {
        // Server-side: not expected
    }

    // -- Ping / Disconnect / Auth ---------------------------------------

    @Override
    public void pingReq() {
        if (state != State.CONNECTED) {
            return;
        }
        sendPacket(MqttPacketEncoder.encodePingResp());
    }

    @Override
    public void pingResp() {
        // Server-side: not expected
    }

    @Override
    public void disconnect(int reasonCode, MqttProperties properties) {
        cleanDisconnect = true;
        state = State.DISCONNECTING;
        addSessionEvent("DISCONNECT");
        if (session != null && !superseded()) {
            willManager.clear(session.getClientId());
            if (session.isCleanSession()) {
                subscriptionManager.removeClient(session.getClientId());
            }
        }
        closeConnection();
    }

    @Override
    public void auth(int reasonCode, MqttProperties properties) {
        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(L10N.getString("log.auth_not_implemented"));
        }
    }

    @Override
    public void parseError(String message) {
        events().warn("log.parse_error").attr("message", message).emit();
        closeConnection();
    }

    // ===================================================================
    // State implementations (async continuation callbacks)
    // ===================================================================

    private class ConnectStateImpl implements ConnectState {

        private final ConnectPacket packet;
        private final String clientId;
        private boolean resolved;

        ConnectStateImpl(ConnectPacket packet, String clientId) {
            this.packet = packet;
            this.clientId = clientId;
        }

        @Override
        public SecurityInfo getSecurityInfo() {
            return endpoint != null && endpoint.isSecure()
                    ? endpoint.getSecurityInfo() : null;
        }

        @Override
        public void acceptConnection(MqttSessionHandler handler) {
            if (resolved) {
                return;
            }
            resolved = true;
            if (handler != null) {
                publishHandler = handler;
                subscribeHandler = handler;
            }
            completeConnect(packet, clientId);
        }

        @Override
        public void rejectBadCredentials() {
            reject(CONNACK_BAD_USERNAME_PASSWORD);
        }

        @Override
        public void rejectNotAuthorized() {
            reject(CONNACK_NOT_AUTHORIZED);
        }

        @Override
        public void reject(int returnCode) {
            if (resolved) {
                return;
            }
            resolved = true;
            cancelTimer(connectTimer);
            connectTimer = null;
            state = State.DISCONNECTING;
            sendConnAck(false, returnCode);
            closeConnection();
        }
    }

    private class PublishStateImpl implements PublishState {

        private final String topicName;
        private final int qos;
        private final boolean retain;
        private final int packetId;
        private final MqttMessageContent content;
        private boolean resolved;

        PublishStateImpl(String topicName, int qos, boolean retain,
                         int packetId, MqttMessageContent content) {
            this.topicName = topicName;
            this.qos = qos;
            this.retain = retain;
            this.packetId = packetId;
            this.content = content;
        }

        @Override
        public void allowPublish() {
            if (resolved) {
                return;
            }
            resolved = true;
            completePublish(topicName, qos, retain, packetId, content);
        }

        @Override
        public void rejectPublish() {
            if (resolved) {
                return;
            }
            resolved = true;
            content.release();
            MqttProtocolHandler.this.rejectPublish(qos, packetId);
        }
    }

    /**
     * Tracks async authorization results for all subscriptions in a
     * single SUBSCRIBE packet. Sends SUBACK when every topic filter
     * has been resolved and {@code end()} has been called.
     */
    private class SubscribeTransaction {

        private final int packetId;
        private final List<String> topicFilters = new ArrayList<>();
        private final List<Integer> returnCodes = new ArrayList<>();
        private int pending;
        private boolean ended;

        SubscribeTransaction(int packetId) {
            this.packetId = packetId;
        }

        void addFilter(String topicFilter, int qos) {
            int index = topicFilters.size();
            topicFilters.add(topicFilter);
            returnCodes.add(0);
            int maxFilters = listener.getMaxSubscribeFilters();
            if (!isTopicFilter(topicFilter)
                    || maxFilters > 0 && index >= maxFilters) {
                returnCodes.set(index, SUBACK_FAILURE);
                return;
            }
            pending++;

            if (subscribeHandler != null) {
                subscribeHandler.authorizeSubscription(
                        stateForIndex(index),
                        session.getClientId(),
                        topicFilter,
                        QoS.fromValue(qos));
            } else {
                if (!maySubscribe(topicFilter)) {
                    returnCodes.set(index, SUBACK_FAILURE);
                    pending--;
                    return;
                }
                QoS requestedQoS = QoS.fromValue(qos);
                subscriptionManager.subscribe(session.getClientId(),
                        topicFilter, requestedQoS);
                returnCodes.set(index, requestedQoS.getValue());
                deliverRetained(topicFilter, requestedQoS);
                pending--;
            }
        }

        void end() {
            ended = true;
            checkComplete();
        }

        private void checkComplete() {
            if (ended && pending == 0) {
                int[] codes = new int[returnCodes.size()];
                for (int i = 0; i < codes.length; i++) {
                    codes[i] = returnCodes.get(i);
                }
                sendPacket(MqttPacketEncoder.encodeSubAck(
                        packetId, codes, MqttProperties.EMPTY, version));
            }
        }

        SubscribeState stateForIndex(final int index) {
            return new SubscribeState() {

                private boolean resolved;

                @Override
                public void grantSubscription(QoS grantedQoS) {
                    if (resolved) {
                        return;
                    }
                    resolved = true;
                    if (!maySubscribe(topicFilters.get(index))) {
                        returnCodes.set(index, SUBACK_FAILURE);
                        pending--;
                        checkComplete();
                        return;
                    }
                    subscriptionManager.subscribe(session.getClientId(),
                            topicFilters.get(index), grantedQoS);
                    returnCodes.set(index, grantedQoS.getValue());
                    deliverRetained(topicFilters.get(index), grantedQoS);
                    pending--;
                    checkComplete();
                }

                @Override
                public void rejectSubscription() {
                    if (resolved) {
                        return;
                    }
                    resolved = true;
                    returnCodes.set(index, SUBACK_FAILURE);
                    pending--;
                    checkComplete();
                }
            };
        }
    }

    // ===================================================================
    // Message routing
    // ===================================================================

    private void routePublish(String topic, MqttMessageContent content,
                              QoS qos, boolean retain) {
        if (topic.equals("$SYS") || topic.startsWith("$SYS/")) {
            content.release(); // the server's own; a client's is dropped
            return;
        }
        if (retain && !subscriptionManager.getRetainedStore().set(topic, content, qos)) {
            events().warn("warn.mqtt_retained_full").attr("topic", topic).emit();
            retain = false; // still delivered now, and released like any other
        }

        Map<String, QoS> subscribers =
                subscriptionManager.resolveSubscribers(topic);
        if (subscribers.isEmpty()) {
            if (!retain) {
                content.release();
            }
            return;
        }

        if (content.isBuffered()) {
            byte[] payload = content.asByteArray();
            for (Map.Entry<String, QoS> entry : subscribers.entrySet()) {
                MqttSession targetSession =
                        subscriptionManager.getSession(entry.getKey());
                if (targetSession == null || !targetSession.isConnected()) {
                    continue;
                }
                QoS effectiveQoS = qos.getValue() <= entry.getValue().getValue()
                        ? qos : entry.getValue();
                deliverBuffered(targetSession, topic, payload, effectiveQoS);
            }
        } else {
            broadcastPublish(subscribers, topic, content, qos);
        }

        if (!retain) {
            content.release();
        }
    }

    /**
     * Delivers a buffered (small) publish to a single subscriber session.
     * Encodes the full packet in one shot.
     */
    /** Whether so much is waiting for a subscriber that it gets no more. */
    private boolean backedUp(Endpoint target, String topic) {
        int max = listener.getMaxQueuedBytes();
        if (target == null || max <= 0 || target.pendingWriteBytes() <= max) {
            return false;
        }
        events().warn("warn.mqtt_subscriber_backed_up").attr("topic", topic).emit();
        return true;
    }

    /** Whether a client owes so many acknowledgements that it gets no more. */
    private boolean unacknowledged(MqttSession target, QoS qos, String topic) {
        int max = listener.getMaxUnacknowledgedMessages();
        if (qos == QoS.AT_MOST_ONCE || max <= 0
                || target.getQoSManager().outboundCount()
                        + target.getQoSManager().pendingCount() < max) {
            return false;
        }
        events().warn("warn.mqtt_unacknowledged_drop").attr("topic", topic).emit();
        return true;
    }

    /** Whether the client may hold this filter: one it has, or one of the allowed number. */
    private boolean maySubscribe(String topicFilter) {
        int max = listener.getMaxSubscriptions();
        Set<String> held = subscriptionManager.getSubscriptions(session.getClientId());
        return max <= 0 || held.size() < max || held.contains(topicFilter);
    }

    /** Sends what was waiting for the client to have room. */
    private void sendPending() {
        QoSManager qosManager = session.getQoSManager();
        QoSManager.PendingMessage next = qosManager.nextPending();
        while (next != null) {
            sendPacket(MqttPacketEncoder.encodePublish(next.getTopic(),
                    next.getQoS().getValue(), false, next.isRetain(),
                    next.getPacketId(), next.getPayload(), MqttProperties.EMPTY, version));
            next = qosManager.nextPending();
        }
    }

    private void deliverBuffered(MqttSession targetSession, String topic,
                                 byte[] payload, QoS qos) {
        if (backedUp(targetSession.getEndpoint(), topic)
                || unacknowledged(targetSession, qos, topic)) {
            return;
        }
        int packetId = 0;
        if (qos != QoS.AT_MOST_ONCE) {
            packetId = targetSession.getQoSManager().admit(topic,
                    new org.bluezoo.gumdrop.mqtt.store.InMemoryMessageStore
                            .InMemoryContent(payload),
                    qos, false);
            if (packetId == QoSManager.NO_PACKET_ID_AVAILABLE) {
                events().warn("warn.mqtt_no_packet_id_drop").attr("topic", topic).emit();
                return;
            }
            if (packetId == QoSManager.WAITING) {
                return;
            }
        }

        ByteBuffer wire = MqttPacketEncoder.encodePublish(
                topic, qos.getValue(), false, false, packetId, payload,
                MqttProperties.EMPTY, targetSession.getVersion());
        Endpoint ep = targetSession.getEndpoint();
        if (ep != null && ep.isOpen()) {
            ep.send(wire);
        }
    }

    /**
     * Per-subscriber delivery state used during horizontal fan-out.
     */
    private static class SubscriberDelivery {
        final Endpoint endpoint;
        final ByteBuffer header;

        SubscriberDelivery(Endpoint endpoint, ByteBuffer header) {
            this.endpoint = endpoint;
            this.header = header;
        }
    }

    /**
     * Horizontal fan-out: reads the content once and broadcasts each
     * chunk to all subscribers. Each subscriber gets its own header
     * (different packetId/QoS) but shares the same payload bytes.
     */
    private void broadcastPublish(Map<String, QoS> subscribers,
                                  String topic,
                                  MqttMessageContent content, QoS qos) {
        List<SubscriberDelivery> deliveries = new ArrayList<>();
        for (Map.Entry<String, QoS> entry : subscribers.entrySet()) {
            MqttSession targetSession =
                    subscriptionManager.getSession(entry.getKey());
            if (targetSession == null || !targetSession.isConnected()) {
                continue;
            }
            Endpoint ep = targetSession.getEndpoint();
            if (ep == null || !ep.isOpen() || backedUp(ep, topic)) {
                continue;
            }

            QoS effectiveQoS = qos.getValue() <= entry.getValue().getValue()
                    ? qos : entry.getValue();
            if (unacknowledged(targetSession, effectiveQoS, topic)) {
                continue;
            }
            int packetId = 0;
            if (effectiveQoS != QoS.AT_MOST_ONCE) {
                packetId = targetSession.getQoSManager().admit(topic, content,
                        effectiveQoS, false);
                if (packetId == QoSManager.NO_PACKET_ID_AVAILABLE) {
                    events().warn("warn.mqtt_no_packet_id_skip").attr("topic", topic).emit();
                    continue;
                }
                if (packetId == QoSManager.WAITING) {
                    continue;
                }
            }

            ByteBuffer header = MqttPacketEncoder.encodePublishHeader(
                    topic, effectiveQoS.getValue(), false, false, packetId,
                    content.size(), MqttProperties.EMPTY,
                    targetSession.getVersion());
            deliveries.add(new SubscriberDelivery(ep, header));
        }

        if (deliveries.isEmpty()) {
            return;
        }

        // Phase 1: send all headers
        for (SubscriberDelivery d : deliveries) {
            if (d.endpoint.isOpen()) {
                d.endpoint.send(d.header);
            }
        }

        // Phase 2: broadcast payload chunks
        try (ReadableByteChannel ch = content.openChannel()) {
            ByteBuffer buf = ByteBuffer.allocate(STREAM_CHUNK_SIZE);
            while (ch.read(buf) != -1) {
                buf.flip();
                for (SubscriberDelivery d : deliveries) {
                    if (d.endpoint.isOpen()) {
                        d.endpoint.send(buf.duplicate());
                    }
                    buf.rewind();
                }
                buf.clear();
            }
        } catch (IOException e) {
            events().warn("log.connection_error").thrown(e).emit();
        }
    }

    /**
     * Delivers a publish to the current client session (used for retained
     * messages and single-subscriber delivery).
     */
    private void deliverToClient(String topic, MqttMessageContent content,
                                 QoS qos, boolean retain) {
        if (backedUp(endpoint, topic)
                || session != null && unacknowledged(session, qos, topic)) {
            return;
        }
        int packetId = 0;
        if (qos != QoS.AT_MOST_ONCE && session != null) {
            packetId = session.getQoSManager().admit(topic, content, qos, retain);
            if (packetId == QoSManager.NO_PACKET_ID_AVAILABLE) {
                events().warn("warn.mqtt_no_packet_id_drop").attr("topic", topic).emit();
                return;
            }
            if (packetId == QoSManager.WAITING) {
                return;
            }
        }

        if (content.isBuffered()) {
            sendPacket(MqttPacketEncoder.encodePublish(
                    topic, qos.getValue(), false, retain, packetId,
                    content.asByteArray(),
                    MqttProperties.EMPTY, version));
        } else {
            sendPacket(MqttPacketEncoder.encodePublishHeader(
                    topic, qos.getValue(), false, retain, packetId,
                    content.size(), MqttProperties.EMPTY, version));
            streamPayload(content, endpoint);
        }
    }

    private void streamPayload(MqttMessageContent content, Endpoint ep) {
        try (ReadableByteChannel ch = content.openChannel()) {
            ByteBuffer buf = ByteBuffer.allocate(STREAM_CHUNK_SIZE);
            while (ch.read(buf) != -1) {
                buf.flip();
                if (ep.isOpen()) {
                    ep.send(buf.duplicate());
                }
                buf.clear();
            }
        } catch (IOException e) {
            events().warn("log.connection_error").thrown(e).emit();
        }
    }

    /** Whether a message may be published to this: one topic, not a pattern. */
    private static boolean isTopicName(String topic) {
        return topic != null && !topic.isEmpty()
                && topic.indexOf('+') < 0 && topic.indexOf('#') < 0;
    }

    /**
     * MQTT 3.1.1 section 4.7.1: a wildcard fills a whole level, and {@code #}
     * only the last one.
     */
    private static boolean isTopicFilter(String filter) {
        int length = filter.length();
        for (int i = 0; i < length; i++) {
            char c = filter.charAt(i);
            if (c != '+' && c != '#') {
                continue;
            }
            boolean startsLevel = i == 0 || filter.charAt(i - 1) == '/';
            boolean endsLevel = i == length - 1 || filter.charAt(i + 1) == '/';
            if (!startsLevel || !endsLevel || c == '#' && i != length - 1) {
                return false;
            }
        }
        return length > 0;
    }

    private void deliverRetained(String topicFilter, QoS grantedQoS) {
        RetainedMessageStore retainedStore =
                subscriptionManager.getRetainedStore();
        List<RetainedMessageStore.RetainedMessage> retained =
                retainedStore.match(topicFilter);
        for (RetainedMessageStore.RetainedMessage rm : retained) {
            QoS deliverQoS = rm.getQoS().getValue() <= grantedQoS.getValue()
                    ? rm.getQoS() : grantedQoS;
            deliverToClient(rm.getTopic(), rm.getContent(), deliverQoS, true);
        }
    }

    private void publishWillMessage(WillManager.WillMessage will) {
        routePublish(will.getTopic(), will.getContent(),
                will.getQoS(), will.isRetain());
    }

    // ===================================================================
    // Telemetry
    // ===================================================================

    private void initConnectionTrace() {
        TelemetryConfig telemetryConfig = endpoint.getTelemetryConfig();
        if (telemetryConfig == null) {
            return;
        }
        String spanName = L10N.getString("telemetry.mqtt_connection");
        Trace trace = telemetryConfig.createTrace(spanName, SpanKind.SERVER);
        endpoint.setTrace(trace);

        if (trace != null) {
            Span rootSpan = trace.getRootSpan();
            rootSpan.addAttribute("net.transport", "ip_tcp");
            if (endpoint.getRemoteAddress() != null) {
                rootSpan.addAttribute("net.peer.ip",
                        endpoint.getRemoteAddress().toString());
            }
            rootSpan.addAttribute("rpc.system", "mqtt");
        }
    }

    private void startSessionSpan() {
        Trace trace = endpoint.getTrace();
        if (trace == null) {
            return;
        }
        String spanName = L10N.getString("telemetry.mqtt_session");
        sessionSpan = trace.startSpan(spanName, SpanKind.SERVER);
    }

    private void startAuthenticatedSpan(String username) {
        Trace trace = endpoint.getTrace();
        if (trace == null) {
            return;
        }
        String spanName = L10N.getString("telemetry.mqtt_authenticated");
        authenticatedSpan = trace.startSpan(spanName, SpanKind.INTERNAL);
        if (authenticatedSpan != null) {
            authenticatedSpan.addAttribute("enduser.id", username);
        }
        addSessionAttribute("enduser.id", username);
    }

    private void endSessionSpan(String message) {
        if (authenticatedSpan != null && !authenticatedSpan.isEnded()) {
            authenticatedSpan.setStatusOk();
            authenticatedSpan.end();
        }
        if (sessionSpan == null || sessionSpan.isEnded()) {
            return;
        }
        if (message != null) {
            sessionSpan.addAttribute("mqtt.result", message);
        }
        sessionSpan.setStatusOk();
        sessionSpan.end();
    }

    private void endSessionSpanError(String message) {
        if (authenticatedSpan != null && !authenticatedSpan.isEnded()) {
            authenticatedSpan.setStatusError(message);
            authenticatedSpan.end();
        }
        if (sessionSpan == null || sessionSpan.isEnded()) {
            return;
        }
        sessionSpan.setStatusError(message);
        sessionSpan.end();
    }

    private void addSessionAttribute(String key, Object value) {
        if (sessionSpan != null && !sessionSpan.isEnded()) {
            if (value instanceof Boolean) {
                sessionSpan.addAttribute(key, (Boolean) value);
            } else {
                sessionSpan.addAttribute(key, String.valueOf(value));
            }
        }
    }

    private void addSessionEvent(String name) {
        if (sessionSpan != null && !sessionSpan.isEnded()) {
            sessionSpan.addEvent(name);
        }
    }

    private MqttServerMetrics getServerMetrics() {
        return listener != null ? listener.getMetrics() : null;
    }

    // ===================================================================
    // Helpers
    // ===================================================================

    /** Closes, taking nothing more from what the client has sent. */
    private void closeConnection() {
        parser.stop();
        endpoint.close();
    }

    private void sendConnAck(boolean sessionPresent, int returnCode) {
        sendPacket(MqttPacketEncoder.encodeConnAck(
                sessionPresent, returnCode, MqttProperties.EMPTY, version));
    }

    private void sendPacket(ByteBuffer data) {
        if (endpoint != null && endpoint.isOpen()) {
            endpoint.send(data);
        }
    }

    private void protocolViolation(String message) {
        events().warn("log.protocol_violation").attr("message", message).emit();
        closeConnection();
    }

    private void keepAliveExpired() {
        if (state == State.CONNECTED) {
            LOGGER.fine(MessageFormat.format(
                    L10N.getString("log.keepalive_expired"),
                    session != null ? session.getClientId() : "unknown"));
            closeConnection();
        }
    }

    private void cancelTimers() {
        cancelTimer(connectTimer);
    }

    private void cancelTimer(TimerHandle timer) {
        if (timer != null) {
            timer.cancel();
        }
    }

    // -- Accessors for testing --

    State getState() {
        return state;
    }

    MqttSession getSession() {
        return session;
    }
}
