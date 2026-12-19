/*
 * CongestionControl.java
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
 * What {@link LossDetector} and the sender ask of a congestion control
 * algorithm. It is told of each packet sent, acknowledged and lost, and
 * gives back how much may be in flight, how fast to send and in what
 * bursts. Internal to the QUIC implementation.
 *
 * <p>Times are in microseconds, rates in bytes per microsecond. Not
 * thread-safe: one instance per connection.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public interface CongestionControl {

    /**
     * Returns the algorithm this runs.
     *
     * @return the algorithm
     */
    CongestionAlgorithm getAlgorithm();

    /**
     * Returns the factor the window is multiplied by on a congestion event,
     * for diagnostics.
     *
     * @return the factor, 1 if loss does not reduce the window by one
     */
    default double getLossReductionFactor() {
        return 1.0;
    }

    /**
     * Returns the congestion window.
     *
     * @return bytes
     */
    long getCongestionWindow();

    /**
     * Returns the bytes sent and neither acknowledged nor lost.
     *
     * @return bytes
     */
    long getBytesInFlight();

    /**
     * Returns the slow start threshold, for diagnostics.
     *
     * @return bytes, or {@link Long#MAX_VALUE} if there is none
     */
    long getSsthresh();

    /**
     * Returns whether {@code bytes} more fit in the congestion window.
     *
     * @param bytes the size of the send
     * @return true if it may be sent
     */
    boolean canSend(int bytes);

    /**
     * Returns the rate to pace at.
     *
     * @param smoothedRttMicros the smoothed round-trip time, or 0 before the
     *                          first sample
     * @return bytes per microsecond, or {@link Double#POSITIVE_INFINITY} not
     *         to pace
     */
    double getPacingRate(long smoothedRttMicros);

    /**
     * Returns how much the pacer releases at once.
     *
     * @return bytes
     */
    long getSendQuantum();

    /**
     * A packet counting towards bytes in flight was sent.
     *
     * @param sentBytes its size
     */
    void onPacketSent(int sentBytes);

    /**
     * A packet in flight was acknowledged.
     *
     * @param sentTimeMicros when it was sent
     * @param sentBytes its size
     * @param appOrFlowControlLimited whether the sender had less to send than
     *                                the window allowed
     * @param nowMicros the current time
     * @param smoothedRttMicros the smoothed round-trip time
     */
    void onPacketAcked(long sentTimeMicros, int sentBytes, boolean appOrFlowControlLimited, long nowMicros,
            long smoothedRttMicros);

    /**
     * A round-trip time was measured.
     *
     * @param latestRttMicros the sample
     */
    void onRttSample(long latestRttMicros);

    /**
     * Given once for each acknowledgement that covers data in flight, after
     * its packets and losses have been reported.
     *
     * @param sample what the acknowledgement showed; not to be kept
     */
    default void onRateSample(RateSample sample) {
    }

    /**
     * A packet in flight was declared lost.
     *
     * @param sentBytes its size
     * @param txInFlight the bytes in flight when it was sent, itself included
     * @param lostSinceSent the bytes declared lost since it was sent, itself included
     * @param appLimited whether the sender had run short when it was sent
     * @param nowMicros the current time
     */
    default void onPacketLost(int sentBytes, long txInFlight, long lostSinceSent, boolean appLimited,
            long nowMicros) {
    }

    /**
     * Sending starts again with nothing in flight, after the sender ran
     * short of data.
     *
     * @param nowMicros the current time
     */
    default void onRestartFromIdle(long nowMicros) {
    }

    /**
     * Returns whether what is sent now is held back by the algorithm itself,
     * so that rate samples taken from it may understate the path.
     *
     * @return true to mark them application limited
     */
    default boolean marksSamplesApplicationLimited() {
        return false;
    }

    /**
     * Takes bytes out of flight that are neither acknowledged nor lost.
     *
     * @param sentBytes the number of bytes
     */
    void removeFromBytesInFlight(int sentBytes);

    /**
     * Loss was detected.
     *
     * @param sentTimeMicros when the latest lost packet was sent
     * @param nowMicros the current time
     */
    void onCongestionEvent(long sentTimeMicros, long nowMicros);

    /**
     * The peer reported that the network marked a packet as having met
     * congestion (ECN-CE).
     *
     * @param sentTimeMicros when the latest packet it covers was sent
     * @param nowMicros the current time
     */
    default void onEcnCongestion(long sentTimeMicros, long nowMicros) {
        onCongestionEvent(sentTimeMicros, nowMicros);
    }

    /**
     * Persistent congestion was established (RFC 9002 section 7.6).
     */
    void onPersistentCongestion();

    /**
     * Starts again for a new network path.
     */
    void reset();

    /**
     * The largest datagram sent has changed.
     *
     * @param maxDatagramSize the new size
     */
    void setMaxDatagramSize(int maxDatagramSize);
}
