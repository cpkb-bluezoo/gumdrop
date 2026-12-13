/*
 * SubscriptionManager.java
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

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.bluezoo.gumdrop.mqtt.codec.QoS;

/**
 * Manages the mapping between MQTT client sessions and their subscriptions.
 *
 * <p>Coordinates the {@link TopicTree} (for topic matching) with
 * per-client session tracking. Provides the primary API for
 * subscribe, unsubscribe, publish-routing, and session cleanup.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class SubscriptionManager {

    private final TopicTree topicTree = new TopicTree();
    private final RetainedMessageStore retainedStore = new RetainedMessageStore();

    private final ConcurrentHashMap<String, MqttSession> sessions =
            new ConcurrentHashMap<>();

    // disconnected clients whose sessions are kept, longest offline first
    private final Set<String> offline = new LinkedHashSet<String>();
    private volatile int maxOfflineSessions = 10000;

    public TopicTree getTopicTree() {
        return topicTree;
    }

    public RetainedMessageStore getRetainedStore() {
        return retainedStore;
    }

    /**
     * Sets how many sessions of disconnected clients are kept; beyond it the
     * one longest offline is discarded with its subscriptions. Zero or less
     * means no limit. The default is 10,000.
     *
     * @param max the limit
     */
    public void setMaxOfflineSessions(int max) {
        this.maxOfflineSessions = max;
    }

    /**
     * Records that a session which outlives its connection has lost it.
     *
     * @param clientId the client identifier
     */
    public synchronized void sessionOffline(String clientId) {
        offline.remove(clientId);
        offline.add(clientId);
        while (maxOfflineSessions > 0 && offline.size() > maxOfflineSessions) {
            removeClient(offline.iterator().next());
        }
    }

    /**
     * Registers a session. If a session with the same client ID already
     * exists, it is replaced (the old session should be disconnected first).
     */
    public synchronized void registerSession(MqttSession session) {
        offline.remove(session.getClientId());
        sessions.put(session.getClientId(), session);
    }

    /**
     * Removes a session registration.
     */
    public MqttSession removeSession(String clientId) {
        return sessions.remove(clientId);
    }

    /**
     * Returns the session for the given client ID, or null.
     */
    public MqttSession getSession(String clientId) {
        return sessions.get(clientId);
    }

    /**
     * Adds a subscription for a client.
     */
    public void subscribe(String clientId, String topicFilter, QoS qos) {
        topicTree.subscribe(topicFilter, clientId, qos);
    }

    /**
     * Removes a subscription for a client.
     */
    public void unsubscribe(String clientId, String topicFilter) {
        topicTree.unsubscribe(topicFilter, clientId);
    }

    /**
     * Removes all subscriptions and session state for a client.
     */
    public synchronized void removeClient(String clientId) {
        offline.remove(clientId);
        topicTree.unsubscribeAll(clientId);
        sessions.remove(clientId);
    }

    /**
     * Returns the set of topic filters a client is subscribed to.
     */
    public Set<String> getSubscriptions(String clientId) {
        return topicTree.getClientTopicFilters(clientId);
    }

    /**
     * Resolves which sessions should receive a published message.
     *
     * @param topicName the publish topic
     * @return map of client ID to effective QoS for each matching subscriber
     */
    public Map<String, QoS> resolveSubscribers(String topicName) {
        return topicTree.matchWithMaxQoS(topicName);
    }

    /**
     * Returns the number of active sessions.
     */
    public int getSessionCount() {
        return sessions.size();
    }
}
