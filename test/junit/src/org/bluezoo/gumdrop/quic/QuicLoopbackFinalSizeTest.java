/*
 * QuicLoopbackFinalSizeTest.java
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

import java.nio.ByteBuffer;

import org.bluezoo.gumdrop.quic.QuicLoopbackScenariosTest.ConnCapture;
import org.bluezoo.gumdrop.quic.frame.QuicFrameWriter;
import org.junit.Before;
import org.junit.Test;

/**
 * The final size of a stream, as a RESET_STREAM or a FIN states it (RFC 9000
 * section 4.5): it cannot change or fall below the data received, and the
 * whole of it counts against flow control.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class QuicLoopbackFinalSizeTest {

    private static final long FLOW_CONTROL_ERROR = 0x3;
    private static final long STREAM_STATE_ERROR = 0x5;
    private static final long FINAL_SIZE_ERROR = 0x6;

    private static final int STREAM_LIMIT = 10000;

    private final ConnCapture server = new ConnCapture();
    private final ConnCapture client = new ConnCapture();
    private QuicLoopback lb;
    private long packetNumber = 1000;

    @Before
    public void connect() throws Exception {
        lb = new QuicLoopback();
        lb.serverFactory.setMaxStreamDataBidiRemote(STREAM_LIMIT);
        lb.startFactories();
        lb.startServer(server);
        lb.startClient(null, client);
        lb.pump();
        assertTrue(server.conn.isEstablished());
    }

    private void toServer(ByteBuffer frames) throws Exception {
        frames.flip();
        lb.injectToServer(QuicForger.forge(client.conn, server.conn, packetNumber++, frames));
        lb.pump();
    }

    private void data(long streamId, long offset, int length, boolean fin) throws Exception {
        ByteBuffer b = ByteBuffer.allocate(length + 64);
        QuicFrameWriter.writeStream(b, streamId, offset, new byte[length], fin);
        toServer(b);
    }

    private void reset(long streamId, long finalSize) throws Exception {
        ByteBuffer b = ByteBuffer.allocate(64);
        QuicFrameWriter.writeResetStream(b, streamId, 0, finalSize);
        toServer(b);
    }

    private void assertClosedWith(long code) throws Exception {
        assertTrue("the connection is still open", server.conn.isClosed());
        assertEquals(code, ((Long) QuicForger.field(server.conn, "deferredCloseErrorCode")).longValue());
    }

    private long received() throws Exception {
        return ((Long) QuicForger.field(server.conn, "connectionBytesReceived")).longValue();
    }

    @Test
    public void resetBelowTheDataReceivedIsRefused() throws Exception {
        data(0, 0, 100, false);
        reset(0, 50);
        assertClosedWith(FINAL_SIZE_ERROR);
    }

    @Test
    public void resetContradictingAFinIsRefused() throws Exception {
        data(0, 0, 100, true);
        reset(0, 200);
        assertClosedWith(FINAL_SIZE_ERROR);
    }

    @Test
    public void dataBeyondTheFinalSizeIsRefused() throws Exception {
        data(0, 0, 100, true);
        data(0, 100, 10, false);
        assertClosedWith(FINAL_SIZE_ERROR);
    }

    @Test
    public void aSecondFinElsewhereIsRefused() throws Exception {
        data(0, 0, 100, true);
        data(0, 0, 50, true);
        assertClosedWith(FINAL_SIZE_ERROR);
    }

    @Test
    public void aFinBelowTheDataReceivedIsRefused() throws Exception {
        data(0, 0, 100, false);
        data(0, 0, 50, true);
        assertClosedWith(FINAL_SIZE_ERROR);
    }

    @Test
    public void resetBeyondTheStreamLimitIsRefused() throws Exception {
        reset(0, STREAM_LIMIT + 1);
        assertClosedWith(FLOW_CONTROL_ERROR);
    }

    @Test
    public void resetSizeCountsAgainstTheConnectionOnce() throws Exception {
        data(0, 0, 100, false);
        long before = received();
        reset(0, 5000);
        reset(0, 5000);
        assertFalse(server.conn.isClosed());
        assertEquals(before + 4900, received());
    }

    @Test
    public void dataArrivingAfterAResetIsNotDelivered() throws Exception {
        reset(0, 100);
        data(0, 0, 100, true);
        assertFalse(server.conn.isClosed());
        assertTrue("no stream was delivered", server.bidi.recs.isEmpty());
    }

    @Test
    public void resetOfAStreamOnlyThePeerReadsIsRefused() throws Exception {
        // stream 3 is the server's own unidirectional stream
        server.conn.openUnidirectionalStream(new QuicLoopbackScenariosTest.Rec());
        lb.pump();
        reset(3, 0);
        assertClosedWith(STREAM_STATE_ERROR);
    }

    @Test
    public void retransmittedDataAndFinAreAccepted() throws Exception {
        data(0, 0, 100, true);
        data(0, 0, 100, true);
        data(0, 0, 50, false);
        assertFalse(server.conn.isClosed());
    }
}
