/*
 * DeliveryRateSampler.java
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
 * Delivery rate estimation (draft-cheng-iccrg-delivery-rate-estimation):
 * each packet sent carries what had been delivered by then, and its
 * acknowledgement gives the data delivered since over the time that took,
 * taken as the longer of the time it took to send and to acknowledge.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
final class DeliveryRateSampler {

    private long delivered;
    private long deliveredTimeMicros;
    private long firstSentTimeMicros;
    // delivered will have to pass this for samples to count as full rate
    // again, or 0 if the sender has not run short
    private long appLimitedUntil;
    private long lost;

    // the sample being put together from one acknowledgement
    private RateSample sample;
    private SentPacket newest;
    private long sendElapsedMicros;
    private long ackElapsedMicros;

    void onSent(SentPacket packet, long bytesInFlight, long nowMicros) {
        if (bytesInFlight == 0) {
            // sending starts again after a pause, which is no part of any rate
            firstSentTimeMicros = nowMicros;
            deliveredTimeMicros = nowMicros;
        }
        packet.delivered = delivered;
        packet.deliveredTimeMicros = deliveredTimeMicros;
        packet.firstSentTimeMicros = firstSentTimeMicros;
        packet.lost = lost;
        packet.appLimited = appLimitedUntil != 0;
        packet.txInFlight = bytesInFlight + packet.getSentBytes();
    }

    void onAppLimited(long bytesInFlight) {
        appLimitedUntil = Math.max(delivered + bytesInFlight, 1);
    }

    void onDelivered(SentPacket packet, long nowMicros) {
        if (sample == null) {
            sample = new RateSample();
        }
        delivered += packet.getSentBytes();
        deliveredTimeMicros = nowMicros;
        sample.newlyAckedBytes += packet.getSentBytes();
        // the most recently sent says the most, whatever order they are
        // acknowledged in
        if (newest == null || packet.delivered > newest.delivered || (packet.delivered == newest.delivered
                && packet.getTimeSentMicros() >= newest.getTimeSentMicros())) {
            newest = packet;
            sendElapsedMicros = packet.getTimeSentMicros() - packet.firstSentTimeMicros;
            ackElapsedMicros = nowMicros - packet.deliveredTimeMicros;
        }
    }

    // Returns the bytes lost since the packet was sent, itself included.
    long onLost(SentPacket packet) {
        lost += packet.getSentBytes();
        return lost - packet.lost;
    }

    boolean isAppLimited() {
        return appLimitedUntil != 0;
    }

    // Returns the sample of the acknowledgement just processed, or null if
    // it covered nothing in flight.
    RateSample takeSample(long newlyLostBytes, long minRttMicros, long nowMicros) {
        if (sample == null) {
            return null;
        }
        if (appLimitedUntil != 0 && delivered > appLimitedUntil) {
            appLimitedUntil = 0;
        }
        RateSample result = sample;
        result.nowMicros = nowMicros;
        result.newlyLostBytes = newlyLostBytes;
        result.totalDelivered = delivered;
        result.priorDelivered = newest.delivered;
        result.delivered = delivered - newest.delivered;
        result.appLimited = newest.appLimited;
        result.rttMicros = nowMicros - newest.getTimeSentMicros();
        result.txInFlight = newest.txInFlight;
        result.lost = lost - newest.lost;
        result.intervalMicros = Math.max(sendElapsedMicros, ackElapsedMicros);
        // less than a round trip is acknowledgements bunched up, not a rate
        if (result.intervalMicros > 0 && result.intervalMicros >= minRttMicros) {
            result.deliveryRate = (double) result.delivered / result.intervalMicros;
        }
        firstSentTimeMicros = newest.getTimeSentMicros();
        sample = null;
        newest = null;
        return result;
    }

    // A new path: what was in flight on the old one no longer counts.
    void reset() {
        appLimitedUntil = 0;
    }
}
