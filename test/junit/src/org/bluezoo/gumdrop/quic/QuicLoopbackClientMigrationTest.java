/*
 * QuicLoopbackClientMigrationTest.java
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

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.After;
import org.junit.Test;

import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.quic.QuicLoopbackScenariosTest.ConnCapture;
import org.bluezoo.gumdrop.quic.QuicLoopbackScenariosTest.Rec;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * An application moving its connection to another local address (RFC 9000
 * section 9).
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class QuicLoopbackClientMigrationTest {

    private static final InetSocketAddress ELSEWHERE = new InetSocketAddress("127.0.0.1", 50007);

    private final QuicLoopback lb;
    private final ConnCapture server = new ConnCapture();
    private final ConnCapture client = new ConnCapture();
    private final Outcome outcome = new Outcome();
    private Endpoint stream;

    private static final class Outcome implements QuicMigrationHandler {
        final List<SocketAddress> migrated = new ArrayList<SocketAddress>();
        final List<IOException> failed = new ArrayList<IOException>();

        @Override
        public void migrated(SocketAddress localAddress) {
            migrated.add(localAddress);
        }

        @Override
        public void migrationFailed(IOException cause) {
            failed.add(cause);
        }
    }

    public QuicLoopbackClientMigrationTest() throws Exception {
        lb = new QuicLoopback();
    }

    @After
    public void clearTickets() {
        SessionTicketCache.clear();
    }

    private void connect() throws Exception {
        lb.startFactories();
        lb.startServer(server);
        lb.startClient(null, client);
        lb.pump();
        assertTrue(client.conn.isEstablished());
        stream = client.conn.openStream(new Rec());
        send();
    }

    private void send() throws Exception {
        stream.send(ByteBuffer.wrap(new byte[10]));
        lb.pump();
        QuicForger.invoke(server.conn, "onAckTimeout");
        lb.pump();
    }

    private int received() {
        return server.bidi.recs.get(0).bytes;
    }

    private static byte[] connectionId(byte[] datagram, int length) {
        return Arrays.copyOfRange(datagram, 1, 1 + length);
    }

    private void refused() throws Exception {
        try {
            client.conn.migrate(ELSEWHERE, outcome);
            fail("migration started");
        } catch (IllegalStateException expected) {
            assertTrue(outcome.failed.isEmpty());
        }
    }

    @Test
    public void connectionMovesToTheNewAddress() throws Exception {
        connect();
        byte[] used = (byte[]) QuicForger.field(client.conn, "peerConnectionId");
        int before = lb.toServerLog.size();
        client.conn.migrate(ELSEWHERE, outcome);
        lb.pump();
        assertEquals(1, outcome.migrated.size());
        assertEquals(ELSEWHERE, outcome.migrated.get(0));
        assertEquals(ELSEWHERE, server.conn.getRemoteSocketAddress());
        int first = before;
        while (!lb.toServerSources.get(first).equals(ELSEWHERE)) {
            first++;
        }
        assertFalse("connection ID reused on the new path",
                Arrays.equals(used, connectionId(lb.toServerLog.get(first), used.length)));
        for (int i = first; i < lb.toServerLog.size(); i++) {
            if (lb.toServerSources.get(i).equals(ELSEWHERE)) {
                assertFalse("connection ID reused on the new path",
                        Arrays.equals(used, connectionId(lb.toServerLog.get(i), used.length)));
            }
        }
        before = lb.toServerLog.size();
        send();
        assertEquals(20, received());
        assertEquals(ELSEWHERE, lb.toServerSources.get(before));
    }

    @Test
    public void theOldPathIsUsedUntilTheNewOneIsValidated() throws Exception {
        connect();
        lb.deadAddress = ELSEWHERE;
        client.conn.migrate(ELSEWHERE, outcome);
        lb.pump();
        send();
        assertEquals(20, received());
        assertEquals(QuicLoopback.CLIENT_ADDRESS, server.conn.getRemoteSocketAddress());
        assertTrue(outcome.migrated.isEmpty());
        assertTrue(outcome.failed.isEmpty());
    }

    @Test
    public void aPathThatDoesNotAnswerIsGivenUp() throws Exception {
        connect();
        lb.deadAddress = ELSEWHERE;
        client.conn.migrate(ELSEWHERE, outcome);
        lb.pump();
        Map<?, ?> attempts = (Map<?, ?>) QuicForger.field(client.conn, "pathValidationAttempts");
        QuicForger.invoke(client.conn, "abandonMigrationValidation", attempts.keySet().iterator().next());
        assertEquals(1, outcome.failed.size());
        assertTrue(lb.closedPaths.contains(ELSEWHERE));
        send();
        assertEquals(20, received());
        // and it may be tried again
        lb.deadAddress = null;
        client.conn.migrate(ELSEWHERE, outcome);
        lb.pump();
        assertEquals(1, outcome.migrated.size());
    }

    @Test
    public void aPathLeftBehindIsClosed() throws Exception {
        connect();
        client.conn.migrate(ELSEWHERE, outcome);
        lb.pump();
        send();
        client.conn.migrate(new InetSocketAddress("127.0.0.1", 50008), outcome);
        lb.pump();
        assertEquals(2, outcome.migrated.size());
        assertTrue(lb.closedPaths.contains(ELSEWHERE));
        assertFalse(lb.closedPaths.contains(QuicLoopback.CLIENT_ADDRESS));
    }

    @Test
    public void closingEndsAMigrationInProgress() throws Exception {
        connect();
        lb.deadAddress = ELSEWHERE;
        client.conn.migrate(ELSEWHERE, outcome);
        client.conn.close();
        assertEquals(1, outcome.failed.size());
        outcome.failed.clear();
        refused();
    }

    @Test
    public void onlyOneMigrationAtATime() throws Exception {
        connect();
        lb.deadAddress = ELSEWHERE;
        client.conn.migrate(ELSEWHERE, outcome);
        refused();
    }

    @Test
    public void aServerDoesNotMigrate() throws Exception {
        connect();
        try {
            server.conn.migrate(ELSEWHERE, outcome);
            fail("migration started");
        } catch (IllegalStateException expected) {
            assertTrue(outcome.failed.isEmpty());
        }
    }

    @Test
    public void notBeforeTheHandshakeIsConfirmed() throws Exception {
        lb.startFactories();
        lb.startServer(server);
        lb.startClient(null, client);
        client.conn = QuicForger.clientConnection(lb.clientEngine);
        refused();
    }

    @Test
    public void notIfTheServerForbadeIt() throws Exception {
        lb.serverFactory.setDisableActiveMigration(true);
        connect();
        refused();
    }

    @Test
    public void notWithoutASpareConnectionId() throws Exception {
        connect();
        Object manager = QuicForger.field(client.conn, "connectionIdManager");
        List<?> peers = (List<?>) QuicForger.field(manager, "peers");
        // keep only the one in use, whose sequence number is zero
        while (peers.size() > 1) {
            peers.remove(peers.size() - 1);
        }
        refused();
    }

    @Test
    public void afterThePreferredAddressItIsAllowedAgain() throws Exception {
        lb.serverFactory.setDisableActiveMigration(true);
        lb.serverFactory.setPreferredAddress(QuicLoopback.SERVER_PREFERRED_ADDRESS, null);
        lb.clientFactory.setMigrateToPreferredAddress(true);
        lb.startFactories();
        lb.startServer(server);
        lb.enableServerPreferredAddress();
        lb.startClient(null, client);
        lb.pump();
        assertEquals(QuicLoopback.SERVER_PREFERRED_ADDRESS, client.conn.getRemoteSocketAddress());
        client.conn.migrate(ELSEWHERE, outcome);
        lb.pump();
        assertEquals(1, outcome.migrated.size());
    }
}
