/*
 * QuicLoopbackMigrationTest.java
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
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with gumdrop. If not, see <http://www.gnu.org/licenses/>.
 */

package org.bluezoo.gumdrop.quic;

import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.Test;

import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.quic.frame.QuicFrameWriter;
import org.bluezoo.gumdrop.quic.recovery.CongestionController;
import org.bluezoo.gumdrop.quic.recovery.LossDetector;

import static org.junit.Assert.*;

/**
 * Which packets may move a connection to another path (RFC 9000 section 9).
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class QuicLoopbackMigrationTest {

    private static final InetSocketAddress ORIGINAL = QuicLoopback.CLIENT_ADDRESS;
    private static final InetSocketAddress OTHER = new InetSocketAddress("127.0.0.1", 50001);

    private QuicLoopbackFramesTest.Fixture f;
    private Endpoint stream;

    /** Tickets cached by other tests would seed remembered transport parameters. */
    @Before
    public void connect() throws Exception {
        SessionTicketCache.clear();
        f = QuicLoopbackFramesTest.Fixture.create();
        stream = f.client.conn.openStream(new QuicLoopbackScenariosTest.Rec());
        send();
        f.lb.pump();
    }

    private void send() {
        stream.send(ByteBuffer.wrap(new byte[10]));
    }

    private Map<?, ?> attempts(QuicConnection connection) throws Exception {
        return (Map<?, ?>) QuicForger.field(connection, "pathValidationAttempts");
    }

    private static final class Hold implements QuicLoopback.Filter {
        final List<byte[]> held = new ArrayList<byte[]>();
        private int pass;

        Hold(int pass) {
            this.pass = pass;
        }

        @Override
        public boolean deliver(boolean toServer, int index, byte[] datagram) {
            if (!toServer) {
                return true;
            }
            if (pass > 0) {
                pass--;
                return true;
            }
            held.add(datagram);
            return false;
        }
    }

    private byte[] pathChallenge(long packetNumber) throws Exception {
        ByteBuffer b = f.buf();
        QuicFrameWriter.writePathChallenge(b, new byte[] {1, 2, 3, 4, 5, 6, 7, 8});
        b.flip();
        return QuicForger.forge(f.client.conn, f.server.conn, packetNumber, b);
    }

    // RFC 9000 section 9.2: a packet with only probing frames does not
    // move the connection, even once the probed path is validated.
    @Test
    public void probingPacketDoesNotMoveThePath() throws Exception {
        // only the client's PATH_RESPONSE gets through, not what follows it
        f.lb.filter = new Hold(1);
        f.lb.clientSource = OTHER;
        f.lb.injectToServer(pathChallenge(50));
        f.lb.pump();
        assertEquals(ORIGINAL, f.server.conn.getRemoteAddress());
    }

    @Test
    public void dataAfterAProbeMovesThePath() throws Exception {
        f.lb.filter = new Hold(1);
        f.lb.clientSource = OTHER;
        f.lb.injectToServer(pathChallenge(50));
        f.lb.pump();
        f.lb.filter = null;
        ByteBuffer b = f.buf();
        QuicFrameWriter.writePing(b);
        b.flip();
        f.lb.injectToServer(QuicForger.forge(f.client.conn, f.server.conn, 51, b));
        f.lb.pump();
        assertEquals(OTHER, f.server.conn.getRemoteAddress());
    }

    // RFC 9000 section 9.3: only the highest-numbered packet moves it.
    @Test
    public void reorderedPacketDoesNotMoveThePath() throws Exception {
        Hold hold = new Hold(0);
        f.lb.filter = hold;
        send();
        f.lb.filter = null;
        send();
        f.lb.pump();
        // only the answer to the challenge follows from the other address:
        // anything newer from there would be a real move
        f.lb.filter = new Hold(1);
        f.lb.clientSource = OTHER;
        f.lb.injectToServer(hold.held.get(0));
        f.lb.pump();
        assertEquals(ORIGINAL, f.server.conn.getRemoteAddress());
    }

    @Test
    public void returningBeforeValidationStaysPut() throws Exception {
        Hold hold = new Hold(1);
        f.lb.filter = hold;
        f.lb.clientSource = OTHER;
        send();
        f.lb.pump();
        assertFalse("the client answered the challenge", hold.held.isEmpty());
        List<byte[]> answers = new ArrayList<byte[]>(hold.held);
        f.lb.filter = null;
        f.lb.clientSource = ORIGINAL;
        send();
        f.lb.pump();
        f.lb.clientSource = OTHER;
        f.lb.injectToServer(answers.get(0));
        assertEquals(ORIGINAL, f.server.conn.getRemoteAddress());
    }

    // RFC 9000 section 8.2.3: a matching response validates the path,
    // whatever else arrived from there while it was awaited, as happens
    // when a NAT rebinds with data in flight.
    @Test
    public void moreDataBeforeTheResponseStillValidatesThePath() throws Exception {
        // only the data gets through, not the client's answer
        Hold hold = new Hold(1);
        f.lb.filter = hold;
        f.lb.clientSource = OTHER;
        send();
        f.lb.pump();
        assertEquals(OTHER, f.server.conn.getRemoteAddress());
        assertFalse("the client answered the challenge", hold.held.isEmpty());
        f.lb.filter = null;
        send();
        f.lb.pump();
        for (byte[] datagram : new ArrayList<byte[]>(hold.held)) {
            f.lb.injectToServer(datagram);
        }
        f.lb.pump();
        assertEquals(OTHER, f.server.conn.getRemoteAddress());
        assertEquals(Boolean.TRUE, QuicForger.field(f.server.conn, "addressValidated"));
    }

    // RFC 9000 section 9: a client discards packets from a server address
    // it does not know.
    @Test
    public void clientIgnoresUnknownServerAddress() throws Exception {
        ByteBuffer b = f.buf();
        QuicFrameWriter.writePing(b);
        b.flip();
        byte[] ping = QuicForger.forge(f.server.conn, f.client.conn, 50, b);
        int before = f.lb.sentToServer;
        f.lb.clientEngine.receivePathDatagram(ping, new InetSocketAddress("127.0.0.1", 50002));
        assertEquals(before, f.lb.sentToServer);
        assertTrue(attempts(f.client.conn).isEmpty());
    }

    // RFC 9000 section 9.3: the server sends to the new address while it
    // validates it, not only once it has.
    @Test
    public void serverSendsToTheNewAddressAtOnce() throws Exception {
        moveWithoutAnswering();
        assertEquals(OTHER, f.server.conn.getRemoteAddress());
    }

    // RFC 9000 section 9.3.1: until then, at most three times the bytes
    // received from there.
    @Test
    public void unvalidatedAddressIsLimitedToThreeTimes() throws Exception {
        int received = moveWithoutAnswering();
        f.server.bidi.recs.get(0).endpoint.send(ByteBuffer.wrap(new byte[5000]));
        f.lb.pump();
        int sent = sentTo(OTHER);
        assertTrue("nothing sent to the new address", sent > 0);
        assertTrue("sent " + sent + " having received " + received, sent <= 3 * received);
    }

    @Test
    public void failedValidationRevertsToTheOldAddress() throws Exception {
        moveWithoutAnswering();
        assertEquals(OTHER, f.server.conn.getRemoteAddress());
        // the clock passes the attempt's deadline
        f.server.conn.clockOffsetMillis += 3600000L;
        QuicForger.invoke(f.server.conn, "onPathValidationTimeout",
                new QuicConnection.PathKey(f.lb.serverEngine.getPrimaryPath(), OTHER));
        assertEquals(ORIGINAL, f.server.conn.getRemoteAddress());
    }

    // RFC 9000 section 9.3.3
    @Test
    public void previousPathIsChallenged() throws Exception {
        int before = sentTo(ORIGINAL);
        moveWithoutAnswering();
        assertTrue(sentTo(ORIGINAL) > before);
    }

    // RFC 9000 section 9.3.3: a copy of a genuine packet forwarded from
    // another address first does not keep the connection there, since the
    // challenge on the old path makes the peer send something newer.
    @Test
    public void forwardedCopyDoesNotKeepTheConnection() throws Exception {
        Hold hold = new Hold(0);
        f.lb.filter = hold;
        send();
        f.lb.filter = null;
        f.lb.clientSource = OTHER;
        f.lb.injectToServer(hold.held.get(0));
        f.lb.clientSource = ORIGINAL;
        f.lb.pump();
        assertEquals(ORIGINAL, f.server.conn.getRemoteAddress());
    }

    // A lost challenge must be repeatable within that limit (section
    // 8.2.1 asks for 1200 bytes only where the limit permits them).
    @Test
    public void lostChallengeIsRepeatedWithinTheLimit() throws Exception {
        moveWithoutAnswering();
        int before = sentTo(OTHER);
        QuicForger.invoke(f.server.conn, "onPathValidationTimeout",
                new QuicConnection.PathKey(f.lb.serverEngine.getPrimaryPath(), OTHER));
        assertTrue("the challenge was not repeated", sentTo(OTHER) > before);
    }

    // RFC 9000 section 9.4: what was measured on the old path does not
    // describe a new one.
    @Test
    public void newAddressStartsTheRttAgain() throws Exception {
        long before = manyRttSamples();
        moveTo(new InetSocketAddress("127.0.0.2", 50001));
        assertTrue(rttSamples() < before);
    }

    // ... unless only the port changed, as when a NAT rebinds.
    @Test
    public void newPortKeepsTheRtt() throws Exception {
        long before = manyRttSamples();
        CongestionController window = detector().getCongestionController();
        long initial = window.getCongestionWindow();
        window.onCongestionEvent(1, 2);
        long reduced = window.getCongestionWindow();
        assertTrue(reduced < initial);
        moveTo(OTHER);
        assertTrue(rttSamples() >= before);
        assertTrue("the window was reset", window.getCongestionWindow() < initial);
    }

    private long manyRttSamples() throws Exception {
        for (int i = 0; i < 20; i++) {
            f.server.bidi.recs.get(0).endpoint.send(ByteBuffer.wrap(new byte[10]));
            f.lb.pump();
            QuicForger.invoke(f.client.conn, "onAckTimeout");
            f.lb.pump();
        }
        long samples = rttSamples();
        assertTrue("only " + samples + " samples", samples >= 10);
        return samples;
    }

    private long rttSamples() throws Exception {
        return detector().getRttEstimator().getSampleCount();
    }

    private LossDetector detector() throws Exception {
        return (LossDetector) QuicForger.field(f.server.conn, "lossDetector");
    }

    private void moveTo(InetSocketAddress address) throws Exception {
        f.lb.clientSource = address;
        send();
        f.lb.pump();
        assertEquals(address, f.server.conn.getRemoteAddress());
    }

    // Moves the client, letting only its first packet from the new address
    // arrive; returns that packet's size.
    private int moveWithoutAnswering() throws Exception {
        Hold hold = new Hold(1);
        int before = f.lb.toServerLog.size();
        f.lb.filter = hold;
        f.lb.clientSource = OTHER;
        send();
        int received = f.lb.toServerLog.get(before).length;
        f.lb.pump();
        return received;
    }

    private int sentTo(InetSocketAddress destination) {
        int total = 0;
        for (int i = 0; i < f.lb.toClientLog.size(); i++) {
            if (destination.equals(f.lb.toClientDestinations.get(i))) {
                total += f.lb.toClientLog.get(i).length;
            }
        }
        return total;
    }
}
