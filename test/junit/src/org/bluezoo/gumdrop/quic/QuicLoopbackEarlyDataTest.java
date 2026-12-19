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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.quic.QuicLoopbackScenariosTest.Acceptor;
import org.bluezoo.gumdrop.quic.QuicLoopbackScenariosTest.Rec;
import org.junit.After;
import org.junit.Test;

/**
 * Session tickets and 0-RTT early data between an in-memory client and
 * server (RFC 9001 section 4.6). The server factory supplies its own ticket
 * keys, so no test-side key installation is needed.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class QuicLoopbackEarlyDataTest {

    @After
    public void clearTickets() {
        SessionTicketCache.clear();
    }

    /** Server side: records the accepted connection and its stream acceptor. */
    private static final class TicketingServer implements QuicEngine.ConnectionAcceptedHandler {
        final Acceptor bidi = new Acceptor();
        QuicConnection conn;

        @Override
        public void connectionAccepted(QuicConnection connection) {
            conn = connection;
            connection.setStreamAcceptHandler(bidi);
        }
    }

    private static void firstConnection(QuicLoopback lb) throws Exception {
        lb.serverFactory.setEarlyDataEnabled(true);
        lb.clientFactory.setEarlyDataEnabled(true);
        lb.startFactories();
        lb.startServer(new TicketingServer());
        lb.startClient(null, new QuicLoopbackScenariosTest.ConnCapture());
        lb.pump();
        lb.pump();
    }

    private static final class Early implements QuicEngine.EarlyDataHandler {
        final List<QuicConnection> ready = new ArrayList<QuicConnection>();
        final Rec stream = new Rec();

        @Override
        public void earlyDataReady(QuicConnection connection) {
            ready.add(connection);
            Endpoint e = connection.openStream(stream);
            if (e != null) {
                e.send(ByteBuffer.wrap(new byte[] {'h', 'i'}));
            }
        }
    }

    @Test
    public void ticketIsCachedAndZeroRttAccepted() throws Exception {
        QuicLoopback lb = new QuicLoopback();
        firstConnection(lb);
        assertNotNull(SessionTicketCache.get("localhost", 4433));

        // Second connection to a new engine of the same factory, so the
        // factory's ticket keys are shared with the first.
        TicketingServer server = new TicketingServer();
        lb.startServer(server);
        Early early = new Early();
        QuicLoopbackScenariosTest.ConnCapture client = new QuicLoopbackScenariosTest.ConnCapture();
        lb.startClientEarly(client, early);
        lb.pump();
        assertEquals(1, early.ready.size());
        assertTrue(client.conn.isEstablished());
        assertEquals(1, server.bidi.recs.size());
        assertEquals("hi", server.bidi.recs.get(0).data.toString());
        assertTrue(client.conn.getSecurityInfo().isEarlyDataAccepted());
    }

    // Early data larger than one datagram: every datagram of it goes out in
    // the first flight, up to the congestion window, not one per
    // acknowledgement. flush stopped after the first datagram that held
    // only 0-RTT stream data (it continued for 1-RTT and for handshake
    // data), so the runner's zerortt case, which wants most of 40 requests
    // in 0-RTT packets, saw a quarter of them.
    @Test
    public void largeEarlyDataLeavesInTheFirstFlight() throws Exception {
        QuicLoopback lb = new QuicLoopback();
        firstConnection(lb);
        assertNotNull(SessionTicketCache.get("localhost", 4433));

        TicketingServer server = new TicketingServer();
        lb.startServer(server);
        final int payload = 8000;
        QuicEngine.EarlyDataHandler big = new QuicEngine.EarlyDataHandler() {
            @Override
            public void earlyDataReady(QuicConnection connection) {
                Endpoint e = connection.openStream(new Rec());
                e.send(ByteBuffer.wrap(new byte[payload]));
            }
        };
        int before = lb.toServerLog.size();
        QuicLoopbackScenariosTest.ConnCapture client = new QuicLoopbackScenariosTest.ConnCapture();
        lb.startClientEarly(client, big);
        // nothing delivered yet: this is all the client sends before any reply
        int bytes = 0;
        for (int i = before; i < lb.toServerLog.size(); i++) {
            bytes += lb.toServerLog.get(i).length;
        }
        assertTrue("the first flight carried " + bytes + " bytes of an 8000 byte request",
                bytes >= payload);
    }

    // A Retry makes the server discard what the client sent before it,
    // 0-RTT packets included. The client must send that early data again
    // as 0-RTT, the keys being unchanged, not wait for the loss to be
    // noticed and send it at 1-RTT after the handshake: the runner counts
    // 1-RTT bytes against the case and lsquic, which answers a
    // ClientHello split over two datagrams with a Retry, failed it.
    @Test
    public void earlyDataLostToARetryIsSentAgainAsZeroRtt() throws Exception {
        QuicLoopback lb = new QuicLoopback();
        firstConnection(lb);
        assertNotNull(SessionTicketCache.get("localhost", 4433));
        // the token from that connection would spare this one the Retry
        lb.clientFactory.setTokenStore(null);

        QuicLoopbackQlogTest.Capture capture = new QuicLoopbackQlogTest.Capture();
        org.bluezoo.gumdrop.telemetry.TelemetryConfig config = new org.bluezoo.gumdrop.telemetry.TelemetryConfig();
        config.exporter(capture);
        lb.clientFactory.setTelemetryConfig(config);
        lb.serverFactory.setRequireRetry(true);
        TicketingServer server = new TicketingServer();
        lb.startServer(server);
        final int payload = 8000;
        QuicEngine.EarlyDataHandler big = new QuicEngine.EarlyDataHandler() {
            @Override
            public void earlyDataReady(QuicConnection connection) {
                Endpoint e = connection.openStream(new Rec());
                e.send(ByteBuffer.wrap(new byte[payload]));
            }
        };
        QuicLoopbackScenariosTest.ConnCapture client = new QuicLoopbackScenariosTest.ConnCapture();
        lb.startClientEarly(client, big);
        lb.pump();
        lb.pump();
        assertTrue(client.conn.isEstablished());

        assertTrue("the server sent a Retry", (Boolean) QuicForger.field(client.conn, "retryProcessed"));
        long zeroRtt = 0;
        long oneRtt = 0;
        for (org.bluezoo.gumdrop.telemetry.LogRecord r : capture.named("client", "quic:packet_sent")) {
            java.util.Map<String, String> p = org.bluezoo.gumdrop.testsupport.FlatJson.flatten(r.getBody());
            long length = Long.parseLong(p.get("raw.length"));
            if ("0RTT".equals(p.get("header.packet_type"))) {
                zeroRtt += length;
            } else if ("1RTT".equals(p.get("header.packet_type"))) {
                oneRtt += length;
            }
        }
        assertTrue("the early data went out twice as 0-RTT: " + zeroRtt, zeroRtt >= payload * 18L / 10);
        assertTrue("and little of it at 1-RTT: " + oneRtt, oneRtt < payload / 2);
    }

    @Test
    public void rejectedZeroRttIsResentAtOneRtt() throws Exception {
        firstConnection(new QuicLoopback());
        assertNotNull(SessionTicketCache.get("localhost", 4433));

        QuicLoopback lb = new QuicLoopback();
        lb.serverFactory.setEarlyDataEnabled(true);
        lb.clientFactory.setEarlyDataEnabled(true);
        lb.startFactories();
        // A server factory with different ticket keys cannot open the ticket.
        TicketingServer server = new TicketingServer();
        lb.startServer(server);
        Early early = new Early();
        QuicLoopbackScenariosTest.ConnCapture client = new QuicLoopbackScenariosTest.ConnCapture();
        lb.startClientEarly(client, early);
        lb.pump();
        lb.pump();
        assertEquals(1, early.ready.size());
        assertTrue(client.conn.isEstablished());
        assertFalse(client.conn.getSecurityInfo().isEarlyDataAccepted());
        assertEquals(1, server.bidi.recs.size());
        assertEquals("hi", server.bidi.recs.get(0).data.toString());
    }

    @Test
    public void ticketResumesWithoutEarlyData() throws Exception {
        QuicLoopback lb = new QuicLoopback();
        lb.startFactories();
        lb.startServer(new TicketingServer());
        QuicLoopbackScenariosTest.ConnCapture first = new QuicLoopbackScenariosTest.ConnCapture();
        lb.startClient(null, first);
        lb.pump();
        lb.pump();
        assertFalse(first.conn.getSecurityInfo().isSessionResumed());
        assertNotNull(SessionTicketCache.get("localhost", 4433));

        TicketingServer server = new TicketingServer();
        lb.startServer(server);
        QuicLoopbackScenariosTest.ConnCapture second = new QuicLoopbackScenariosTest.ConnCapture();
        lb.startClient(null, second);
        lb.pump();
        lb.pump();
        assertTrue(second.conn.isEstablished());
        assertTrue(second.conn.getSecurityInfo().isSessionResumed());
        assertTrue(server.conn.getSecurityInfo().isSessionResumed());
        assertFalse(second.conn.getSecurityInfo().isEarlyDataAccepted());
    }
}
