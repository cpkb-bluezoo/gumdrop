/*
 * QuicLoopbackPausedStreamTest.java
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

import java.nio.ByteBuffer;
import java.util.Map;

import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.quic.QuicLoopbackScenariosTest.ConnCapture;
import org.bluezoo.gumdrop.quic.QuicLoopbackScenariosTest.Rec;
import org.junit.Test;

/**
 * A stream whose reading is paused is given no more flow-control credit, so
 * the peer cannot make the receiver hold more than it had already offered.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class QuicLoopbackPausedStreamTest {

    private static final int STREAM_LIMIT = 40000;
    private static final int TOTAL = 400000;

    private static void tick(QuicLoopback lb, ConnCapture client, ConnCapture server)
            throws Exception {
        for (int i = 0; i < 10; i++) {
            client.conn.clockOffsetMillis += 400L;
            QuicForger.invoke(client.conn, "onLossDetectionTimeout");
            server.conn.clockOffsetMillis += 400L;
            QuicForger.invoke(server.conn, "onLossDetectionTimeout");
            lb.pump();
        }
    }

    @Test
    public void pausedStreamIsGivenNoMoreCredit() throws Exception {
        QuicLoopback lb = new QuicLoopback();
        lb.serverFactory.setMaxStreamDataBidiRemote(STREAM_LIMIT);
        lb.startFactories();
        ConnCapture server = new ConnCapture();
        ConnCapture client = new ConnCapture();
        lb.startServer(server);
        lb.startClient(null, client);
        lb.pump();
        Endpoint sender = client.conn.openStream(new Rec());
        sender.send(ByteBuffer.wrap(new byte[10]));
        lb.pump();
        Rec received = server.bidi.recs.get(0);
        received.endpoint.pauseRead();

        sender.send(ByteBuffer.wrap(new byte[TOTAL - 10]));
        lb.pump();
        tick(lb, client, server);
        Map<?, ?> perStream = (Map<?, ?>) QuicForger.field(server.conn, "streamBytesReceived");
        long held = ((Long) perStream.get(Long.valueOf(0L))).longValue();
        assertTrue("accepted " + held + " octets while paused", held <= STREAM_LIMIT);
        assertEquals(10, received.bytes);

        received.endpoint.resumeRead();
        lb.pump();
        tick(lb, client, server);
        assertEquals(TOTAL, received.bytes);
    }
}
