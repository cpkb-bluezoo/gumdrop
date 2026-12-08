/*
 * Session.java
 * Copyright (C) 2005, 2025 Chris Burdess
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

package org.bluezoo.gumdrop.servlet.session;

import org.bluezoo.gumdrop.util.IteratorEnumeration;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ResourceBundle;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionAttributeListener;
import jakarta.servlet.http.HttpSessionBindingEvent;
import jakarta.servlet.http.HttpSessionBindingListener;
import jakarta.servlet.http.HttpSessionListener;

/**
 * HTTP session implementation.
 *
 * <p>Supports cluster replication with:
 * <ul>
 *   <li>Version tracking for ordering updates</li>
 *   <li>Dirty attribute tracking for delta replication</li>
 *   <li>Full/delta serialization modes</li>
 * </ul>
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
class Session implements HttpSession {

    private static final ResourceBundle L10N =
            ResourceBundle.getBundle("org.bluezoo.gumdrop.servlet.session.L10N");

    /**
     * Global version counter for ordering session updates across the cluster.
     * Each session modification increments this counter.
     */
    private static final AtomicLong GLOBAL_VERSION = new AtomicLong(0);

    final SessionContext context;
    volatile String id; // 32 chars, hex representation of 16 octets
    long creationTime;
    long lastAccessedTime;
    int maxInactiveInterval;
    Map<String, Object> attributes;

    // Cluster replication state
    /** Session version for ordering updates */
    long version;
    /** Names of attributes modified since last replication */
    private Set<String> dirtyAttributes;
    /** Names of attributes removed since last replication */
    private Set<String> removedAttributes;
    /** True if the session is new and hasn't been replicated yet */
    boolean isNew;

    /** The manager holding this session, or null if none does. */
    SessionManager manager;
    private boolean invalidating;
    private volatile boolean invalid;

    Session(SessionContext context, String id) {
        this.context = context;
        this.id = id;
        creationTime = System.currentTimeMillis();
        lastAccessedTime = creationTime;
        // the context's timeout is in minutes, a session's in seconds
        int minutes = context.getSessionTimeout();
        maxInactiveInterval = minutes > 0
                ? (int) Math.min(minutes * 60L, Integer.MAX_VALUE) : -1;
        attributes = new LinkedHashMap<>();
        version = GLOBAL_VERSION.incrementAndGet();
        dirtyAttributes = new HashSet<>();
        removedAttributes = new HashSet<>();
        isNew = true;
    }

    /**
     * Gives the session a new id. Other nodes know it by the old one, so
     * the next replication must send the whole of it.
     */
    synchronized void changeId(String newId) {
        id = newId;
        isNew = true;
        version = GLOBAL_VERSION.incrementAndGet();
    }

    /** Whether the session has been idle for longer than it is allowed. */
    boolean isExpired(long now) {
        int seconds = maxInactiveInterval;
        return seconds > 0 && now - lastAccessedTime > seconds * 1000L;
    }

    // Serialize to a compact form for cluster replication
    void serializeId(ByteBuffer buf) throws IOException {
        // session id is 32 characters representing 16 bytes
        for (int i = 0; i < 32; ) {
            int hi = Character.digit(id.charAt(i++), 0x10);
            int lo = Character.digit(id.charAt(i++), 0x10);
            buf.put((byte) ((hi << 4) | lo));
        }
    }

    /**
     * Serializes this session to a ByteBuffer using Protobuf format.
     *
     * @return a ByteBuffer containing the serialized session (ready for reading)
     * @throws IOException if serialization fails
     */
    ByteBuffer serialize() throws IOException {
        return SessionSerializer.serialize(this);
    }

    static String deserializeId(ByteBuffer buf) throws IOException {
        byte[] idbytes = new byte[16];
        buf.get(idbytes);
        StringBuilder sb = new StringBuilder(32);
        for (byte b : idbytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    /**
     * Deserializes a session from a ByteBuffer using Protobuf format.
     *
     * @param context the session context
     * @param buf the buffer containing the serialized session
     * @return the deserialized session
     * @throws IOException if deserialization fails
     */
    static Session deserialize(SessionContext context, ByteBuffer buf) throws IOException {
        return SessionSerializer.deserialize(context, buf);
    }

    @Override
    public long getCreationTime() {
        checkValid();
        return creationTime;
    }

    @Override
    public String getId() {
        return id;
    }

    @Override
    public long getLastAccessedTime() {
        checkValid();
        return lastAccessedTime;
    }

    @Override
    public ServletContext getServletContext() {
        return context;
    }

    @Override
    public void setMaxInactiveInterval(int interval) {
        maxInactiveInterval = interval;
    }

    @Override
    public int getMaxInactiveInterval() {
        return maxInactiveInterval;
    }

    @Override
    public synchronized Object getAttribute(String name) {
        checkValid();
        return attributes.get(name);
    }

    @Override
    public synchronized Enumeration<String> getAttributeNames() {
        checkValid();
        return new IteratorEnumeration<String>(attributes.keySet());
    }

    @Override
    public synchronized void setAttribute(String name, Object value) {
        checkValid();
        Object oldValue = attributes.put(name, value);
        // Track as dirty for cluster replication
        dirtyAttributes.add(name);
        removedAttributes.remove(name);
        version = GLOBAL_VERSION.incrementAndGet();

        HttpSessionBindingEvent event = new HttpSessionBindingEvent(this, name, value);
        if (oldValue != null && oldValue instanceof HttpSessionBindingListener) {
            ((HttpSessionBindingListener) oldValue).valueUnbound(event);
        }
        if (value instanceof HttpSessionBindingListener) {
            ((HttpSessionBindingListener) value).valueBound(event);
        }
        // Notify context session attribute listeners
        for (HttpSessionAttributeListener l : context.getSessionAttributeListeners()) {
            if (oldValue == null) {
                l.attributeAdded(event);
            } else {
                l.attributeReplaced(event);
            }
        }
    }

    @Override
    public synchronized void removeAttribute(String name) {
        checkValid();
        Object oldValue = attributes.remove(name);
        if (oldValue != null) {
            // Track removal for cluster replication
            dirtyAttributes.remove(name);
            removedAttributes.add(name);
            version = GLOBAL_VERSION.incrementAndGet();

            HttpSessionBindingEvent event = new HttpSessionBindingEvent(this, name, oldValue);
            if (oldValue instanceof HttpSessionBindingListener) {
                ((HttpSessionBindingListener) oldValue).valueUnbound(event);
            }
            for (HttpSessionAttributeListener l : context.getSessionAttributeListeners()) {
                l.attributeRemoved(event);
            }
        }
    }

    @Override
    public void invalidate() {
        invalidate(true);
    }

    /**
     * Ends the session: tells the session listeners, takes it out of its
     * manager so that its id no longer finds it, and unbinds its
     * attributes.
     *
     * @param notifyCluster whether other nodes are to drop it too
     * @throws IllegalStateException if the session is already invalid
     */
    void invalidate(boolean notifyCluster) {
        synchronized (this) {
            if (invalid || invalidating) {
                throw new IllegalStateException(L10N.getString("err.session_invalidated"));
            }
            invalidating = true;
        }
        try {
            // the listeners may still read the attributes
            for (HttpSessionListener l : context.getSessionListeners()) {
                l.sessionDestroyed(new jakarta.servlet.http.HttpSessionEvent(this));
            }
        } finally {
            if (manager != null) {
                manager.discard(this, notifyCluster);
            }
            List<String> names;
            synchronized (this) {
                names = new ArrayList<String>(attributes.keySet());
            }
            try {
                for (String name : names) {
                    removeAttribute(name);
                }
            } finally {
                invalid = true;
            }
        }
    }

    private void checkValid() {
        if (invalid) {
            throw new IllegalStateException(L10N.getString("err.session_invalidated"));
        }
    }

    @Override
    public boolean isNew() {
        checkValid();
        return lastAccessedTime == creationTime;
    }

    @Override
    public HttpSession.Accessor getAccessor() {
        return new HttpSession.Accessor() {
            @Override
            public void access(java.util.function.Consumer<HttpSession> callback) {
                callback.accept(Session.this);
            }
        };
    }

    // -- Cluster replication support --

    /**
     * Returns true if this session has changes that need to be replicated.
     */
    synchronized boolean isDirty() {
        return isNew || !dirtyAttributes.isEmpty() || !removedAttributes.isEmpty();
    }

    /**
     * Returns true if the session should be replicated as a full snapshot
     * rather than a delta update.
     */
    synchronized boolean needsFullReplication() {
        if (isNew) {
            return true;
        }
        int totalAttributes = attributes.size();
        int changedCount = dirtyAttributes.size() + removedAttributes.size();
        return totalAttributes > 0 && changedCount > totalAttributes / 2;
    }

    /**
     * Returns the set of attribute names that have been modified.
     */
    synchronized Set<String> getDirtyAttributes() {
        return Collections.unmodifiableSet(new HashSet<>(dirtyAttributes));
    }

    /**
     * Returns the set of attribute names that have been removed.
     */
    synchronized Set<String> getRemovedAttributes() {
        return Collections.unmodifiableSet(new HashSet<>(removedAttributes));
    }

    /**
     * Clears the dirty state after successful replication.
     */
    synchronized void clearDirtyState() {
        dirtyAttributes.clear();
        removedAttributes.clear();
        isNew = false;
    }

    /**
     * Serializes only the dirty attributes for delta replication.
     */
    ByteBuffer serializeDelta() throws IOException {
        return SessionSerializer.serializeDelta(this, getDirtyAttributes(), getRemovedAttributes());
    }

    /**
     * Applies a delta update from another node.
     */
    synchronized boolean applyDelta(long deltaVersion, Map<String, Object> updatedAttrs,
                                    Set<String> removedAttrNames) {
        if (deltaVersion <= version) {
            return false;
        }
        for (Map.Entry<String, Object> entry : updatedAttrs.entrySet()) {
            attributes.put(entry.getKey(), entry.getValue());
        }
        for (String name : removedAttrNames) {
            attributes.remove(name);
        }
        version = deltaVersion;
        long currentGlobal = GLOBAL_VERSION.get();
        if (deltaVersion > currentGlobal) {
            GLOBAL_VERSION.compareAndSet(currentGlobal, deltaVersion);
        }
        return true;
    }

    /**
     * Updates this session from a received full session snapshot.
     */
    synchronized void updateFrom(Session receivedSession) {
        if (receivedSession.version <= version) {
            return;
        }
        creationTime = receivedSession.creationTime;
        lastAccessedTime = receivedSession.lastAccessedTime;
        maxInactiveInterval = receivedSession.maxInactiveInterval;
        attributes = new LinkedHashMap<>(receivedSession.attributes);
        version = receivedSession.version;
        dirtyAttributes.clear();
        removedAttributes.clear();
        isNew = false;
    }

}

