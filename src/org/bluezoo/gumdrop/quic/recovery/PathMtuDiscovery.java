/*
 * PathMtuDiscovery.java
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

package org.bluezoo.gumdrop.quic.recovery;

/**
 * Searches for the largest datagram a network path carries, by probing it
 * (RFC 8899, as applied to QUIC by RFC 9000 section 14.3). Every path
 * carries {@link #BASE_SIZE}; larger sizes are used only once a probe of
 * that size has been acknowledged.
 *
 * <p>The caller sends the probes and reports what became of each. Like the
 * rest of this package it keeps no clock or timer of its own.
 *
 * <p>Not thread-safe: one instance per path.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see <a href="https://www.rfc-editor.org/rfc/rfc8899">RFC 8899</a>
 */
public final class PathMtuDiscovery {

    /** RFC 9000 section 14: the datagram size every path must carry. */
    public static final int BASE_SIZE = 1200;

    /** RFC 8899 section 5.1.1: how long after a search before looking for a larger size again. */
    public static final long RAISE_INTERVAL_MICROS = 600_000_000L;

    /** RFC 8899 section 5.1.2: losses of one probe size before it is ruled out. */
    private static final int MAX_PROBES = 3;

    /** What fits an Ethernet frame under IPv6 or IPv4: the usual answer, so tried first. */
    private static final int ETHERNET_SIZE = 1452;

    /** The search stops when this little is left to find. */
    private static final int GRANULARITY = 20;

    private final int ceiling;
    private int current = BASE_SIZE;
    // the largest size not yet ruled out
    private int upper;
    // the size of the probe in flight, or 0
    private int outstanding;
    private int losses;
    private boolean searchComplete;
    private long searchCompletedMicros;

    /**
     * Creates a search.
     *
     * @param ceiling the largest size to try: the smaller of the local limit
     *                and the peer's {@code max_udp_payload_size}
     */
    public PathMtuDiscovery(int ceiling) {
        this.ceiling = Math.max(ceiling, BASE_SIZE);
        this.upper = this.ceiling;
    }

    /**
     * Returns the largest size known to get through.
     *
     * @return the size in bytes of UDP payload
     */
    public int getCurrentSize() {
        return current;
    }

    /**
     * Returns the size of the probe now due.
     *
     * @param nowMicros the current time
     * @return the size, or 0 if no probe is due
     */
    public int nextProbeSize(long nowMicros) {
        if (outstanding != 0) {
            return 0;
        }
        if (upper - current < GRANULARITY) {
            if (!searchComplete) {
                searchComplete = true;
                searchCompletedMicros = nowMicros;
            }
            if (current >= ceiling || nowMicros - searchCompletedMicros < RAISE_INTERVAL_MICROS) {
                return 0;
            }
            upper = ceiling;
            searchComplete = false;
            if (upper - current < GRANULARITY) {
                return 0;
            }
        }
        if (current < ETHERNET_SIZE && upper >= ETHERNET_SIZE) {
            return ETHERNET_SIZE;
        }
        return current + (upper - current + 1) / 2;
    }

    /**
     * Records that a probe was sent.
     *
     * @param size its size, from {@link #nextProbeSize}
     */
    public void onProbeSent(int size) {
        outstanding = size;
    }

    /**
     * Records that the outstanding probe was acknowledged.
     *
     * @param size the probe's size
     * @param nowMicros the current time
     */
    public void onProbeAcknowledged(int size, long nowMicros) {
        if (size != outstanding) {
            return;
        }
        outstanding = 0;
        losses = 0;
        current = size;
    }

    /**
     * Records that the outstanding probe was lost.
     *
     * @param size the probe's size
     * @param nowMicros the current time
     */
    public void onProbeLost(int size, long nowMicros) {
        if (size != outstanding) {
            return;
        }
        outstanding = 0;
        if (++losses >= MAX_PROBES) {
            losses = 0;
            upper = size - 1;
        }
    }

    /**
     * Records that the system would not send the outstanding probe, as when
     * it exceeds the interface's MTU: its size is ruled out at once.
     *
     * @param size the probe's size
     */
    public void onProbeRefused(int size) {
        if (size != outstanding) {
            return;
        }
        outstanding = 0;
        losses = 0;
        upper = size - 1;
    }

    /**
     * Records that datagrams of the current size have stopped getting
     * through (RFC 8899 section 4.3): goes back to the base size, and
     * searches again below the size that failed.
     */
    public void onBlackHole() {
        if (current == BASE_SIZE) {
            return;
        }
        upper = current - 1;
        current = BASE_SIZE;
        outstanding = 0;
        losses = 0;
        searchComplete = false;
    }
}
