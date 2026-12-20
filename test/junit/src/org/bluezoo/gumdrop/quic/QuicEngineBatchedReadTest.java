/*
 * QuicEngineBatchedReadTest.java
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
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.StandardProtocolFamily;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;

import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.ProtocolHandler;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.StreamAcceptHandler;
import org.bluezoo.gumdrop.testsupport.InlineSelectorLoop;
import org.bluezoo.gumdrop.testsupport.TestCertificates;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * An engine with a socket of its own reads the datagrams waiting on it as
 * a batch, up to a limit, and replies once it has read them. The sockets
 * here are real ones on the loopback interface, read on the test's thread.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class QuicEngineBatchedReadTest {

    private static final byte[] REQUEST = {'q'};
    private static final byte[] RESPONSE = {'r'};

    private final InlineSelectorLoop loop = new InlineSelectorLoop();
    private Selector selector;
    private DatagramChannel serverChannel;
    private DatagramChannel clientChannel;
    private QuicEngine server;
    private QuicEngine client;
    private QuicConnection serverConnection;
    private QuicConnection clientConnection;

    private int requests;
    private int responses;
    /** The request on which the server closes the connection, or zero. */
    private int closeOnRequest;

    /** One stream, at either end. */
    private abstract static class StreamHandler implements ProtocolHandler {
        Endpoint endpoint;

        @Override
        public void connected(Endpoint e) {
            endpoint = e;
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

    private final class ServerStream extends StreamHandler {
        @Override
        public void receive(ByteBuffer data) {
            data.position(data.limit());
            requests++;
            if (requests == closeOnRequest) {
                serverConnection.closeWithApplicationError(0, "enough");
            } else {
                endpoint.send(ByteBuffer.wrap(RESPONSE));
            }
        }
    }

    private final class ClientStream extends StreamHandler {
        @Override
        public void receive(ByteBuffer data) {
            responses += data.remaining();
            data.position(data.limit());
        }
    }

    @Before
    public void connect() throws Exception {
        QuicTransportFactory serverFactory = new QuicTransportFactory();
        serverFactory.setServerCredentials(TestCertificates.ec256().credentials());
        serverFactory.setApplicationProtocols("test");
        serverFactory.setVerifyPeer(false);
        serverFactory.start();
        QuicTransportFactory clientFactory = new QuicTransportFactory();
        clientFactory.setApplicationProtocols("test");
        clientFactory.setVerifyPeer(false);
        clientFactory.setVerifyHostname(false);
        clientFactory.setTokenStore(new InMemoryQuicTokenStore(4));
        clientFactory.start();

        serverChannel = open();
        clientChannel = open();
        server = new QuicEngine(serverFactory, true);
        server.init(serverChannel);
        server.setSelectorLoop(loop);
        server.setConnectionAcceptedHandler(new QuicEngine.ConnectionAcceptedHandler() {
            @Override
            public void connectionAccepted(QuicConnection connection) {
                serverConnection = connection;
                connection.setStreamAcceptHandler(new StreamAcceptHandler() {
                    @Override
                    public ProtocolHandler acceptStream(Endpoint stream) {
                        return new ServerStream();
                    }
                });
            }
        });
        client = new QuicEngine(clientFactory, false);
        client.init(clientChannel);
        client.setSelectorLoop(loop);
        client.connectTo((InetSocketAddress) serverChannel.getLocalAddress(), null,
                new QuicEngine.ConnectionAcceptedHandler() {
                    @Override
                    public void connectionAccepted(QuicConnection connection) {
                        clientConnection = connection;
                    }
                }, "localhost");

        selector = Selector.open();
        serverChannel.register(selector, SelectionKey.OP_READ, server);
        clientChannel.register(selector, SelectionKey.OP_READ, client);
        settle();
        assertTrue(clientConnection != null && clientConnection.isEstablished());
        assertTrue(serverConnection != null && serverConnection.isEstablished());
    }

    @After
    public void closeSockets() throws IOException {
        selector.close();
        serverChannel.close();
        clientChannel.close();
        SessionTicketCache.clear();
    }

    private static DatagramChannel open() throws IOException {
        DatagramChannel channel = DatagramChannel.open(StandardProtocolFamily.INET);
        channel.configureBlocking(false);
        channel.setOption(StandardSocketOptions.SO_RCVBUF, Integer.valueOf(4000000));
        channel.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
        return channel;
    }

    // Reads both sockets until nothing has arrived for a while.
    private void settle() throws IOException {
        for (int round = 0; round < 1000 && selector.select(200) > 0; round++) {
            for (SelectionKey key : selector.selectedKeys()) {
                ((QuicEngine) key.attachment()).onReadable();
            }
            selector.selectedKeys().clear();
        }
    }

    // Each request is a stream of its own, sent in a datagram of its own.
    private void sendRequests(int count) {
        for (int i = 0; i < count; i++) {
            clientConnection.openStream(new ClientStream()).send(ByteBuffer.wrap(REQUEST));
        }
    }

    private int datagramsWaitingForClient() throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(65535);
        int count = 0;
        while (clientChannel.receive(buffer) != null) {
            buffer.clear();
            count++;
        }
        return count;
    }

    @Test
    public void oneWakeReadsEveryWaitingDatagram() {
        sendRequests(20);
        server.onReadable();
        assertEquals(20, requests);
    }

    @Test
    public void repliesToABatchShareDatagrams() throws Exception {
        sendRequests(20);
        server.onReadable();
        assertEquals(20, requests);
        int datagrams = datagramsWaitingForClient();
        assertTrue("20 small responses in " + datagrams + " datagrams", datagrams >= 1 && datagrams <= 2);
    }

    @Test
    public void oneWakeReadsNoMoreThanItsLimit() throws Exception {
        sendRequests(80);
        server.onReadable();
        assertEquals(64, requests);
        server.onReadable();
        assertEquals(80, requests);
    }

    // A connection closed part of the way through a batch still sends the
    // responses written before it was closed.
    @Test
    public void closingDuringABatchSendsWhatWasAlreadyWritten() throws Exception {
        closeOnRequest = 5;
        sendRequests(5);
        server.onReadable();
        settle();
        assertEquals(4, responses);
        assertTrue(clientConnection.isClosed());
    }
}
