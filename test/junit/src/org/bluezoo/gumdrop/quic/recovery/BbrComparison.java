/*
 * BbrComparison.java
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
 * Prints the comparison of BBR with CUBIC recorded in docs/QUIC-BBR.md. Run
 * its main method with the unit test classes on the class path.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public final class BbrComparison {

    private static final long SECOND = 1_000_000;
    private static final long RTT = 40000;
    private static final double MBIT = 10;

    private BbrComparison() {
    }

    private static CongestionControl control(boolean bbr, long seed) {
        return bbr ? new BbrCongestionControl(Bottleneck.MSS, seed)
                : new CongestionController(Bottleneck.MSS, CongestionAlgorithm.CUBIC);
    }

    private static void alone(String path, double queueInBdp, double loss) {
        StringBuilder line = new StringBuilder("| " + path + " |");
        for (boolean bbr : new boolean[] {false, true}) {
            Bottleneck link = new Bottleneck(MBIT, RTT, queueInBdp, loss);
            Bottleneck.Flow flow = link.add(control(bbr, 7), 0);
            link.runTo(5 * SECOND);
            link.measureFromNow();
            link.runTo(65 * SECOND);
            line.append(String.format(" %.1f | %.0f |", link.share(flow) * MBIT, link.meanQueueDelayMillis()));
        }
        System.out.println(line);
    }

    private static void together(String path, double queueInBdp, boolean first, boolean second) {
        Bottleneck link = new Bottleneck(MBIT, RTT, queueInBdp, 0);
        Bottleneck.Flow a = link.add(control(first, 7), 0);
        Bottleneck.Flow b = link.add(control(second, 11), 2 * SECOND);
        link.runTo(20 * SECOND);
        link.measureFromNow();
        link.runTo(140 * SECOND);
        double x = link.share(a) * MBIT;
        double y = link.share(b) * MBIT;
        // Jain's index: 1 when equal, 0.5 when one has it all
        double jain = (x + y) * (x + y) / (2 * (x * x + y * y));
        System.out.println(String.format("| %s | %.1f | %.1f | %.2f | %.0f |", path, x, y, jain,
                link.meanQueueDelayMillis()));
    }

    public static void main(String[] args) {
        System.out.println("alone: path | CUBIC Mbit/s | CUBIC ms | BBR Mbit/s | BBR ms |");
        alone("buffer of 1 BDP", 1, 0);
        alone("buffer of 0.25 BDP", 0.25, 0);
        alone("buffer of 8 BDP", 8, 0);
        alone("1 BDP, 0.1% random loss", 1, 0.001);
        alone("1 BDP, 1% random loss", 1, 0.01);
        alone("1 BDP, 3% random loss", 1, 0.03);
        alone("1 BDP, 10% random loss", 1, 0.1);
        System.out.println("together: flows, buffer | first | second | Jain | queue ms |");
        for (double queue : new double[] {0.25, 1, 2, 8}) {
            together("CUBIC and CUBIC, " + queue + " BDP", queue, false, false);
            together("BBR and BBR, " + queue + " BDP", queue, true, true);
            together("BBR and CUBIC, " + queue + " BDP", queue, true, false);
        }
    }
}
