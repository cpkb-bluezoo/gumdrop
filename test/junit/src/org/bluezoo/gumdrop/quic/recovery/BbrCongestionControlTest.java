/*
 * BbrCongestionControlTest.java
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

import java.util.HashSet;
import java.util.Set;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * BBR over a simulated bottleneck: 10 Mbit/s with a 40 ms round trip.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class BbrCongestionControlTest {

    private static final long SECOND = 1_000_000;

    private static BbrCongestionControl bbr() {
        return new BbrCongestionControl(Bottleneck.MSS, 7);
    }

    private static CongestionControl cubic() {
        return new CongestionController(Bottleneck.MSS, CongestionAlgorithm.CUBIC);
    }

    // One flow, measured from 5 s to 35 s.
    private static double[] alone(CongestionControl control, double queueInBdp, double loss) {
        Bottleneck link = new Bottleneck(10, 40000, queueInBdp, loss);
        Bottleneck.Flow flow = link.add(control, 0);
        link.runTo(5 * SECOND);
        link.measureFromNow();
        link.runTo(35 * SECOND);
        return new double[] {link.share(flow), link.meanQueueDelayMillis()};
    }

    @Test
    public void startupFillsThePipeAndSettlesIntoProbing() {
        BbrCongestionControl control = bbr();
        Bottleneck link = new Bottleneck(10, 40000, 1, 0);
        link.add(control, 0);
        assertEquals(BbrCongestionControl.STARTUP, control.getState());
        link.runTo(2 * SECOND);
        int state = control.getState();
        assertTrue("state " + state, state >= BbrCongestionControl.PROBE_BW_DOWN
                && state <= BbrCongestionControl.PROBE_BW_UP);
    }

    @Test
    public void everyStateIsVisited() {
        BbrCongestionControl control = bbr();
        Bottleneck link = new Bottleneck(10, 40000, 1, 0);
        link.add(control, 0);
        Set<Integer> seen = new HashSet<Integer>();
        for (long t = 0; t < 25 * SECOND; t += 2000) {
            link.runTo(t);
            seen.add(Integer.valueOf(control.getState()));
        }
        assertEquals(seen.toString(), 7, seen.size());
    }

    @Test
    public void fillsTheLink() {
        double share = alone(bbr(), 1, 0)[0];
        assertTrue("used " + share, share > 0.9);
    }

    @Test
    public void randomLossIsNotTakenForCongestion() {
        double share = alone(bbr(), 1, 0.01)[0];
        double loss = alone(cubic(), 1, 0.01)[0];
        assertTrue("used " + share, share > 0.85);
        assertTrue("used " + share + " to CUBIC's " + loss, share > 1.5 * loss);
    }

    @Test
    public void aDeepBufferIsNotFilled() {
        double[] bbr = alone(bbr(), 8, 0);
        double[] cubic = alone(cubic(), 8, 0);
        assertTrue("used " + bbr[0], bbr[0] > 0.9);
        assertTrue("queued " + bbr[1] + " ms to CUBIC's " + cubic[1], bbr[1] < cubic[1] / 3);
    }

    @Test
    public void aShallowBufferStillCarries() {
        double share = alone(bbr(), 0.25, 0)[0];
        assertTrue("used " + share, share > 0.8);
    }

    @Test
    public void twoFlowsShare() {
        Bottleneck link = new Bottleneck(10, 40000, 1, 0);
        Bottleneck.Flow first = link.add(bbr(), 0);
        Bottleneck.Flow second = link.add(new BbrCongestionControl(Bottleneck.MSS, 11), 2 * SECOND);
        link.runTo(20 * SECOND);
        link.measureFromNow();
        link.runTo(80 * SECOND);
        double a = link.share(first);
        double b = link.share(second);
        assertTrue(a + " and " + b, a + b > 0.85 && Math.min(a, b) > 0.3);
    }
}
