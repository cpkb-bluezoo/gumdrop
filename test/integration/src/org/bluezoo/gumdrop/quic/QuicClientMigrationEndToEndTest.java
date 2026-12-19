/*
 * QuicClientMigrationEndToEndTest.java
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
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.IntegrationLoop;
import org.bluezoo.gumdrop.ProtocolHandler;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.StreamAcceptHandler;
import org.bluezoo.gumdrop.testsupport.TestCertificates;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * A client moving its connection to another socket, over real loopback UDP.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class QuicClientMigrationEndToEndTest {

    // Counts the bytes a stream receives.
    private static class Sink implements ProtocolHandler {
        final CountDownLatch connected = new CountDownLatch(1);
        final CountDownLatch received = new CountDownLatch(20);
        final CountDownLatch replied = new CountDownLatch(1);
        final AtomicReference<Endpoint> endpoint = new AtomicReference<Endpoint>();

        @Override
        public void connected(Endpoint e) {
            endpoint.set(e);
            e.send(ByteBuffer.wrap(new byte[10]));
            connected.countDown();
        }

        @Override
        public void receive(ByteBuffer data) {
            while (data.hasRemaining()) {
                data.get();
                received.countDown();
                replied.countDown();
            }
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
    public void connectionMovesToAnotherSocket() throws Exception {
        SelectorLoop loop = new SelectorLoop(0);
        loop.start();
        QuicEngine serverEngine = null;
        QuicEngine clientEngine = null;
        try {
            QuicTransportFactory serverFactory = new QuicTransportFactory();
            serverFactory.setApplicationProtocols("test");
            serverFactory.setServerCredentials(TestCertificates.ec256().credentials());
            serverFactory.start();
            final Sink server = new Sink() {
                @Override
                public void connected(Endpoint e) {
                    endpoint.set(e);
                }

                @Override
                public void receive(ByteBuffer data) {
                    super.receive(data);
                    endpoint.get().send(ByteBuffer.wrap(new byte[1]));
                }
            };
            serverEngine = serverFactory.createServerEngine(InetAddress.getLoopbackAddress(), 0,
                    new StreamAcceptHandler() {
                        @Override
                        public ProtocolHandler acceptStream(Endpoint stream) {
                            return server;
                        }
                    }, loop);
            int port = ((InetSocketAddress) serverEngine.getLocalAddress()).getPort();

            QuicTransportFactory clientFactory = new QuicTransportFactory();
            clientFactory.setApplicationProtocols("test");
            clientFactory.setVerifyPeer(false);
            clientFactory.setVerifyHostname(false);
            clientFactory.start();
            final Sink client = new Sink();
            clientEngine = clientFactory.connect(InetAddress.getLoopbackAddress(), port, client, loop,
                    TestCertificates.SERVER_NAME);
            assertTrue(client.connected.await(5, TimeUnit.SECONDS));

            Field field = QuicEngine.class.getDeclaredField("clientConnection");
            field.setAccessible(true);
            final QuicConnection connection = (QuicConnection) field.get(clientEngine);
            final SocketAddress before = clientEngine.getLocalAddress();
            final AtomicReference<SocketAddress> movedTo = new AtomicReference<SocketAddress>();
            final AtomicReference<Exception> failure = new AtomicReference<Exception>();
            final CountDownLatch outcome = new CountDownLatch(1);
            final QuicMigrationHandler handler = new QuicMigrationHandler() {
                @Override
                public void migrated(SocketAddress localAddress) {
                    movedTo.set(localAddress);
                    client.endpoint.get().send(ByteBuffer.wrap(new byte[10]));
                    outcome.countDown();
                }

                @Override
                public void migrationFailed(IOException cause) {
                    failure.set(cause);
                    outcome.countDown();
                }
            };
            // The server's reply follows its HANDSHAKE_DONE and spare
            // connection ID, so the connection may migrate once it is here.
            assertTrue(client.replied.await(5, TimeUnit.SECONDS));
            loop.invokeLater(new Runnable() {
                @Override
                public void run() {
                    try {
                        connection.migrate(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), handler);
                    } catch (IOException e) {
                        handler.migrationFailed(e);
                    } catch (RuntimeException e) {
                        failure.set(e);
                        outcome.countDown();
                    }
                }
            });
            assertTrue(outcome.await(10, TimeUnit.SECONDS));
            assertNull(failure.get());
            assertNotEquals(before, movedTo.get());
            assertTrue("data sent after moving arrives", server.received.await(5, TimeUnit.SECONDS));
            // The server moves once it has processed the whole datagram that
            // carried the data, so look from the loop, after that.
            final AtomicReference<SocketAddress> seen = new AtomicReference<SocketAddress>();
            final CountDownLatch looked = new CountDownLatch(1);
            loop.invokeLater(new Runnable() {
                @Override
                public void run() {
                    seen.set(server.endpoint.get().getRemoteAddress());
                    looked.countDown();
                }
            });
            assertTrue(looked.await(5, TimeUnit.SECONDS));
            assertEquals(((InetSocketAddress) movedTo.get()).getPort(),
                    ((InetSocketAddress) seen.get()).getPort());
        } finally {
            loop.shutdown();
            loop.awaitQuiesce(2000);
            if (clientEngine != null) {
                IntegrationLoop.close(clientEngine);
            }
            if (serverEngine != null) {
                IntegrationLoop.close(serverEngine);
            }
        }
    }
}
