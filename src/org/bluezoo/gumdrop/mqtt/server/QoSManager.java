/*
 * QoSManager.java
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

package org.bluezoo.gumdrop.mqtt.server;

import org.bluezoo.gumdrop.mqtt.store.InMemoryMessageStore;
import java.util.Deque;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.bluezoo.gumdrop.mqtt.codec.QoS;
import org.bluezoo.gumdrop.mqtt.store.MqttMessageContent;

/**
 * Tracks in-flight QoS 1 and QoS 2 message state for a single MQTT session.
 *
 * <p>QoS 1 flow: PUBLISH -&gt; PUBACK<br>
 * QoS 2 flow: PUBLISH -&gt; PUBREC -&gt; PUBREL -&gt; PUBCOMP
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class QoSManager {

    /** State of a QoS 2 exchange. */
    public enum QoS2State {
        WAIT_PUBREC,
        WAIT_PUBREL,
        WAIT_PUBCOMP
    }

    /**
     * An in-flight message awaiting acknowledgment.
     */
    public static class InFlightMessage {
        private final int packetId;
        private final String topic;
        private final MqttMessageContent content;
        private final QoS qos;
        private volatile QoS2State qos2State;
        private volatile int retryCount;

        public InFlightMessage(int packetId, String topic,
                               MqttMessageContent content, QoS qos) {
            this.packetId = packetId;
            this.topic = topic;
            this.content = content;
            this.qos = qos;
            if (qos == QoS.EXACTLY_ONCE) {
                this.qos2State = QoS2State.WAIT_PUBREC;
            }
        }

        public int getPacketId() { return packetId; }
        public String getTopic() { return topic; }
        public MqttMessageContent getContent() { return content; }
        public QoS getQoS() { return qos; }
        public QoS2State getQoS2State() { return qos2State; }
        public void setQoS2State(QoS2State state) { this.qos2State = state; }
        public int getRetryCount() { return retryCount; }
        public void incrementRetryCount() { retryCount++; }
    }

    private final AtomicInteger nextPacketId = new AtomicInteger(1);
    private final ConcurrentHashMap<Integer, InFlightMessage> outbound =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, InFlightMessage> inbound =
            new ConcurrentHashMap<>();

    /** Sentinel returned by {@link #nextPacketId()} when the entire
     * 1-65535 packet identifier space is currently in use. */
    public static final int NO_PACKET_ID_AVAILABLE = -1;

    /** Returned by {@link #admit} for a message held until there is room. */
    public static final int WAITING = 0;

    // MQTT 5 section 3.3.4: how many the client will take unacknowledged
    private int receiveMaximum = 65535;
    private final Deque<PendingMessage> waiting = new ArrayDeque<PendingMessage>();

    /** A message held back until the client has room for it. */
    public static class PendingMessage {
        private final String topic;
        private final byte[] payload;
        private final QoS qos;
        private final boolean retain;
        private int packetId;

        PendingMessage(String topic, byte[] payload, QoS qos, boolean retain) {
            this.topic = topic;
            this.payload = payload;
            this.qos = qos;
            this.retain = retain;
        }

        public String getTopic() { return topic; }
        public byte[] getPayload() { return payload; }
        public QoS getQoS() { return qos; }
        public boolean isRetain() { return retain; }
        /** The identifier it was given when its turn came. */
        public int getPacketId() { return packetId; }
    }

    /**
     * Sets how many QoS 1 and 2 messages the client takes before acknowledging
     * one.
     *
     * @param max the client's Receive Maximum
     */
    public synchronized void setReceiveMaximum(int max) {
        this.receiveMaximum = max;
    }

    /**
     * Takes a QoS 1 or 2 message for this client. If there is room it is
     * tracked as in flight and the caller sends it under the identifier
     * returned; otherwise it is held until {@link #nextPending} releases it.
     * A message whose payload is not in memory cannot be held.
     *
     * @param topic the topic
     * @param content the content, tracked while in flight
     * @param qos the QoS it will be delivered with
     * @param retain the retain flag to send
     * @return the packet identifier, {@link #WAITING}, or
     *         {@link #NO_PACKET_ID_AVAILABLE} if the message is lost
     */
    public synchronized int admit(String topic, MqttMessageContent content,
                                  QoS qos, boolean retain) {
        if (!waiting.isEmpty() || outbound.size() >= receiveMaximum) {
            if (!content.isBuffered()) {
                return NO_PACKET_ID_AVAILABLE;
            }
            waiting.add(new PendingMessage(topic, content.asByteArray(), qos, retain));
            return WAITING;
        }
        int packetId = nextPacketId();
        if (packetId != NO_PACKET_ID_AVAILABLE) {
            trackOutbound(new InFlightMessage(packetId, topic, content, qos));
        }
        return packetId;
    }

    /**
     * Releases the oldest held message if the client now has room, tracking it
     * as in flight.
     *
     * @return the message to send, or null
     */
    public synchronized PendingMessage nextPending() {
        if (waiting.isEmpty() || outbound.size() >= receiveMaximum) {
            return null;
        }
        int packetId = nextPacketId();
        if (packetId == NO_PACKET_ID_AVAILABLE) {
            return null;
        }
        PendingMessage message = waiting.poll();
        message.packetId = packetId;
        trackOutbound(new InFlightMessage(packetId, message.topic,
                new InMemoryMessageStore.InMemoryContent(message.payload), message.qos));
        return message;
    }

    public synchronized int pendingCount() {
        return waiting.size();
    }

    /**
     * Allocates the next packet identifier (1-65535, wrapping).
     *
     * <p>If every identifier is currently in use (65535 QoS 1/2 messages
     * awaiting acknowledgment for this session - a misbehaving or
     * malicious peer that never acks), this previously spun the calling
     * thread in a tight, unbounded loop forever (a livelock pinning a
     * CPU core, since the id space never frees up on its own without the
     * caller backing off). It now makes at most one pass over the id
     * space and returns {@link #NO_PACKET_ID_AVAILABLE} instead, letting
     * the caller apply backpressure (e.g. skip/defer this delivery).
     *
     * @return an id in 1-65535, or {@link #NO_PACKET_ID_AVAILABLE} if
     *      none are free
     */
    public int nextPacketId() {
        for (int attempts = 0; attempts < 65535; attempts++) {
            int current;
            int next;
            do {
                current = nextPacketId.get();
                next = (current >= 65535) ? 1 : current + 1;
            } while (!nextPacketId.compareAndSet(current, next));
            if (!outbound.containsKey(next) && !inbound.containsKey(next)) {
                return next;
            }
        }
        return NO_PACKET_ID_AVAILABLE;
    }

    /**
     * Registers an outbound in-flight message (we published, awaiting ack).
     */
    public void trackOutbound(InFlightMessage msg) {
        outbound.put(msg.getPacketId(), msg);
    }

    /**
     * Called when PUBACK is received for a QoS 1 outbound message.
     *
     * @return the completed message, or null if not found
     */
    public InFlightMessage completeQoS1Outbound(int packetId) {
        return outbound.remove(packetId);
    }

    /**
     * Called when PUBREC is received for a QoS 2 outbound message.
     * Transitions to WAIT_PUBCOMP state.
     *
     * @return the in-flight message, or null
     */
    public InFlightMessage receivedPubRec(int packetId) {
        InFlightMessage msg = outbound.get(packetId);
        if (msg != null && msg.getQoS() == QoS.EXACTLY_ONCE) {
            msg.setQoS2State(QoS2State.WAIT_PUBCOMP);
        }
        return msg;
    }

    /**
     * Called when PUBCOMP is received, completing a QoS 2 outbound exchange.
     *
     * @return the completed message, or null
     */
    public InFlightMessage completePubComp(int packetId) {
        return outbound.remove(packetId);
    }

    /**
     * Registers an inbound QoS 2 message (peer published, we sent PUBREC).
     */
    public void trackInboundQoS2(InFlightMessage msg) {
        msg.setQoS2State(QoS2State.WAIT_PUBREL);
        inbound.put(msg.getPacketId(), msg);
    }

    /**
     * Called when PUBREL is received for an inbound QoS 2 message.
     * Completes the exchange and returns the message for delivery.
     *
     * @return the message to deliver, or null
     */
    public InFlightMessage receivedPubRel(int packetId) {
        return inbound.remove(packetId);
    }

    /**
     * Returns whether a QoS 2 inbound message is already tracked
     * (duplicate detection).
     */
    public boolean isInboundQoS2Tracked(int packetId) {
        return inbound.containsKey(packetId);
    }

    /**
     * Returns the number of outbound in-flight messages.
     */
    public int outboundCount() {
        return outbound.size();
    }

    /**
     * Returns the number of inbound QoS 2 messages awaiting PUBREL.
     */
    public int inboundCount() {
        return inbound.size();
    }

    /**
     * Returns all outbound in-flight messages (for session resume/retry).
     */
    public Map<Integer, InFlightMessage> getOutboundMessages() {
        return outbound;
    }

    /**
     * Clears all tracked state.
     */
    public void clear() {
        outbound.clear();
        synchronized (this) {
            waiting.clear();
        }
        inbound.clear();
    }
}
