/*
 * EcnValidator.java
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
 * Decides whether 1-RTT packets are marked ECT(0), and checks the counts
 * the peer reports for them (RFC 9000 section 13.4.2 and appendix A.4).
 *
 * <p>A path is tested with its first ten marked packets. Marking then
 * pauses until an acknowledgement shows the counts to be right, and stops
 * for good on the path if one shows them wrong, if every test packet is
 * lost, or if probe timeouts mount up.
 *
 * <p>The counts are totals for the connection, so they are kept across a
 * change of path; only the verdict is not.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
final class EcnValidator {

    private static final int TESTING_PACKETS = 10;
    private static final int FAILING_PTO_COUNT = 3;

    private enum State { TESTING, UNKNOWN, CAPABLE, FAILED }

    private State state = State.TESTING;
    private boolean available;
    private int testingSent;
    private int testingLost;
    private long markedSent;
    private long reportedEct0;
    private long reportedCe;

    void setAvailable(boolean available) {
        this.available = available;
    }

    /** Returns whether the packet about to be recorded is to be marked. */
    boolean markNext() {
        if (state == State.TESTING && testingSent >= TESTING_PACKETS) {
            state = State.UNKNOWN;
        }
        if (!available || (state != State.TESTING && state != State.CAPABLE)) {
            return false;
        }
        if (state == State.TESTING) {
            testingSent++;
        }
        markedSent++;
        return true;
    }

    /**
     * Checks the counts of an acknowledgement that advanced the largest
     * acknowledged.
     *
     * @param newlyMarked the marked packets it newly acknowledges
     * @param counts ECT(0), ECT(1) and CE, or null if it carried none
     * @return true if more packets arrived marked as congested
     */
    boolean onAcknowledgement(int newlyMarked, long[] counts) {
        if (state == State.FAILED) {
            return false;
        }
        if (counts == null) {
            if (newlyMarked > 0) {
                state = State.FAILED;
            }
            return false;
        }
        long ect0 = counts[0] - reportedEct0;
        long ce = counts[2] - reportedCe;
        if (ect0 < 0 || ce < 0 || counts[1] != 0 || ect0 + ce < newlyMarked
                || counts[0] + counts[2] > markedSent) {
            state = State.FAILED;
            return false;
        }
        reportedEct0 = counts[0];
        reportedCe = counts[2];
        if (newlyMarked > 0) {
            state = State.CAPABLE;
        }
        return ce > 0 && state == State.CAPABLE;
    }

    /** A marked packet was declared lost. */
    void onMarkedPacketLost() {
        testingLost++;
        if (state != State.CAPABLE && testingSent >= TESTING_PACKETS && testingLost >= testingSent) {
            state = State.FAILED;
        }
    }

    void onProbeTimeout(int ptoCount) {
        // the marks themselves may be why nothing gets through
        if (ptoCount >= FAILING_PTO_COUNT && testingSent > 0) {
            state = State.FAILED;
        }
    }

    void reset() {
        state = State.TESTING;
        testingSent = 0;
        testingLost = 0;
    }
}
