/*
 * QuicEngineAdmissionTest.java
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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.util.Collections;
import java.util.List;

import org.bluezoo.gumdrop.util.CidrNetwork;
import org.bluezoo.gumdrop.Listener;
import org.bluezoo.gumdrop.dns.DoQListener;
import org.bluezoo.gumdrop.http.h3.Http3Listener;
import org.bluezoo.gumdrop.quic.QuicLoopbackScenariosTest.ConnCapture;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * A server {@link QuicEngine} applies its listener's admission rules to new
 * connections, as the TCP accept loop does.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class QuicEngineAdmissionTest {

    private final Http3Listener listener = new Http3Listener();
    private QuicLoopback lb;

    @Before
    public void createLoopback() throws Exception {
        lb = new QuicLoopback();
    }

    @After
    public void clearTickets() {
        SessionTicketCache.clear();
    }

    private ConnCapture startServer(boolean requireRetry) {
        ConnCapture server = new ConnCapture();
        lb.startFactories();
        lb.serverFactory.setListener(listener);
        lb.serverFactory.setRequireRetry(requireRetry);
        lb.startServer(server);
        return server;
    }

    private void connect() {
        SessionTicketCache.clear();
        lb.startClient(null, new ConnCapture());
        lb.pump();
    }

    private static List<CidrNetwork> loopbackNetwork() {
        return Collections.singletonList(new CidrNetwork("127.0.0.0/8"));
    }

    @Test
    public void blockedAddressGetsNoReply() throws Exception {
        listener.blockedNetworks(loopbackNetwork());
        ConnCapture server = startServer(false);
        connect();
        assertNull(server.conn);
        assertEquals(0, lb.toClientLog.size());
    }

    @Test
    public void blockedAddressIsNotSentARetry() throws Exception {
        listener.blockedNetworks(loopbackNetwork());
        ConnCapture server = startServer(true);
        connect();
        assertNull(server.conn);
        assertEquals(0, lb.toClientLog.size());
    }

    @Test
    public void addressOutsideTheAllowedNetworksIsRefused() throws Exception {
        listener.allowedNetworks(Collections.singletonList(new CidrNetwork("10.0.0.0/8")));
        ConnCapture server = startServer(false);
        connect();
        assertNull(server.conn);
    }

    @Test
    public void connectionLimitAppliesAndIsReleased() throws Exception {
        listener.maxConnections(1);
        ConnCapture server = startServer(true);
        connect();
        QuicConnection first = server.conn;
        assertNotNull(first);
        assertEquals(1, listener.getActiveConnectionCount());

        server.conn = null;
        connect();
        assertNull("over the limit", server.conn);

        first.abort();
        assertEquals(0, listener.getActiveConnectionCount());
        connect();
        assertNotNull(server.conn);
    }

    @Test
    public void perAddressLimitApplies() throws Exception {
        listener.maxConnectionsPerIP(1);
        ConnCapture server = startServer(false);
        connect();
        assertNotNull(server.conn);

        server.conn = null;
        connect();
        assertNull("same address over its limit", server.conn);

        lb.clientSource = new InetSocketAddress("127.0.0.2", 50000);
        connect();
        assertNotNull("another address has its own limit", server.conn);
    }

    @Test
    public void closingTheEngineReleasesItsConnections() throws Exception {
        startServer(false);
        connect();
        assertEquals(1, listener.getActiveConnectionCount());
        lb.serverEngine.close();
        assertEquals(0, listener.getActiveConnectionCount());
    }

    @Test
    public void quicListenersApplyTheirOwnRules() throws Exception {
        assertListenerWired(Http3Listener.class, new Http3Listener());
        assertListenerWired(DoQListener.class, new DoQListener());
    }

    private static void assertListenerWired(Class<?> type, Listener instance) throws Exception {
        Method create = type.getDeclaredMethod("createTransportFactory");
        create.setAccessible(true);
        QuicTransportFactory factory = (QuicTransportFactory) create.invoke(instance);
        assertSame(instance, factory.getListener());
    }
}
