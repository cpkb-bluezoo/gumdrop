/*
 * PathMtuDiscoveryTest.java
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

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * The search for a path's maximum datagram size (RFC 8899, RFC 9000 section
 * 14.3).
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class PathMtuDiscoveryTest {

    // Answers every probe as a path of the given MTU would, until none is due.
    private static void search(PathMtuDiscovery mtu, int pathMtu, long now) {
        for (int i = 0; i < 100; i++) {
            int size = mtu.nextProbeSize(now);
            if (size == 0) {
                return;
            }
            mtu.onProbeSent(size);
            if (size <= pathMtu) {
                mtu.onProbeAcknowledged(size, now);
            } else {
                mtu.onProbeLost(size, now);
            }
        }
        throw new AssertionError("the search did not end");
    }

    private static void assertFound(int pathMtu, PathMtuDiscovery mtu) {
        int size = mtu.getCurrentSize();
        assertTrue(size + " for a path of " + pathMtu, size <= pathMtu && size > pathMtu - 20);
    }

    @Test
    public void startsAtTheSizeEveryPathCarries() {
        assertEquals(1200, new PathMtuDiscovery(1452).getCurrentSize());
    }

    @Test
    public void triesTheCeilingFirstWhenItIsTheUsualEthernetSize() {
        PathMtuDiscovery mtu = new PathMtuDiscovery(1452);
        assertEquals(1452, mtu.nextProbeSize(0));
        mtu.onProbeSent(1452);
        assertEquals("one probe at a time", 0, mtu.nextProbeSize(0));
        mtu.onProbeAcknowledged(1452, 0);
        assertEquals(1452, mtu.getCurrentSize());
        assertEquals(0, mtu.nextProbeSize(1));
    }

    @Test
    public void findsTheSizeOfSmallerAndLargerPaths() {
        for (int pathMtu : new int[] { 1200, 1280, 1380, 1452, 4000, 9000 }) {
            PathMtuDiscovery mtu = new PathMtuDiscovery(9000);
            search(mtu, pathMtu, 0);
            assertFound(pathMtu, mtu);
        }
    }

    @Test
    public void oneLostProbeDoesNotRuleASizeOut() {
        PathMtuDiscovery mtu = new PathMtuDiscovery(1452);
        for (int i = 0; i < 2; i++) {
            assertEquals(1452, mtu.nextProbeSize(0));
            mtu.onProbeSent(1452);
            mtu.onProbeLost(1452, 0);
        }
        assertEquals(1452, mtu.nextProbeSize(0));
    }

    @Test
    public void neverProbesWhenTheCeilingIsTheBaseSize() {
        assertEquals(0, new PathMtuDiscovery(1200).nextProbeSize(0));
    }

    @Test
    public void looksAgainForALargerPathLater() {
        PathMtuDiscovery mtu = new PathMtuDiscovery(1452);
        search(mtu, 1300, 0);
        long later = PathMtuDiscovery.RAISE_INTERVAL_MICROS;
        assertEquals(0, mtu.nextProbeSize(later - 1));
        search(mtu, 1452, later);
        assertEquals(1452, mtu.getCurrentSize());
    }

    @Test
    public void aBlackHoleGoesBackToTheBaseAndSearchesBelowTheOldSize() {
        PathMtuDiscovery mtu = new PathMtuDiscovery(1452);
        search(mtu, 1452, 0);
        mtu.onBlackHole();
        assertEquals(1200, mtu.getCurrentSize());
        int probe = mtu.nextProbeSize(0);
        assertTrue("probe of " + probe, probe > 1200 && probe < 1452);
        search(mtu, 1350, 0);
        assertFound(1350, mtu);
    }

    // A send the system refuses needs no repeat to be believed.
    @Test
    public void aRefusedProbeRulesItsSizeOutAtOnce() {
        PathMtuDiscovery mtu = new PathMtuDiscovery(1452);
        mtu.onProbeSent(mtu.nextProbeSize(0));
        mtu.onProbeRefused(1452);
        int next = mtu.nextProbeSize(0);
        assertTrue("then " + next, next > 1200 && next < 1452);
    }
}
