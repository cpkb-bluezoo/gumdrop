/*
 * LossDetector.java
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
import java.util.EnumMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.concurrent.ThreadLocalRandom;

import org.bluezoo.gumdrop.quic.tls.EncryptionLevel;

/**
 * Per-connection loss detection (RFC 9002 section 6, Appendix A),
 * driving one {@link RttEstimator} and one {@link CongestionController}.
 *
 * <p>Tracks sent packets per packet number space, using
 * {@link EncryptionLevel} directly as the space discriminator -- its
 * three values ({@code INITIAL}/{@code HANDSHAKE}/{@code ONE_RTT}) are
 * exactly RFC 9002's three packet number spaces (Initial/Handshake/
 * ApplicationData), so no separate enumeration is needed.
 *
 * <p>Like every class in this package, time is supplied explicitly by
 * the caller as microseconds rather than read from a system clock, and
 * PTO/loss timeouts are returned as plain deadlines -- this class never
 * schedules a real timer itself. Not yet wired to a live connection:
 * anti-amplification (RFC 9002 Appendix A.6) and persistent congestion
 * (section 7.6) are not implemented; see the package documentation.
 *
 * <p>Not thread-safe: one instance per connection.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see <a href="https://www.rfc-editor.org/rfc/rfc9002#appendix-A">RFC 9002 Appendix A</a>
 */
public final class LossDetector {

    /** RFC 9002 section 6.1.1: reordering tolerance in packets before packet-threshold loss. */
    public static final int K_PACKET_THRESHOLD = 3;

    /** RFC 9002 section 6.1.2: reordering tolerance in time, as an RTT multiplier. */
    public static final double K_TIME_THRESHOLD = 9.0 / 8.0;

    /** RFC 9002 Appendix A.2: timer granularity. */
    public static final long K_GRANULARITY = 1000;

    /** RFC 9002 section 7.6.1: multiplier on the RTT-based term to get the persistent congestion duration. */
    public static final int K_PERSISTENT_CONGESTION_THRESHOLD = 3;

    /** Sentinel for {@link #setAckElicitingThreshold}: the rule is off. */
    private static final long NO_THRESHOLD = -1;

    /** Sentinel meaning "no packet number space loss/PTO timeout is currently needed". */
    public static final long NO_TIMEOUT = -1;

    /** The result of {@link #onAckReceived}. */
    public static final class AckResult {

        private final List<SentPacket> newlyAcked;
        private final List<SentPacket> newlyLost;

        AckResult(List<SentPacket> newlyAcked, List<SentPacket> newlyLost) {
            this.newlyAcked = newlyAcked;
            this.newlyLost = newlyLost;
        }

        /**
         * Returns the packets newly acknowledged by this ACK frame.
         *
         * @return the newly acknowledged packets, possibly empty
         */
        public List<SentPacket> getNewlyAcked() {
            return newlyAcked;
        }

        /**
         * Returns the packets newly declared lost while processing this ACK frame.
         *
         * @return the newly lost packets, possibly empty
         */
        public List<SentPacket> getNewlyLost() {
            return newlyLost;
        }
    }

    /** The result of {@link #onLossDetectionTimeout}. */
    public static final class TimeoutResult {

        private final List<SentPacket> newlyLost;
        private final EncryptionLevel lossSpace;
        private final EncryptionLevel probeSpace;

        TimeoutResult(List<SentPacket> newlyLost, EncryptionLevel lossSpace, EncryptionLevel probeSpace) {
            this.newlyLost = newlyLost;
            this.lossSpace = lossSpace;
            this.probeSpace = probeSpace;
        }

        /**
         * Returns the packets declared lost by time-threshold loss
         * detection, if that is why the timer fired.
         *
         * @return the newly lost packets, empty if this was a PTO instead
         */
        public List<SentPacket> getNewlyLost() {
            return newlyLost;
        }

        /**
         * Returns the packet number space {@link #getNewlyLost} belongs
         * to, if the timer fired because of time-threshold loss detection.
         *
         * @return the space the loss was detected in, or {@code null} if
         *         this was a Probe Timeout instead
         */
        public EncryptionLevel getLossSpace() {
            return lossSpace;
        }

        /**
         * Returns the packet number space a probe should be sent in, if
         * the timer fired because of a Probe Timeout.
         *
         * @return the space to probe in, or {@code null} if this was
         *         time-threshold loss detection instead
         */
        public EncryptionLevel getProbeSpace() {
            return probeSpace;
        }
    }

    // Keyed (not just ordered) by packet number, rather than a plain
    // send-order list: onAckReceived resolves each ACK range via a
    // single subMap lookup instead of scanning every outstanding packet
    // against every range, and loss detection bounds its scan to
    // headMap(largestAcked) instead of visiting every outstanding packet
    // regardless of whether it could possibly be lost yet.
    private final Map<EncryptionLevel, NavigableMap<Long, SentPacket>> sentPackets = new EnumMap<EncryptionLevel, NavigableMap<Long, SentPacket>>(
            EncryptionLevel.class);
    // Incrementally maintained rather than recomputed by scanning
    // sentPackets, since hasAckElicitingInFlight is called from the loss
    // detection timeout path on essentially every flush().
    private final Map<EncryptionLevel, Integer> ackElicitingInFlightCount = new EnumMap<EncryptionLevel, Integer>(
            EncryptionLevel.class);
    private final Map<EncryptionLevel, Long> largestAckedPacket = new EnumMap<EncryptionLevel, Long>(
            EncryptionLevel.class);
    private final Map<EncryptionLevel, Long> timeOfLastAckEliciting = new EnumMap<EncryptionLevel, Long>(
            EncryptionLevel.class);
    private final Map<EncryptionLevel, Long> lossTime = new EnumMap<EncryptionLevel, Long>(EncryptionLevel.class);

    private final RttEstimator rttEstimator = new RttEstimator();
    private final CongestionControl congestionController;
    private final DeliveryRateSampler sampler = new DeliveryRateSampler();
    private final Pacer pacer;
    private final EcnValidator ecn = new EcnValidator();
    private boolean ecnMarkPending;
    private boolean recordingProbe;
    private boolean appLimited;
    // 1-RTT packets below this number went by a path since left: their
    // fate says nothing about this one (RFC 9000 section 9.4).
    private long pathFirstPacketNumber;

    private int ptoCount;
    private boolean handshakeConfirmed;
    private long ackElicitingThreshold = NO_THRESHOLD;

    /**
     * 0 until the first RTT sample is taken (RFC 9002 section 7.6.2 --
     * persistent congestion only considers packets sent after this
     * point, since {@code first_rtt_sample} is itself the earliest
     * moment the RTT-based persistent-congestion duration in section
     * 7.6.1 is even meaningful). Cleared only for a new path.
     */
    private long firstRttSampleTime;

    /**
     * Creates a NewReno loss detector.
     *
     * @param maxDatagramSize the sender's current maximum UDP payload
     *                        size, passed through to a new {@link CongestionController}
     */
    public LossDetector(int maxDatagramSize) {
        this(maxDatagramSize, CongestionAlgorithm.NEW_RENO);
    }

    /**
     * Creates a loss detector.
     *
     * @param maxDatagramSize the sender's current maximum UDP payload
     *                        size, passed through to a new {@link CongestionController}
     * @param algorithm the congestion control algorithm to run
     */
    public LossDetector(int maxDatagramSize, CongestionAlgorithm algorithm) {
        this(maxDatagramSize, algorithm == CongestionAlgorithm.BBR
                ? new BbrCongestionControl(maxDatagramSize, ThreadLocalRandom.current().nextLong())
                : new CongestionController(maxDatagramSize, algorithm));
    }

    LossDetector(int maxDatagramSize, CongestionControl control) {
        this.congestionController = control;
        // RFC 9002 section 7.7: limit bursts to the initial congestion window.
        this.pacer = new Pacer(congestionController.getCongestionWindow(), maxDatagramSize);
        for (EncryptionLevel level : EncryptionLevel.values()) {
            sentPackets.put(level, new TreeMap<Long, SentPacket>());
            ackElicitingInFlightCount.put(level, 0);
            largestAckedPacket.put(level, -1L);
            timeOfLastAckEliciting.put(level, 0L);
            lossTime.put(level, 0L);
        }
    }

    /**
     * Returns the RTT estimator this detector maintains.
     *
     * @return the RTT estimator
     */
    public RttEstimator getRttEstimator() {
        return rttEstimator;
    }

    /**
     * Returns the congestion control this detector drives.
     *
     * @return the congestion control
     */
    public CongestionControl getCongestionControl() {
        return congestionController;
    }

    /**
     * Returns the NewReno or CUBIC controller this detector drives.
     *
     * @return the controller, or null if another algorithm is in use
     */
    public CongestionController getCongestionController() {
        return congestionController instanceof CongestionController
                ? (CongestionController) congestionController : null;
    }

    /**
     * Sets the Ack-Eliciting Threshold the peer is known to be applying
     * (draft-ietf-quic-ack-frequency section 6.5). While more ack-eliciting
     * application data packets than this are in flight, the peer cannot be
     * holding an ACK back for its max_ack_delay, so the Probe Timeout
     * leaves that term out.
     *
     * @param threshold the threshold, or a negative number for none
     */
    public void setAckElicitingThreshold(long threshold) {
        this.ackElicitingThreshold = threshold < 0 ? NO_THRESHOLD : threshold;
    }

    /**
     * Starts again for a new network path (RFC 9000 section 9.4): the
     * RTT estimate, congestion window and pacer return to their initial
     * state, and 1-RTT packets sent before the move no longer count in
     * flight, nor will their acknowledgement or loss be measured.
     *
     * @param firstPacketNumber the first 1-RTT packet number sent on the new path
     */
    public void resetForNewPath(long firstPacketNumber) {
        for (SentPacket packet : sentPackets.get(EncryptionLevel.ONE_RTT).values()) {
            if (packet.isInFlight() && packet.getPacketNumber() < firstPacketNumber
                    && onCurrentPath(EncryptionLevel.ONE_RTT, packet)) {
                congestionController.removeFromBytesInFlight(packet.getSentBytes());
            }
        }
        pathFirstPacketNumber = firstPacketNumber;
        rttEstimator.reset();
        congestionController.reset();
        sampler.reset();
        pacer.reset();
        firstRttSampleTime = 0;
        ptoCount = 0;
        ecn.reset();
    }

    private boolean onCurrentPath(EncryptionLevel level, SentPacket packet) {
        return level != EncryptionLevel.ONE_RTT || packet.getPacketNumber() >= pathFirstPacketNumber;
    }

    /**
     * Records that the handshake is confirmed (RFC 9001 section 4.1.2),
     * affecting ACK delay clamping ({@link RttEstimator#onRttSample})
     * and PTO computation's treatment of the ApplicationData space.
     *
     * @param handshakeConfirmed the new state
     */
    public void setHandshakeConfirmed(boolean handshakeConfirmed) {
        this.handshakeConfirmed = handshakeConfirmed;
    }

    /**
     * Records that a packet was sent (RFC 9002 Appendix A.5's {@code OnPacketSent}).
     *
     * @param level the packet number space
     * @param packetNumber the packet number
     * @param nowMicros the current time
     * @param ackEliciting true if an acknowledgment is expected
     * @param inFlight true if this packet counts toward bytes in flight
     * @param sentBytes the number of bytes sent
     */
    public void onPacketSent(EncryptionLevel level, long packetNumber, long nowMicros,
            boolean ackEliciting, boolean inFlight, int sentBytes) {
        SentPacket packet = new SentPacket(packetNumber, nowMicros, ackEliciting, inFlight, sentBytes);
        sentPackets.get(level).put(packetNumber, packet);
        if (level == EncryptionLevel.ONE_RTT && handshakeConfirmed && !recordingProbe && ecn.markNext()) {
            packet.ecnMarked = true;
            ecnMarkPending = true;
        }
        if (ackEliciting && inFlight) {
            ackElicitingInFlightCount.put(level, ackElicitingInFlightCount.get(level) + 1);
        }
        if (inFlight) {
            if (ackEliciting) {
                timeOfLastAckEliciting.put(level, nowMicros);
            }
            long bytesInFlight = congestionController.getBytesInFlight();
            if (bytesInFlight == 0 && sampler.isAppLimited()) {
                congestionController.onRestartFromIdle(nowMicros);
            }
            if (congestionController.marksSamplesApplicationLimited()) {
                sampler.onAppLimited(bytesInFlight);
            }
            sampler.onSent(packet, bytesInFlight, nowMicros);
            congestionController.onPacketSent(sentBytes);
            pacer.setSendQuantum(congestionController.getSendQuantum());
            pacer.onPacketSent(sentBytes, nowMicros, pacingRate(), bytesInFlight == 0);
        }
    }

    /**
     * Sets whether packets can be marked ECT(0): whether the path they go
     * by can set the codepoint, and it has not been turned off.
     *
     * @param available true if they can
     */
    public void setEcnAvailable(boolean available) {
        ecn.setAvailable(available);
    }

    /**
     * Returns whether a packet recorded since the last call is to be
     * marked ECT(0). Only 1-RTT packets sent once the handshake is confirmed
     * are.
     *
     * @return true if the datagram carrying it is to be marked
     */
    public boolean takeEcnMark() {
        boolean mark = ecnMarkPending;
        ecnMarkPending = false;
        return mark;
    }

    /**
     * Records that a path MTU probe was sent. It is tracked as any other
     * 1-RTT packet, except that losing it is not taken as a sign of
     * congestion (RFC 9000 section 14.4).
     *
     * @param packetNumber the packet number
     * @param nowMicros the current time
     * @param sentBytes the number of bytes sent
     */
    public void onMtuProbeSent(long packetNumber, long nowMicros, int sentBytes) {
        // a probe has already gone, unmarked
        recordingProbe = true;
        onPacketSent(EncryptionLevel.ONE_RTT, packetNumber, nowMicros, true, true, sentBytes);
        recordingProbe = false;
        sentPackets.get(EncryptionLevel.ONE_RTT).get(Long.valueOf(packetNumber)).mtuProbe = true;
    }

    /**
     * Changes the datagram size the congestion controller and pacer work
     * in, as path MTU discovery finds it.
     *
     * @param maxDatagramSize the largest UDP payload now sent
     */
    public void setMaxDatagramSize(int maxDatagramSize) {
        congestionController.setMaxDatagramSize(maxDatagramSize);
        pacer.setDatagramBytes(maxDatagramSize);
    }

    /**
     * Returns when the oldest ack-eliciting packet still in flight in a
     * packet number space was sent: how long the peer has had something
     * to acknowledge.
     *
     * @param level the packet number space
     * @return the send time in microseconds, or -1 if nothing ack-eliciting is in flight
     */
    public long getOldestAckElicitingInFlightTime(EncryptionLevel level) {
        for (SentPacket packet : sentPackets.get(level).values()) {
            if (packet.isAckEliciting() && packet.isInFlight()) {
                return packet.getTimeSentMicros();
            }
        }
        return -1;
    }

    /**
     * Returns the packet numbers of the ack-eliciting packets still in
     * flight in a packet number space, oldest first: the candidates for
     * the data a Probe Timeout probe repeats (RFC 9002 section 6.2.4).
     *
     * @param level the packet number space
     * @return the packet numbers, ascending; empty if nothing is in flight
     */
    public List<Long> getAckElicitingInFlight(EncryptionLevel level) {
        List<Long> result = new ArrayList<Long>();
        for (SentPacket packet : sentPackets.get(level).values()) {
            if (packet.isAckEliciting() && packet.isInFlight()) {
                result.add(Long.valueOf(packet.getPacketNumber()));
            }
        }
        return result;
    }

    /**
     * Returns how long to wait before {@code bytes} of congestion-controlled
     * data may be sent, so that sending is spread over the round trip rather
     * than done in one burst (RFC 9002 section 7.7). Callers apply this only
     * to data they are free to delay; ACKs, probes and connection close are
     * not paced. Nothing is paced until the first RTT sample, since before
     * that the rate would rest on the guessed initial RTT.
     *
     * @param bytes the size of the next send
     * @param nowMicros the current time
     * @return 0 if it may be sent now, otherwise the wait in microseconds
     */
    public long getPacingDelayMicros(int bytes, long nowMicros) {
        pacer.setSendQuantum(congestionController.getSendQuantum());
        return pacer.delayMicros(bytes, nowMicros, pacingRate(), congestionController.getBytesInFlight() == 0);
    }

    /**
     * Records whether the sender is currently limited by its application
     * (or the peer's flow control) rather than by the congestion window,
     * in which case acknowledgements do not grow the window (RFC 9002
     * section 7.8). Starts false: a sender is assumed window-limited
     * until its owner says otherwise.
     *
     * @param appLimited true if the sender ran out of data to send before
     *                   it ran out of congestion window
     */
    public void setAppLimited(boolean appLimited) {
        this.appLimited = appLimited;
        if (appLimited) {
            sampler.onAppLimited(congestionController.getBytesInFlight());
        }
    }

    /**
     * Returns the current pacing rate, for diagnostics.
     *
     * @return bits per second, or 0 while sending is not paced (no RTT sample yet)
     */
    public long getPacingRateBitsPerSecond() {
        double rate = pacingRate();
        if (rate == Double.POSITIVE_INFINITY) {
            return 0;
        }
        return (long) (rate * 8_000_000.0);
    }

    private double pacingRate() {
        return congestionController.getPacingRate(rttEstimator.hasRttSample() ? rttEstimator.getSmoothedRtt() : 0);
    }

    /**
     * Processes a received ACK frame (RFC 9002 Appendix A.7's {@code OnAckReceived}).
     *
     * @param level the packet number space the ACK frame arrived in
     * @param largestAcked the ACK frame's Largest Acknowledged field
     * @param ackDelayMicros the ACK frame's ACK Delay field, converted to microseconds
     * @param ackRanges every acknowledged packet number range in the
     *                  frame, as {@code {low, high}} pairs -- see
     *                  {@code QuicFrameHandler#ackFrameReceived}
     * @param maxAckDelayMicros the peer's {@code max_ack_delay} transport parameter
     * @param nowMicros the current time
     * @param peerAddressValidated true once {@code PeerCompletedAddressValidation()}
     *                             (RFC 9002 Appendix A.8) holds, resetting the PTO count
     * @return the newly acknowledged and newly lost packets
     */
    public AckResult onAckReceived(EncryptionLevel level, long largestAcked, long ackDelayMicros,
            long[][] ackRanges, long maxAckDelayMicros, long nowMicros, boolean peerAddressValidated) {
        return onAckReceived(level, largestAcked, ackDelayMicros, ackRanges, maxAckDelayMicros, nowMicros,
                peerAddressValidated, null);
    }

    /**
     * Processes an ACK frame, with the ECN counts it carried.
     *
     * @param level the packet number space
     * @param largestAcked the largest packet number acknowledged
     * @param ackDelayMicros the ACK delay
     * @param ackRanges the acknowledged ranges
     * @param maxAckDelayMicros the peer's {@code max_ack_delay}
     * @param nowMicros the current time
     * @param peerAddressValidated as for the method without counts
     * @param ecnCounts the ECT(0), ECT(1) and ECN-CE counts, or null if the
     *                  frame had none
     * @return the newly acknowledged and newly lost packets
     */
    public AckResult onAckReceived(EncryptionLevel level, long largestAcked, long ackDelayMicros,
            long[][] ackRanges, long maxAckDelayMicros, long nowMicros, boolean peerAddressValidated,
            long[] ecnCounts) {
        long currentLargest = largestAckedPacket.get(level);
        largestAckedPacket.put(level, currentLargest < 0 ? largestAcked : Math.max(currentLargest, largestAcked));

        List<SentPacket> newlyAcked = detectAndRemoveAckedPackets(level, ackRanges);
        if (newlyAcked.isEmpty()) {
            return new AckResult(newlyAcked, new ArrayList<SentPacket>());
        }

        SentPacket largestNewlyAcked = newlyAcked.get(newlyAcked.size() - 1);
        if (largestNewlyAcked.getPacketNumber() == largestAcked && includesAckEliciting(newlyAcked)
                && onCurrentPath(level, largestNewlyAcked)) {
            rttEstimator.onRttSample(nowMicros - largestNewlyAcked.getTimeSentMicros(), ackDelayMicros,
                    maxAckDelayMicros, handshakeConfirmed);
            congestionController.onRttSample(rttEstimator.getLatestRtt());
            if (firstRttSampleTime == 0) {
                firstRttSampleTime = nowMicros;
            }
        }

        List<SentPacket> newlyLost = detectAndRemoveLostPackets(level, nowMicros);
        onPacketsLost(level, newlyLost, maxAckDelayMicros, nowMicros);

        // RFC 9000 section 13.4.2.1: a reordered ACK's counts are stale
        if (level == EncryptionLevel.ONE_RTT && largestAcked > currentLargest) {
            int marked = 0;
            for (SentPacket acked : newlyAcked) {
                if (acked.ecnMarked) {
                    marked++;
                }
            }
            if (ecn.onAcknowledgement(marked, ecnCounts) && onCurrentPath(level, largestNewlyAcked)) {
                congestionController.onEcnCongestion(largestNewlyAcked.getTimeSentMicros(), nowMicros);
            }
        }

        for (SentPacket acked : newlyAcked) {
            if (acked.isInFlight() && onCurrentPath(level, acked)) {
                sampler.onDelivered(acked, nowMicros);
                congestionController.onPacketAcked(acked.getTimeSentMicros(), acked.getSentBytes(), appLimited,
                        nowMicros, rttEstimator.getSmoothedRtt());
            }
        }
        long lostBytes = 0;
        for (SentPacket lost : newlyLost) {
            if (lost.isInFlight() && onCurrentPath(level, lost) && !lost.mtuProbe) {
                lostBytes += lost.getSentBytes();
            }
        }
        RateSample sample = sampler.takeSample(lostBytes, rttEstimator.getMinRtt(), nowMicros);
        if (sample != null) {
            congestionController.onRateSample(sample);
        }

        if (peerAddressValidated) {
            ptoCount = 0;
        }
        return new AckResult(newlyAcked, newlyLost);
    }

    // RFC 9002 Appendix A.7's DetectAndRemoveAckedPackets: every sent
    // packet whose number falls in any of ackRanges is newly acked.
    // sentPackets is keyed by packet number, so each range is resolved
    // via a single subMap lookup instead of scanning every outstanding
    // packet against every range. ackRanges arrive in descending
    // packet-number order (RFC 9000 section 19.3.1 encodes them starting
    // from the largest range down), so matches are collected into a
    // separate sorted map to still return ascending packet-number order,
    // which callers depend on (the RTT sample below takes the last
    // element as the largest newly-acked packet, and
    // isInPersistentCongestion's consecutive-run detection on the lost
    // side assumes ascending order too).
    private List<SentPacket> detectAndRemoveAckedPackets(EncryptionLevel level, long[][] ackRanges) {
        NavigableMap<Long, SentPacket> packets = sentPackets.get(level);
        TreeMap<Long, SentPacket> newlyAcked = new TreeMap<Long, SentPacket>();
        for (long[] range : ackRanges) {
            if (range[0] > range[1]) {
                continue;
            }
            newlyAcked.putAll(packets.subMap(range[0], true, range[1], true));
        }
        for (SentPacket packet : newlyAcked.values()) {
            packets.remove(packet.getPacketNumber());
            if (packet.isAckEliciting() && packet.isInFlight()) {
                ackElicitingInFlightCount.put(level, ackElicitingInFlightCount.get(level) - 1);
            }
        }
        return new ArrayList<SentPacket>(newlyAcked.values());
    }

    private static boolean includesAckEliciting(List<SentPacket> packets) {
        for (SentPacket packet : packets) {
            if (packet.isAckEliciting()) {
                return true;
            }
        }
        return false;
    }

    // RFC 9002 Appendix A.10's DetectAndRemoveLostPackets. Only packets
    // at or below largestAcked can be lost, so headMap bounds the scan
    // to exactly those, rather than visiting every outstanding packet
    // (including ones sent after largestAcked) only to skip most of them.
    private List<SentPacket> detectAndRemoveLostPackets(EncryptionLevel level, long nowMicros) {
        long largestAcked = largestAckedPacket.get(level);
        lossTime.put(level, 0L);
        List<SentPacket> lost = new ArrayList<SentPacket>();

        long lossDelay = (long) (K_TIME_THRESHOLD * Math.max(rttEstimator.getLatestRtt(), rttEstimator.getSmoothedRtt()));
        lossDelay = Math.max(lossDelay, K_GRANULARITY);
        long lostSendTime = nowMicros - lossDelay;

        NavigableMap<Long, SentPacket> candidates = sentPackets.get(level).headMap(largestAcked, true);
        Iterator<Map.Entry<Long, SentPacket>> it = candidates.entrySet().iterator();
        while (it.hasNext()) {
            SentPacket packet = it.next().getValue();
            if (packet.getTimeSentMicros() <= lostSendTime || largestAcked >= packet.getPacketNumber() + K_PACKET_THRESHOLD) {
                it.remove();
                if (packet.isAckEliciting() && packet.isInFlight()) {
                    ackElicitingInFlightCount.put(level, ackElicitingInFlightCount.get(level) - 1);
                }
                lost.add(packet);
            } else {
                long candidateLossTime = packet.getTimeSentMicros() + lossDelay;
                long currentLossTime = lossTime.get(level);
                lossTime.put(level, currentLossTime == 0 ? candidateLossTime : Math.min(currentLossTime, candidateLossTime));
            }
        }
        return lost;
    }

    // RFC 9002 Appendix B.8's OnPacketsLost: notifies the congestion
    // controller of the loss (shared by both callers of
    // detectAndRemoveLostPackets -- onAckReceived and
    // onLossDetectionTimeout -- so a timer-driven time-threshold loss
    // shrinks the congestion window exactly like an ACK-driven one does,
    // which onLossDetectionTimeout previously skipped entirely), then
    // checks whether that loss also constitutes persistent congestion.
    private void onPacketsLost(EncryptionLevel level, List<SentPacket> lost, long maxAckDelayMicros,
            long nowMicros) {
        if (lost.isEmpty()) {
            return;
        }
        long sentTimeOfLastLoss = 0;
        for (SentPacket packet : lost) {
            if (packet.isInFlight() && onCurrentPath(level, packet)) {
                // a lost packet is no longer in flight: left counted, each
                // loss would take its bytes out of the window for good
                congestionController.removeFromBytesInFlight(packet.getSentBytes());
                if (!packet.mtuProbe) {
                    if (packet.ecnMarked) {
                        ecn.onMarkedPacketLost();
                    }
                    long lostSinceSent = sampler.onLost(packet);
                    congestionController.onPacketLost(packet.getSentBytes(), packet.txInFlight, lostSinceSent,
                            packet.appLimited, nowMicros);
                    sentTimeOfLastLoss = Math.max(sentTimeOfLastLoss, packet.getTimeSentMicros());
                }
            }
        }
        if (sentTimeOfLastLoss != 0) {
            congestionController.onCongestionEvent(sentTimeOfLastLoss, nowMicros);
        }

        if (firstRttSampleTime == 0) {
            return;
        }
        if (isInPersistentCongestion(lost, maxAckDelayMicros)) {
            congestionController.onPersistentCongestion();
        }
    }

    // RFC 9002 section 7.6.2: persistent congestion requires two
    // ack-eliciting packets, both sent after the first RTT sample, that
    // are declared lost with the duration between their send times
    // exceeding section 7.6.1's threshold and nothing sent between them
    // ever acknowledged.
    //
    // The "nothing acknowledged between them" check is approximated
    // here, conservatively, as a maximal run of *consecutive* packet
    // numbers within `lost` that are all lost together: since
    // sentPackets only ever holds still-outstanding packets (an
    // acknowledged one is removed the moment detectAndRemoveAckedPackets
    // sees it, well before loss detection runs), a gap in packet-number
    // continuity within a batch of otherwise-lost packets can only be
    // explained by an acknowledgment having removed the missing packet
    // number at some point -- a still-pending, not-yet-lost packet would
    // still be present and wouldn't create a gap. This is strictly more
    // conservative than the RFC's literal text (which only requires the
    // two *boundary* packets to be lost, not everything between them),
    // so this can only under-detect persistent congestion relative to a
    // fully cross-packet-number-space-aware implementation, never
    // over-detect -- an accepted simplification given persistent
    // congestion is itself an additional-safety-margin mechanism on top
    // of ordinary loss-based congestion response, not the primary signal.
    private boolean isInPersistentCongestion(List<SentPacket> lost, long maxAckDelayMicros) {
        long durationThreshold = (rttEstimator.getSmoothedRtt()
                + Math.max(4 * rttEstimator.getRttVar(), K_GRANULARITY) + maxAckDelayMicros)
                * K_PERSISTENT_CONGESTION_THRESHOLD;

        SentPacket runFirstAckEliciting = null;
        SentPacket previous = null;
        for (SentPacket packet : lost) {
            if (packet.getTimeSentMicros() <= firstRttSampleTime) {
                runFirstAckEliciting = null;
                previous = null;
                continue;
            }
            boolean continuesRun = previous != null && packet.getPacketNumber() == previous.getPacketNumber() + 1;
            if (!continuesRun) {
                runFirstAckEliciting = null;
            }
            if (packet.isAckEliciting() && !packet.mtuProbe) {
                if (runFirstAckEliciting == null) {
                    runFirstAckEliciting = packet;
                } else if (packet.getTimeSentMicros() - runFirstAckEliciting.getTimeSentMicros() >= durationThreshold) {
                    return true;
                }
            }
            previous = packet;
        }
        return false;
    }

    /**
     * Computes when the loss detection timer should next fire (RFC 9002
     * Appendix A.8's {@code SetLossDetectionTimer}), for the caller to
     * arm via a real timer.
     *
     * @param serverAtAntiAmplificationLimit true if this endpoint is a
     *                                       server still limited by the
     *                                       RFC 9000 section 8.1
     *                                       anti-amplification limit
     *                                       (not otherwise tracked here)
     * @param peerAddressValidated true once {@code PeerCompletedAddressValidation()} holds
     * @param hasHandshakeKeys true once Handshake-level packet
     *                         protection keys have been derived --
     *                         determines which space an anti-deadlock
     *                         probe targets when nothing is in flight
     *                         and the peer's address is not yet validated
     * @param maxAckDelayMicros the peer's {@code max_ack_delay} transport parameter
     * @param nowMicros the current time
     * @return the absolute deadline, or {@link #NO_TIMEOUT} if no timer is needed
     */
    public long getLossDetectionTimeout(boolean serverAtAntiAmplificationLimit, boolean peerAddressValidated,
            boolean hasHandshakeKeys, long maxAckDelayMicros, long nowMicros) {
        long earliestLossTime = earliestLossTime();
        if (earliestLossTime != 0) {
            return earliestLossTime;
        }
        if (serverAtAntiAmplificationLimit) {
            return NO_TIMEOUT;
        }
        if (!hasAckElicitingInFlight() && peerAddressValidated) {
            return NO_TIMEOUT;
        }
        return (Long) ptoTimeAndSpace(peerAddressValidated, hasHandshakeKeys, maxAckDelayMicros, nowMicros)[0];
    }

    private long earliestLossTime() {
        long earliest = 0;
        for (EncryptionLevel level : EncryptionLevel.values()) {
            long candidate = lossTime.get(level);
            if (candidate != 0 && (earliest == 0 || candidate < earliest)) {
                earliest = candidate;
            }
        }
        return earliest;
    }

    private EncryptionLevel earliestLossSpace() {
        long earliest = 0;
        EncryptionLevel space = EncryptionLevel.INITIAL;
        for (EncryptionLevel level : EncryptionLevel.values()) {
            long candidate = lossTime.get(level);
            if (candidate != 0 && (earliest == 0 || candidate < earliest)) {
                earliest = candidate;
                space = level;
            }
        }
        return space;
    }

    /**
     * Returns whether any ack-eliciting packet is in flight in any space.
     *
     * @return true if one is
     */
    public boolean hasAckElicitingInFlight() {
        for (EncryptionLevel level : EncryptionLevel.values()) {
            if (ackElicitingInFlightCount.get(level) > 0) {
                return true;
            }
        }
        return false;
    }

    // RFC 9002 Appendix A.8's GetPtoTimeAndSpace, returned as {timeout,
    // space} since Java has no tuple type -- the caller only ever needs
    // the pair together (getLossDetectionTimeout for the timeout,
    // onLossDetectionTimeout for the space).
    private Object[] ptoTimeAndSpace(boolean peerAddressValidated, boolean hasHandshakeKeys,
            long maxAckDelayMicros, long nowMicros) {
        long duration = (rttEstimator.getSmoothedRtt() + Math.max(4 * rttEstimator.getRttVar(), K_GRANULARITY))
                * (1L << ptoCount);

        if (!hasAckElicitingInFlight()) {
            // Anti-deadlock PTO: only reachable before peerAddressValidated.
            EncryptionLevel space = hasHandshakeKeys ? EncryptionLevel.HANDSHAKE : EncryptionLevel.INITIAL;
            return new Object[] { nowMicros + duration, space };
        }

        long ptoTimeout = Long.MAX_VALUE;
        EncryptionLevel ptoSpace = EncryptionLevel.INITIAL;
        for (EncryptionLevel level : EncryptionLevel.values()) {
            if (!hasAckElicitingInFlight(level)) {
                continue;
            }
            long levelDuration = duration;
            if (level == EncryptionLevel.ONE_RTT) {
                if (!handshakeConfirmed) {
                    return new Object[] { ptoTimeout == Long.MAX_VALUE ? NO_TIMEOUT : ptoTimeout, ptoSpace };
                }
                if (ackElicitingThreshold == NO_THRESHOLD
                        || ackElicitingInFlightCount.get(level) <= ackElicitingThreshold) {
                    levelDuration += maxAckDelayMicros * (1L << ptoCount);
                }
            }
            long candidate = timeOfLastAckEliciting.get(level) + levelDuration;
            if (candidate < ptoTimeout) {
                ptoTimeout = candidate;
                ptoSpace = level;
            }
        }
        return new Object[] { ptoTimeout == Long.MAX_VALUE ? NO_TIMEOUT : ptoTimeout, ptoSpace };
    }

    private boolean hasAckElicitingInFlight(EncryptionLevel level) {
        return ackElicitingInFlightCount.get(level) > 0;
    }

    /**
     * Handles loss detection timer expiry (RFC 9002 Appendix A.9's
     * {@code OnLossDetectionTimeout}).
     *
     * @param peerAddressValidated true once {@code PeerCompletedAddressValidation()} holds
     * @param hasHandshakeKeys true once Handshake-level packet
     *                         protection keys have been derived
     * @param maxAckDelayMicros the peer's {@code max_ack_delay} transport parameter
     * @param nowMicros the current time
     * @return either the packets lost by time-threshold detection, or
     *         (if nothing was lost) the packet number space a probe
     *         should be sent in
     */
    public TimeoutResult onLossDetectionTimeout(boolean peerAddressValidated, boolean hasHandshakeKeys,
            long maxAckDelayMicros, long nowMicros) {
        long earliestLossTime = earliestLossTime();
        if (earliestLossTime != 0) {
            EncryptionLevel space = earliestLossSpace();
            List<SentPacket> lost = detectAndRemoveLostPackets(space, nowMicros);
            onPacketsLost(space, lost, maxAckDelayMicros, nowMicros);
            return new TimeoutResult(lost, space, null);
        }

        Object[] ptoTimeAndSpace = ptoTimeAndSpace(peerAddressValidated, hasHandshakeKeys, maxAckDelayMicros, nowMicros);
        EncryptionLevel probeSpace = (EncryptionLevel) ptoTimeAndSpace[1];
        ptoCount++;
        ecn.onProbeTimeout(ptoCount);
        return new TimeoutResult(new ArrayList<SentPacket>(), null, probeSpace);
    }

    /**
     * Stops tracking one packet that is known not to have arrived and is
     * being sent again at once (the 0-RTT packets a Retry made the server
     * discard): it no longer counts against the congestion window and is
     * not waited for. It is not a loss, so no congestion event follows.
     *
     * @param level the packet number space
     * @param packetNumber the packet; a no-op if it is not tracked
     */
    public void discardPacket(EncryptionLevel level, long packetNumber) {
        SentPacket packet = sentPackets.get(level).remove(Long.valueOf(packetNumber));
        if (packet == null) {
            return;
        }
        if (packet.isInFlight() && onCurrentPath(level, packet)) {
            congestionController.removeFromBytesInFlight(packet.getSentBytes());
        }
        if (packet.isAckEliciting()) {
            ackElicitingInFlightCount.put(level, ackElicitingInFlightCount.get(level) - 1);
        }
    }

    /**
     * Discards all tracked state for a packet number space (RFC 9002
     * Appendix A.11), for when Initial or Handshake keys are dropped.
     *
     * @param level the packet number space being discarded (never
     *              {@link EncryptionLevel#ONE_RTT})
     */
    public void discardPacketNumberSpace(EncryptionLevel level) {
        for (SentPacket packet : sentPackets.get(level).values()) {
            if (packet.isInFlight()) {
                congestionController.removeFromBytesInFlight(packet.getSentBytes());
            }
        }
        sentPackets.get(level).clear();
        ackElicitingInFlightCount.put(level, 0);
        timeOfLastAckEliciting.put(level, 0L);
        lossTime.put(level, 0L);
        ptoCount = 0;
    }
}
