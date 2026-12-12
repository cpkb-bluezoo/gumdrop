/*
 * TopicTree.java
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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.bluezoo.gumdrop.mqtt.codec.QoS;

/**
 * Trie-based topic tree for MQTT topic filter matching.
 *
 * <p>Supports MQTT wildcard semantics:
 * <ul>
 *   <li>{@code +} - single-level wildcard, matches exactly one topic level</li>
 *   <li>{@code #} - multi-level wildcard, matches zero or more levels
 *       (must be the last level in the filter)</li>
 * </ul>
 *
 * <p>Topics starting with {@code $} (e.g. {@code $SYS/}) do not match
 * wildcard filters at the root level per the MQTT specification.
 *
 * <p>This class is thread-safe. All structural modifications use
 * {@link ConcurrentHashMap} for lock-free reads.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class TopicTree {

    /**
     * A subscription entry associating a subscriber identity with a QoS level.
     */
    public static class SubscriptionEntry {
        private final String clientId;
        private final QoS qos;

        public SubscriptionEntry(String clientId, QoS qos) {
            this.clientId = clientId;
            this.qos = qos;
        }

        public String getClientId() {
            return clientId;
        }

        public QoS getQoS() {
            return qos;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof SubscriptionEntry)) {
                return false;
            }
            SubscriptionEntry that = (SubscriptionEntry) o;
            return clientId.equals(that.clientId);
        }

        @Override
        public int hashCode() {
            return clientId.hashCode();
        }
    }

    private static class Node {
        final ConcurrentHashMap<String, Node> children = new ConcurrentHashMap<>();
        final Set<SubscriptionEntry> subscribers =
                ConcurrentHashMap.newKeySet();
    }

    private final Node root = new Node();

    /**
     * Reverse index: client id -&gt; the set of topic filters that client
     * currently has subscribed, so {@link #unsubscribeAll} can remove
     * exactly those paths (issue #144) instead of walking the whole tree
     * per disconnecting client.
     */
    private final Map<String, Set<String>> clientFilters = new ConcurrentHashMap<>();

    /**
     * Adds a subscription for the given topic filter.
     *
     * @param topicFilter the topic filter (may contain + and # wildcards)
     * @param clientId the subscriber's client identifier
     * @param qos the requested QoS level
     */
    public void subscribe(String topicFilter, String clientId, QoS qos) {
        Node current = root;
        int pos = 0;
        while (true) {
            int end = topicFilter.indexOf('/', pos);
            String level = end < 0 ? topicFilter.substring(pos)
                    : topicFilter.substring(pos, end);
            Node child = current.children.get(level);
            if (child == null) {
                child = new Node();
                Node existing = current.children.putIfAbsent(level, child);
                if (existing != null) {
                    child = existing;
                }
            }
            current = child;
            if (end < 0) {
                break;
            }
            pos = end + 1;
        }
        // Remove any existing subscription for this client (to update QoS)
        current.subscribers.remove(new SubscriptionEntry(clientId, qos));
        current.subscribers.add(new SubscriptionEntry(clientId, qos));
        Set<String> filters = clientFilters.get(clientId);
        if (filters == null) {
            filters = ConcurrentHashMap.newKeySet();
            Set<String> existingFilters = clientFilters.putIfAbsent(clientId, filters);
            if (existingFilters != null) {
                filters = existingFilters;
            }
        }
        filters.add(topicFilter);
    }

    /**
     * Removes a subscription for the given topic filter.
     *
     * @param topicFilter the topic filter
     * @param clientId the subscriber's client identifier
     */
    public void unsubscribe(String topicFilter, String clientId) {
        unsubscribePath(topicFilter, clientId);
        Set<String> filters = clientFilters.get(clientId);
        if (filters != null) {
            filters.remove(topicFilter);
            if (filters.isEmpty()) {
                clientFilters.remove(clientId, filters);
            }
        }
    }

    /**
     * Removes all subscriptions for the given client.
     *
     * <p>Uses the {@link #clientFilters} reverse index to remove exactly
     * the paths this client subscribed to - O(filters subscribed by this
     * client), not O(tree size) - see issue #144.
     *
     * @param clientId the client identifier
     */
    public void unsubscribeAll(String clientId) {
        Set<String> filters = clientFilters.remove(clientId);
        if (filters != null) {
            for (String topicFilter : filters) {
                unsubscribePath(topicFilter, clientId);
            }
        }
    }

    /**
     * Returns the topic filters the given client is currently subscribed to.
     *
     * @param clientId the client identifier
     * @return an unmodifiable view of the client's topic filters, or empty
     *         if the client has no subscriptions
     */
    public Set<String> getClientTopicFilters(String clientId) {
        Set<String> filters = clientFilters.get(clientId);
        return filters != null ? Collections.unmodifiableSet(filters)
                : Collections.emptySet();
    }

    /**
     * Walks down to the node for {@code topicFilter}, removes {@code
     * clientId}'s subscription there, then prunes any now-empty nodes
     * (no subscribers, no children) back up the path - otherwise the tree
     * only ever grows under connection churn (issue #144).
     *
     * <p>Pruning uses {@code ConcurrentHashMap.remove(key, value)}, an
     * atomic compare-and-remove keyed on the exact {@code Node} instance
     * observed empty, so a concurrent {@link #subscribe} that lands on the
     * same node is never silently dropped by a stale prune - the removal
     * only succeeds if that Node is still the one mapped at that key.
     */
    private void unsubscribePath(String topicFilter, String clientId) {
        String[] levels = topicFilter.split("/", -1);
        List<Node> path = new ArrayList<>(levels.length + 1);
        path.add(root);
        Node current = root;
        for (String level : levels) {
            Node child = current.children.get(level);
            if (child == null) {
                return;
            }
            path.add(child);
            current = child;
        }
        removeSubscriber(current.subscribers, clientId);
        for (int i = levels.length; i > 0; i--) {
            Node node = path.get(i);
            if (!node.subscribers.isEmpty() || !node.children.isEmpty()) {
                break;
            }
            Node parent = path.get(i - 1);
            parent.children.remove(levels[i - 1], node);
        }
    }

    private static void removeSubscriber(Set<SubscriptionEntry> subscribers,
                                         String clientId) {
        Iterator<SubscriptionEntry> it = subscribers.iterator();
        while (it.hasNext()) {
            if (it.next().getClientId().equals(clientId)) {
                it.remove();
            }
        }
    }

    /**
     * Returns all subscriptions matching the given publish topic name.
     *
     * <p>The topic name must not contain wildcards. Topics starting
     * with {@code $} do not match root-level wildcard filters.
     *
     * @param topicName the publish topic name
     * @return matching subscription entries (may contain duplicates from
     *         overlapping filters; the caller should deduplicate by clientId
     *         and use the highest QoS)
     */
    public List<SubscriptionEntry> match(String topicName) {
        boolean dollarTopic = topicName.startsWith("$");
        List<SubscriptionEntry> result = new ArrayList<>();
        matchLevels(topicName, dollarTopic, result);
        return result;
    }

    /**
     * Collects the subscribers of every filter matching the topic. Walked with
     * a list of its own: a topic may have as many levels as a packet holds
     * octets, far more than the call stack does.
     */
    private void matchLevels(String topic, boolean dollarTopic,
                             List<SubscriptionEntry> result) {
        Deque<Visit> pending = new ArrayDeque<Visit>();
        pending.push(new Visit(root, 0));
        while (!pending.isEmpty()) {
            Visit visit = pending.pop();
            Node node = visit.node;
            int pos = visit.pos;
            if (pos < 0) {
                result.addAll(node.subscribers);
                // # at the end matches zero trailing levels
                Node hashNode = node.children.get("#");
                if (hashNode != null) {
                    result.addAll(hashNode.subscribers);
                }
                continue;
            }
            int end = topic.indexOf('/', pos);
            String level = end < 0 ? topic.substring(pos) : topic.substring(pos, end);
            int next = end < 0 ? -1 : end + 1;
            // Exact match
            Node exactChild = node.children.get(level);
            if (exactChild != null) {
                pending.push(new Visit(exactChild, next));
            }
            // $-prefixed topics don't match root-level wildcards
            if (dollarTopic && pos == 0) {
                continue;
            }
            // Single-level wildcard (+)
            Node plusChild = node.children.get("+");
            if (plusChild != null) {
                pending.push(new Visit(plusChild, next));
            }
            // Multi-level wildcard (#)
            Node hashChild = node.children.get("#");
            if (hashChild != null) {
                result.addAll(hashChild.subscribers);
            }
        }
    }

    /** A node still to be matched against the topic from a position. */
    private static final class Visit {
        final Node node;
        final int pos;

        Visit(Node node, int pos) {
            this.node = node;
            this.pos = pos;
        }
    }

    /**
     * Returns the set of client IDs with active subscriptions matching
     * the given topic, deduplicated with the maximum QoS per client.
     *
     * @param topicName the publish topic name
     * @return map of client ID to effective QoS
     */
    public Map<String, QoS> matchWithMaxQoS(String topicName) {
        List<SubscriptionEntry> entries = match(topicName);
        Map<String, QoS> result = new HashMap<>();
        for (SubscriptionEntry entry : entries) {
            QoS existing = result.get(entry.getClientId());
            if (existing == null
                    || existing.getValue() < entry.getQoS().getValue()) {
                result.put(entry.getClientId(), entry.getQoS());
            }
        }
        return result;
    }
}
