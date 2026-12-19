/*
 * EcnTest.java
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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.bluezoo.gumdrop.quic.tls.EncryptionLevel;
import org.junit.Before;
import org.junit.Test;

/**
 * ECN marking, its validation (RFC 9000 section 13.4.2 and appendix A.4)
 * and the response to congestion marks (RFC 9002 section 7.1).
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class EcnTest {

    private static final int MSS = 1200;

    private LossDetector detector;
    private long nextPacket;
    private long now = 1000;

    @Before
    public void setUp() {
        detector = new LossDetector(MSS, CongestionAlgorithm.NEW_RENO);
        detector.setHandshakeConfirmed(true);
        detector.setEcnAvailable(true);
    }

    // Sends one 1-RTT packet and returns whether to mark it.
    private boolean send() {
        now += 100;
        detector.onPacketSent(EncryptionLevel.ONE_RTT, nextPacket++, now, true, true, MSS);
        return detector.takeEcnMark();
    }

    private void send(int count) {
        for (int i = 0; i < count; i++) {
            send();
        }
    }

    private void ack(long low, long high, long[] counts) {
        now += 20000;
        detector.onAckReceived(EncryptionLevel.ONE_RTT, high, 0, new long[][] {{low, high}}, 25000, now, true,
                counts);
    }

    private static long[] counts(long ect0, long ect1, long ce) {
        return new long[] {ect0, ect1, ce};
    }

    private long window() {
        return detector.getCongestionControl().getCongestionWindow();
    }

    @Test
    public void nothingIsMarkedBeforeTheHandshakeIsConfirmed() {
        detector.setHandshakeConfirmed(false);
        assertFalse(send());
        detector.setHandshakeConfirmed(true);
        assertTrue(send());
    }

    @Test
    public void nothingIsMarkedWhereThePathCannot() {
        detector.setEcnAvailable(false);
        assertFalse(send());
    }

    @Test
    public void testingStopsAfterTenPacketsUntilTheyAreAnswered() {
        for (int i = 0; i < 10; i++) {
            assertTrue("packet " + i, send());
        }
        assertFalse(send());
        ack(0, 10, counts(10, 0, 0));
        assertTrue("validated", send());
    }

    @Test
    public void matchingCountsKeepMarkingOn() {
        send(3);
        ack(0, 2, counts(3, 0, 0));
        send(20);
        ack(3, 22, counts(23, 0, 0));
        assertTrue(send());
    }

    @Test
    public void anAcknowledgementWithoutCountsStopsMarking() {
        send(2);
        ack(0, 1, null);
        assertFalse(send());
    }

    @Test
    public void countsShortOfWhatWasAcknowledgedStopMarking() {
        send(3);
        ack(0, 2, counts(2, 0, 0));
        assertFalse(send());
    }

    @Test
    public void aCodepointThatWasNeverSentStopsMarking() {
        send(2);
        ack(0, 1, counts(2, 1, 0));
        assertFalse(send());
    }

    @Test
    public void countsAboveWhatWasSentStopMarking() {
        send(2);
        ack(0, 1, counts(3, 0, 0));
        assertFalse(send());
    }

    @Test
    public void countsThatGoBackStopMarking() {
        send(3);
        ack(0, 2, counts(3, 0, 0));
        send(3);
        ack(3, 5, counts(2, 0, 4));
        assertFalse(send());
    }

    @Test
    public void losingEveryTestingPacketStopsMarking() {
        detector.setEcnAvailable(false);
        send(1);
        ack(0, 0, null);
        detector.setEcnAvailable(true);
        send(10);
        // only later, unmarked packets arrive: all ten are declared lost
        send(5);
        ack(11, 15, null);
        assertFalse(send());
        detector.resetForNewPath(nextPacket);
        assertTrue("another path is tried afresh", send());
    }

    @Test
    public void aCongestionMarkShrinksTheWindow() {
        send(5);
        ack(0, 0, counts(1, 0, 0));
        long before = window();
        ack(1, 4, counts(4, 0, 1));
        assertTrue(window() + " < " + before, window() < before);
        assertTrue("marking goes on", send());
    }

    // RFC 9000 section 13.4.2.1: counts are only read from an
    // acknowledgement that advances the largest acknowledged.
    @Test
    public void aReorderedAcknowledgementIsNotChecked() {
        send(4);
        ack(3, 3, counts(4, 0, 0));
        long before = window();
        ack(0, 2, counts(1, 0, 0));
        assertEquals(before <= window(), true);
        assertTrue(send());
    }

    // The counts are the peer's totals for the connection, not the path.
    @Test
    public void countsCarryOverToANewPath() {
        send(3);
        ack(0, 2, counts(3, 0, 0));
        detector.resetForNewPath(nextPacket);
        send(3);
        ack(3, 5, counts(6, 0, 0));
        assertTrue(send());
    }
}
