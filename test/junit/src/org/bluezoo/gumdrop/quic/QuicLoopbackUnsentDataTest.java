/*
 * QuicLoopbackUnsentDataTest.java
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

import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.quic.QuicLoopbackScenariosTest.ConnCapture;
import org.bluezoo.gumdrop.quic.QuicLoopbackScenariosTest.Rec;
import org.junit.Test;

/**
 * A stream reports the data its peer has not yet made room for, so that a
 * sender can stop producing more.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class QuicLoopbackUnsentDataTest {

    private static final int STREAM_LIMIT = 40000;
    private static final int TOTAL = 400000;

    @Test
    public void unsentDataIsCountedUntilThePeerTakesIt() throws Exception {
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
        assertEquals(0, sender.pendingWriteBytes());
        Rec received = server.bidi.recs.get(0);
        received.endpoint.pauseRead();

        sender.send(ByteBuffer.wrap(new byte[TOTAL - 10]));
        lb.pump();
        int unsent = sender.pendingWriteBytes();
        assertTrue("unsent " + unsent, unsent >= TOTAL - STREAM_LIMIT);

        final boolean[] ready = new boolean[1];
        sender.onWriteReady(new Runnable() {
            @Override
            public void run() {
                ready[0] = true;
            }
        });
        received.endpoint.resumeRead();
        for (int i = 0; i < 10; i++) {
            client.conn.clockOffsetMillis += 400L;
            QuicForger.invoke(client.conn, "onLossDetectionTimeout");
            server.conn.clockOffsetMillis += 400L;
            QuicForger.invoke(server.conn, "onLossDetectionTimeout");
            lb.pump();
        }
        assertEquals(TOTAL, received.bytes);
        assertEquals(0, sender.pendingWriteBytes());
        assertTrue(ready[0]);
    }
}
