/*
 * RateSample.java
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
 * What one acknowledgement showed of the rate data is being delivered at,
 * following draft-cheng-iccrg-delivery-rate-estimation. Times are in
 * microseconds, rates in bytes per microsecond.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public final class RateSample {

    double deliveryRate;
    long delivered;
    long intervalMicros;
    long priorDelivered;
    long totalDelivered;
    boolean appLimited;
    long newlyAckedBytes;
    long newlyLostBytes;
    long rttMicros;
    long txInFlight;
    long lost;
    long nowMicros;

    RateSample() {
    }

    /** @return when the acknowledgement was processed */
    public long getNowMicros() {
        return nowMicros;
    }

    /** @return the delivery rate, or 0 if this acknowledgement gives none */
    public double getDeliveryRate() {
        return deliveryRate;
    }

    /** @return the bytes delivered over the interval */
    public long getDelivered() {
        return delivered;
    }

    /** @return the time the delivered bytes took */
    public long getIntervalMicros() {
        return intervalMicros;
    }

    /** @return the bytes delivered when the newest packet acknowledged was sent */
    public long getPriorDelivered() {
        return priorDelivered;
    }

    /** @return the bytes delivered on the connection so far */
    public long getTotalDelivered() {
        return totalDelivered;
    }

    /** @return whether the sender had run short of data, so that the rate may understate the path */
    public boolean isAppLimited() {
        return appLimited;
    }

    /** @return the bytes this acknowledgement newly covers */
    public long getNewlyAckedBytes() {
        return newlyAckedBytes;
    }

    /** @return the bytes newly declared lost with it */
    public long getNewlyLostBytes() {
        return newlyLostBytes;
    }

    /** @return the round-trip time of the newest packet acknowledged */
    public long getRttMicros() {
        return rttMicros;
    }

    /** @return the bytes in flight when that packet was sent, itself included */
    public long getTxInFlight() {
        return txInFlight;
    }

    /** @return the bytes lost since that packet was sent */
    public long getLost() {
        return lost;
    }
}
