/*
 * QuicEngineGroupTest.java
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
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.ProtocolHandler;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.StreamAcceptHandler;
import org.bluezoo.gumdrop.quic.QuicLoopbackScenariosTest.ConnCapture;
import org.bluezoo.gumdrop.quic.QuicLoopbackScenariosTest.Rec;
import org.bluezoo.gumdrop.testsupport.TestCertificates;
import org.junit.After;
import org.junit.Assume;
import org.junit.Test;

/**
 * Server engines sharing one address: connections are spread over their
 * loops, and a datagram reaching an engine that does not have its
 * connection is passed to the one that does.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class QuicEngineGroupTest {

    private static final int CLIENTS = 24;

    private final List<SelectorLoop> loops = new ArrayList<SelectorLoop>();

    @After
    public void stopLoops() throws Exception {
        for (SelectorLoop loop : loops) {
            loop.shutdown();
        }
        for (SelectorLoop loop : loops) {
            loop.join();
        }
        SessionTicketCache.clear();
    }

    private SelectorLoop startLoop(int index) {
        SelectorLoop loop = new SelectorLoop(index);
        loop.start();
        loops.add(loop);
        return loop;
    }

    private static QuicTransportFactory serverFactory() throws Exception {
        QuicTransportFactory factory = new QuicTransportFactory();
        factory.setServerCredentials(TestCertificates.ec256().credentials());
        factory.setApplicationProtocols("test");
        factory.setVerifyPeer(false);
        factory.start();
        return factory;
    }

    private static QuicTransportFactory clientFactory() {
        QuicTransportFactory factory = new QuicTransportFactory();
        factory.setApplicationProtocols("test");
        factory.setVerifyPeer(false);
        factory.setVerifyHostname(false);
        factory.setTokenStore(new InMemoryQuicTokenStore(64));
        factory.start();
        return factory;
    }

    private static int portOf(QuicEngine engine) {
        return ((InetSocketAddress) engine.getLocalAddress()).getPort();
    }

    private static boolean linux() {
        return System.getProperty("os.name").startsWith("Linux");
    }

    /** A client stream that sends one byte and counts down on the reply. */
    private static final class Ping implements ProtocolHandler {
        private final CountDownLatch answered;

        Ping(CountDownLatch answered) {
            this.answered = answered;
        }

        @Override
        public void connected(Endpoint endpoint) {
            endpoint.send(ByteBuffer.wrap(new byte[] {'q'}));
        }

        @Override
        public void receive(ByteBuffer data) {
            data.position(data.limit());
            answered.countDown();
        }

        @Override
        public void securityEstablished(SecurityInfo info) {
        }

        @Override
        public void disconnected() {
        }

        @Override
        public void error(Exception cause) {
        }
    }

    /** A server stream that answers whatever arrives. */
    private static final class Pong implements ProtocolHandler {
        private final Endpoint stream;

        Pong(Endpoint stream) {
            this.stream = stream;
        }

        @Override
        public void connected(Endpoint endpoint) {
        }

        @Override
        public void receive(ByteBuffer data) {
            data.position(data.limit());
            stream.send(ByteBuffer.wrap(new byte[] {'r'}));
        }

        @Override
        public void securityEstablished(SecurityInfo info) {
        }

        @Override
        public void disconnected() {
        }

        @Override
        public void error(Exception cause) {
        }
    }

    @Test
    public void connectionsAreSpreadOverTheLoops() throws Exception {
        Assume.assumeTrue(linux());
        final Set<Thread> serving = Collections.newSetFromMap(new ConcurrentHashMap<Thread, Boolean>());
        QuicEngine.ConnectionAcceptedHandler handler = new QuicEngine.ConnectionAcceptedHandler() {
            @Override
            public void connectionAccepted(QuicConnection connection) {
                serving.add(Thread.currentThread());
                connection.setStreamAcceptHandler(new StreamAcceptHandler() {
                    @Override
                    public ProtocolHandler acceptStream(final Endpoint stream) {
                        return new Pong(stream);
                    }
                });
            }
        };
        SelectorLoop[] server = {startLoop(1), startLoop(2)};
        InetAddress local = InetAddress.getByName("127.0.0.1");
        List<QuicEngine> engines = serverFactory().createServerEngines(local, 0, handler, server);
        assertEquals(2, engines.size());
        int port = portOf(engines.get(0));
        assertEquals(port, portOf(engines.get(1)));

        SelectorLoop client = startLoop(3);
        QuicTransportFactory clients = clientFactory();
        CountDownLatch answered = new CountDownLatch(CLIENTS);
        for (int i = 0; i < CLIENTS; i++) {
            // a socket each, so each has an address of its own to be chosen by
            clients.connect(local, port, new Ping(answered), client, "localhost");
        }
        assertTrue("answered all but " + answered.getCount(), answered.await(20, TimeUnit.SECONDS));
        // both loops miss out with a chance of one in eight million
        assertEquals(2, serving.size());
    }

    // Without this check a second server would quietly take a share of the
    // first one's datagrams
    @Test
    public void aPortInUseIsStillRefused() throws Exception {
        QuicTransportFactory factory = serverFactory();
        InetAddress local = InetAddress.getByName("127.0.0.1");
        SelectorLoop[] server = {startLoop(1), startLoop(2)};
        int port = portOf(factory.createServerEngines(local, 0, new ConnCapture(), server).get(0));
        try {
            factory.createServerEngines(local, port, new ConnCapture(), server);
            fail("bound a port already in use");
        } catch (IOException e) {
            assertNotNull(e);
        }
    }

    @Test
    public void aDatagramForAnotherEnginesConnectionIsPassedToIt() throws Exception {
        QuicLoopback lb = new QuicLoopback();
        lb.startFactories();
        ConnCapture server = new ConnCapture();
        lb.startServer(server);
        final int[] sentByOther = new int[1];
        QuicEngine other = lb.serverFactory.createServerEngine(new QuicDatagramPath() {
            @Override
            public int send(SocketAddress address, ByteBuffer packet) {
                sentByOther[0]++;
                return packet.remaining();
            }

            @Override
            public SocketAddress getLocalAddress() {
                return QuicLoopback.SERVER_ADDRESS;
            }

            @Override
            public boolean isOpen() {
                return true;
            }

            @Override
            public void close() {
            }
        }, new ConnCapture(), lb.serverEngine.getSelectorLoop());
        QuicEngineGroup group = new QuicEngineGroup();
        lb.serverEngine.setGroup(group);
        other.setGroup(group);
        ConnCapture client = new ConnCapture();
        lb.startClient(null, client);
        lb.pump();

        Rec stream = new Rec();
        client.conn.openStream(stream).send(ByteBuffer.wrap("hello".getBytes("US-ASCII")));
        // everything the client has sent arrives at the other engine's socket
        int sent = lb.toServerLog.size();
        byte[] datagram = lb.toServerLog.get(sent - 1);
        other.receivePathDatagram(datagram, lb.clientSource);

        assertEquals("hello", server.bidi.recs.get(0).data.toString());
        assertEquals(0, sentByOther[0]);

        server.conn.close();
        assertEquals("nothing left to pass on", 0, group.size());
    }
}
