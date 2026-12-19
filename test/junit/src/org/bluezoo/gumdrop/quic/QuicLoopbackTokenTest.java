/*
 * QuicLoopbackTokenTest.java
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
 * along with gumdrop.
 * If not, see <http://www.gnu.org/licenses/>.
 */

package org.bluezoo.gumdrop.quic;

import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

import org.junit.After;
import org.junit.Test;

import org.bluezoo.gumdrop.quic.QuicLoopbackScenariosTest.ConnCapture;
import org.bluezoo.gumdrop.quic.QuicLoopbackScenariosTest.Rec;
import org.bluezoo.gumdrop.quic.cid.QuicLbConfig;
import org.bluezoo.gumdrop.quic.frame.QuicFrameWriter;
import org.bluezoo.gumdrop.quic.packet.LongHeaderCodec;
import org.bluezoo.gumdrop.quic.tls.EncryptionLevel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Address validation tokens over an in-memory pair (RFC 9000 sections 8.1
 * and 19.7).
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class QuicLoopbackTokenTest {

    private static final long FRAME_ENCODING_ERROR = 0x7;
    private static final long PROTOCOL_VIOLATION = 0xa;
    private static final long INVALID_TOKEN = 0xb;

    private final QuicLoopback lb;
    private final ConnCapture server = new ConnCapture();
    private final ConnCapture client = new ConnCapture();

    public QuicLoopbackTokenTest() throws Exception {
        lb = new QuicLoopback();
    }

    @After
    public void clearTickets() {
        SessionTicketCache.clear();
    }

    private void start() throws Exception {
        lb.startFactories();
        lb.startServer(server);
        lb.startClient(null, client);
    }

    private static ByteBuffer newToken(int length) {
        ByteBuffer frames = ByteBuffer.allocate(QuicFrameWriter.newTokenLength(length));
        QuicFrameWriter.writeNewToken(frames, new byte[length]);
        frames.flip();
        return frames;
    }

    private static long nextPacketNumber(QuicConnection receiver) throws Exception {
        long[] largest = (long[]) QuicForger.field(receiver, "largestReceived");
        return largest[2] + 1;
    }

    private static long closeCode(QuicConnection conn) throws Exception {
        assertTrue("the connection is still open", conn.isClosed());
        return ((Long) QuicForger.field(conn, "deferredCloseErrorCode")).longValue();
    }

    @Test
    public void serverRefusesNewToken() throws Exception {
        start();
        lb.pump();
        lb.injectToServer(QuicForger.forge(client.conn, server.conn, nextPacketNumber(server.conn), newToken(16)));
        assertEquals(PROTOCOL_VIOLATION, closeCode(server.conn));
    }

    @Test
    public void emptyNewTokenIsAnEncodingError() throws Exception {
        start();
        lb.pump();
        lb.injectToClient(QuicForger.forge(server.conn, client.conn, nextPacketNumber(client.conn), newToken(0)));
        assertEquals(FRAME_ENCODING_ERROR, closeCode(client.conn));
    }

    // RFC 9000 section 8.1.2: a client accepts one Retry, so another would
    // leave it waiting; the server closes instead, keeping no state.
    @Test
    public void invalidRetryTokenIsRefused() throws Exception {
        lb.serverFactory.setRequireRetry(true);
        // hold back the Initials that answer the Retry
        final List<byte[]> answers = new ArrayList<byte[]>();
        lb.filter = new QuicLoopback.Filter() {
            @Override
            public boolean deliver(boolean toServer, int index, byte[] datagram) {
                if (!toServer || LongHeaderCodec.parsePrefix(datagram).getToken().length == 0) {
                    return true;
                }
                answers.add(datagram);
                return false;
            }
        };
        start();
        QuicConnection connection = QuicForger.clientConnection(lb.clientEngine);
        lb.pump();
        // present its token from an address it was not sealed for
        lb.clientSource = new InetSocketAddress("127.0.0.2", 50001);
        lb.filter = null;
        lb.injectToServer(answers.get(0));
        lb.pump();
        assertNull(server.conn);
        assertNotNull(connection);
        assertEquals(INVALID_TOKEN, closeCode(connection));
    }

    // A token that is not a Retry token counts as none.
    @Test
    public void unrecognisedTokenGetsARetry() throws Exception {
        lb.serverFactory.setRequireRetry(true);
        start();
        lb.pump();
        byte[] junk = new byte[48];
        junk[0] = 0x7f;
        assertRetried(junk, "127.0.0.1", 1);
    }

    // Delivers a first Initial carrying a token, from an address. Its
    // payload is not protected: whether a connection is made for it is
    // decided on the header.
    private byte[] present(byte[] token, String address, int version) throws Exception {
        byte[] dcid = new byte[] { 9, 8, 7, 6, 5, 4, 3, 2 };
        byte[] header = LongHeaderCodec.build(LongHeaderCodec.TYPE_INITIAL, version, dcid, new byte[8], token, 0, 4,
                1200);
        byte[] datagram = new byte[header.length + 1200];
        System.arraycopy(header, 0, datagram, 0, header.length);
        server.conn = null;
        lb.clientSource = new InetSocketAddress(address, 50009);
        int before = lb.toClientLog.size();
        lb.injectToServer(datagram);
        return lb.toClientLog.size() > before ? lb.toClientLog.get(before) : null;
    }

    private void assertRetried(byte[] token, String address, int version) throws Exception {
        byte[] reply = present(token, address, version);
        assertNotNull(reply);
        assertEquals(LongHeaderCodec.TYPE_RETRY, LongHeaderCodec.parsePrefix(reply).getPacketType());
        assertNull(server.conn);
    }

    private void assertValidated() throws Exception {
        assertNotNull("no connection was made", server.conn);
        assertTrue(((Boolean) QuicForger.field(server.conn, "addressValidated")).booleanValue());
    }

    @Test
    public void serverIssuesATokenThatSkipsRetry() throws Exception {
        lb.serverFactory.setRequireRetry(true);
        start();
        lb.pump();
        byte[] token = client.conn.receivedNewToken;
        assertNotNull("no NEW_TOKEN arrived", token);
        assertEquals(2, token[0]);
        present(token, "127.0.0.1", 1);
        assertValidated();
    }

    @Test
    public void tokenForAnotherAddressCountsAsNone() throws Exception {
        lb.serverFactory.setRequireRetry(true);
        start();
        lb.pump();
        byte[] token = client.conn.receivedNewToken;
        assertNotNull("no NEW_TOKEN arrived", token);
        assertRetried(token, "127.0.0.2", 1);
    }

    @Test
    public void tokenLiftsTheAmplificationLimitWithoutRetry() throws Exception {
        start();
        lb.pump();
        byte[] token = client.conn.receivedNewToken;
        assertNotNull("no NEW_TOKEN arrived", token);
        present(token, "127.0.0.1", 1);
        assertValidated();
    }

    @Test
    public void lostTokenIsSentAgain() throws Exception {
        start();
        lb.pump();
        client.conn.receivedNewToken = null;
        long packetNumber = ((Long) QuicForger.field(server.conn, "newTokenPacketNumber")).longValue();
        java.lang.reflect.Method requeue = QuicConnection.class.getDeclaredMethod("requeueLostPacket",
                EncryptionLevel.class, long.class);
        requeue.setAccessible(true);
        requeue.invoke(server.conn, EncryptionLevel.ONE_RTT, Long.valueOf(packetNumber));
        // as after any loss, the next flush sends what was requeued
        QuicForger.invoke(server.conn, "flush");
        lb.pump();
        assertNotNull(client.conn.receivedNewToken);
    }

    @Test
    public void newAddressIsSentATokenOfItsOwn() throws Exception {
        lb.serverFactory.setRequireRetry(true);
        start();
        lb.pump();
        client.conn.receivedNewToken = null;
        lb.clientSource = new InetSocketAddress("127.0.0.2", 50001);
        client.conn.openStream(new Rec()).send(ByteBuffer.wrap(new byte[10]));
        lb.pump();
        byte[] token = client.conn.receivedNewToken;
        assertNotNull("no NEW_TOKEN followed the move", token);
        present(token, "127.0.0.2", 1);
        assertValidated();
    }

    @Test
    public void noTokenWhenTheLifetimeIsZero() throws Exception {
        lb.serverFactory.setNewTokenLifetimeMs(0);
        start();
        lb.pump();
        assertNull(client.conn.receivedNewToken);
    }

    // Tokens would let a client's own choice of connection ID create state,
    // which QUIC-LB requires Retry to prevent.
    @Test
    public void noTokenWithQuicLb() throws Exception {
        lb.serverFactory.setRequireRetry(true);
        lb.serverFactory.setQuicLbConfig(new QuicLbConfig(0, new byte[] { 1, 2, 3 }, 4, new byte[16], true));
        start();
        lb.pump();
        assertTrue(client.conn.isEstablished());
        assertNull(client.conn.receivedNewToken);
    }
}
