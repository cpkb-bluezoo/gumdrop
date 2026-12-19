/*
 * QuicLoopbackMtuTest.java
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

import java.net.InetSocketAddress;
import java.net.SocketOption;
import java.net.StandardProtocolFamily;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;

import java.util.List;
import java.util.Map;
import org.bluezoo.gumdrop.telemetry.LogRecord;
import org.bluezoo.gumdrop.telemetry.TelemetryConfig;
import org.bluezoo.gumdrop.testsupport.FlatJson;
import org.junit.After;
import org.junit.Test;

import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.quic.QuicLoopbackScenariosTest.ConnCapture;
import org.bluezoo.gumdrop.quic.QuicLoopbackScenariosTest.Rec;
import org.bluezoo.gumdrop.quic.recovery.LossDetector;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Path MTU discovery over an in-memory path of a chosen MTU (RFC 9000
 * section 14.3).
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class QuicLoopbackMtuTest {

    private final QuicLoopback lb;
    private final ConnCapture server = new ConnCapture();
    private final ConnCapture client = new ConnCapture();

    public QuicLoopbackMtuTest() throws Exception {
        lb = new QuicLoopback();
    }

    @After
    public void clearTickets() {
        SessionTicketCache.clear();
    }

    private void connect(int mtu) throws Exception {
        lb.mtu = mtu;
        lb.mtuProbing = true;
        lb.startFactories();
        lb.startServer(server);
        lb.startClient(null, client);
        lb.pump();
        assertTrue(client.conn.isEstablished());
    }

    private static int datagramSize(QuicConnection conn) throws Exception {
        return ((Integer) QuicForger.field(conn, "datagramSize")).intValue();
    }

    // Small writes and their acknowledgements, so that lost probes are
    // noticed and the search goes on.
    private void traffic(int rounds) throws Exception {
        Endpoint stream = client.conn.openStream(new Rec());
        for (int i = 0; i < rounds; i++) {
            stream.send(ByteBuffer.wrap(new byte[10]));
            lb.pump();
            QuicForger.invoke(server.conn, "onAckTimeout");
            lb.pump();
        }
    }

    private static int largest(QuicLoopback pair, int from) {
        int largest = 0;
        for (int i = from; i < pair.toServerLog.size(); i++) {
            largest = Math.max(largest, pair.toServerLog.get(i).length);
        }
        return largest;
    }

    @Test
    public void largerSizeIsFoundAndUsed() throws Exception {
        connect(65535);
        assertEquals(1452, datagramSize(client.conn));
        assertEquals(1452, datagramSize(server.conn));
        int before = lb.toServerLog.size();
        client.conn.openStream(new Rec()).send(ByteBuffer.wrap(new byte[10000]));
        lb.pump();
        // the budget allows for a longer packet number than is used
        int sent = largest(lb, before);
        assertTrue("sent " + sent, sent > 1440 && sent <= 1452);
    }

    @Test
    public void narrowerPathIsFoundWithoutTakingItForCongestion() throws Exception {
        connect(1350);
        traffic(100);
        int size = datagramSize(client.conn);
        assertTrue("settled on " + size, size <= 1350 && size > 1330);
        LossDetector detector = (LossDetector) QuicForger.field(client.conn, "lossDetector");
        assertEquals(Long.MAX_VALUE, detector.getCongestionController().getSsthresh());
    }

    @Test
    public void baseSizeIsKeptWhereNothingLargerGetsThrough() throws Exception {
        connect(1200);
        traffic(100);
        assertEquals(1200, datagramSize(client.conn));
    }

    @Test
    public void newAddressStartsAgainFromTheBase() throws Exception {
        connect(65535);
        assertEquals(1452, datagramSize(server.conn));
        lb.mtu = 1200;
        lb.clientSource = new InetSocketAddress("127.0.0.2", 50001);
        client.conn.openStream(new Rec()).send(ByteBuffer.wrap(new byte[10]));
        lb.pump();
        assertEquals(1200, datagramSize(server.conn));
    }

    @Test
    public void socketsSendWithDontFragment() throws Exception {
        DatagramChannel channel = DatagramChannel.open(StandardProtocolFamily.INET);
        try {
            SocketOption<?> option = null;
            for (SocketOption<?> supported : channel.supportedOptions()) {
                if ("IP_DONTFRAGMENT".equals(supported.name())) {
                    option = supported;
                }
            }
            if (option != null) {
                new QuicTransportFactory().configureSocket(channel);
                assertEquals(Boolean.TRUE, channel.getOption(option));
            }
        } finally {
            channel.close();
        }
    }

    // Sends a large amount, firing the timers that a lossy path needs.
    private Rec bulk(int length) throws Exception {
        client.conn.openStream(new Rec()).send(ByteBuffer.wrap(new byte[length]));
        for (int i = 0; i < 200; i++) {
            lb.pump();
            QuicForger.invoke(client.conn, "onLossDetectionTimeout");
            lb.pump();
            QuicForger.invoke(server.conn, "onAckTimeout");
        }
        lb.pump();
        assertTrue("nothing arrived", !server.bidi.recs.isEmpty());
        return server.bidi.recs.get(0);
    }

    @Test
    public void aPathThatShrinksToTheBaseStillDelivers() throws Exception {
        connect(65535);
        lb.mtu = 1200;
        assertEquals(30000, bulk(30000).bytes);
        assertEquals(1200, datagramSize(client.conn));
    }

    @Test
    public void aPathThatShrinksIsSearchedAgain() throws Exception {
        connect(65535);
        lb.mtu = 1350;
        assertEquals(30000, bulk(30000).bytes);
        traffic(100);
        int size = datagramSize(client.conn);
        assertTrue("settled on " + size, size <= 1350 && size > 1330);
    }

    @Test
    public void someLostFullDatagramsAreNotABlackHole() throws Exception {
        connect(65535);
        final int[] dropped = new int[1];
        lb.filter = new QuicLoopback.Filter() {
            @Override
            public boolean deliver(boolean toServer, int index, byte[] datagram) {
                if (toServer && datagram.length > 1200 && dropped[0] < 4) {
                    dropped[0]++;
                    return false;
                }
                return true;
            }
        };
        assertEquals(30000, bulk(30000).bytes);
        assertEquals(1452, datagramSize(client.conn));
    }

    @Test
    public void aRefusedSendRulesTheSizeOutAtOnce() throws Exception {
        lb.refuseAbove = 1350;
        connect(65535);
        int size = datagramSize(client.conn);
        assertTrue("settled on " + size, size <= 1350 && size > 1330);
    }

    @Test
    public void probingCanBeTurnedOff() throws Exception {
        lb.clientFactory.setPathMtuDiscoveryEnabled(false);
        connect(65535);
        assertEquals(1200, datagramSize(client.conn));
        assertEquals("the server still probes", 1452, datagramSize(server.conn));
    }

    @Test
    public void theNewSizeIsLogged() throws Exception {
        QuicLoopbackQlogTest.Capture capture = new QuicLoopbackQlogTest.Capture();
        TelemetryConfig config = new TelemetryConfig();
        config.exporter(capture);
        lb.clientFactory.setTelemetryConfig(config);
        connect(65535);
        List<LogRecord> records = capture.named("client", "quic:mtu_updated");
        assertEquals(1, records.size());
        Map<String, String> data = FlatJson.flatten(records.get(0).getBody());
        assertEquals("1200", data.get("old"));
        assertEquals("1452", data.get("new"));
    }
}
