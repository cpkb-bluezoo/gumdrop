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
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;

import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.quic.frame.QuicFrameWriter;
import org.bluezoo.gumdrop.quic.recovery.LossDetector;
import org.bluezoo.gumdrop.quic.recovery.RttEstimator;
import org.bluezoo.gumdrop.quic.QuicLoopbackScenariosTest.ConnCapture;
import org.bluezoo.gumdrop.quic.tls.EncryptionLevel;
import org.bluezoo.gumdrop.quic.QuicLoopbackScenariosTest.Rec;
import org.junit.Test;

/**
 * A connection with nothing received for the idle timeout, the smaller of the
 * two advertised, is discarded without a CONNECTION_CLOSE (RFC 9000 section
 * 10.1).
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class QuicLoopbackIdleTimeoutTest {

    private QuicLoopback lb;
    private ConnCapture server;
    private ConnCapture client;

    private void connect(long clientTimeout, long serverTimeout) throws Exception {
        lb = new QuicLoopback();
        lb.clientFactory.setMaxIdleTimeout(clientTimeout);
        lb.serverFactory.setMaxIdleTimeout(serverTimeout);
        lb.startFactories();
        server = new ConnCapture();
        lb.startServer(server);
        client = new ConnCapture();
        lb.startClient(null, client);
        lb.pump();
        assertTrue(client.conn.isEstablished());
        long now = System.nanoTime();
        client.conn.frozenNanos = now;
        server.conn.frozenNanos = now;
    }

    private static void idle(QuicConnection conn, long millis) {
        conn.clockOffsetMillis += millis;
        conn.checkIdleTimeout();
    }

    @Test
    public void theSmallerOfTheTwoTimeoutsApplies() throws Exception {
        connect(60000, 10000);
        idle(client.conn, 9000);
        assertFalse(client.conn.isClosed());
        int sent = lb.toServerLog.size();
        idle(client.conn, 2000);
        assertTrue(client.conn.isClosed());
        lb.pump();
        assertEquals("closed silently", sent, lb.toServerLog.size());
    }

    @Test
    public void theServerDiscardsAnIdleConnectionToo() throws Exception {
        connect(10000, 60000);
        idle(server.conn, 11000);
        assertTrue(server.conn.isClosed());
    }

    @Test
    public void aReceivedPacketRestartsTheTimer() throws Exception {
        connect(10000, 10000);
        Endpoint stream = client.conn.openStream(new Rec());
        stream.send(ByteBuffer.wrap(new byte[] {1}));
        lb.pump();
        client.conn.clockOffsetMillis += 8000;
        server.conn.clockOffsetMillis += 8000;
        stream.send(ByteBuffer.wrap(new byte[] {2}));
        lb.pump();
        idle(server.conn, 8000);
        assertFalse(server.conn.isClosed());
        idle(server.conn, 3000);
        assertTrue(server.conn.isClosed());
    }

    @Test
    public void noTimeoutWhenNeitherSideAsksForOne() throws Exception {
        connect(0, 0);
        idle(client.conn, 3600000);
        assertFalse(client.conn.isClosed());
    }

    private static void elapse(QuicLoopbackIdleTimeoutTest t, long millis) throws Exception {
        t.client.conn.clockOffsetMillis += millis;
        t.server.conn.clockOffsetMillis += millis;
        t.client.conn.checkIdleTimeout();
        t.server.conn.checkIdleTimeout();
        t.lb.pump();
        // no timers run here, so send the acknowledgement that would follow
        QuicForger.invoke(t.server.conn, "onAckTimeout");
        t.lb.pump();
    }

    @Test
    public void aClientKeepsAConnectionWithAnOpenRequestAlive() throws Exception {
        connect(10000, 10000);
        client.conn.openStream(new Rec()).send(ByteBuffer.wrap(new byte[] {1}));
        lb.pump();
        for (int i = 0; i < 6; i++) {
            elapse(this, 6000);
        }
        assertFalse("client", client.conn.isClosed());
        assertFalse("server", server.conn.isClosed());
    }

    @Test
    public void aConnectionWithNothingOpenIsNotKeptAlive() throws Exception {
        connect(10000, 10000);
        int sent = lb.toServerLog.size();
        client.conn.clockOffsetMillis += 6000;
        client.conn.checkIdleTimeout();
        lb.pump();
        assertEquals(sent, lb.toServerLog.size());
    }

    @Test
    public void aServerDoesNotSendKeepAlives() throws Exception {
        connect(10000, 10000);
        client.conn.openStream(new Rec()).send(ByteBuffer.wrap(new byte[] {1}));
        lb.pump();
        int sent = lb.toClientLog.size();
        server.conn.clockOffsetMillis += 6000;
        server.conn.checkIdleTimeout();
        lb.pump();
        assertEquals(sent, lb.toClientLog.size());
    }

}
