/*
 * WebDAVLock.java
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

package org.bluezoo.gumdrop.webdav;

import java.nio.file.Path;
import java.util.UUID;

/**
 * Represents a WebDAV lock on a resource.
 *
 * <p>Implements RFC 4918 section 6.5 (lock tokens) and section 14.1 (activelock element).
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see <a href="https://www.rfc-editor.org/rfc/rfc4918">RFC 4918</a>
 */
class WebDAVLock {

    /** Lock scope: exclusive (section 14.13) or shared (section 14.26) */
    enum Scope { EXCLUSIVE, SHARED }
    /** Lock type: write (section 14.29) */
    enum Type { WRITE }

    /**
     * Test seam: milliseconds added to the system clock for every lock
     * timestamp, so unit tests can age locks deterministically. Always 0
     * in production.
     */
    static volatile long clockOffsetMillis = 0L;

    private final String token;
    private final Path path;
    private final Scope scope;
    private final Type type;
    private final int depth;
    private final String owner;
    private final long createdAt;
    private long expiresAt;

    WebDAVLock(Path path, Scope scope, Type type, int depth,
               String owner, long timeoutSeconds) {
        this.token = DavConstants.LOCK_TOKEN_SCHEME + UUID.randomUUID().toString();
        this.path = path;
        this.scope = scope;
        this.type = type;
        this.depth = depth;
        this.owner = owner;
        this.createdAt = now();
        this.expiresAt = timeoutSeconds < 0 ? Long.MAX_VALUE 
                : createdAt + (timeoutSeconds * 1000);
    }

    /**
     * Restores a lock read back from a shared lock record.
     */
    WebDAVLock(String token, Path path, Scope scope, Type type, int depth,
               String owner, long createdAt, long expiresAt) {
        this.token = token;
        this.path = path;
        this.scope = scope;
        this.type = type;
        this.depth = depth;
        this.owner = owner;
        this.createdAt = createdAt;
        this.expiresAt = expiresAt;
    }

    private static long now() {
        return System.currentTimeMillis() + clockOffsetMillis;
    }

    long getCreatedAt() {
        return createdAt;
    }

    /** Absolute expiry in epoch milliseconds, or {@link Long#MAX_VALUE} for an infinite lock. */
    long getExpiresAt() {
        return expiresAt;
    }

    String getToken() {
        return token;
    }

    Path getPath() {
        return path;
    }

    Scope getScope() {
        return scope;
    }

    Type getType() {
        return type;
    }

    int getDepth() {
        return depth;
    }

    String getOwner() {
        return owner;
    }

    boolean isExpired() {
        return now() > expiresAt;
    }

    long getRemainingTimeoutSeconds() {
        if (expiresAt == Long.MAX_VALUE) {
            return -1;
        }
        long remaining = (expiresAt - now()) / 1000;
        return remaining > 0 ? remaining : 0;
    }

    void refresh(long timeoutSeconds) {
        if (timeoutSeconds < 0) {
            this.expiresAt = Long.MAX_VALUE;
        } else {
            this.expiresAt = now() + (timeoutSeconds * 1000);
        }
    }

    /**
     * Returns whether this lock covers the target path (RFC 4918 section 14.4 depth element).
     */
    boolean covers(Path targetPath) {
        if (path.equals(targetPath)) {
            return true;
        }
        if (depth == DavConstants.DEPTH_INFINITY) {
            return targetPath.startsWith(path);
        }
        if (depth == DavConstants.DEPTH_1) {
            Path parent = targetPath.getParent();
            return parent != null && parent.equals(path);
        }
        return false;
    }

    @Override
    public String toString() {
        return "WebDAVLock{token=" + token + ", path=" + path + 
               ", scope=" + scope + ", depth=" + depth + "}";
    }
}
