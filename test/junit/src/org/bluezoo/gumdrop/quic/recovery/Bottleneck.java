/*
 * Bottleneck.java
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
import java.util.PriorityQueue;
import java.util.Random;

import org.bluezoo.gumdrop.quic.tls.EncryptionLevel;

/**
 * Bulk senders sharing one link, on a virtual clock: a drop-tail queue
 * served at a fixed rate, a fixed propagation delay each way, and optional
 * random loss. Each packet is acknowledged by itself as it arrives, and
 * acknowledgements are not lost.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
final class Bottleneck {

    static final int MSS = 1200;

    /** One sender and what it has achieved since the measurement began. */
    static final class Flow {
        final LossDetector detector;
        final long startMicros;
        long delivered;
        long sent;
        private long next;
        private long wakeAt = -1;
        private long timerAt = -1;

        Flow(CongestionControl control, long startMicros) {
            this.detector = new LossDetector(MSS, control);
            this.startMicros = startMicros;
            detector.setHandshakeConfirmed(true);
        }
    }

    private static final int WAKE = 0;
    private static final int ACK = 1;
    private static final int TIMER = 2;

    private static final class Event implements Comparable<Event> {
        final long at;
        final long order;
        final int type;
        final Flow flow;
        final long packetNumber;

        Event(long at, long order, int type, Flow flow, long packetNumber) {
            this.at = at;
            this.order = order;
            this.type = type;
            this.flow = flow;
            this.packetNumber = packetNumber;
        }

        @Override
        public int compareTo(Event other) {
            int c = Long.compare(at, other.at);
            return c != 0 ? c : Long.compare(order, other.order);
        }
    }

    private final double bytesPerMicro;
    private final long rttMicros;
    private final long queueLimit;
    private final double lossRate;
    private final Random random = new Random(1);
    private final PriorityQueue<Event> events = new PriorityQueue<Event>();
    private final List<Flow> flows = new ArrayList<Flow>();
    private long order;
    private long now;
    private long linkFreeAt;
    private long measuredFrom;
    private double queueDelaySum;
    private long queued;

    Bottleneck(double megabitsPerSecond, long rttMicros, double queueInBdp, double lossRate) {
        this.bytesPerMicro = megabitsPerSecond / 8;
        this.rttMicros = rttMicros;
        this.queueLimit = (long) (queueInBdp * bytesPerMicro * rttMicros);
        this.lossRate = lossRate;
    }

    Flow add(CongestionControl control, long startMicros) {
        Flow flow = new Flow(control, startMicros);
        flows.add(flow);
        push(startMicros, WAKE, flow, 0);
        return flow;
    }

    private void push(long at, int type, Flow flow, long packetNumber) {
        events.add(new Event(at, order++, type, flow, packetNumber));
    }

    // Runs to the given time.
    void runTo(long until) {
        while (!events.isEmpty() && events.peek().at <= until) {
            Event event = events.poll();
            now = event.at;
            Flow flow = event.flow;
            if (event.type == ACK) {
                LossDetector.AckResult result = flow.detector.onAckReceived(EncryptionLevel.ONE_RTT,
                        event.packetNumber, 0, new long[][] {{event.packetNumber, event.packetNumber}}, 0, now,
                        true);
                flow.delivered += (long) result.getNewlyAcked().size() * MSS;
            } else if (event.type == TIMER) {
                if (event.at != flow.timerAt) {
                    continue;
                }
                flow.timerAt = -1;
                LossDetector.TimeoutResult result = flow.detector.onLossDetectionTimeout(true, true, 0, now);
                if (result.getProbeSpace() != null) {
                    send(flow);
                }
            } else {
                flow.wakeAt = -1;
            }
            sendWhatMayBeSent(flow);
            arm(flow);
        }
        now = until;
    }

    private void sendWhatMayBeSent(Flow flow) {
        while (flow.detector.getCongestionControl().canSend(MSS)) {
            long wait = flow.detector.getPacingDelayMicros(MSS, now);
            if (wait > 0) {
                if (flow.wakeAt < 0) {
                    flow.wakeAt = now + wait;
                    push(flow.wakeAt, WAKE, flow, 0);
                }
                return;
            }
            send(flow);
        }
    }

    private void send(Flow flow) {
        long packetNumber = flow.next++;
        flow.detector.onPacketSent(EncryptionLevel.ONE_RTT, packetNumber, now, true, true, MSS);
        flow.sent += MSS;
        long backlog = (long) (Math.max(0, linkFreeAt - now) * bytesPerMicro);
        if (backlog + MSS > queueLimit + MSS || random.nextDouble() < lossRate) {
            return;
        }
        queueDelaySum += Math.max(0, linkFreeAt - now);
        queued++;
        linkFreeAt = Math.max(now, linkFreeAt) + (long) (MSS / bytesPerMicro);
        push(linkFreeAt + rttMicros, ACK, flow, packetNumber);
    }

    private void arm(Flow flow) {
        long deadline = flow.detector.getLossDetectionTimeout(false, true, true, 0, now);
        if (deadline == LossDetector.NO_TIMEOUT) {
            flow.timerAt = -1;
        } else if (deadline != flow.timerAt) {
            flow.timerAt = Math.max(deadline, now);
            push(flow.timerAt, TIMER, flow, 0);
        }
    }

    // Forgets what has happened so far.
    void measureFromNow() {
        measuredFrom = now;
        queueDelaySum = 0;
        queued = 0;
        for (Flow flow : flows) {
            flow.delivered = 0;
            flow.sent = 0;
        }
    }

    // The part of the link the flow has used since the measurement began.
    double share(Flow flow) {
        return flow.delivered / (bytesPerMicro * (now - measuredFrom));
    }

    double meanQueueDelayMillis() {
        return queued == 0 ? 0 : queueDelaySum / queued / 1000;
    }
}
