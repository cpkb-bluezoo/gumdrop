/*
 * RateSampleTest.java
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

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

import org.bluezoo.gumdrop.quic.tls.EncryptionLevel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * The delivery rate samples a congestion controller is given, and what the
 * pacer takes from it.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class RateSampleTest {

    // Records what it is told; sends are limited only by what the test does.
    private static final class Recorder implements CongestionControl {
        final List<RateSample> samples = new ArrayList<RateSample>();
        final List<Long> lostTxInFlight = new ArrayList<Long>();
        long inFlight;
        double pacingRate = Double.POSITIVE_INFINITY;
        long quantum = 1000;

        @Override
        public CongestionAlgorithm getAlgorithm() {
            return CongestionAlgorithm.NEW_RENO;
        }

        @Override
        public long getCongestionWindow() {
            return 12000;
        }

        @Override
        public long getBytesInFlight() {
            return inFlight;
        }

        @Override
        public long getSsthresh() {
            return Long.MAX_VALUE;
        }

        @Override
        public boolean canSend(int bytes) {
            return true;
        }

        @Override
        public double getPacingRate(long smoothedRttMicros) {
            return pacingRate;
        }

        @Override
        public long getSendQuantum() {
            return quantum;
        }

        @Override
        public void onPacketSent(int sentBytes) {
            inFlight += sentBytes;
        }

        @Override
        public void onPacketAcked(long sentTimeMicros, int sentBytes, boolean limited, long nowMicros,
                long smoothedRttMicros) {
            inFlight -= sentBytes;
        }

        @Override
        public void onRttSample(long latestRttMicros) {
        }

        @Override
        public void onRateSample(RateSample sample) {
            samples.add(sample);
        }

        @Override
        public void onPacketLost(int sentBytes, long txInFlight, long lostSinceSent, boolean appLimited,
                long nowMicros) {
            lostTxInFlight.add(Long.valueOf(txInFlight));
        }

        @Override
        public void removeFromBytesInFlight(int sentBytes) {
            inFlight -= sentBytes;
        }

        @Override
        public void onCongestionEvent(long sentTimeMicros, long nowMicros) {
        }

        @Override
        public void onPersistentCongestion() {
        }

        @Override
        public void reset() {
        }

        @Override
        public void setMaxDatagramSize(int maxDatagramSize) {
        }
    }

    private final Recorder recorder = new Recorder();
    private final LossDetector detector = new LossDetector(1000, recorder);
    private long next;

    private long send(long now) {
        long packetNumber = next++;
        detector.onPacketSent(EncryptionLevel.ONE_RTT, packetNumber, now, true, true, 1000);
        return packetNumber;
    }

    private RateSample ack(long first, long last, long now) {
        int before = recorder.samples.size();
        detector.onAckReceived(EncryptionLevel.ONE_RTT, last, 0, new long[][] {{first, last}}, 0, now, true);
        assertEquals("one sample an acknowledgement", before + 1, recorder.samples.size());
        return recorder.samples.get(before);
    }

    @Test
    public void rateOfAFlightIsWhatItDeliveredOverItsRoundTrip() {
        for (int i = 0; i < 10; i++) {
            send(0);
        }
        RateSample sample = ack(0, 9, 100000);
        assertEquals(10000, sample.getDelivered());
        assertEquals(100000, sample.getIntervalMicros());
        assertEquals(0.1, sample.getDeliveryRate(), 1e-9);
        assertEquals(10000, sample.getNewlyAckedBytes());
        assertEquals(100000, sample.getRttMicros());
        assertEquals(10000, sample.getTxInFlight());
        assertFalse(sample.isAppLimited());
    }

    @Test
    public void theLongerOfTheSendingAndAcknowledgingTimesIsUsed() {
        send(0);
        ack(0, 0, 100000);
        send(100000);
        send(300000);
        RateSample sample = ack(1, 2, 400000);
        assertEquals(1000, sample.getPriorDelivered());
        assertEquals(2000, sample.getDelivered());
        assertEquals(3000, sample.getTotalDelivered());
        assertEquals(300000, sample.getIntervalMicros());
    }

    @Test
    public void samplesTakenShortOfDataSayIt() {
        send(0);
        detector.setAppLimited(true);
        assertFalse("sent before running short", ack(0, 0, 100000).isAppLimited());
        send(100000);
        detector.setAppLimited(false);
        assertTrue(ack(1, 1, 200000).isAppLimited());
        send(200000);
        assertFalse(ack(2, 2, 300000).isAppLimited());
    }

    @Test
    public void reorderedAcknowledgementsDoNotCountTwice() {
        send(0);
        send(1000);
        send(2000);
        assertEquals(1000, ack(2, 2, 100000).getDelivered());
        RateSample sample = ack(0, 1, 101000);
        assertEquals(0, sample.getPriorDelivered());
        assertEquals(3000, sample.getDelivered());
        assertEquals(101000, sample.getIntervalMicros());
    }

    @Test
    public void lossesAreReportedWithTheAcknowledgement() {
        for (int i = 0; i < 5; i++) {
            send(0);
        }
        RateSample sample = ack(3, 4, 100000);
        assertEquals(2000, sample.getNewlyLostBytes());
        assertEquals(2000, sample.getLost());
        assertEquals(2, recorder.lostTxInFlight.size());
        assertEquals(Long.valueOf(1000), recorder.lostTxInFlight.get(0));
    }

    @Test
    public void thePacerTakesItsRateAndBurstFromTheController() {
        for (int i = 0; i < 12; i++) {
            send(0);
        }
        recorder.pacingRate = 0.01;
        recorder.quantum = 3000;
        // the initial burst is spent: wait for a whole quantum
        assertEquals(300000, detector.getPacingDelayMicros(1000, 0));
    }
}
