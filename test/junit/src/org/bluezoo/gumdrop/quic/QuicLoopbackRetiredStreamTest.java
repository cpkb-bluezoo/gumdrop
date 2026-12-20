/*
 * ClientConnectApplyTest.java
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


package org.bluezoo.gumdrop.quic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.util.List;

import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.quic.QuicLoopbackScenariosTest.ConnCapture;
import org.bluezoo.gumdrop.quic.QuicLoopbackScenariosTest.Rec;
import org.bluezoo.gumdrop.quic.recovery.LossDetector;
import org.bluezoo.gumdrop.quic.recovery.RttEstimator;
import org.junit.Test;

/**
 * Issue 566: a prioritised stream that is closed in both directions while
 * its data is still queued keeps its place in the send order, and its data
 * is still sent. Retiring the stream used to drop its priority while it was
 * a member of the priority-ordered set, which corrupted the set's ordering,
 * so the stream could not be removed once drained and the next flush
 * dereferenced a stream that no longer had a queue.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class QuicLoopbackRetiredStreamTest {

    private static final int RESPONSE = 20000;

    @Test
    public void retiringAPrioritisedStreamWhileItsDataIsQueuedStillSendsTheData() throws Exception {
        QuicLoopback lb = new QuicLoopback();
        lb.startFactories();
        ConnCapture server = new ConnCapture();
        lb.startServer(server);
        ConnCapture client = new ConnCapture();
        lb.startClient(null, client);
        lb.pump();
        assertTrue(client.conn.isEstablished());
        long now = System.nanoTime();
        client.conn.frozenNanos = now;
        server.conn.frozenNanos = now;
        // A long round trip keeps the server's pacer to its initial burst
        // per millisecond tick, so a 20 KB response cannot leave in one go
        // and the retirement below happens with data still queued.
        Object rtt = ((LossDetector) QuicForger.field(server.conn, "lossDetector")).getRttEstimator();
        Field smoothed = RttEstimator.class.getDeclaredField("smoothedRtt");
        smoothed.setAccessible(true);
        smoothed.setLong(rtt, 100_000L);

        // Stream 0: request with FIN, a low-priority response left queued.
        Rec first = new Rec();
        Endpoint request0 = client.conn.openStream(first);
        request0.send(ByteBuffer.wrap(new byte[] {1}));
        request0.close();
        lb.pump();
        Endpoint response0 = server.bidi.recs.get(0).endpoint;
        server.conn.setStreamSendPriority(0, 0);
        response0.send(ByteBuffer.wrap(new byte[RESPONSE]));
        lb.pump();

        // Stream 4: higher priority, so it sits before stream 0 in the
        // order; its response is queued and the stream closed in both
        // directions while most of that response is still waiting.
        Rec second = new Rec();
        Endpoint request4 = client.conn.openStream(second);
        request4.send(ByteBuffer.wrap(new byte[] {2}));
        request4.close();
        lb.pump();
        Endpoint response4 = server.bidi.recs.get(1).endpoint;
        server.conn.setStreamSendPriority(4, 10);
        response4.send(ByteBuffer.wrap(new byte[RESPONSE]));
        response4.close();
        lb.pump();

        // Let the pacer release the rest, a tick at a time.
        for (int tick = 0; tick < 500 && (first.bytes < RESPONSE || second.bytes < RESPONSE); tick++) {
            server.conn.clockOffsetMillis += 1;
            client.conn.clockOffsetMillis += 1;
            QuicForger.invoke(server.conn, "onPacingTimeout");
            lb.pump();
        }
        assertEquals("stream 4 response", RESPONSE, second.bytes);
        assertEquals("stream 0 response", RESPONSE, first.bytes);
    }

    // A response usually goes out after both directions are closed, which
    // is when the connection forgets the stream. Whoever is sending still
    // has to hear that its data has gone
    @Test
    public void aStreamRetiredWithDataQueuedIsToldWhenItHasGone() throws Exception {
        QuicLoopback lb = new QuicLoopback();
        lb.startFactories();
        ConnCapture server = new ConnCapture();
        lb.startServer(server);
        ConnCapture client = new ConnCapture();
        lb.startClient(null, client);
        lb.pump();
        long now = System.nanoTime();
        client.conn.frozenNanos = now;
        server.conn.frozenNanos = now;
        // as above, so that the response is still queued when it is closed
        Object rtt = ((LossDetector) QuicForger.field(server.conn, "lossDetector")).getRttEstimator();
        Field smoothed = RttEstimator.class.getDeclaredField("smoothedRtt");
        smoothed.setAccessible(true);
        smoothed.setLong(rtt, 100_000L);

        Rec received = new Rec();
        Endpoint request = client.conn.openStream(received);
        request.send(ByteBuffer.wrap(new byte[] {1}));
        request.close();
        lb.pump();
        QuicStreamEndpoint response = (QuicStreamEndpoint) server.bidi.recs.get(0).endpoint;
        response.send(ByteBuffer.wrap(new byte[RESPONSE]));
        final boolean[] sent = new boolean[1];
        response.onSent(new Runnable() {
            @Override
            public void run() {
                sent[0] = true;
            }
        });
        response.close();
        lb.pump();
        assertTrue("still queued after the close", response.pendingWriteBytes() > 0);
        for (int tick = 0; tick < 500 && received.bytes < RESPONSE; tick++) {
            server.conn.clockOffsetMillis += 1;
            client.conn.clockOffsetMillis += 1;
            QuicForger.invoke(server.conn, "onPacingTimeout");
            lb.pump();
        }

        assertEquals("response received", RESPONSE, received.bytes);
        assertEquals("nothing left unsent", 0, response.pendingWriteBytes());
        assertTrue("told the data was sent", sent[0]);
    }

    // RFC 9000 section 4.5: the final size is what was sent, not what was
    // queued. A peer that has stopped reading has not allowed the rest, and
    // closes the connection over a final size beyond its limit
    @Test
    public void aResetStatesTheSizeSentNotTheSizeQueued() throws Exception {
        QuicLoopback lb = new QuicLoopback();
        lb.clientFactory.setMaxStreamDataBidiLocal(10000);
        lb.startFactories();
        ConnCapture server = new ConnCapture();
        lb.startServer(server);
        ConnCapture client = new ConnCapture();
        lb.startClient(null, client);
        lb.pump();

        Rec received = new Rec();
        Endpoint request = client.conn.openStream(received);
        request.send(ByteBuffer.wrap(new byte[] {1}));
        lb.pump();
        request.pauseRead();
        QuicStreamEndpoint response = (QuicStreamEndpoint) server.bidi.recs.get(0).endpoint;
        response.send(ByteBuffer.wrap(new byte[RESPONSE * 2]));
        lb.pump();
        assertTrue("held back by the peer's limit", response.pendingWriteBytes() > 0);

        // hold the frame back, to read it before it goes
        Field suppress = QuicConnection.class.getDeclaredField("suppressFlush");
        suppress.setAccessible(true);
        suppress.setBoolean(server.conn, true);
        response.resetStream(1L);
        List<?> resets = (List<?>) QuicForger.field(server.conn, "pendingResetStreams");
        assertEquals("final size", 10000L, ((long[]) resets.get(0))[2]);
    }
}
