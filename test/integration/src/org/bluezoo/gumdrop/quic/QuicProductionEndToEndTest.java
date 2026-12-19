/*
 * QuicProductionEndToEndTest.java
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

import org.bluezoo.gumdrop.crypto.CryptoServices;
import org.bluezoo.gumdrop.IntegrationLoop;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import org.bluezoo.gumdrop.quic.packet.QuicVersion;
import org.bluezoo.gumdrop.tls.CipherSuite;
import org.bluezoo.gumdrop.tls.SessionTicket;

import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.Listener;
import org.bluezoo.gumdrop.ProtocolHandler;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.StreamAcceptHandler;
import org.bluezoo.gumdrop.TimerHandle;

import org.bluezoo.gumdrop.quic.frame.QuicFrameHandler;
import org.bluezoo.gumdrop.quic.frame.QuicFrameParser;
import org.bluezoo.gumdrop.quic.frame.QuicFrameWriter;
import org.bluezoo.gumdrop.quic.packet.PacketNumberCodec;
import org.bluezoo.gumdrop.quic.packet.PacketProtection;
import org.bluezoo.gumdrop.quic.packet.PacketProtectionKeys;
import org.bluezoo.gumdrop.quic.packet.QuicAeadAlgorithm;
import org.bluezoo.gumdrop.quic.packet.ShortHeaderCodec;
import org.bluezoo.gumdrop.quic.packet.TransportParameters;
import org.bluezoo.gumdrop.quic.recovery.CongestionController;
import org.bluezoo.gumdrop.quic.recovery.LossDetector;
import org.bluezoo.gumdrop.quic.recovery.SentPacket;
import org.bluezoo.gumdrop.quic.tls.EncryptionLevel;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Drives a real client+server QUIC handshake and stream exchange purely
 * through the production classes ({@link QuicTransportFactory},
 * {@link QuicEngine}, {@link QuicConnection}, {@link QuicStreamEndpoint})
 * over real loopback UDP sockets on a real {@link SelectorLoop} thread --
 * unlike {@link QuicHandshakeEndToEndTest}/{@link QuicStreamEndToEndTest},
 * which drive the hand-called {@link QuicTestPeer} harness in-process with
 * no actual sockets or event loop involved.
 *
 * <p>This is the parity proof for the Stage 3 rewire: everything
 * {@code QuicTestPeer} exercises manually (Agent15 TLS 1.3, AEAD/header
 * protection, connection ID handling, stream flow control) here runs
 * through the real production I/O path instead.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class QuicProductionEndToEndTest {

    private static final String SERVER_NAME = "test.gumdrop.local";
    private static final String ALPN = "gumdrop-test";

    private static Path certsDirectory;
    private static Path certFile;
    private static Path keyFile;

    @BeforeClass
    public static void generatePemFiles() throws Exception {
        certsDirectory = Files.createTempDirectory("quic-production-e2e-test");
        Path keystorePath = certsDirectory.resolve("server.p12");
        certFile = certsDirectory.resolve("cert.pem");
        keyFile = certsDirectory.resolve("key.pem");

        run(new ProcessBuilder(
                "keytool", "-genkeypair",
                "-alias", "server",
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-validity", "1",
                "-dname", "CN=" + SERVER_NAME,
                "-keystore", keystorePath.toString(),
                "-storetype", "PKCS12",
                "-storepass", "changeit",
                "-keypass", "changeit"), "keytool");

        run(new ProcessBuilder(
                "openssl", "pkcs12", "-in", keystorePath.toString(),
                "-nodes", "-nocerts", "-out", keyFile.toString(),
                "-passin", "pass:changeit"), "openssl (key export)");

        run(new ProcessBuilder(
                "openssl", "pkcs12", "-in", keystorePath.toString(),
                "-nokeys", "-out", certFile.toString(),
                "-passin", "pass:changeit"), "openssl (cert export)");
    }

    private static void run(ProcessBuilder pb, String toolName) throws Exception {
        pb.redirectErrorStream(true);
        Process process = pb.start();
        boolean finished = process.waitFor(30, TimeUnit.SECONDS);
        if (!finished || process.exitValue() != 0) {
            fail(toolName + " failed to produce test PEM files");
        }
    }

    @AfterClass
    public static void deletePemFiles() throws IOException {
        if (certsDirectory == null) {
            return;
        }
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(certsDirectory)) {
            for (Path entry : entries) {
                Files.deleteIfExists(entry);
            }
        }
        Files.deleteIfExists(certsDirectory);
    }

    /**
     * Completes a real handshake, then exchanges a request/response pair
     * on a client-opened bidirectional stream -- the same shape DNS-over-
     * QUIC uses (RFC 9250 section 4.2).
     */
    @Test
    public void testHandshakeAndStreamRoundTrip() throws Exception {
        SelectorLoop loop = new SelectorLoop(0);
        loop.start();
        QuicEngine serverEngine = null;
        QuicEngine clientEngine = null;
        try {
            QuicTransportFactory serverFactory = new QuicTransportFactory();
            serverFactory.setApplicationProtocols(ALPN);
            serverFactory.setCertFile(certFile);
            serverFactory.setKeyFile(keyFile);
            serverFactory.start();

            final CountDownLatch serverReceivedFin = new CountDownLatch(1);
            final AtomicReference<byte[]> serverReceived = new AtomicReference<byte[]>();
            final AtomicReference<Endpoint> serverStreamEndpoint = new AtomicReference<Endpoint>();

            serverEngine = serverFactory.createServerEngine(
                    InetAddress.getLoopbackAddress(), 0,
                    new StreamAcceptHandler() {
                        @Override
                        public ProtocolHandler acceptStream(Endpoint stream) {
                            return new ProtocolHandler() {
                                @Override
                                public void connected(Endpoint endpoint) {
                                    serverStreamEndpoint.set(endpoint);
                                }

                                @Override
                                public void receive(ByteBuffer data) {
                                    byte[] bytes = new byte[data.remaining()];
                                    data.get(bytes);
                                    serverReceived.set(bytes);
                                }

                                @Override
                                public void securityEstablished(SecurityInfo info) {
                                }

                                @Override
                                public void readFinished() {
                                    Endpoint endpoint = serverStreamEndpoint.get();
                                    endpoint.send(ByteBuffer.wrap("pong".getBytes(StandardCharsets.US_ASCII)));
                                    endpoint.close();
                                    serverReceivedFin.countDown();
                                }

                                @Override
                                public void disconnected() {
                                }

                                @Override
                                public void error(Exception cause) {
                                    fail("Server stream error: " + cause);
                                }
                            };
                        }
                    }, loop);

            int port = ((InetSocketAddress) serverEngine.getLocalAddress()).getPort();

            QuicTransportFactory clientFactory = new QuicTransportFactory();
            clientFactory.setApplicationProtocols(ALPN);
            clientFactory.setVerifyPeer(false);
            clientFactory.start();

            final CountDownLatch clientReceivedFin = new CountDownLatch(1);
            final AtomicReference<byte[]> clientReceived = new AtomicReference<byte[]>();

            clientEngine = clientFactory.connect(
                    InetAddress.getLoopbackAddress(), port,
                    new ProtocolHandler() {
                        @Override
                        public void connected(Endpoint endpoint) {
                            endpoint.send(ByteBuffer.wrap("ping".getBytes(StandardCharsets.US_ASCII)));
                            endpoint.close();
                        }

                        @Override
                        public void receive(ByteBuffer data) {
                            byte[] bytes = new byte[data.remaining()];
                            data.get(bytes);
                            clientReceived.set(bytes);
                        }

                        @Override
                        public void securityEstablished(SecurityInfo info) {
                        }

                        @Override
                        public void readFinished() {
                            clientReceivedFin.countDown();
                        }

                        @Override
                        public void disconnected() {
                        }

                        @Override
                        public void error(Exception cause) {
                            fail("Client stream error: " + cause);
                        }
                    }, loop, SERVER_NAME);

            assertTrue("Server should have received the client's FIN within 5s",
                    serverReceivedFin.await(5, TimeUnit.SECONDS));
            assertTrue("Client should have received the server's FIN within 5s",
                    clientReceivedFin.await(5, TimeUnit.SECONDS));

            assertEquals("ping", new String(serverReceived.get(), StandardCharsets.US_ASCII));
            assertEquals("pong", new String(clientReceived.get(), StandardCharsets.US_ASCII));
        } finally {
            // Stop the loop thread first so closing the engines from this
            // (test) thread doesn't race its own concurrent I/O processing.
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

    /**
     * RFC 9221: after a handshake that advertises {@code
     * max_datagram_frame_size}, a DATAGRAM sent on the connection is
     * delivered to the peer's {@link ProtocolHandler#datagramReceived}
     * and can be echoed the same way. An oversized payload is refused
     * locally rather than sent.
     */
    @Test
    public void testDatagramRoundTrip() throws Exception {
        SelectorLoop loop = new SelectorLoop(0);
        loop.start();
        QuicEngine serverEngine = null;
        QuicEngine clientEngine = null;
        try {
            QuicTransportFactory serverFactory = new QuicTransportFactory();
            serverFactory.setApplicationProtocols(ALPN);
            serverFactory.setCertFile(certFile);
            serverFactory.setKeyFile(keyFile);
            serverFactory.start();

            final CountDownLatch serverGotDatagram = new CountDownLatch(1);
            final AtomicReference<byte[]> serverReceived = new AtomicReference<byte[]>();

            serverEngine = serverFactory.createServerEngine(
                    InetAddress.getLoopbackAddress(), 0,
                    new QuicEngine.ConnectionAcceptedHandler() {
                        @Override
                        public void connectionAccepted(final QuicConnection connection) {
                            connection.setDatagramHandler(new ProtocolHandler() {
                                @Override
                                public void connected(Endpoint endpoint) {
                                }

                                @Override
                                public void receive(ByteBuffer data) {
                                }

                                @Override
                                public void securityEstablished(SecurityInfo info) {
                                }

                                @Override
                                public void disconnected() {
                                }

                                @Override
                                public void error(Exception cause) {
                                    fail("Server datagram handler error: " + cause);
                                }

                                @Override
                                public void datagramReceived(ByteBuffer data) {
                                    byte[] bytes = new byte[data.remaining()];
                                    data.get(bytes);
                                    serverReceived.set(bytes);
                                    connection.sendDatagram(ByteBuffer.wrap(bytes));
                                    serverGotDatagram.countDown();
                                }
                            });
                        }
                    }, loop);

            int port = ((InetSocketAddress) serverEngine.getLocalAddress()).getPort();

            QuicTransportFactory clientFactory = new QuicTransportFactory();
            clientFactory.setApplicationProtocols(ALPN);
            clientFactory.setVerifyPeer(false);
            clientFactory.start();

            final CountDownLatch clientGotDatagram = new CountDownLatch(1);
            final AtomicReference<byte[]> clientReceived = new AtomicReference<byte[]>();
            final AtomicReference<Boolean> oversizedRejected = new AtomicReference<Boolean>();
            final byte[] payload = "rfc9221".getBytes(StandardCharsets.US_ASCII);

            clientEngine = clientFactory.connect(
                    InetAddress.getLoopbackAddress(), port,
                    new QuicEngine.ConnectionAcceptedHandler() {
                        @Override
                        public void connectionAccepted(QuicConnection connection) {
                            connection.setDatagramHandler(new ProtocolHandler() {
                                @Override
                                public void connected(Endpoint endpoint) {
                                }

                                @Override
                                public void receive(ByteBuffer data) {
                                }

                                @Override
                                public void securityEstablished(SecurityInfo info) {
                                }

                                @Override
                                public void disconnected() {
                                }

                                @Override
                                public void error(Exception cause) {
                                    fail("Client datagram handler error: " + cause);
                                }

                                @Override
                                public void datagramReceived(ByteBuffer data) {
                                    byte[] bytes = new byte[data.remaining()];
                                    data.get(bytes);
                                    clientReceived.set(bytes);
                                    clientGotDatagram.countDown();
                                }
                            });
                            assertTrue("Peer advertised DATAGRAM support",
                                    connection.getPeerMaxDatagramFrameSize() > 0);
                            assertTrue("DATAGRAM within the peer's limit should be queued",
                                    connection.sendDatagram(ByteBuffer.wrap(payload)));
                            byte[] tooLarge = new byte[70000];
                            oversizedRejected.set(Boolean.valueOf(
                                    !connection.sendDatagram(ByteBuffer.wrap(tooLarge))));
                        }
                    }, loop, SERVER_NAME);

            assertTrue("Server should have received the DATAGRAM within 5s",
                    serverGotDatagram.await(5, TimeUnit.SECONDS));
            assertTrue("Client should have received the echoed DATAGRAM within 5s",
                    clientGotDatagram.await(5, TimeUnit.SECONDS));
            assertArrayEquals(payload, serverReceived.get());
            assertArrayEquals(payload, clientReceived.get());
            assertEquals(Boolean.TRUE, oversizedRejected.get());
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

    /**
     * RFC 9221 section 3: an endpoint that omitted {@code
     * max_datagram_frame_size} (or sent 0) does not support DATAGRAM.
     * {@link QuicConnection#sendDatagram} must refuse rather than send.
     */
    @Test
    public void testDatagramNotSentWhenPeerOmitsMaxDatagramFrameSize() throws Exception {
        SelectorLoop loop = new SelectorLoop(0);
        loop.start();
        QuicEngine serverEngine = null;
        QuicEngine clientEngine = null;
        try {
            QuicTransportFactory serverFactory = new QuicTransportFactory();
            serverFactory.setApplicationProtocols(ALPN);
            serverFactory.setCertFile(certFile);
            serverFactory.setKeyFile(keyFile);
            serverFactory.setMaxDatagramFrameSize(0);
            serverFactory.start();

            final CountDownLatch serverGotDatagram = new CountDownLatch(1);

            serverEngine = serverFactory.createServerEngine(
                    InetAddress.getLoopbackAddress(), 0,
                    new QuicEngine.ConnectionAcceptedHandler() {
                        @Override
                        public void connectionAccepted(QuicConnection connection) {
                            connection.setDatagramHandler(new ProtocolHandler() {
                                @Override
                                public void connected(Endpoint endpoint) {
                                }

                                @Override
                                public void receive(ByteBuffer data) {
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

                                @Override
                                public void datagramReceived(ByteBuffer data) {
                                    serverGotDatagram.countDown();
                                }
                            });
                        }
                    }, loop);

            int port = ((InetSocketAddress) serverEngine.getLocalAddress()).getPort();

            QuicTransportFactory clientFactory = new QuicTransportFactory();
            clientFactory.setApplicationProtocols(ALPN);
            clientFactory.setVerifyPeer(false);
            clientFactory.start();

            final CountDownLatch handshakeDone = new CountDownLatch(1);
            final AtomicReference<Boolean> sendRefused = new AtomicReference<Boolean>();

            clientEngine = clientFactory.connect(
                    InetAddress.getLoopbackAddress(), port,
                    new QuicEngine.ConnectionAcceptedHandler() {
                        @Override
                        public void connectionAccepted(QuicConnection connection) {
                            sendRefused.set(Boolean.valueOf(
                                    !connection.sendDatagram(ByteBuffer.wrap(
                                            "nope".getBytes(StandardCharsets.US_ASCII)))));
                            handshakeDone.countDown();
                        }
                    }, loop, SERVER_NAME);

            assertTrue("Handshake should complete within 5s",
                    handshakeDone.await(5, TimeUnit.SECONDS));
            assertEquals(Boolean.TRUE, sendRefused.get());
            assertFalse("Server must not receive a DATAGRAM the client refused to send",
                    serverGotDatagram.await(300, TimeUnit.MILLISECONDS));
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

    /**
     * RFC 9221 section 4: receiving a DATAGRAM when this endpoint did
     * not advertise {@code max_datagram_frame_size} (or advertised 0)
     * is a connection error of type PROTOCOL_VIOLATION.
     */
    @Test
    public void testDatagramReceivedWithoutAdvertisementIsProtocolViolation() throws Exception {
        SelectorLoop loop = new SelectorLoop(0);
        loop.start();
        QuicEngine serverEngine = null;
        QuicEngine clientEngine = null;
        DatagramChannel injector = null;
        try {
            QuicTransportFactory serverFactory = new QuicTransportFactory();
            serverFactory.setApplicationProtocols(ALPN);
            serverFactory.setCertFile(certFile);
            serverFactory.setKeyFile(keyFile);
            serverFactory.setMaxDatagramFrameSize(0);
            serverFactory.start();

            serverEngine = serverFactory.createServerEngine(
                    InetAddress.getLoopbackAddress(), 0,
                    new StreamAcceptHandler() {
                        @Override
                        public ProtocolHandler acceptStream(Endpoint stream) {
                            return new ProtocolHandler() {
                                @Override
                                public void connected(Endpoint endpoint) {
                                }

                                @Override
                                public void receive(ByteBuffer data) {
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
                            };
                        }
                    }, loop);

            InetSocketAddress serverAddress = (InetSocketAddress) serverEngine.getLocalAddress();

            QuicTransportFactory clientFactory = new QuicTransportFactory();
            clientFactory.setApplicationProtocols(ALPN);
            clientFactory.setVerifyPeer(false);
            clientFactory.start();

            final CountDownLatch clientConnected = new CountDownLatch(1);
            final CountDownLatch clientStreamError = new CountDownLatch(1);
            final AtomicReference<Exception> clientError = new AtomicReference<Exception>();

            clientEngine = clientFactory.connect(
                    InetAddress.getLoopbackAddress(), serverAddress.getPort(),
                    new ProtocolHandler() {
                        @Override
                        public void connected(Endpoint endpoint) {
                            endpoint.send(ByteBuffer.wrap("hello".getBytes(StandardCharsets.US_ASCII)));
                            clientConnected.countDown();
                        }

                        @Override
                        public void receive(ByteBuffer data) {
                        }

                        @Override
                        public void securityEstablished(SecurityInfo info) {
                        }

                        @Override
                        public void disconnected() {
                        }

                        @Override
                        public void error(Exception cause) {
                            clientError.set(cause);
                            clientStreamError.countDown();
                        }
                    }, loop, SERVER_NAME);

            assertTrue("Client stream should be connected within 5s",
                    clientConnected.await(5, TimeUnit.SECONDS));
            QuicConnection clientConnection = getPrivateField(clientEngine, "clientConnection", QuicConnection.class);
            waitForConnectionIdle(clientConnection);

            @SuppressWarnings("unchecked")
            Map<EncryptionLevel, PacketProtectionKeys> clientSendKeys =
                    getPrivateField(clientConnection, "sendKeys", Map.class);
            PacketProtectionKeys clientToServerKeys = clientSendKeys.get(EncryptionLevel.ONE_RTT);
            byte[] serverConnectionId = getPrivateField(clientConnection, "peerConnectionId", byte[].class);

            final CountDownLatch pnStolen = new CountDownLatch(1);
            final AtomicReference<Long> packetNumber = new AtomicReference<Long>();
            loop.invokeLater(new Runnable() {
                @Override
                public void run() {
                    try {
                        long[] sendPacketNumber = getPrivateField(clientConnection, "sendPacketNumber", long[].class);
                        long pn = sendPacketNumber[EncryptionLevel.ONE_RTT.ordinal()]++;
                        packetNumber.set(Long.valueOf(pn));
                    } catch (Exception e) {
                        fail(e.getMessage());
                    } finally {
                        pnStolen.countDown();
                    }
                }
            });
            assertTrue(pnStolen.await(5, TimeUnit.SECONDS));

            injector = DatagramChannel.open();
            injector.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            injector.configureBlocking(false);
            byte[] forged = forgeDatagramPacket(clientToServerKeys, serverConnectionId,
                    packetNumber.get().longValue(), "unsolicited".getBytes(StandardCharsets.US_ASCII));
            sendReliably(injector, forged, serverAddress);

            assertTrue("Client should observe PROTOCOL_VIOLATION within 5s",
                    clientStreamError.await(5, TimeUnit.SECONDS));
            Exception cause = clientError.get();
            assertNotNull(cause);
            assertTrue(cause instanceof QuicConnectionCloseException);
            QuicConnectionCloseException qcce = (QuicConnectionCloseException) cause;
            assertFalse(qcce.isApplicationError());
            assertEquals(0xaL, qcce.getErrorCode());
        } finally {
            if (injector != null) {
                injector.close();
            }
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

    /**
     * RFC 9000 section 4.6: {@link QuicConnection#openStream} must not
     * mint a stream ID the peer has not granted. With
     * {@code initial_max_streams_bidi = 1} the first client open succeeds
     * immediately; the second is queued (returns {@code null}) until the
     * server raises the limit with MAX_STREAMS, at which point
     * {@code connected} fires and the queued stream can send.
     */
    @Test
    public void testOpenStreamHonoursPeerMaxStreamsCredit() throws Exception {
        SelectorLoop loop = new SelectorLoop(0);
        loop.start();
        QuicEngine serverEngine = null;
        QuicEngine clientEngine = null;
        try {
            QuicTransportFactory serverFactory = new QuicTransportFactory();
            serverFactory.setApplicationProtocols(ALPN);
            serverFactory.setCertFile(certFile);
            serverFactory.setKeyFile(keyFile);
            serverFactory.setMaxStreamsBidi(1);
            serverFactory.start();

            final AtomicReference<QuicConnection> serverConnectionRef = new AtomicReference<QuicConnection>();
            final CountDownLatch firstStreamReceived = new CountDownLatch(1);
            final CountDownLatch secondStreamReceived = new CountDownLatch(1);
            final AtomicReference<String> firstPayload = new AtomicReference<String>();
            final AtomicReference<String> secondPayload = new AtomicReference<String>();

            serverEngine = serverFactory.createServerEngine(
                    InetAddress.getLoopbackAddress(), 0,
                    new QuicEngine.ConnectionAcceptedHandler() {
                        @Override
                        public void connectionAccepted(QuicConnection connection) {
                            serverConnectionRef.set(connection);
                            connection.setStreamAcceptHandler(new StreamAcceptHandler() {
                                @Override
                                public ProtocolHandler acceptStream(Endpoint stream) {
                                    return new ProtocolHandler() {
                                        private final java.io.ByteArrayOutputStream buf =
                                                new java.io.ByteArrayOutputStream();

                                        @Override
                                        public void connected(Endpoint endpoint) {
                                        }

                                        @Override
                                        public void receive(ByteBuffer data) {
                                            byte[] bytes = new byte[data.remaining()];
                                            data.get(bytes);
                                            buf.write(bytes, 0, bytes.length);
                                        }

                                        @Override
                                        public void securityEstablished(SecurityInfo info) {
                                        }

                                        @Override
                                        public void readFinished() {
                                            String payload = new String(buf.toByteArray(),
                                                    StandardCharsets.US_ASCII);
                                            if (firstPayload.compareAndSet(null, payload)) {
                                                firstStreamReceived.countDown();
                                            } else {
                                                secondPayload.set(payload);
                                                secondStreamReceived.countDown();
                                            }
                                        }

                                        @Override
                                        public void disconnected() {
                                        }

                                        @Override
                                        public void error(Exception cause) {
                                            fail("Server stream error: " + cause);
                                        }
                                    };
                                }
                            });
                        }
                    }, loop);

            int port = ((InetSocketAddress) serverEngine.getLocalAddress()).getPort();

            QuicTransportFactory clientFactory = new QuicTransportFactory();
            clientFactory.setApplicationProtocols(ALPN);
            clientFactory.setVerifyPeer(false);
            clientFactory.start();

            final CountDownLatch handshakeDone = new CountDownLatch(1);
            final CountDownLatch secondStreamOpened = new CountDownLatch(1);
            final AtomicReference<Endpoint> firstOpen = new AtomicReference<Endpoint>();
            final AtomicReference<Endpoint> secondOpenImmediate = new AtomicReference<Endpoint>();

            clientEngine = clientFactory.connect(
                    InetAddress.getLoopbackAddress(), port,
                    new QuicEngine.ConnectionAcceptedHandler() {
                        @Override
                        public void connectionAccepted(QuicConnection connection) {
                            Endpoint first = connection.openStream(new ProtocolHandler() {
                                @Override
                                public void connected(Endpoint endpoint) {
                                    endpoint.send(ByteBuffer.wrap("one".getBytes(StandardCharsets.US_ASCII)));
                                    endpoint.close();
                                }

                                @Override
                                public void receive(ByteBuffer data) {
                                }

                                @Override
                                public void securityEstablished(SecurityInfo info) {
                                }

                                @Override
                                public void disconnected() {
                                }

                                @Override
                                public void error(Exception cause) {
                                    fail("First client stream error: " + cause);
                                }
                            });
                            firstOpen.set(first);
                            Endpoint second = connection.openStream(new ProtocolHandler() {
                                @Override
                                public void connected(Endpoint endpoint) {
                                    endpoint.send(ByteBuffer.wrap("two".getBytes(StandardCharsets.US_ASCII)));
                                    endpoint.close();
                                    secondStreamOpened.countDown();
                                }

                                @Override
                                public void receive(ByteBuffer data) {
                                }

                                @Override
                                public void securityEstablished(SecurityInfo info) {
                                }

                                @Override
                                public void disconnected() {
                                }

                                @Override
                                public void error(Exception cause) {
                                    fail("Second client stream error: " + cause);
                                }
                            });
                            secondOpenImmediate.set(second);
                            handshakeDone.countDown();
                        }
                    }, loop, SERVER_NAME);

            assertTrue("handshake should complete", handshakeDone.await(5, TimeUnit.SECONDS));
            assertNotNull("first stream must open immediately under the peer's initial credit of 1",
                    firstOpen.get());
            assertNull("second stream must be queued until MAX_STREAMS raises the limit",
                    secondOpenImmediate.get());

            assertTrue("server should receive the first stream",
                    firstStreamReceived.await(5, TimeUnit.SECONDS));
            assertEquals("one", firstPayload.get());
            assertFalse("queued stream must not open before the server grants more credit",
                    secondStreamOpened.await(200, TimeUnit.MILLISECONDS));

            loop.invokeLater(new Runnable() {
                @Override
                public void run() {
                    QuicConnection serverConnection = serverConnectionRef.get();
                    assertNotNull("server connection should exist", serverConnection);
                    serverConnection.grantMaxStreams(true, 2);
                }
            });

            assertTrue("queued open must complete once MAX_STREAMS raises the limit",
                    secondStreamOpened.await(5, TimeUnit.SECONDS));
            assertTrue("server should receive the second stream",
                    secondStreamReceived.await(5, TimeUnit.SECONDS));
            assertEquals("two", secondPayload.get());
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

    /**
     * Regression test for a false-positive Probe Timeout retransmit:
     * {@link QuicConnection#flush} used to call its own
     * {@code scheduleLossDetectionTimer()} only on the branch where it
     * actually had bytes to send -- so once an ACK cleared everything a
     * connection had outstanding, leaving a subsequent {@code flush()}
     * nothing to build, the loss detection timer armed for that
     * now-acknowledged data was left running rather than re-evaluated.
     * Left alone, RFC 9002 Appendix A.8's {@code SetLossDetectionTimer}
     * would have returned
     * {@link org.bluezoo.gumdrop.quic.recovery.LossDetector#NO_TIMEOUT}
     * (nothing ack-eliciting remains in flight and the peer's address is
     * validated) and cancelled it -- instead a stale timer could stay
     * armed for its original deadline and, on firing, find nothing lost
     * and nothing in flight, misread that as a Probe Timeout, and send a
     * spurious anti-deadlock PING nothing actually required.
     *
     * <p>Exercised directly rather than by racing real network timing to
     * reproduce the exact "ACK arrives, nothing left pending" moment:
     * once a real client+server handshake settles with no application
     * data ever sent (proven quiescent by polling the client's own
     * private {@code timerHandle} field down to {@code null}, which only
     * happens once a real {@code flush()} call has legitimately found
     * {@code NO_TIMEOUT}), a sentinel {@link TimerHandle} is planted
     * directly into that field and the connection's package-private
     * {@code flush()} is invoked directly -- with nothing whatsoever
     * queued to send, this is exactly the code path the bug lived in.
     * The fix must observably cancel and clear the sentinel; the bug
     * left it untouched.
     */
    @Test
    public void testLossDetectionTimerCancelledOnEmptyFlush() throws Exception {
        SelectorLoop loop = new SelectorLoop(0);
        loop.start();
        QuicEngine serverEngine = null;
        QuicEngine clientEngine = null;
        try {
            QuicTransportFactory serverFactory = new QuicTransportFactory();
            serverFactory.setApplicationProtocols(ALPN);
            serverFactory.setCertFile(certFile);
            serverFactory.setKeyFile(keyFile);
            serverFactory.start();

            serverEngine = serverFactory.createServerEngine(
                    InetAddress.getLoopbackAddress(), 0,
                    new StreamAcceptHandler() {
                        @Override
                        public ProtocolHandler acceptStream(Endpoint stream) {
                            return new ProtocolHandler() {
                                @Override
                                public void connected(Endpoint endpoint) {
                                }

                                @Override
                                public void receive(ByteBuffer data) {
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
                            };
                        }
                    }, loop);

            int port = ((InetSocketAddress) serverEngine.getLocalAddress()).getPort();

            QuicTransportFactory clientFactory = new QuicTransportFactory();
            clientFactory.setApplicationProtocols(ALPN);
            clientFactory.setVerifyPeer(false);
            clientFactory.start();

            final CountDownLatch clientConnected = new CountDownLatch(1);

            clientEngine = clientFactory.connect(
                    InetAddress.getLoopbackAddress(), port,
                    new ProtocolHandler() {
                        @Override
                        public void connected(Endpoint endpoint) {
                            clientConnected.countDown();
                        }

                        @Override
                        public void receive(ByteBuffer data) {
                        }

                        @Override
                        public void securityEstablished(SecurityInfo info) {
                        }

                        @Override
                        public void disconnected() {
                        }

                        @Override
                        public void error(Exception cause) {
                            fail("Client stream error: " + cause);
                        }
                    }, loop, SERVER_NAME);

            assertTrue("Client should have connected within 5s", clientConnected.await(5, TimeUnit.SECONDS));

            final QuicConnection clientConnection =
                    getPrivateField(clientEngine, "clientConnection", QuicConnection.class);

            // Wait for the handshake's own tail traffic (HANDSHAKE_DONE,
            // its ACK, etc.) to settle to a genuinely idle connection --
            // every one of those exchanges legitimately calls
            // scheduleLossDetectionTimer() via flush()'s "has bytes"
            // branch (unaffected by the bug), so reaching null here relies
            // on nothing this test is trying to prove.
            waitForConnectionIdle(clientConnection);

            // Plant a sentinel directly, then invoke the exact code path
            // under test: flush() with nothing whatsoever pending.
            // Marshalled through invokeLater so this plant/flush/readback
            // sequence runs atomically on the SelectorLoop thread itself
            // -- run directly from the JUnit thread instead (as this used
            // to), a late straggler packet (a delayed ACK, a
            // retransmission -- still possible even after the idle check
            // above, which only proves the connection *was* idle at the
            // instant it was sampled) could arrive on the loop thread in
            // between and legitimately re-arm a real timer, racing the
            // sentinel.
            final SentinelTimerHandle sentinel = new SentinelTimerHandle();
            final AtomicReference<TimerHandle> observedHandle = new AtomicReference<TimerHandle>();
            final AtomicReference<Exception> failure = new AtomicReference<Exception>();
            final CountDownLatch flushed = new CountDownLatch(1);
            loop.invokeLater(new Runnable() {
                @Override
                public void run() {
                    try {
                        setPrivateField(clientConnection, "timerHandle", sentinel);
                        clientConnection.flush();
                        observedHandle.set(getPrivateField(clientConnection, "timerHandle", TimerHandle.class));
                    } catch (Exception e) {
                        failure.set(e);
                    } finally {
                        flushed.countDown();
                    }
                }
            });
            assertTrue("The sentinel-plant/flush task should run on the loop thread within 5s",
                    flushed.await(5, TimeUnit.SECONDS));
            if (failure.get() != null) {
                throw failure.get();
            }

            assertTrue("flush() with nothing to send must still re-evaluate (and "
                    + "here, cancel) the loss detection timer rather than leaving "
                    + "a stale one armed", sentinel.cancelled);
            assertNull("The now-cancelled sentinel must also be cleared from the "
                    + "field, not merely cancelled in place", observedHandle.get());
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

    private static final class SentinelTimerHandle implements TimerHandle {
        boolean cancelled;

        @Override
        public void cancel() {
            cancelled = true;
        }

        @Override
        public boolean isCancelled() {
            return cancelled;
        }
    }

    /**
     * RFC 8446 section 4.6.1: Agent15's server engine automatically
     * issues a session ticket once a handshake completes, to any client
     * that offered {@code psk_dhe_ke} -- which every client does,
     * unconditionally, regardless of whether it is actually resuming
     * anything (confirmed against Agent15's own upstream source).
     * Confirms {@link QuicTlsClientEngine}/{@link QuicConnection}'s newly
     * wired plumbing actually captures that ticket into
     * {@link SessionTicketCache}, keyed by the server name/port used to
     * connect, along with the peer's real transport parameters -- the
     * foundation the 0-RTT work builds on.
     */
    @Test
    public void testSessionTicketCapturedAfterHandshake() throws Exception {
        SessionTicketCache.clear();
        SelectorLoop loop = new SelectorLoop(0);
        loop.start();
        QuicEngine serverEngine = null;
        QuicEngine clientEngine = null;
        try {
            QuicTransportFactory serverFactory = new QuicTransportFactory();
            serverFactory.setApplicationProtocols(ALPN);
            serverFactory.setCertFile(certFile);
            serverFactory.setKeyFile(keyFile);
            serverFactory.start();

            final AtomicReference<Endpoint> serverStreamEndpoint = new AtomicReference<Endpoint>();

            serverEngine = serverFactory.createServerEngine(
                    InetAddress.getLoopbackAddress(), 0,
                    new StreamAcceptHandler() {
                        @Override
                        public ProtocolHandler acceptStream(Endpoint stream) {
                            return new ProtocolHandler() {
                                @Override
                                public void connected(Endpoint endpoint) {
                                    serverStreamEndpoint.set(endpoint);
                                }

                                @Override
                                public void receive(ByteBuffer data) {
                                }

                                @Override
                                public void securityEstablished(SecurityInfo info) {
                                }

                                @Override
                                public void readFinished() {
                                    // Close this side too, so the client
                                    // observes its own readFinished()
                                    // once both directions of the stream
                                    // have finished.
                                    serverStreamEndpoint.get().close();
                                }

                                @Override
                                public void disconnected() {
                                }

                                @Override
                                public void error(Exception cause) {
                                    fail("Server stream error: " + cause);
                                }
                            };
                        }
                    }, loop);

            int port = ((InetSocketAddress) serverEngine.getLocalAddress()).getPort();

            QuicTransportFactory clientFactory = new QuicTransportFactory();
            clientFactory.setApplicationProtocols(ALPN);
            clientFactory.setVerifyPeer(false);
            clientFactory.start();

            final CountDownLatch clientFin = new CountDownLatch(1);

            clientEngine = clientFactory.connect(
                    InetAddress.getLoopbackAddress(), port,
                    new ProtocolHandler() {
                        @Override
                        public void connected(Endpoint endpoint) {
                            endpoint.send(ByteBuffer.wrap("ping".getBytes(StandardCharsets.US_ASCII)));
                            endpoint.close();
                        }

                        @Override
                        public void receive(ByteBuffer data) {
                        }

                        @Override
                        public void securityEstablished(SecurityInfo info) {
                        }

                        @Override
                        public void readFinished() {
                            clientFin.countDown();
                        }

                        @Override
                        public void disconnected() {
                        }

                        @Override
                        public void error(Exception cause) {
                            fail("Client stream error: " + cause);
                        }
                    }, loop, SERVER_NAME);

            assertTrue("Client stream should close within 5s", clientFin.await(5, TimeUnit.SECONDS));

            SessionTicketCache.Entry entry = awaitSessionTicket(SERVER_NAME, port);
            byte[] psk = entry.toTicket().getPsk();
            assertNotNull("Cached ticket should carry a PSK", psk);
            assertTrue("Cached ticket PSK should be non-empty", psk.length > 0);
            TransportParameters remembered = entry.toTransportParameters();
            assertTrue("Remembered transport parameters should round-trip a real limit",
                    remembered.getInitialMaxData() > 0);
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

    /**
     * RFC 9001 section 4.6.1: with 0-RTT enabled server-side, a client
     * presenting a valid session ticket can send application data
     * (STREAM frames) in 0-RTT packets, coalesced with its Initial
     * packet (RFC 9000 section 12.2 order), before the handshake
     * completes -- and the real production server must both derive
     * usable 0-RTT keys while processing that same Initial's ClientHello
     * and correctly process MULTIPLE 0-RTT packets coalesced after it in
     * the same datagram. The latter is also the regression test for the
     * previous {@code receiveOnePacket} behaviour, which unconditionally
     * returned -1 (abandoning the rest of the datagram) the instant it
     * saw a 0-RTT packet type.
     *
     * <p>The client side of this test is driven by hand via
     * {@link QuicTestPeer} rather than a second real {@link
     * QuicTransportFactory} connection: presenting a ticket before
     * {@code startHandshake} has no seam in the production {@code
     * QuicEngine.connectTo}/{@code QuicTransportFactory.connect} path
     * yet (that seam is Part 3 of this stage) -- this test exercises the
     * server-side machinery in isolation, ahead of that.
     */
    @Test
    public void testZeroRttPacketDeliversStreamDataToServer() throws Exception {
        SessionTicketCache.clear();
        SelectorLoop loop = new SelectorLoop(0);
        loop.start();
        QuicEngine serverEngine = null;
        QuicEngine firstClientEngine = null;
        DatagramChannel rawClientChannel = null;
        try {
            final Map<Long, byte[]> serverReceivedByStream = new ConcurrentHashMap<Long, byte[]>();
            final Map<Long, CountDownLatch> streamDataLatches = new ConcurrentHashMap<Long, CountDownLatch>();
            final CountDownLatch streamAReceived = new CountDownLatch(1);
            final CountDownLatch streamBReceived = new CountDownLatch(1);
            QuicTransportFactory serverFactory = new QuicTransportFactory();
            serverFactory.setApplicationProtocols(ALPN);
            serverFactory.setCertFile(certFile);
            serverFactory.setKeyFile(keyFile);
            serverFactory.setEarlyDataEnabled(true);
            serverFactory.start();
            serverEngine = serverFactory.createServerEngine(
                    InetAddress.getLoopbackAddress(), 0,
                    streamCapturingAcceptHandler(serverReceivedByStream, streamDataLatches), loop);
            InetSocketAddress serverAddress = (InetSocketAddress) serverEngine.getLocalAddress();

            firstClientEngine = captureSessionTicketViaRealHandshake(serverAddress, loop);
            SessionTicket ticket =
                    awaitSessionTicket(SERVER_NAME, serverAddress.getPort()).toTicket();

            byte[] clientInitialDcid = QuicHandshakeEndToEndTest.randomConnectionId();
            byte[] clientScid = QuicHandshakeEndToEndTest.randomConnectionId();
            TransportParameters clientParams = QuicHandshakeEndToEndTest.defaultTransportParameters(clientScid);
            QuicTestPeer secondClient = QuicTestPeer.newClient(clientInitialDcid, clientParams, ALPN);
            secondClient.presentSessionTicket(ticket);
            secondClient.startHandshake(SERVER_NAME);
            assertTrue("0-RTT keys should be derivable right after ClientHello is built",
                    secondClient.earlySecretsAvailableFired);

            byte[] initialDatagram = secondClient.buildPacket(EncryptionLevel.INITIAL,
                    clientInitialDcid, clientScid, false, false, 1200);

            long streamA = secondClient.openBidiStream();
            streamDataLatches.put(Long.valueOf(streamA), streamAReceived);
            secondClient.queueStreamData(streamA, "zero-rtt-a".getBytes(StandardCharsets.US_ASCII), false);
            byte[] zeroRttA = secondClient.buildZeroRttPacket(clientInitialDcid, clientScid, 0);

            long streamB = secondClient.openBidiStream();
            streamDataLatches.put(Long.valueOf(streamB), streamBReceived);
            secondClient.queueStreamData(streamB, "zero-rtt-b".getBytes(StandardCharsets.US_ASCII), false);
            byte[] zeroRttB = secondClient.buildZeroRttPacket(clientInitialDcid, clientScid, 0);

            byte[] coalesced = new byte[initialDatagram.length + zeroRttA.length + zeroRttB.length];
            System.arraycopy(initialDatagram, 0, coalesced, 0, initialDatagram.length);
            System.arraycopy(zeroRttA, 0, coalesced, initialDatagram.length, zeroRttA.length);
            System.arraycopy(zeroRttB, 0, coalesced, initialDatagram.length + zeroRttA.length, zeroRttB.length);

            rawClientChannel = DatagramChannel.open();
            rawClientChannel.send(ByteBuffer.wrap(coalesced), serverAddress);

            assertEquals("zero-rtt-a", new String(awaitStreamData(serverReceivedByStream, streamA, streamAReceived),
                    StandardCharsets.US_ASCII));
            assertEquals("zero-rtt-b", new String(awaitStreamData(serverReceivedByStream, streamB, streamBReceived),
                    StandardCharsets.US_ASCII));
        } finally {
            if (rawClientChannel != null) {
                rawClientChannel.close();
            }
            loop.shutdown();
            loop.awaitQuiesce(2000);
            if (firstClientEngine != null) {
                IntegrationLoop.close(firstClientEngine);
            }
            if (serverEngine != null) {
                IntegrationLoop.close(serverEngine);
            }
        }
    }

    /**
     * The negative-path counterpart to {@link
     * #testZeroRttPacketDeliversStreamDataToServer}: with 0-RTT
     * disabled server-side (the default), the same coalesced Initial +
     * 0-RTT datagram must not deliver the 0-RTT stream's data at all --
     * {@code isEarlyDataAccepted()} returning false means the server
     * never derives {@code zeroRttRecvKeys}, so the 0-RTT packet is
     * silently dropped (the same {@code keys == null} path already
     * exercised whenever 0-RTT is never attempted at all -- proving this
     * negative case doesn't require re-proving that the rest of the
     * handshake still completes, since every other test in this suite
     * already completes full handshakes through that exact code path).
     */
    @Test
    public void testZeroRttDisabledServerNeverDeliversStreamData() throws Exception {
        SessionTicketCache.clear();
        SelectorLoop loop = new SelectorLoop(0);
        loop.start();
        QuicEngine serverEngine = null;
        QuicEngine firstClientEngine = null;
        DatagramChannel rawClientChannel = null;
        try {
            final Map<Long, byte[]> serverReceivedByStream = new ConcurrentHashMap<Long, byte[]>();
            QuicTransportFactory serverFactory = new QuicTransportFactory();
            serverFactory.setApplicationProtocols(ALPN);
            serverFactory.setCertFile(certFile);
            serverFactory.setKeyFile(keyFile);
            serverFactory.setEarlyDataEnabled(true);
            serverFactory.start();
            serverEngine = serverFactory.createServerEngine(
                    InetAddress.getLoopbackAddress(), 0, streamCapturingAcceptHandler(serverReceivedByStream), loop);
            InetSocketAddress serverAddress = (InetSocketAddress) serverEngine.getLocalAddress();

            firstClientEngine = captureSessionTicketViaRealHandshake(serverAddress, loop);
            serverFactory.setEarlyDataEnabled(false); // the server now declines
            SessionTicket ticket =
                    awaitSessionTicket(SERVER_NAME, serverAddress.getPort()).toTicket();

            byte[] clientInitialDcid = QuicHandshakeEndToEndTest.randomConnectionId();
            byte[] clientScid = QuicHandshakeEndToEndTest.randomConnectionId();
            TransportParameters clientParams = QuicHandshakeEndToEndTest.defaultTransportParameters(clientScid);
            QuicTestPeer secondClient = QuicTestPeer.newClient(clientInitialDcid, clientParams, ALPN);
            secondClient.presentSessionTicket(ticket);
            secondClient.startHandshake(SERVER_NAME);

            byte[] initialDatagram = secondClient.buildPacket(EncryptionLevel.INITIAL,
                    clientInitialDcid, clientScid, false, false, 1200);
            long rejectedStream = secondClient.openBidiStream();
            secondClient.queueStreamData(rejectedStream,
                    "should-not-arrive".getBytes(StandardCharsets.US_ASCII), false);
            byte[] zeroRtt = secondClient.buildZeroRttPacket(clientInitialDcid, clientScid, 0);

            byte[] coalesced = new byte[initialDatagram.length + zeroRtt.length];
            System.arraycopy(initialDatagram, 0, coalesced, 0, initialDatagram.length);
            System.arraycopy(zeroRtt, 0, coalesced, initialDatagram.length, zeroRtt.length);

            rawClientChannel = DatagramChannel.open();

            final CountDownLatch serverRegistered = new CountDownLatch(1);
            final CountDownLatch serverDatagramProcessed = new CountDownLatch(1);
            final QuicEngine registeredServerEngine = serverEngine;
            QuicEngine.ConnectionRegisteredObserver previousRegistrar =
                    QuicEngine.connectionRegisteredObserver;
            QuicEngine.connectionRegisteredObserver =
                    new QuicEngine.ConnectionRegisteredObserver() {
                @Override
                public void connectionRegistered(QuicEngine engine, final QuicConnection connection) {
                    if (engine == registeredServerEngine) {
                        serverRegistered.countDown();
                        // registerConnectionId runs before receive() finishes
                        // parsing a coalesced Initial+0-RTT datagram; defer
                        // until the current datagram handler returns.
                        connection.getSelectorLoop().invokeLater(new Runnable() {
                            @Override
                            public void run() {
                                serverDatagramProcessed.countDown();
                            }
                        });
                    }
                }
            };
            try {
                rawClientChannel.send(ByteBuffer.wrap(coalesced), serverAddress);
                assertTrue(serverRegistered.await(5, TimeUnit.SECONDS));
                assertTrue("Server should finish processing the coalesced datagram within 5s",
                        serverDatagramProcessed.await(5, TimeUnit.SECONDS));
            } finally {
                QuicEngine.connectionRegisteredObserver = previousRegistrar;
            }

            assertFalse("Server must not have processed the rejected 0-RTT stream's data",
                    serverReceivedByStream.containsKey(rejectedStream));
        } finally {
            if (rawClientChannel != null) {
                rawClientChannel.close();
            }
            loop.shutdown();
            loop.awaitQuiesce(2000);
            if (firstClientEngine != null) {
                IntegrationLoop.close(firstClientEngine);
            }
            if (serverEngine != null) {
                IntegrationLoop.close(serverEngine);
            }
        }
    }

    private static StreamAcceptHandler streamCapturingAcceptHandler(final Map<Long, byte[]> receivedByStream) {
        return streamCapturingAcceptHandler(receivedByStream,
                new ConcurrentHashMap<Long, CountDownLatch>());
    }

    private static StreamAcceptHandler streamCapturingAcceptHandler(final Map<Long, byte[]> receivedByStream,
            final Map<Long, CountDownLatch> dataReceivedLatches) {
        return new StreamAcceptHandler() {
            @Override
            public ProtocolHandler acceptStream(final Endpoint stream) {
                return new ProtocolHandler() {
                    @Override
                    public void connected(Endpoint endpoint) {
                    }

                    @Override
                    public void receive(ByteBuffer data) {
                        byte[] bytes = new byte[data.remaining()];
                        data.get(bytes);
                        long streamId = ((QuicStreamEndpoint) stream).getStreamId();
                        receivedByStream.put(streamId, bytes);
                        CountDownLatch latch = dataReceivedLatches.get(Long.valueOf(streamId));
                        if (latch != null) {
                            latch.countDown();
                        }
                    }

                    @Override
                    public void securityEstablished(SecurityInfo info) {
                    }

                    @Override
                    public void readFinished() {
                        stream.close();
                    }

                    @Override
                    public void disconnected() {
                    }

                    @Override
                    public void error(Exception cause) {
                        fail("Server stream error: " + cause);
                    }
                };
            }
        };
    }

    /**
     * RFC 9000 section 13.2.4 ("Limiting Ranges by Tracking ACK Frames"):
     * an outgoing ACK frame's coverage must not be forgotten the moment
     * it is merely *written* -- only once this endpoint learns the peer
     * actually received it, by seeing an ACK for the packet that carried
     * it. Before this fix, {@code receivedUnacked} was cleared
     * unconditionally the instant an ACK frame was written into a
     * buffer, regardless of whether that packet then failed to seal, was
     * withheld by anti-amplification, failed to send, or was simply lost
     * on the wire -- any one of those would permanently forget every
     * packet number the ACK covered, with no retry, guaranteeing the
     * peer would eventually (and wrongly) conclude those packets were
     * lost and retransmit them.
     *
     * <p>Exercised directly, white-box, against a real, fully-handshaken
     * server {@link QuicConnection} -- {@code flush()} itself is
     * package-private and called directly, and the new private
     * {@code retireAcknowledgedRanges} is invoked via reflection to
     * simulate the peer's own confirmation arriving:
     * <ol>
     * <li>Seed a synthetic "received, not yet acked" peer packet number,
     * flush (sends a real ACK covering it), and confirm the number is
     * <em>not</em> discarded merely because that ACK was sent -- the
     * core regression this test targets.</li>
     * <li>Without ever confirming that first ACK, seed a second
     * synthetic packet number and flush again: the new ACK-carrying
     * packet's recorded coverage must include <em>both</em> numbers,
     * proving unconfirmed coverage survives across multiple flushes
     * (exactly what a lost first ACK datagram needs to be safe).</li>
     * <li>Only once the peer's own ACK for the <em>first</em>
     * ACK-carrying packet is simulated does that packet's specific
     * coverage retire -- and only that coverage, not the second,
     * unrelated packet's.</li>
     * </ol>
     */
    @Test
    public void testAckCoverageRetainedUntilConfirmedByPeer() throws Exception {
        SelectorLoop loop = new SelectorLoop(0);
        loop.start();
        QuicEngine serverEngine = null;
        QuicEngine clientEngine = null;
        try {
            QuicTransportFactory serverFactory = new QuicTransportFactory();
            serverFactory.setApplicationProtocols(ALPN);
            serverFactory.setCertFile(certFile);
            serverFactory.setKeyFile(keyFile);
            serverFactory.start();

            final AtomicReference<QuicConnection> serverConnectionRef = new AtomicReference<QuicConnection>();
            final CountDownLatch serverConnected = new CountDownLatch(1);
            final CountDownLatch oneRttKeysReady = new CountDownLatch(1);

            serverEngine = serverFactory.createServerEngine(
                    InetAddress.getLoopbackAddress(), 0,
                    serverConnectionAwaitingOneRttKeys(serverConnectionRef, serverConnected, oneRttKeysReady),
                    loop);
            InetSocketAddress serverAddress = (InetSocketAddress) serverEngine.getLocalAddress();

            QuicTransportFactory clientFactory = new QuicTransportFactory();
            clientFactory.setApplicationProtocols(ALPN);
            clientFactory.setVerifyPeer(false);
            clientFactory.start();

            clientEngine = clientFactory.connect(
                    InetAddress.getLoopbackAddress(), serverAddress.getPort(),
                    new QuicEngine.ConnectionAcceptedHandler() {
                        @Override
                        public void connectionAccepted(QuicConnection connection) {
                        }
                    }, loop, SERVER_NAME);

            assertTrue("Server should have accepted the connection within 5s",
                    serverConnected.await(5, TimeUnit.SECONDS));

            QuicConnection serverConnection = serverConnectionRef.get();

            // connectionAccepted can fire a hair before 1-RTT send keys
            // are actually installed; wait for them before manipulating
            // the connection directly.
            assertTrue("Server should have 1-RTT send keys within 5s",
                    oneRttKeysReady.await(5, TimeUnit.SECONDS));
            waitForConnectionIdle(serverConnection);

            final AtomicReference<Throwable> coverageFailure = new AtomicReference<Throwable>();
            final CountDownLatch coverageDone = new CountDownLatch(1);
            loop.invokeLater(new Runnable() {
                @Override
                public void run() {
                    try {
                        // --- Step 1: seed one synthetic unacked peer packet, flush ---
                        long firstPeerPacketNumber = 999L;
                        seedReceivedUnacked(serverConnection, firstPeerPacketNumber);
                        long firstAckCarryingPacketNumber = getNextOneRttSendPacketNumber(serverConnection);
                        serverConnection.flush();

                        assertTrue("The synthetic packet number must still be tracked as unacked immediately "
                                + "after flush() merely built and sent the ACK covering it -- confirmation "
                                + "from the peer, not the act of writing the frame, is what should retire it",
                                getReceivedUnackedOneRtt(serverConnection)
                                        .contains(Long.valueOf(firstPeerPacketNumber)));
                        // (the connection's own handshake has left other packet
                        // numbers pending too: every packet received is
                        // acknowledged, ack-eliciting or not)
                        long[] firstCoverage = getSentAckCoverageOneRtt(serverConnection)
                                .get(Long.valueOf(firstAckCarryingPacketNumber));
                        java.util.Arrays.sort(firstCoverage);
                        assertTrue("The ACK-carrying packet's recorded coverage should include what "
                                + "was pending at the moment it was built",
                                java.util.Arrays.binarySearch(firstCoverage, firstPeerPacketNumber) >= 0);
                        assertFalse(java.util.Arrays.binarySearch(firstCoverage, 1000L) >= 0);

                        // --- Step 2: without confirming the first ACK, seed a second
                        // packet and flush again -- the first packet's coverage must
                        // still be pending and get folded into the new ACK too. ---
                        long secondPeerPacketNumber = 1000L;
                        seedReceivedUnacked(serverConnection, secondPeerPacketNumber);
                        long secondAckCarryingPacketNumber = getNextOneRttSendPacketNumber(serverConnection);
                        serverConnection.flush();

                        long[] secondCoverage = getSentAckCoverageOneRtt(serverConnection)
                                .get(Long.valueOf(secondAckCarryingPacketNumber));
                        java.util.Arrays.sort(secondCoverage);
                        assertTrue("An unconfirmed first ACK's coverage must survive into a second, "
                                + "later flush -- exactly what protects against the first ACK datagram "
                                + "never reaching the peer",
                                java.util.Arrays.binarySearch(secondCoverage, firstPeerPacketNumber) >= 0
                                        && java.util.Arrays.binarySearch(secondCoverage, secondPeerPacketNumber) >= 0);

                        // --- Step 3: simulate the peer confirming only the *first*
                        // ACK-carrying packet -- only its specific coverage retires. ---
                        LossDetector lossDetector =
                                getPrivateField(serverConnection, "lossDetector", LossDetector.class);
                        LossDetector.AckResult ackResult = lossDetector.onAckReceived(EncryptionLevel.ONE_RTT,
                                firstAckCarryingPacketNumber, 0,
                                new long[][] { { firstAckCarryingPacketNumber, firstAckCarryingPacketNumber } },
                                25, System.currentTimeMillis(), true);
                        assertEquals("Sanity check: the loss detector must recognize the first ACK-carrying "
                                + "packet as genuinely in flight and newly acked", 1, ackResult.getNewlyAcked().size());

                        Method retire = QuicConnection.class.getDeclaredMethod(
                                "retireAcknowledgedRanges", EncryptionLevel.class, List.class);
                        retire.setAccessible(true);
                        retire.invoke(serverConnection, EncryptionLevel.ONE_RTT, ackResult.getNewlyAcked());

                        assertFalse("Once the peer confirms it received the first ACK, the packet number it "
                                + "covered must finally be retired",
                                getReceivedUnackedOneRtt(serverConnection)
                                        .contains(Long.valueOf(firstPeerPacketNumber)));
                        assertTrue("The second, still-unconfirmed packet number must be untouched by "
                                + "retiring the first",
                                getReceivedUnackedOneRtt(serverConnection)
                                        .contains(Long.valueOf(secondPeerPacketNumber)));
                        assertNull("The first packet's coverage tracking entry itself must also be cleaned "
                                + "up once retired",
                                getSentAckCoverageOneRtt(serverConnection)
                                        .get(Long.valueOf(firstAckCarryingPacketNumber)));
                    } catch (Throwable t) {
                        coverageFailure.set(t);
                    } finally {
                        coverageDone.countDown();
                    }
                }
            });
            assertTrue("ACK coverage checks should run on the loop thread within 5s",
                    coverageDone.await(5, TimeUnit.SECONDS));
            if (coverageFailure.get() != null) {
                Throwable t = coverageFailure.get();
                if (t instanceof Exception) {
                    throw (Exception) t;
                }
                throw (Error) t;
            }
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

    /**
     * RFC 9002 section 2: a packet is "in flight" only when it is
     * ack-eliciting or contains a PADDING frame. Before this fix,
     * {@code buildProtectedPacket} passed {@code inFlight = true} to
     * {@code LossDetector.onPacketSent} unconditionally, so a bare
     * ACK-only packet (nothing else owed -- no CRYPTO/STREAM/HANDSHAKE_DONE/
     * etc.) still inflated bytes-in-flight and would have counted toward
     * a spurious congestion-window reduction had it ever been (wrongly)
     * declared lost.
     */
    @Test
    public void testAckOnlyPacketIsNotCountedInFlight() throws Exception {
        SelectorLoop loop = new SelectorLoop(0);
        loop.start();
        QuicEngine serverEngine = null;
        QuicEngine clientEngine = null;
        try {
            QuicTransportFactory serverFactory = new QuicTransportFactory();
            serverFactory.setApplicationProtocols(ALPN);
            serverFactory.setCertFile(certFile);
            serverFactory.setKeyFile(keyFile);
            serverFactory.start();

            final AtomicReference<QuicConnection> serverConnectionRef = new AtomicReference<QuicConnection>();
            final CountDownLatch serverConnected = new CountDownLatch(1);
            final CountDownLatch oneRttKeysReady = new CountDownLatch(1);

            serverEngine = serverFactory.createServerEngine(
                    InetAddress.getLoopbackAddress(), 0,
                    serverConnectionAwaitingOneRttKeys(serverConnectionRef, serverConnected, oneRttKeysReady),
                    loop);
            InetSocketAddress serverAddress = (InetSocketAddress) serverEngine.getLocalAddress();

            QuicTransportFactory clientFactory = new QuicTransportFactory();
            clientFactory.setApplicationProtocols(ALPN);
            clientFactory.setVerifyPeer(false);
            clientFactory.start();

            clientEngine = clientFactory.connect(
                    InetAddress.getLoopbackAddress(), serverAddress.getPort(),
                    new QuicEngine.ConnectionAcceptedHandler() {
                        @Override
                        public void connectionAccepted(QuicConnection connection) {
                        }
                    }, loop, SERVER_NAME);

            assertTrue("Server should have accepted the connection within 5s",
                    serverConnected.await(5, TimeUnit.SECONDS));

            QuicConnection serverConnection = serverConnectionRef.get();

            assertTrue("Server should have 1-RTT send keys within 5s",
                    oneRttKeysReady.await(5, TimeUnit.SECONDS));
            waitForConnectionIdle(serverConnection);

            final long peerPacketNumber = 4242L;
            final AtomicReference<SentPacket> sentRef = new AtomicReference<SentPacket>();
            final AtomicLong bytesInFlightBeforeRef = new AtomicLong();
            final AtomicLong bytesInFlightAfterRef = new AtomicLong();
            final AtomicReference<Throwable> ackOnlyFailure = new AtomicReference<Throwable>();
            final CountDownLatch ackOnlyDone = new CountDownLatch(1);
            loop.invokeLater(new Runnable() {
                @Override
                public void run() {
                    try {
                        LossDetector lossDetector =
                                getPrivateField(serverConnection, "lossDetector", LossDetector.class);
                        CongestionController congestionController = lossDetector.getCongestionController();
                        bytesInFlightBeforeRef.set(congestionController.getBytesInFlight());

                        seedReceivedUnacked(serverConnection, peerPacketNumber);
                        long ackOnlyPacketNumber = getNextOneRttSendPacketNumber(serverConnection);
                        serverConnection.flush();

                        sentRef.set(findSentPacket(lossDetector, EncryptionLevel.ONE_RTT, ackOnlyPacketNumber));
                        bytesInFlightAfterRef.set(congestionController.getBytesInFlight());
                    } catch (Throwable t) {
                        ackOnlyFailure.set(t);
                    } finally {
                        ackOnlyDone.countDown();
                    }
                }
            });
            assertTrue("ACK-only seed/flush should run on the loop thread within 5s",
                    ackOnlyDone.await(5, TimeUnit.SECONDS));
            if (ackOnlyFailure.get() != null) {
                Throwable t = ackOnlyFailure.get();
                if (t instanceof Exception) {
                    throw (Exception) t;
                }
                throw (Error) t;
            }

            SentPacket sent = sentRef.get();
            assertNotNull("The ACK-only packet must still be tracked by the loss detector", sent);
            assertFalse("An ACK-only packet carries no ack-eliciting frame", sent.isAckEliciting());
            assertFalse("An ACK-only packet must not count as in flight (RFC 9002 section 2)",
                    sent.isInFlight());
            assertEquals("Bytes in flight must be unchanged by an ACK-only packet",
                    bytesInFlightBeforeRef.get(), bytesInFlightAfterRef.get());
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

    /**
     * RFC 9000 section 13.2.5/19.3 (ACK Delay) and section 18.2
     * (max_ack_delay): before this fix, the outgoing ACK Delay field was
     * always written as {@code 0} regardless of how long this endpoint
     * actually sat on the acknowledgment, and {@code peerMaxAckDelay()}
     * ignored whatever the peer's transport parameters actually
     * declared, always returning a hardcoded {@code 25}.
     */
    @Test
    public void testOutgoingAckDelayAndPeerMaxAckDelayReflectRealState() throws Exception {
        SelectorLoop loop = new SelectorLoop(0);
        loop.start();
        QuicEngine serverEngine = null;
        QuicEngine clientEngine = null;
        try {
            QuicTransportFactory serverFactory = new QuicTransportFactory();
            serverFactory.setApplicationProtocols(ALPN);
            serverFactory.setCertFile(certFile);
            serverFactory.setKeyFile(keyFile);
            serverFactory.start();

            final AtomicReference<QuicConnection> serverConnectionRef = new AtomicReference<QuicConnection>();
            final CountDownLatch serverConnected = new CountDownLatch(1);
            final CountDownLatch oneRttKeysReady = new CountDownLatch(1);

            serverEngine = serverFactory.createServerEngine(
                    InetAddress.getLoopbackAddress(), 0,
                    serverConnectionAwaitingOneRttKeys(serverConnectionRef, serverConnected, oneRttKeysReady),
                    loop);
            InetSocketAddress serverAddress = (InetSocketAddress) serverEngine.getLocalAddress();

            QuicTransportFactory clientFactory = new QuicTransportFactory();
            clientFactory.setApplicationProtocols(ALPN);
            clientFactory.setVerifyPeer(false);
            clientFactory.start();

            clientEngine = clientFactory.connect(
                    InetAddress.getLoopbackAddress(), serverAddress.getPort(),
                    new QuicEngine.ConnectionAcceptedHandler() {
                        @Override
                        public void connectionAccepted(QuicConnection connection) {
                        }
                    }, loop, SERVER_NAME);

            assertTrue("Server should have accepted the connection within 5s",
                    serverConnected.await(5, TimeUnit.SECONDS));

            QuicConnection serverConnection = serverConnectionRef.get();

            assertTrue("Server should have 1-RTT send keys within 5s",
                    oneRttKeysReady.await(5, TimeUnit.SECONDS));
            waitForConnectionIdle(serverConnection);

            // computeAckDelay reads largestReceivedTime, which the loop
            // thread updates on every received packet -- marshal the
            // synthetic-time manipulation onto that thread (same pattern
            // as waitForIdleAndReadSendPacketNumber below).
            final AtomicReference<Throwable> ackDelayFailure = new AtomicReference<Throwable>();
            final CountDownLatch ackDelayDone = new CountDownLatch(1);
            loop.invokeLater(new Runnable() {
                @Override
                public void run() {
                    try {
                        Method computeAckDelay = QuicConnection.class.getDeclaredMethod(
                                "computeAckDelay", EncryptionLevel.class);
                        computeAckDelay.setAccessible(true);

                        long[] largestReceivedTime =
                                getPrivateField(serverConnection, "largestReceivedTime", long[].class);
                        long originalTime = largestReceivedTime[EncryptionLevel.ONE_RTT.ordinal()];

                        largestReceivedTime[EncryptionLevel.ONE_RTT.ordinal()] = -1;
                        long delayWhenNeverReceived =
                                (Long) computeAckDelay.invoke(serverConnection, EncryptionLevel.ONE_RTT);
                        assertEquals("No delay should be reported before any packet has been received at this level",
                                0, delayWhenNeverReceived);

                        long simulatedElapsedMillis = 200;
                        // the connection measures with a monotonic nanosecond clock
                        largestReceivedTime[EncryptionLevel.ONE_RTT.ordinal()] =
                                System.nanoTime() - simulatedElapsedMillis * 1000000L;
                        long delay = (Long) computeAckDelay.invoke(serverConnection, EncryptionLevel.ONE_RTT);
                        assertTrue("A real elapsed receipt-to-send gap must produce a nonzero ACK Delay, "
                                + "not the old hardcoded zero (was " + delay + ")", delay > 0);
                        long expectedApprox = (simulatedElapsedMillis * 1000) >>> 3;
                        assertTrue("ACK Delay should be roughly consistent with the simulated elapsed time "
                                + "(expected around " + expectedApprox + ", was " + delay + ")",
                                delay >= expectedApprox / 4 && delay <= expectedApprox * 8);

                        largestReceivedTime[EncryptionLevel.ONE_RTT.ordinal()] = originalTime;

                        // The delay is reported in microseconds and also reflects any
                        // ACK_FREQUENCY request in force; pin that state to "none" so
                        // that only the transport parameter is being tested.
                        Method peerMaxAckDelay =
                                QuicConnection.class.getDeclaredMethod("peerMaxAckDelayMicros");
                        peerMaxAckDelay.setAccessible(true);
                        Object originalAcked = getField(serverConnection, "ackFrequencyAckedDelayMicros");
                        Object originalPending = getField(serverConnection, "ackFrequencyPendingDelayMicros");
                        setPrivateField(serverConnection, "ackFrequencyAckedDelayMicros", Long.valueOf(-1));
                        setPrivateField(serverConnection, "ackFrequencyPendingDelayMicros", Long.valueOf(-1));

                        TransportParameters original =
                                getPrivateField(serverConnection, "peerTransportParameters", TransportParameters.class);
                        assertNotNull("A real handshake should have populated peer transport parameters", original);

                        setPrivateField(serverConnection, "peerTransportParameters", null);
                        long defaultDelay = (Long) peerMaxAckDelay.invoke(serverConnection);
                        assertEquals("With no peer transport parameters yet, the RFC default must apply",
                                TransportParameters.DEFAULT_MAX_ACK_DELAY * 1000L, defaultDelay);

                        TransportParameters custom = new TransportParameters();
                        custom.setMaxAckDelay(777);
                        setPrivateField(serverConnection, "peerTransportParameters", custom);
                        long customDelay = (Long) peerMaxAckDelay.invoke(serverConnection);
                        assertEquals("The peer's actual declared max_ack_delay must be used, not a hardcoded value",
                                777 * 1000L, customDelay);

                        setPrivateField(serverConnection, "peerTransportParameters", original);
                        setPrivateField(serverConnection, "ackFrequencyAckedDelayMicros", originalAcked);
                        setPrivateField(serverConnection, "ackFrequencyPendingDelayMicros", originalPending);
                    } catch (Throwable t) {
                        ackDelayFailure.set(t);
                    } finally {
                        ackDelayDone.countDown();
                    }
                }
            });
            assertTrue("ACK Delay / peerMaxAckDelay checks should run on the loop thread within 5s",
                    ackDelayDone.await(5, TimeUnit.SECONDS));
            if (ackDelayFailure.get() != null) {
                Throwable t = ackDelayFailure.get();
                if (t instanceof Exception) {
                    throw (Exception) t;
                }
                throw (Error) t;
            }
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

    /**
     * RFC 9001 section 4.9 ("Discarding Unused Keys"): once Initial or
     * Handshake keys are no longer needed, an endpoint MUST discard
     * them -- and per RFC 9002 Appendix A.11, retire the corresponding
     * loss-detection packet-number space. Before this fix, neither ever
     * happened: the {@code discarded} array was declared but never set
     * true anywhere, and {@code LossDetector.discardPacketNumberSpace}
     * had no caller in the entire codebase, so every connection kept
     * its Initial/Handshake send and receive keys, and the loss
     * detector kept accumulating {@code sentPackets} entries for those
     * two packet-number spaces, for the connection's entire lifetime --
     * an unbounded memory leak, and (for any Initial/Handshake packet
     * that was ever sent but never acknowledged) bytes permanently and
     * incorrectly charged against the congestion window.
     *
     * <p>Verified on both ends of a real handshake: the client discards
     * Initial keys once it has sent a Handshake packet and Handshake
     * keys once it receives HANDSHAKE_DONE; the server discards Initial
     * keys once it has processed a Handshake packet and Handshake keys
     * once it confirms the handshake (queues HANDSHAKE_DONE). 1-RTT
     * must never be discarded.
     */
    @Test
    public void testInitialAndHandshakeStateDiscardedOnceNoLongerNeeded() throws Exception {
        SelectorLoop loop = new SelectorLoop(0);
        loop.start();
        QuicEngine serverEngine = null;
        QuicEngine clientEngine = null;
        try {
            QuicTransportFactory serverFactory = new QuicTransportFactory();
            serverFactory.setApplicationProtocols(ALPN);
            serverFactory.setCertFile(certFile);
            serverFactory.setKeyFile(keyFile);
            serverFactory.start();

            final AtomicReference<QuicConnection> serverConnectionRef = new AtomicReference<QuicConnection>();
            final CountDownLatch serverConnected = new CountDownLatch(1);

            serverEngine = serverFactory.createServerEngine(
                    InetAddress.getLoopbackAddress(), 0,
                    new QuicEngine.ConnectionAcceptedHandler() {
                        @Override
                        public void connectionAccepted(QuicConnection connection) {
                            serverConnectionRef.set(connection);
                            serverConnected.countDown();
                        }
                    }, loop);
            InetSocketAddress serverAddress = (InetSocketAddress) serverEngine.getLocalAddress();

            QuicTransportFactory clientFactory = new QuicTransportFactory();
            clientFactory.setApplicationProtocols(ALPN);
            clientFactory.setVerifyPeer(false);
            clientFactory.start();

            final CountDownLatch clientConnected = new CountDownLatch(1);
            clientEngine = clientFactory.connect(
                    InetAddress.getLoopbackAddress(), serverAddress.getPort(),
                    new QuicEngine.ConnectionAcceptedHandler() {
                        @Override
                        public void connectionAccepted(QuicConnection connection) {
                            clientConnected.countDown();
                        }
                    }, loop, SERVER_NAME);

            assertTrue("Server should have accepted the connection within 5s",
                    serverConnected.await(5, TimeUnit.SECONDS));
            assertTrue("Client should have completed its handshake within 5s",
                    clientConnected.await(5, TimeUnit.SECONDS));

            QuicConnection serverConnection = serverConnectionRef.get();
            QuicConnection clientConnection = getPrivateField(clientEngine, "clientConnection", QuicConnection.class);

            awaitLevelDiscarded(serverConnection, EncryptionLevel.HANDSHAKE);
            awaitLevelDiscarded(clientConnection, EncryptionLevel.HANDSHAKE);

            for (QuicConnection conn : new QuicConnection[] { serverConnection, clientConnection }) {
                assertTrue("Initial state should be discarded once no longer needed",
                        isLevelDiscarded(conn, EncryptionLevel.INITIAL));
                assertTrue("Handshake state should be discarded once the handshake is confirmed",
                        isLevelDiscarded(conn, EncryptionLevel.HANDSHAKE));
                assertFalse("1-RTT must never be discarded", isLevelDiscarded(conn, EncryptionLevel.ONE_RTT));

                Map<EncryptionLevel, PacketProtectionKeys> sendKeys = getSendKeys(conn);
                assertNull("Initial send keys must be discarded", sendKeys.get(EncryptionLevel.INITIAL));
                assertNull("Handshake send keys must be discarded", sendKeys.get(EncryptionLevel.HANDSHAKE));
                assertNotNull("1-RTT send keys must remain", sendKeys.get(EncryptionLevel.ONE_RTT));

                Map<EncryptionLevel, PacketProtectionKeys> recvKeys = getRecvKeys(conn);
                assertNull("Initial receive keys must be discarded", recvKeys.get(EncryptionLevel.INITIAL));
                assertNull("Handshake receive keys must be discarded", recvKeys.get(EncryptionLevel.HANDSHAKE));
                assertNotNull("1-RTT receive keys must remain", recvKeys.get(EncryptionLevel.ONE_RTT));

                LossDetector lossDetector = getPrivateField(conn, "lossDetector", LossDetector.class);
                assertTrue("LossDetector must have discarded the Initial packet-number space",
                        getSentPacketsForLevel(lossDetector, EncryptionLevel.INITIAL).isEmpty());
                assertTrue("LossDetector must have discarded the Handshake packet-number space",
                        getSentPacketsForLevel(lossDetector, EncryptionLevel.HANDSHAKE).isEmpty());
            }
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

    private static boolean isLevelDiscarded(QuicConnection connection, EncryptionLevel level) throws Exception {
        boolean[] discarded = getPrivateField(connection, "discarded", boolean[].class);
        return discarded[level.ordinal()];
    }

    private static Map<EncryptionLevel, PacketProtectionKeys> getSendKeys(QuicConnection connection) throws Exception {
        @SuppressWarnings("unchecked")
        Map<EncryptionLevel, PacketProtectionKeys> sendKeys =
                getPrivateField(connection, "sendKeys", Map.class);
        return sendKeys;
    }

    private static Map<EncryptionLevel, PacketProtectionKeys> getRecvKeys(QuicConnection connection) throws Exception {
        @SuppressWarnings("unchecked")
        Map<EncryptionLevel, PacketProtectionKeys> recvKeys =
                getPrivateField(connection, "recvKeys", Map.class);
        return recvKeys;
    }

    private static java.util.NavigableMap<Long, SentPacket> getSentPacketsForLevel(LossDetector lossDetector,
            EncryptionLevel level) throws Exception {
        @SuppressWarnings("unchecked")
        Map<EncryptionLevel, java.util.NavigableMap<Long, SentPacket>> sentPackets =
                getPrivateField(lossDetector, "sentPackets", Map.class);
        return sentPackets.get(level);
    }

    private static SentPacket findSentPacket(LossDetector lossDetector, EncryptionLevel level, long packetNumber)
            throws Exception {
        return getSentPacketsForLevel(lossDetector, level).get(packetNumber);
    }

    private static Object getOneRttSendKeys(QuicConnection connection) throws Exception {
        @SuppressWarnings("unchecked")
        Map<EncryptionLevel, Object> sendKeys = getPrivateField(connection, "sendKeys", Map.class);
        return sendKeys.get(EncryptionLevel.ONE_RTT);
    }

    private static long getNextOneRttSendPacketNumber(QuicConnection connection) throws Exception {
        long[] sendPacketNumber = getPrivateField(connection, "sendPacketNumber", long[].class);
        return sendPacketNumber[EncryptionLevel.ONE_RTT.ordinal()];
    }

    private static void seedReceivedUnacked(QuicConnection connection, long peerPacketNumber) throws Exception {
        @SuppressWarnings("unchecked")
        Map<EncryptionLevel, TreeSet<Long>> receivedUnacked =
                getPrivateField(connection, "receivedUnacked", Map.class);
        TreeSet<Long> unacked = receivedUnacked.get(EncryptionLevel.ONE_RTT);
        if (unacked == null) {
            unacked = new TreeSet<Long>();
            receivedUnacked.put(EncryptionLevel.ONE_RTT, unacked);
        }
        unacked.add(Long.valueOf(peerPacketNumber));
        boolean[] ackOwed = getPrivateField(connection, "ackOwed", boolean[].class);
        ackOwed[EncryptionLevel.ONE_RTT.ordinal()] = true;
    }

    private static TreeSet<Long> getReceivedUnackedOneRtt(QuicConnection connection) throws Exception {
        @SuppressWarnings("unchecked")
        Map<EncryptionLevel, TreeSet<Long>> receivedUnacked =
                getPrivateField(connection, "receivedUnacked", Map.class);
        return receivedUnacked.get(EncryptionLevel.ONE_RTT);
    }

    private static Map<Long, long[]> getSentAckCoverageOneRtt(QuicConnection connection) throws Exception {
        @SuppressWarnings("unchecked")
        Map<EncryptionLevel, Map<Long, long[]>> sentAckCoverage =
                getPrivateField(connection, "sentAckCoverage", Map.class);
        return sentAckCoverage.get(EncryptionLevel.ONE_RTT);
    }

    // Completes a normal production client handshake against the given
    // server (opening and immediately closing a stream, sending no
    // data), which is enough to make the server issue a session ticket
    // (see testSessionTicketCapturedAfterHandshake) -- polls until it
    // appears in SessionTicketCache. Returns the client engine so the
    // caller can close it; the caller is expected to already have
    // cleared SessionTicketCache and to read the ticket back out itself.
    private static QuicEngine captureSessionTicketViaRealHandshake(InetSocketAddress serverAddress, SelectorLoop loop)
            throws Exception {
        QuicTransportFactory clientFactory = new QuicTransportFactory();
        clientFactory.setApplicationProtocols(ALPN);
        clientFactory.setVerifyPeer(false);
        clientFactory.start();

        final CountDownLatch clientFin = new CountDownLatch(1);
        QuicEngine clientEngine = clientFactory.connect(
                InetAddress.getLoopbackAddress(), serverAddress.getPort(),
                new ProtocolHandler() {
                    @Override
                    public void connected(Endpoint endpoint) {
                        endpoint.close();
                    }

                    @Override
                    public void receive(ByteBuffer data) {
                    }

                    @Override
                    public void securityEstablished(SecurityInfo info) {
                    }

                    @Override
                    public void readFinished() {
                        clientFin.countDown();
                    }

                    @Override
                    public void disconnected() {
                    }

                    @Override
                    public void error(Exception cause) {
                        fail("Ticket-capture client stream error: " + cause);
                    }
                }, loop, SERVER_NAME);

        assertTrue("Ticket-capture client stream should close within 5s", clientFin.await(5, TimeUnit.SECONDS));

        SessionTicketCache.Entry entry = awaitSessionTicket(SERVER_NAME, serverAddress.getPort());
        assertNotNull("A session ticket should have been cached after the handshake", entry);
        return clientEngine;
    }

    private static byte[] awaitStreamData(Map<Long, byte[]> received, long streamId,
            CountDownLatch receivedLatch) throws InterruptedException {
        assertTrue("Server never received data for stream " + streamId + " within 5s",
                receivedLatch.await(5, TimeUnit.SECONDS));
        byte[] data = received.get(streamId);
        assertNotNull(data);
        return data;
    }

    /**
     * The genuine end-to-end proof of Part 3 of the 0-RTT work: a real
     * second {@link HttpClient}-shaped connection (production {@link
     * QuicTransportFactory}/{@link QuicEngine} client, not the
     * hand-driven {@link QuicTestPeer} the earlier 0-RTT tests use)
     * automatically presents a cached session ticket and sends data from
     * {@link QuicEngine.EarlyDataHandler#earlyDataReady} -- fired before
     * the handshake otherwise completes -- and that data genuinely
     * arrives server-side while the client's own {@link
     * QuicConnection#isEstablished()} is still false. Not just "fast":
     * a real fewer-round-trips proof.
     */
    @Test
    public void testEarlyDataHandlerSendsBeforeHandshakeCompletes() throws Exception {
        SessionTicketCache.clear();
        SelectorLoop loop = new SelectorLoop(0);
        loop.start();
        QuicEngine serverEngine = null;
        QuicEngine firstClientEngine = null;
        QuicEngine secondClientEngine = null;
        try {
            final Map<Long, byte[]> serverReceivedByStream = new ConcurrentHashMap<Long, byte[]>();
            final Map<Long, CountDownLatch> streamDataLatches = new ConcurrentHashMap<Long, CountDownLatch>();
            final CountDownLatch streamZeroReceived = new CountDownLatch(1);
            streamDataLatches.put(Long.valueOf(0L), streamZeroReceived);
            QuicTransportFactory serverFactory = new QuicTransportFactory();
            serverFactory.setApplicationProtocols(ALPN);
            serverFactory.setCertFile(certFile);
            serverFactory.setKeyFile(keyFile);
            serverFactory.setEarlyDataEnabled(true);
            serverFactory.start();
            serverEngine = serverFactory.createServerEngine(
                    InetAddress.getLoopbackAddress(), 0,
                    streamCapturingAcceptHandler(serverReceivedByStream, streamDataLatches), loop);
            InetSocketAddress serverAddress = (InetSocketAddress) serverEngine.getLocalAddress();

            firstClientEngine = captureSessionTicketViaRealHandshake(serverAddress, loop);

            QuicTransportFactory secondClientFactory = new QuicTransportFactory();
            secondClientFactory.setApplicationProtocols(ALPN);
            secondClientFactory.setVerifyPeer(false);
            secondClientFactory.setEarlyDataEnabled(true);
            secondClientFactory.start();

            final AtomicReference<Boolean> establishedAtSendTime = new AtomicReference<Boolean>();
            final AtomicReference<QuicConnection> clientConnectionRef = new AtomicReference<QuicConnection>();
            final CountDownLatch earlyDataSent = new CountDownLatch(1);
            final CountDownLatch clientHandshakeComplete = new CountDownLatch(1);

            secondClientEngine = secondClientFactory.connect(
                    InetAddress.getLoopbackAddress(), serverAddress.getPort(),
                    new QuicEngine.ConnectionAcceptedHandler() {
                        @Override
                        public void connectionAccepted(QuicConnection connection) {
                            clientHandshakeComplete.countDown();
                        }
                    },
                    new QuicEngine.EarlyDataHandler() {
                        @Override
                        public void earlyDataReady(QuicConnection connection) {
                            establishedAtSendTime.set(connection.isEstablished());
                            clientConnectionRef.set(connection);
                            Endpoint endpoint = connection.openStream(new ProtocolHandler() {
                                @Override
                                public void connected(Endpoint endpoint) {
                                }

                                @Override
                                public void receive(ByteBuffer data) {
                                }

                                @Override
                                public void securityEstablished(SecurityInfo info) {
                                }

                                @Override
                                public void disconnected() {
                                }

                                @Override
                                public void error(Exception cause) {
                                    fail("Client 0-RTT stream error: " + cause);
                                }
                            });
                            endpoint.send(ByteBuffer.wrap("zero-rtt-payload".getBytes(StandardCharsets.US_ASCII)));
                            earlyDataSent.countDown();
                        }
                    },
                    loop, SERVER_NAME);

            assertTrue("earlyDataReady should fire", earlyDataSent.await(5, TimeUnit.SECONDS));
            assertNotNull("earlyDataReady should have observed the connection's established state",
                    establishedAtSendTime.get());
            assertFalse("Connection must not yet be established when 0-RTT data is queued -- "
                    + "otherwise this isn't proving genuine 0-RTT, just a fast handshake",
                    establishedAtSendTime.get().booleanValue());

            assertEquals("zero-rtt-payload", new String(awaitStreamData(serverReceivedByStream, 0L, streamZeroReceived),
                    StandardCharsets.US_ASCII));

            assertTrue("Client handshake should complete after 0-RTT data is accepted",
                    clientHandshakeComplete.await(5, TimeUnit.SECONDS));

            // Positive-path regression guard for Part 4's rejection
            // handling, added alongside it: accepted 0-RTT must not
            // trigger any resend-as-if-rejected bookkeeping.
            Object zeroRttState = getPrivateField(clientConnectionRef.get(), "zeroRttState", Object.class);
            assertEquals("ACCEPTED", zeroRttState.toString());
            @SuppressWarnings("unchecked")
            Map<Long, ?> sentZeroRttStream = getPrivateField(clientConnectionRef.get(), "sentZeroRttStream", Map.class);
            assertFalse("Accepted 0-RTT data should still be recorded as sent, not discarded",
                    sentZeroRttStream.isEmpty());
        } finally {
            loop.shutdown();
            loop.awaitQuiesce(2000);
            if (secondClientEngine != null) {
                IntegrationLoop.close(secondClientEngine);
            }
            if (firstClientEngine != null) {
                IntegrationLoop.close(firstClientEngine);
            }
            if (serverEngine != null) {
                IntegrationLoop.close(serverEngine);
            }
        }
    }

    /**
     * RFC 9000 section 7.4.1: a server accepting 0-RTT must not send
     * real transport parameters more restrictive than what it remembered
     * offering (what the client's already-sent 0-RTT data assumed).
     * {@code QuicConnection} enforces this defensively on the client side
     * (not itself an RFC requirement -- the obligation is the server's --
     * but continuing under limits the peer has just contradicted isn't
     * safe either way).
     *
     * <p>Drives a real second connection through a real 0-RTT handshake
     * (accepted, confirmed via the private {@code zeroRttState} field) so
     * the remembered transport parameters used for the comparison are
     * genuine, then directly re-invokes the same {@code
     * QuicTlsEngineListener} callback Agent15 would call
     * ({@code transportParametersReceived}) with a hand-built, deliberately
     * shrunk {@link TransportParameters} -- simulating a second, hostile
     * or broken delivery of transport parameters -- and asserts the
     * connection closes with the expected reason.
     */
    @Test
    public void testZeroRttTransportParameterShrinkClosesConnection() throws Exception {
        SessionTicketCache.clear();
        SelectorLoop loop = new SelectorLoop(0);
        loop.start();
        QuicEngine serverEngine = null;
        QuicEngine firstClientEngine = null;
        QuicEngine secondClientEngine = null;
        try {
            final Map<Long, byte[]> serverReceivedByStream = new ConcurrentHashMap<Long, byte[]>();
            final Map<Long, CountDownLatch> streamDataLatches = new ConcurrentHashMap<Long, CountDownLatch>();
            final CountDownLatch streamZeroReceived = new CountDownLatch(1);
            streamDataLatches.put(Long.valueOf(0L), streamZeroReceived);
            QuicTransportFactory serverFactory = new QuicTransportFactory();
            serverFactory.setApplicationProtocols(ALPN);
            serverFactory.setCertFile(certFile);
            serverFactory.setKeyFile(keyFile);
            serverFactory.setEarlyDataEnabled(true);
            serverFactory.start();
            serverEngine = serverFactory.createServerEngine(
                    InetAddress.getLoopbackAddress(), 0,
                    streamCapturingAcceptHandler(serverReceivedByStream, streamDataLatches), loop);
            InetSocketAddress serverAddress = (InetSocketAddress) serverEngine.getLocalAddress();

            firstClientEngine = captureSessionTicketViaRealHandshake(serverAddress, loop);

            QuicTransportFactory secondClientFactory = new QuicTransportFactory();
            secondClientFactory.setApplicationProtocols(ALPN);
            secondClientFactory.setVerifyPeer(false);
            secondClientFactory.setEarlyDataEnabled(true);
            secondClientFactory.start();

            final CountDownLatch connected = new CountDownLatch(1);
            final AtomicReference<QuicConnection> clientConnectionRef = new AtomicReference<QuicConnection>();

            secondClientEngine = secondClientFactory.connect(
                    InetAddress.getLoopbackAddress(), serverAddress.getPort(),
                    new QuicEngine.ConnectionAcceptedHandler() {
                        @Override
                        public void connectionAccepted(QuicConnection connection) {
                            clientConnectionRef.set(connection);
                            connected.countDown();
                        }
                    },
                    loop, SERVER_NAME);

            assertTrue("Second connection should establish within 5s", connected.await(5, TimeUnit.SECONDS));

            QuicConnection clientConnection = clientConnectionRef.get();
            Object zeroRttState = getPrivateField(clientConnection, "zeroRttState", Object.class);
            assertEquals("This test requires 0-RTT to have genuinely been offered and "
                    + "accepted on the real handshake -- otherwise the shrink check has "
                    + "nothing real to compare against and the test would pass vacuously",
                    "ACCEPTED", zeroRttState.toString());

            TransportParameters remembered =
                    getPrivateField(clientConnection, "peerTransportParameters", TransportParameters.class);
            assertNotNull(remembered);
            assertTrue("Test requires a non-zero remembered initial_max_data to shrink meaningfully",
                    remembered.getInitialMaxData() > 0);

            TransportParameters shrunk = new TransportParameters();
            shrunk.setInitialMaxData(remembered.getInitialMaxData() - 1);
            shrunk.setInitialMaxStreamDataBidiLocal(remembered.getInitialMaxStreamDataBidiLocal());
            shrunk.setInitialMaxStreamDataBidiRemote(remembered.getInitialMaxStreamDataBidiRemote());
            shrunk.setInitialMaxStreamDataUni(remembered.getInitialMaxStreamDataUni());
            shrunk.setInitialMaxStreamsBidi(remembered.getInitialMaxStreamsBidi());
            shrunk.setInitialMaxStreamsUni(remembered.getInitialMaxStreamsUni());
            // without this the delivery is refused for another reason
            shrunk.setInitialSourceConnectionId(remembered.getInitialSourceConnectionId());

            clientConnection.transportParametersReceived(shrunk);

            Boolean closed = getPrivateField(clientConnection, "closed", Boolean.class);
            assertTrue("Connection must close once the peer's real transport parameters "
                    + "shrink below what was remembered for already-offered 0-RTT data",
                    closed.booleanValue());
            String deferredCloseReason = getPrivateField(clientConnection, "deferredCloseReason", String.class);
            assertEquals("0-RTT transport parameters reduced below remembered values", deferredCloseReason);
        } finally {
            loop.shutdown();
            loop.awaitQuiesce(2000);
            if (secondClientEngine != null) {
                IntegrationLoop.close(secondClientEngine);
            }
            if (firstClientEngine != null) {
                IntegrationLoop.close(firstClientEngine);
            }
            if (serverEngine != null) {
                IntegrationLoop.close(serverEngine);
            }
        }
    }

    /**
     * RFC 9001 section 4.6.1: if the server rejects 0-RTT (early data
     * disabled server-side here, while the client still attempts it),
     * the client's queued stream data must be transparently resent at
     * 1-RTT once the handshake completes -- "as if it had never been
     * sent" -- and must still reach the server, at the same stream ID
     * and offset 0, with the exact original bytes. Verifies both the
     * observable outcome (data still arrives) and the internal
     * bookkeeping (0-RTT keys discarded, nothing left recorded as sent
     * under 0-RTT).
     */
    @Test
    public void testZeroRttRejectedResendsTransparentlyAtOneRtt() throws Exception {
        SessionTicketCache.clear();
        SelectorLoop loop = new SelectorLoop(0);
        loop.start();
        QuicEngine serverEngine = null;
        QuicEngine firstClientEngine = null;
        QuicEngine secondClientEngine = null;
        try {
            final Map<Long, byte[]> serverReceivedByStream = new ConcurrentHashMap<Long, byte[]>();
            final Map<Long, CountDownLatch> streamDataLatches = new ConcurrentHashMap<Long, CountDownLatch>();
            final CountDownLatch streamZeroReceived = new CountDownLatch(1);
            streamDataLatches.put(Long.valueOf(0L), streamZeroReceived);
            QuicTransportFactory serverFactory = new QuicTransportFactory();
            serverFactory.setApplicationProtocols(ALPN);
            serverFactory.setCertFile(certFile);
            serverFactory.setKeyFile(keyFile);
            serverFactory.setEarlyDataEnabled(true);
            serverFactory.start();
            serverEngine = serverFactory.createServerEngine(
                    InetAddress.getLoopbackAddress(), 0,
                    streamCapturingAcceptHandler(serverReceivedByStream, streamDataLatches), loop);
            InetSocketAddress serverAddress = (InetSocketAddress) serverEngine.getLocalAddress();

            firstClientEngine = captureSessionTicketViaRealHandshake(serverAddress, loop);
            serverFactory.setEarlyDataEnabled(false); // the server now declines

            QuicTransportFactory secondClientFactory = new QuicTransportFactory();
            secondClientFactory.setApplicationProtocols(ALPN);
            secondClientFactory.setVerifyPeer(false);
            secondClientFactory.setEarlyDataEnabled(true); // client still attempts
            secondClientFactory.start();

            final AtomicReference<QuicConnection> clientConnectionRef = new AtomicReference<QuicConnection>();
            final CountDownLatch earlyDataSent = new CountDownLatch(1);
            final CountDownLatch clientHandshakeComplete = new CountDownLatch(1);

            secondClientEngine = secondClientFactory.connect(
                    InetAddress.getLoopbackAddress(), serverAddress.getPort(),
                    new QuicEngine.ConnectionAcceptedHandler() {
                        @Override
                        public void connectionAccepted(QuicConnection connection) {
                            clientHandshakeComplete.countDown();
                        }
                    },
                    new QuicEngine.EarlyDataHandler() {
                        @Override
                        public void earlyDataReady(QuicConnection connection) {
                            clientConnectionRef.set(connection);
                            Endpoint endpoint = connection.openStream(new ProtocolHandler() {
                                @Override
                                public void connected(Endpoint endpoint) {
                                }

                                @Override
                                public void receive(ByteBuffer data) {
                                }

                                @Override
                                public void securityEstablished(SecurityInfo info) {
                                }

                                @Override
                                public void disconnected() {
                                }

                                @Override
                                public void error(Exception cause) {
                                    fail("Client 0-RTT stream error: " + cause);
                                }
                            });
                            endpoint.send(ByteBuffer.wrap("rejected-zero-rtt".getBytes(StandardCharsets.US_ASCII)));
                            earlyDataSent.countDown();
                        }
                    },
                    loop, SERVER_NAME);

            assertTrue("earlyDataReady should fire", earlyDataSent.await(5, TimeUnit.SECONDS));
            assertTrue("Client handshake should still complete despite the server's rejection",
                    clientHandshakeComplete.await(5, TimeUnit.SECONDS));

            assertEquals("rejected-zero-rtt", new String(awaitStreamData(serverReceivedByStream, 0L, streamZeroReceived),
                    StandardCharsets.US_ASCII));

            QuicConnection clientConnection = clientConnectionRef.get();
            assertNotNull(clientConnection);
            Object zeroRttState = getPrivateField(clientConnection, "zeroRttState", Object.class);
            assertEquals("REJECTED", zeroRttState.toString());
            assertNull("0-RTT send keys should be discarded once rejected",
                    getPrivateField(clientConnection, "zeroRttSendKeys", Object.class));
            @SuppressWarnings("unchecked")
            Map<Long, ?> sentZeroRttStreamAfterDiscard =
                    getPrivateField(clientConnection, "sentZeroRttStream", Map.class);
            assertTrue("sentZeroRttStream should be empty once its contents are moved back to pendingStream",
                    sentZeroRttStreamAfterDiscard.isEmpty());
        } finally {
            loop.shutdown();
            loop.awaitQuiesce(2000);
            if (secondClientEngine != null) {
                IntegrationLoop.close(secondClientEngine);
            }
            if (firstClientEngine != null) {
                IntegrationLoop.close(firstClientEngine);
            }
            if (serverEngine != null) {
                IntegrationLoop.close(serverEngine);
            }
        }
    }

    /**
     * Configures a small initial MAX_STREAM_DATA on the server, then has
     * the client send a much larger payload in small chunks -- without
     * receive-side flow control growth, the server's initial window
     * would permanently stall the transfer once exhausted (see the class
     * documentation on the Stage 4 deadlock this fixes). Proves the
     * server's auto-tuned MAX_STREAM_DATA updates actually unblock it.
     */
    @Test
    public void testFlowControlWindowGrowthUnblocksLargeTransfer() throws Exception {
        SelectorLoop loop = new SelectorLoop(0);
        loop.start();
        QuicEngine serverEngine = null;
        QuicEngine clientEngine = null;
        try {
            final int chunkSize = 10;
            final int chunkCount = 20;
            final int totalSize = chunkSize * chunkCount;

            QuicTransportFactory serverFactory = new QuicTransportFactory();
            serverFactory.setApplicationProtocols(ALPN);
            serverFactory.setCertFile(certFile);
            serverFactory.setKeyFile(keyFile);
            // Deliberately much smaller than totalSize: only auto-tune
            // growth (not the initial window) can get the full transfer through.
            serverFactory.setMaxStreamDataBidiRemote(16);
            serverFactory.setMaxData(1024);
            serverFactory.start();

            final CountDownLatch serverReceivedFin = new CountDownLatch(1);
            final java.io.ByteArrayOutputStream serverReceived = new java.io.ByteArrayOutputStream();

            serverEngine = serverFactory.createServerEngine(
                    InetAddress.getLoopbackAddress(), 0,
                    new StreamAcceptHandler() {
                        @Override
                        public ProtocolHandler acceptStream(Endpoint stream) {
                            return new ProtocolHandler() {
                                @Override
                                public void connected(Endpoint endpoint) {
                                }

                                @Override
                                public void receive(ByteBuffer data) {
                                    byte[] bytes = new byte[data.remaining()];
                                    data.get(bytes);
                                    synchronized (serverReceived) {
                                        serverReceived.write(bytes, 0, bytes.length);
                                    }
                                }

                                @Override
                                public void securityEstablished(SecurityInfo info) {
                                }

                                @Override
                                public void readFinished() {
                                    serverReceivedFin.countDown();
                                }

                                @Override
                                public void disconnected() {
                                }

                                @Override
                                public void error(Exception cause) {
                                    fail("Server stream error: " + cause);
                                }
                            };
                        }
                    }, loop);

            int port = ((InetSocketAddress) serverEngine.getLocalAddress()).getPort();

            QuicTransportFactory clientFactory = new QuicTransportFactory();
            clientFactory.setApplicationProtocols(ALPN);
            clientFactory.setVerifyPeer(false);
            clientFactory.start();

            clientEngine = clientFactory.connect(
                    InetAddress.getLoopbackAddress(), port,
                    new ProtocolHandler() {
                        @Override
                        public void connected(Endpoint endpoint) {
                            byte[] payload = new byte[totalSize];
                            for (int i = 0; i < payload.length; i++) {
                                payload[i] = (byte) ('A' + (i % 26));
                            }
                            for (int i = 0; i < chunkCount; i++) {
                                ByteBuffer chunk = ByteBuffer.wrap(payload, i * chunkSize, chunkSize);
                                endpoint.send(chunk);
                            }
                            endpoint.close();
                        }

                        @Override
                        public void receive(ByteBuffer data) {
                        }

                        @Override
                        public void securityEstablished(SecurityInfo info) {
                        }

                        @Override
                        public void disconnected() {
                        }

                        @Override
                        public void error(Exception cause) {
                            fail("Client stream error: " + cause);
                        }
                    }, loop, SERVER_NAME);

            assertTrue("Server should have received the full oversized transfer within 10s "
                    + "(the window must grow past its small initial size to get here)",
                    serverReceivedFin.await(10, TimeUnit.SECONDS));

            byte[] received;
            synchronized (serverReceived) {
                received = serverReceived.toByteArray();
            }
            assertEquals(totalSize, received.length);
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

    /**
     * Crafts a single real (correctly encrypted/header-protected) STREAM
     * frame whose offset deliberately exceeds the server's advertised
     * MAX_STREAM_DATA, using the negotiated 1-RTT keys and connection ID
     * from a genuinely completed handshake -- proving the server detects
     * the RFC 9000 section 11 violation and closes the connection, rather
     * than accepting unbounded data from a misbehaving peer.
     *
     * <p>{@link QuicStreamEndpoint#send} can never construct such a frame
     * itself (it self-enforces against the peer's advertised limit), so
     * this reaches directly into the client's negotiated key material via
     * reflection to forge one, the same way a non-conformant/malicious
     * peer's own independent implementation could.
     */
    @Test
    public void testFlowControlViolationClosesConnection() throws Exception {
        SelectorLoop loop = new SelectorLoop(0);
        loop.start();
        QuicEngine serverEngine = null;
        QuicEngine clientEngine = null;
        DatagramChannel forgeChannel = null;
        try {
            QuicTransportFactory serverFactory = new QuicTransportFactory();
            serverFactory.setApplicationProtocols(ALPN);
            serverFactory.setCertFile(certFile);
            serverFactory.setKeyFile(keyFile);
            serverFactory.setMaxStreamDataBidiRemote(100);
            serverFactory.start();

            final CountDownLatch maliciousStreamDisconnected = new CountDownLatch(1);
            final AtomicReference<Exception> maliciousStreamError = new AtomicReference<Exception>();

            serverEngine = serverFactory.createServerEngine(
                    InetAddress.getLoopbackAddress(), 0,
                    new StreamAcceptHandler() {
                        @Override
                        public ProtocolHandler acceptStream(Endpoint stream) {
                            return new ProtocolHandler() {
                                @Override
                                public void connected(Endpoint endpoint) {
                                }

                                @Override
                                public void receive(ByteBuffer data) {
                                }

                                @Override
                                public void securityEstablished(SecurityInfo info) {
                                }

                                @Override
                                public void disconnected() {
                                }

                                @Override
                                public void error(Exception cause) {
                                    maliciousStreamError.set(cause);
                                    maliciousStreamDisconnected.countDown();
                                }
                            };
                        }
                    }, loop);

            InetSocketAddress serverAddress = (InetSocketAddress) serverEngine.getLocalAddress();

            QuicTransportFactory clientFactory = new QuicTransportFactory();
            clientFactory.setApplicationProtocols(ALPN);
            clientFactory.setVerifyPeer(false);
            clientFactory.start();

            final CountDownLatch clientConnected = new CountDownLatch(1);
            final AtomicReference<Endpoint> clientEndpoint = new AtomicReference<Endpoint>();

            clientEngine = clientFactory.connect(
                    InetAddress.getLoopbackAddress(), serverAddress.getPort(),
                    new ProtocolHandler() {
                        @Override
                        public void connected(Endpoint endpoint) {
                            clientEndpoint.set(endpoint);
                            clientConnected.countDown();
                        }

                        @Override
                        public void receive(ByteBuffer data) {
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
                    }, loop, SERVER_NAME);

            assertTrue("Client should have connected within 5s", clientConnected.await(5, TimeUnit.SECONDS));

            // Reach into the client's negotiated ONE_RTT key material and
            // the connection ID it addresses the server with -- nothing
            // else can produce a packet the server will actually decrypt.
            QuicConnection clientConnection = getPrivateField(clientEngine, "clientConnection", QuicConnection.class);
            @SuppressWarnings("unchecked")
            Map<EncryptionLevel, PacketProtectionKeys> sendKeys =
                    getPrivateField(clientConnection, "sendKeys", Map.class);
            PacketProtectionKeys oneRttKeys = sendKeys.get(EncryptionLevel.ONE_RTT);
            byte[] serverConnectionId = getPrivateField(clientConnection, "peerConnectionId", byte[].class);
            long packetNumber =
                    waitForIdleAndReadSendPacketNumber(loop, clientConnection, EncryptionLevel.ONE_RTT);

            // RFC 9000 section 11: this stream ID has never been used, so
            // its very first frame already exceeds the server's
            // advertised MAX_STREAM_DATA (100) with room to spare.
            long violatingStreamId = 4;
            long violatingOffset = 200;
            byte[] violatingData = "XXXXXXXXXX".getBytes(StandardCharsets.US_ASCII);

            byte[] forgedPacket = forgeStreamPacket(oneRttKeys, serverConnectionId, packetNumber,
                    violatingStreamId, violatingOffset, violatingData);

            forgeChannel = DatagramChannel.open();
            forgeChannel.send(ByteBuffer.wrap(forgedPacket), serverAddress);

            assertTrue("Server should close the connection on a flow-control violation within 5s",
                    maliciousStreamDisconnected.await(5, TimeUnit.SECONDS));
            Exception cause = maliciousStreamError.get();
            assertNotNull("An error close must deliver an exception, not the "
                    + "argument-free disconnected() a clean close uses", cause);
            assertTrue("The exception must carry the CONNECTION_CLOSE detail",
                    cause instanceof QuicConnectionCloseException);
            QuicConnectionCloseException qcce = (QuicConnectionCloseException) cause;
            assertFalse("A flow-control violation is a transport-level error, not application-level",
                    qcce.isApplicationError());
            assertEquals("RFC 9000 section 20.1: FLOW_CONTROL_ERROR = 0x3",
                    0x3L, qcce.getErrorCode());
        } finally {
            if (forgeChannel != null) {
                forgeChannel.close();
            }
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

    /**
     * RFC 9000 section 2.2: STREAM frames carry an explicit byte offset
     * and are not guaranteed to arrive in order -- the underlying
     * transport is UDP. Forges two raw STREAM packets for the same new
     * stream with the second half of a message sent (and thus processed)
     * before the first, and asserts the server's real
     * {@code ProtocolHandler.receive()} sees the bytes reassembled into
     * correct stream order, not arrival order -- proving
     * {@link org.bluezoo.gumdrop.quic.tls.StreamReassembler} is actually
     * wired into the production receive path, not just correct in
     * isolation.
     */
    @Test
    public void testOutOfOrderStreamDataReassembledInOrder() throws Exception {
        SelectorLoop loop = new SelectorLoop(0);
        loop.start();
        QuicEngine serverEngine = null;
        QuicEngine clientEngine = null;
        DatagramChannel forgeChannel = null;
        try {
            QuicTransportFactory serverFactory = new QuicTransportFactory();
            serverFactory.setApplicationProtocols(ALPN);
            serverFactory.setCertFile(certFile);
            serverFactory.setKeyFile(keyFile);
            serverFactory.start();

            final StringBuilder received = new StringBuilder();
            final CountDownLatch fullyReceived = new CountDownLatch(1);

            serverEngine = serverFactory.createServerEngine(
                    InetAddress.getLoopbackAddress(), 0,
                    new StreamAcceptHandler() {
                        @Override
                        public ProtocolHandler acceptStream(Endpoint stream) {
                            return new ProtocolHandler() {
                                @Override
                                public void connected(Endpoint endpoint) {
                                }

                                @Override
                                public void receive(ByteBuffer data) {
                                    byte[] chunk = new byte[data.remaining()];
                                    data.get(chunk);
                                    synchronized (received) {
                                        received.append(new String(chunk, StandardCharsets.US_ASCII));
                                        if (received.length() >= 11) {
                                            fullyReceived.countDown();
                                        }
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
                            };
                        }
                    }, loop);

            InetSocketAddress serverAddress = (InetSocketAddress) serverEngine.getLocalAddress();

            QuicTransportFactory clientFactory = new QuicTransportFactory();
            clientFactory.setApplicationProtocols(ALPN);
            clientFactory.setVerifyPeer(false);
            clientFactory.start();

            final CountDownLatch clientConnected = new CountDownLatch(1);

            clientEngine = clientFactory.connect(
                    InetAddress.getLoopbackAddress(), serverAddress.getPort(),
                    new ProtocolHandler() {
                        @Override
                        public void connected(Endpoint endpoint) {
                            clientConnected.countDown();
                        }

                        @Override
                        public void receive(ByteBuffer data) {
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
                    }, loop, SERVER_NAME);

            assertTrue("Client should have connected within 5s", clientConnected.await(5, TimeUnit.SECONDS));

            // Reach into the client's negotiated ONE_RTT key material and
            // the connection ID it addresses the server with -- nothing
            // else can produce a packet the server will actually decrypt.
            QuicConnection clientConnection = getPrivateField(clientEngine, "clientConnection", QuicConnection.class);
            @SuppressWarnings("unchecked")
            Map<EncryptionLevel, PacketProtectionKeys> sendKeys =
                    getPrivateField(clientConnection, "sendKeys", Map.class);
            PacketProtectionKeys oneRttKeys = sendKeys.get(EncryptionLevel.ONE_RTT);
            byte[] serverConnectionId = getPrivateField(clientConnection, "peerConnectionId", byte[].class);
            long packetNumber =
                    waitForIdleAndReadSendPacketNumber(loop, clientConnection, EncryptionLevel.ONE_RTT);

            long streamId = 0; // first client-initiated bidi stream, never opened via the real API
            byte[] firstHalf = "hello ".getBytes(StandardCharsets.US_ASCII);
            byte[] secondHalf = "world".getBytes(StandardCharsets.US_ASCII);

            byte[] secondHalfPacket = forgeStreamPacket(oneRttKeys, serverConnectionId, packetNumber,
                    streamId, firstHalf.length, secondHalf);
            byte[] firstHalfPacket = forgeStreamPacket(oneRttKeys, serverConnectionId, packetNumber + 1,
                    streamId, 0, firstHalf);

            forgeChannel = DatagramChannel.open();
            // Deliberately reversed: the second half of the message is
            // sent (and thus processed by the server) before the first --
            // the reassembler must buffer it rather than deliver it early.
            forgeChannel.send(ByteBuffer.wrap(secondHalfPacket), serverAddress);
            forgeChannel.send(ByteBuffer.wrap(firstHalfPacket), serverAddress);

            assertTrue("Server should reassemble and deliver the complete message within 5s",
                    fullyReceived.await(5, TimeUnit.SECONDS));
            assertEquals("hello world", received.toString());
        } finally {
            if (forgeChannel != null) {
                forgeChannel.close();
            }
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

    /**
     * {@link QuicTransportFactory#setNamedGroups} is now actually
     * consulted client-side (previously a silent no-op -- see {@link
     * org.bluezoo.gumdrop.quic.tls.QuicTlsClientEngineTest} for the
     * focused resolution-logic coverage). This is the end-to-end proof
     * that explicitly requesting a classical named group doesn't break
     * a real handshake against a real server.
     */
    @Test
    public void testClientHandshakeCompletesWithConfiguredNamedGroup() throws Exception {
        assertNamedGroupsAllowHandshake("secp256r1");
    }

    /**
     * A hybrid post-quantum group, configured by its IANA registry name
     * as the only group offered, completes a real handshake -- with no
     * classical group in the list there is nothing to downgrade to.
     */
    @Test
    public void testClientHandshakeCompletesWithHybridNamedGroup() throws Exception {
        assertNamedGroupsAllowHandshake("X25519MLKEM768");
    }

    /**
     * A configured list whose first entry the engine does not implement
     * (x448, a real IANA group name) must fall back to the first entry
     * it does support, rather than failing the connection outright.
     */
    @Test
    public void testClientHandshakeFallsBackWhenPreferredGroupUnsupported() throws Exception {
        assertNamedGroupsAllowHandshake("x448:x25519");
    }

    private void assertNamedGroupsAllowHandshake(String namedGroups) throws Exception {
        SelectorLoop loop = new SelectorLoop(0);
        loop.start();
        QuicEngine serverEngine = null;
        QuicEngine clientEngine = null;
        try {
            QuicTransportFactory serverFactory = new QuicTransportFactory();
            serverFactory.setApplicationProtocols(ALPN);
            serverFactory.setCertFile(certFile);
            serverFactory.setKeyFile(keyFile);
            serverFactory.start();

            serverEngine = serverFactory.createServerEngine(
                    InetAddress.getLoopbackAddress(), 0,
                    new StreamAcceptHandler() {
                        @Override
                        public ProtocolHandler acceptStream(Endpoint stream) {
                            return null;
                        }
                    }, loop);

            int port = ((InetSocketAddress) serverEngine.getLocalAddress()).getPort();

            QuicTransportFactory clientFactory = new QuicTransportFactory();
            clientFactory.setApplicationProtocols(ALPN);
            clientFactory.setVerifyPeer(false);
            clientFactory.setNamedGroups(namedGroups);
            clientFactory.start();

            final CountDownLatch clientConnected = new CountDownLatch(1);

            clientEngine = clientFactory.connect(
                    InetAddress.getLoopbackAddress(), port,
                    new ProtocolHandler() {
                        @Override
                        public void connected(Endpoint endpoint) {
                            clientConnected.countDown();
                        }

                        @Override
                        public void receive(ByteBuffer data) {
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
                    }, loop, SERVER_NAME);

            assertTrue("Handshake with namedGroups=\"" + namedGroups + "\" should complete within 5s",
                    clientConnected.await(5, TimeUnit.SECONDS));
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

    /**
     * {@link QuicTransportFactory#setCipherSuites} is now actually
     * consulted by both sides (previously a silent no-op -- see {@link
     * org.bluezoo.gumdrop.quic.tls.QuicCipherSuitesTest} for the focused
     * resolution-logic coverage). Forces the client down to ChaCha20-
     * Poly1305 only and confirms the real negotiated cipher, observed
     * via {@link SecurityInfo#getCipherSuite()} on the client's own
     * {@code securityEstablished} callback, is exactly that -- proving
     * the configured list is actually offered/accepted, not just that
     * the handshake happens to still complete.
     */
    @Test
    public void testClientHandshakeNegotiatesConfiguredCipherSuite() throws Exception {
        SelectorLoop loop = new SelectorLoop(0);
        loop.start();
        QuicEngine serverEngine = null;
        QuicEngine clientEngine = null;
        try {
            QuicTransportFactory serverFactory = new QuicTransportFactory();
            serverFactory.setApplicationProtocols(ALPN);
            serverFactory.setCertFile(certFile);
            serverFactory.setKeyFile(keyFile);
            serverFactory.start();

            serverEngine = serverFactory.createServerEngine(
                    InetAddress.getLoopbackAddress(), 0,
                    new StreamAcceptHandler() {
                        @Override
                        public ProtocolHandler acceptStream(Endpoint stream) {
                            return null;
                        }
                    }, loop);

            int port = ((InetSocketAddress) serverEngine.getLocalAddress()).getPort();

            QuicTransportFactory clientFactory = new QuicTransportFactory();
            clientFactory.setApplicationProtocols(ALPN);
            clientFactory.setVerifyPeer(false);
            clientFactory.setCipherSuites("TLS_CHACHA20_POLY1305_SHA256");
            clientFactory.start();

            final CountDownLatch securityEstablished = new CountDownLatch(1);
            final AtomicReference<SecurityInfo> clientSecurityInfo = new AtomicReference<SecurityInfo>();

            clientEngine = clientFactory.connect(
                    InetAddress.getLoopbackAddress(), port,
                    new ProtocolHandler() {
                        @Override
                        public void connected(Endpoint endpoint) {
                        }

                        @Override
                        public void receive(ByteBuffer data) {
                        }

                        @Override
                        public void securityEstablished(SecurityInfo info) {
                            // Fires right after connected() on the same
                            // event-loop thread (see QuicConnection) --
                            // waited on directly, rather than on
                            // connected(), so the test thread can't race
                            // ahead of this call after countDown() wakes it.
                            clientSecurityInfo.set(info);
                            securityEstablished.countDown();
                        }

                        @Override
                        public void disconnected() {
                        }

                        @Override
                        public void error(Exception cause) {
                        }
                    }, loop, SERVER_NAME);

            assertTrue("Handshake forcing ChaCha20-Poly1305 should complete within 5s",
                    securityEstablished.await(5, TimeUnit.SECONDS));
            SecurityInfo info = clientSecurityInfo.get();
            assertNotNull("securityEstablished should have been called", info);
            assertEquals("TLS_CHACHA20_POLY1305_SHA256", info.getCipherSuite());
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

    /**
     * RFC 9000 section 19.19: a peer's application-level (0x1d)
     * CONNECTION_CLOSE must reach the stream's {@code error(Exception)}
     * with a {@link QuicConnectionCloseException} carrying
     * {@code applicationError=true} and the peer's code/reason -- not the
     * argument-free {@code disconnected()} a clean close uses. Unlike
     * {@link #testFlowControlViolationClosesConnection}, which exercises
     * the *local* {@code closeWithError} trigger (a transport-level close
     * this endpoint decides on itself), this exercises
     * {@code connectionCloseFrameReceived} -- an application-level close
     * genuinely initiated by the peer.
     */
    @Test
    public void testPeerApplicationCloseDeliversException() throws Exception {
        SelectorLoop loop = new SelectorLoop(0);
        loop.start();
        QuicEngine serverEngine = null;
        QuicEngine clientEngine = null;
        DatagramChannel forgeChannel = null;
        try {
            QuicTransportFactory serverFactory = new QuicTransportFactory();
            serverFactory.setApplicationProtocols(ALPN);
            serverFactory.setCertFile(certFile);
            serverFactory.setKeyFile(keyFile);
            serverFactory.start();

            final CountDownLatch serverStreamRegistered = new CountDownLatch(1);
            final CountDownLatch serverStreamError = new CountDownLatch(1);
            final AtomicReference<Exception> serverError = new AtomicReference<Exception>();

            serverEngine = serverFactory.createServerEngine(
                    InetAddress.getLoopbackAddress(), 0,
                    new StreamAcceptHandler() {
                        @Override
                        public ProtocolHandler acceptStream(Endpoint stream) {
                            return new ProtocolHandler() {
                                @Override
                                public void connected(Endpoint endpoint) {
                                    // Forging the CONNECTION_CLOSE too early
                                    // (before the server has registered this
                                    // stream) would have nothing for
                                    // QuicConnection.close()'s dispatch loop
                                    // to call error() on -- wait for this,
                                    // not just the client-side connected().
                                    serverStreamRegistered.countDown();
                                }

                                @Override
                                public void receive(ByteBuffer data) {
                                }

                                @Override
                                public void securityEstablished(SecurityInfo info) {
                                }

                                @Override
                                public void disconnected() {
                                }

                                @Override
                                public void error(Exception cause) {
                                    serverError.set(cause);
                                    serverStreamError.countDown();
                                }
                            };
                        }
                    }, loop);

            InetSocketAddress serverAddress = (InetSocketAddress) serverEngine.getLocalAddress();

            QuicTransportFactory clientFactory = new QuicTransportFactory();
            clientFactory.setApplicationProtocols(ALPN);
            clientFactory.setVerifyPeer(false);
            clientFactory.start();

            final CountDownLatch clientConnected = new CountDownLatch(1);

            clientEngine = clientFactory.connect(
                    InetAddress.getLoopbackAddress(), serverAddress.getPort(),
                    new ProtocolHandler() {
                        @Override
                        public void connected(Endpoint endpoint) {
                            // A QUIC stream doesn't exist from the peer's
                            // point of view until a frame referencing it
                            // actually arrives -- send something so the
                            // server's acceptStream()/connected() fires and
                            // registers a stream for the forged
                            // CONNECTION_CLOSE dispatch to reach.
                            endpoint.send(ByteBuffer.wrap("hello".getBytes(StandardCharsets.US_ASCII)));
                            clientConnected.countDown();
                        }

                        @Override
                        public void receive(ByteBuffer data) {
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
                    }, loop, SERVER_NAME);

            assertTrue("Client should have connected within 5s", clientConnected.await(5, TimeUnit.SECONDS));
            assertTrue("Server should have registered the stream within 5s",
                    serverStreamRegistered.await(5, TimeUnit.SECONDS));

            // As in testFlowControlViolationClosesConnection: forge a raw
            // packet using the client's own negotiated key material and
            // connection ID, the same way a non-conformant/malicious
            // peer's own independent implementation could -- this time an
            // application-level CONNECTION_CLOSE rather than a violating
            // STREAM frame.
            QuicConnection clientConnection = getPrivateField(clientEngine, "clientConnection", QuicConnection.class);
            @SuppressWarnings("unchecked")
            Map<EncryptionLevel, PacketProtectionKeys> sendKeys =
                    getPrivateField(clientConnection, "sendKeys", Map.class);
            PacketProtectionKeys oneRttKeys = sendKeys.get(EncryptionLevel.ONE_RTT);
            byte[] serverConnectionId = getPrivateField(clientConnection, "peerConnectionId", byte[].class);
            long[] sendPacketNumber = getPrivateField(clientConnection, "sendPacketNumber", long[].class);
            long packetNumber = sendPacketNumber[EncryptionLevel.ONE_RTT.ordinal()];

            long applicationErrorCode = 0x10c; // arbitrary ALPN-scoped code
            String reason = "server going away";
            byte[] forgedPacket = forgeConnectionClosePacket(oneRttKeys, serverConnectionId,
                    packetNumber, applicationErrorCode, reason);

            forgeChannel = DatagramChannel.open();
            forgeChannel.send(ByteBuffer.wrap(forgedPacket), serverAddress);

            assertTrue("Server should deliver error() on a peer application close within 5s",
                    serverStreamError.await(5, TimeUnit.SECONDS));
            Exception cause = serverError.get();
            assertNotNull(cause);
            assertTrue(cause instanceof QuicConnectionCloseException);
            QuicConnectionCloseException qcce = (QuicConnectionCloseException) cause;
            assertTrue("An application-level CONNECTION_CLOSE must report applicationError=true",
                    qcce.isApplicationError());
            assertEquals(applicationErrorCode, qcce.getErrorCode());
            assertEquals(reason, qcce.getReason());
        } finally {
            if (forgeChannel != null) {
                forgeChannel.close();
            }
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

    /**
     * Send-side symmetry: {@code QuicConnection.closeWithApplicationError}
     * must actually emit a 0x1d (application-level) CONNECTION_CLOSE, not
     * the 0x1c (transport-level) frame {@code sendConnectionClose} used to
     * hardcode unconditionally. Proven by having the *server* call it and
     * asserting the *client* -- a real, independent peer that decodes the
     * wire bytes itself -- observes {@code applicationError=true} with the
     * right code/reason, rather than inspecting captured bytes directly.
     */
    @Test
    public void testCloseWithApplicationErrorDeliversToPeer() throws Exception {
        SelectorLoop loop = new SelectorLoop(0);
        loop.start();
        QuicEngine serverEngine = null;
        QuicEngine clientEngine = null;
        try {
            QuicTransportFactory serverFactory = new QuicTransportFactory();
            serverFactory.setApplicationProtocols(ALPN);
            serverFactory.setCertFile(certFile);
            serverFactory.setKeyFile(keyFile);
            serverFactory.start();

            final CountDownLatch serverStreamRegistered = new CountDownLatch(1);

            serverEngine = serverFactory.createServerEngine(
                    InetAddress.getLoopbackAddress(), 0,
                    new StreamAcceptHandler() {
                        @Override
                        public ProtocolHandler acceptStream(Endpoint stream) {
                            return new ProtocolHandler() {
                                @Override
                                public void connected(Endpoint endpoint) {
                                    serverStreamRegistered.countDown();
                                }

                                @Override
                                public void receive(ByteBuffer data) {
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
                            };
                        }
                    }, loop);

            InetSocketAddress serverAddress = (InetSocketAddress) serverEngine.getLocalAddress();

            QuicTransportFactory clientFactory = new QuicTransportFactory();
            clientFactory.setApplicationProtocols(ALPN);
            clientFactory.setVerifyPeer(false);
            clientFactory.start();

            final CountDownLatch clientStreamError = new CountDownLatch(1);
            final AtomicReference<Exception> clientError = new AtomicReference<Exception>();

            clientEngine = clientFactory.connect(
                    InetAddress.getLoopbackAddress(), serverAddress.getPort(),
                    new ProtocolHandler() {
                        @Override
                        public void connected(Endpoint endpoint) {
                            endpoint.send(ByteBuffer.wrap("hello".getBytes(StandardCharsets.US_ASCII)));
                        }

                        @Override
                        public void receive(ByteBuffer data) {
                        }

                        @Override
                        public void securityEstablished(SecurityInfo info) {
                        }

                        @Override
                        public void disconnected() {
                        }

                        @Override
                        public void error(Exception cause) {
                            clientError.set(cause);
                            clientStreamError.countDown();
                        }
                    }, loop, SERVER_NAME);

            assertTrue("Server should have registered the stream within 5s",
                    serverStreamRegistered.await(5, TimeUnit.SECONDS));

            @SuppressWarnings("unchecked")
            Map<String, QuicConnection> serverConnections =
                    getPrivateField(serverEngine, "connections", Map.class);
            QuicConnection serverConnection = serverConnections.values().iterator().next();

            final long applicationErrorCode = 0x42;
            final String reason = "graceful application shutdown";
            // closeWithApplicationError touches connection state (closed,
            // sendPacketNumber, timers, streams) that QuicConnection's own
            // threading model confines to the connection's SelectorLoop
            // thread -- every real caller (HTTP/3 handler code) already
            // runs there via the loop's own event dispatch, so calling it
            // directly from this test thread would race the loop thread's
            // own concurrent processing of this same connection.
            loop.invokeLater(new Runnable() {
                @Override
                public void run() {
                    serverConnection.closeWithApplicationError(applicationErrorCode, reason);
                }
            });

            assertTrue("Client should deliver error() from the server's application close within 5s",
                    clientStreamError.await(5, TimeUnit.SECONDS));
            Exception cause = clientError.get();
            assertNotNull(cause);
            assertTrue(cause instanceof QuicConnectionCloseException);
            QuicConnectionCloseException qcce = (QuicConnectionCloseException) cause;
            assertTrue("closeWithApplicationError must be delivered to the peer as "
                    + "an application-level (0x1d) close, not transport-level (0x1c)",
                    qcce.isApplicationError());
            assertEquals(applicationErrorCode, qcce.getErrorCode());
            assertEquals(reason, qcce.getReason());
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

    /**
     * Builds a single real 1-RTT application-level (0x1d) CONNECTION_CLOSE
     * packet, mirroring {@link #forgeStreamPacket}'s construction sequence.
     */
    private static byte[] forgeConnectionClosePacket(PacketProtectionKeys keys, byte[] destinationConnectionId,
            long packetNumber, long errorCode, String reason) throws Exception {
        int pnLength = PacketNumberCodec.encodedLength(packetNumber, -1);
        byte[] header = ShortHeaderCodec.build(destinationConnectionId, false, packetNumber, pnLength);

        int frameBytes = QuicFrameWriter.connectionCloseLength(true, errorCode, reason);
        ByteBuffer payload = ByteBuffer.allocate(frameBytes);
        QuicFrameWriter.writeConnectionClose(payload, true, errorCode, 0, reason);
        payload.flip();
        byte[] plaintext = new byte[payload.remaining()];
        payload.get(plaintext);

        byte[] ciphertext = PacketProtection.seal(keys, packetNumber, header, plaintext);
        byte[] packet = new byte[header.length + ciphertext.length];
        System.arraycopy(header, 0, packet, 0, header.length);
        System.arraycopy(ciphertext, 0, packet, header.length, ciphertext.length);

        int pnOffset = ShortHeaderCodec.packetNumberOffset(destinationConnectionId.length);
        byte[] sample = new byte[QuicAeadAlgorithm.SAMPLE_LENGTH];
        System.arraycopy(packet, pnOffset + 4, sample, 0, sample.length);
        byte[] mask = PacketProtection.headerProtectionMask(keys, sample);
        PacketProtection.xorFirstByte(packet, mask, false);
        PacketProtection.xorPacketNumberBytes(packet, pnOffset, pnLength, mask);

        return packet;
    }

    /**
     * Builds a single real 1-RTT packet containing one STREAM frame,
     * using the same sequence {@code QuicConnection.buildAndSendPacket}
     * and {@code QuicTestPeer.buildPacket} both follow -- but built by
     * hand here since neither can be told to violate flow control.
     */
    private static byte[] forgeStreamPacket(PacketProtectionKeys keys, byte[] destinationConnectionId,
            long packetNumber, long streamId, long offset, byte[] data) throws Exception {
        int pnLength = PacketNumberCodec.encodedLength(packetNumber, -1);
        byte[] header = ShortHeaderCodec.build(destinationConnectionId, false, packetNumber, pnLength);

        int frameBytes = QuicFrameWriter.streamLength(streamId, offset, data.length);
        ByteBuffer payload = ByteBuffer.allocate(frameBytes);
        QuicFrameWriter.writeStream(payload, streamId, offset, data, false);
        payload.flip();
        byte[] plaintext = new byte[payload.remaining()];
        payload.get(plaintext);

        byte[] ciphertext = PacketProtection.seal(keys, packetNumber, header, plaintext);
        byte[] packet = new byte[header.length + ciphertext.length];
        System.arraycopy(header, 0, packet, 0, header.length);
        System.arraycopy(ciphertext, 0, packet, header.length, ciphertext.length);

        int pnOffset = ShortHeaderCodec.packetNumberOffset(destinationConnectionId.length);
        byte[] sample = new byte[QuicAeadAlgorithm.SAMPLE_LENGTH];
        System.arraycopy(packet, pnOffset + 4, sample, 0, sample.length);
        byte[] mask = PacketProtection.headerProtectionMask(keys, sample);
        PacketProtection.xorFirstByte(packet, mask, false);
        PacketProtection.xorPacketNumberBytes(packet, pnOffset, pnLength, mask);

        return packet;
    }

    private static SessionTicketCache.Entry awaitSessionTicket(String host, int port) throws Exception {
        SessionTicketCache.Entry existing = SessionTicketCache.get(host, port);
        if (existing != null) {
            return existing;
        }
        final CountDownLatch cached = new CountDownLatch(1);
        SessionTicketCache.putObserver = new Runnable() {
            @Override
            public void run() {
                cached.countDown();
            }
        };
        try {
            assertTrue("A session ticket should have been cached after the handshake",
                    cached.await(5, TimeUnit.SECONDS));
            SessionTicketCache.Entry entry = SessionTicketCache.get(host, port);
            assertNotNull(entry);
            return entry;
        } finally {
            SessionTicketCache.putObserver = null;
        }
    }

    /**
     * Runs {@code trigger} and waits until the connection has received and
     * fully handled the given packet number at a level. A peer that never
     * acknowledges what the connection sends (a forging test client) leaves
     * its probe timeout armed for good, so "no loss-detection timer" is not
     * a usable signal that the connection has finished with an input.
     */
    private static void awaitPacketProcessed(final QuicConnection connection,
            final EncryptionLevel level, final long packetNumber, Runnable trigger)
            throws Exception {
        final CountDownLatch processed = new CountDownLatch(1);
        QuicConnection.PacketProcessedObserver previous = QuicConnection.packetProcessedObserver;
        QuicConnection.packetProcessedObserver = new QuicConnection.PacketProcessedObserver() {
            @Override
            public void packetProcessed(QuicConnection conn, EncryptionLevel l, long pn) {
                if (conn == connection && l == level && pn == packetNumber) {
                    processed.countDown();
                }
            }
        };
        try {
            trigger.run();
            assertTrue("Connection should have handled packet " + packetNumber
                    + " at " + level + " within 5s", processed.await(5, TimeUnit.SECONDS));
        } finally {
            QuicConnection.packetProcessedObserver = previous;
        }
    }

    private static void waitForConnectionIdle(final QuicConnection connection) throws Exception {
        final CountDownLatch idle = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(1);
        connection.runWhenLossDetectionIdle(new Runnable() {
            @Override
            public void run() {
                idle.countDown();
                done.countDown();
            }
        });
        assertTrue("Connection should go idle (no loss-detection timer armed) within 5s",
                idle.await(5, TimeUnit.SECONDS));
        assertTrue(done.await(5, TimeUnit.SECONDS));
    }

    private static QuicEngine.ConnectionAcceptedHandler serverConnectionAwaitingOneRttKeys(
            final AtomicReference<QuicConnection> serverConnectionRef,
            final CountDownLatch serverConnected,
            final CountDownLatch oneRttKeysReady) {
        return new QuicEngine.ConnectionAcceptedHandler() {
            @Override
            public void connectionAccepted(QuicConnection connection) {
                serverConnectionRef.set(connection);
                connection.runWhenOneRttSendKeysReady(new Runnable() {
                    @Override
                    public void run() {
                        oneRttKeysReady.countDown();
                    }
                });
                serverConnected.countDown();
            }
        };
    }

    private static void awaitOneRttSendKeys(final QuicConnection connection) throws Exception {
        final CountDownLatch ready = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(1);
        connection.runWhenOneRttSendKeysReady(new Runnable() {
            @Override
            public void run() {
                ready.countDown();
                done.countDown();
            }
        });
        assertTrue("Server should have 1-RTT send keys within 5s",
                ready.await(5, TimeUnit.SECONDS));
        assertTrue(done.await(5, TimeUnit.SECONDS));
    }

    private static void awaitLevelDiscarded(final QuicConnection connection,
            final EncryptionLevel level) throws Exception {
        final CountDownLatch discarded = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(1);
        connection.getSelectorLoop().invokeLater(new Runnable() {
            @Override
            public void run() {
                try {
                    if (isLevelDiscarded(connection, level)) {
                        discarded.countDown();
                        done.countDown();
                        return;
                    }
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
                QuicConnection.EncryptionLevelDiscardedObserver previous =
                        QuicConnection.encryptionLevelDiscardedObserver;
                QuicConnection.encryptionLevelDiscardedObserver =
                        new QuicConnection.EncryptionLevelDiscardedObserver() {
                    @Override
                    public void encryptionLevelDiscarded(QuicConnection conn, EncryptionLevel lvl) {
                        if (conn == connection && lvl == level) {
                            QuicConnection.encryptionLevelDiscardedObserver = previous;
                            discarded.countDown();
                            done.countDown();
                        }
                    }
                };
            }
        });
        assertTrue("Encryption level " + level + " should be discarded within 5s",
                discarded.await(5, TimeUnit.SECONDS));
        assertTrue(done.await(5, TimeUnit.SECONDS));
    }

    private static InetSocketAddress awaitMigrationTo(QuicConnection connection,
            final InetSocketAddress expected, Runnable trigger) throws Exception {
        InetSocketAddress current = getPrivateField(connection, "remoteAddress", InetSocketAddress.class);
        if (expected.equals(current)) {
            return current;
        }
        final CountDownLatch migrated = new CountDownLatch(1);
        final AtomicReference<InetSocketAddress> result = new AtomicReference<InetSocketAddress>();
        QuicConnection.MigrationCompletedObserver previous = QuicConnection.migrationCompletedObserver;
        QuicConnection.migrationCompletedObserver =
                new QuicConnection.MigrationCompletedObserver() {
            @Override
            public void migrationCompleted(QuicConnection conn, InetSocketAddress newRemote) {
                if (conn == connection && expected.equals(newRemote)) {
                    result.set(newRemote);
                    migrated.countDown();
                }
            }
        };
        try {
            trigger.run();
            assertTrue("Expected migration to " + expected + " within 10s",
                    migrated.await(10, TimeUnit.SECONDS));
            return result.get();
        } finally {
            QuicConnection.migrationCompletedObserver = previous;
        }
    }

    private static void awaitPathValidationRejected(QuicConnection connection,
            final InetSocketAddress candidate) throws Exception {
        final CountDownLatch rejected = new CountDownLatch(1);
        QuicConnection.PathValidationRejectedObserver previous =
                QuicConnection.pathValidationRejectedObserver;
        QuicConnection.pathValidationRejectedObserver =
                new QuicConnection.PathValidationRejectedObserver() {
            @Override
            public void pathValidationRejected(QuicConnection conn, InetSocketAddress addr) {
                if (conn == connection && candidate.equals(addr)) {
                    rejected.countDown();
                }
            }
        };
        try {
            assertTrue("Extra path candidate " + candidate + " should be rejected within 5s",
                    rejected.await(5, TimeUnit.SECONDS));
        } finally {
            QuicConnection.pathValidationRejectedObserver = previous;
        }
    }

    private static void awaitPathValidationAbandoned(QuicConnection connection,
            final InetSocketAddress candidate) throws Exception {
        @SuppressWarnings("unchecked")
        Map<InetSocketAddress, ?> attempts =
                getPrivateField(connection, "pathValidationAttempts", Map.class);
        if (!attempts.containsKey(candidate)) {
            return;
        }
        final CountDownLatch abandoned = new CountDownLatch(1);
        QuicConnection.PathValidationAbandonedObserver previous =
                QuicConnection.pathValidationAbandonedObserver;
        QuicConnection.pathValidationAbandonedObserver =
                new QuicConnection.PathValidationAbandonedObserver() {
            @Override
            public void pathValidationAbandoned(QuicConnection conn, InetSocketAddress addr) {
                if (conn == connection && candidate.equals(addr)) {
                    abandoned.countDown();
                }
            }
        };
        try {
            assertTrue("Path validation for " + candidate + " should be abandoned within 15s",
                    abandoned.await(15, TimeUnit.SECONDS));
        } finally {
            QuicConnection.pathValidationAbandonedObserver = previous;
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T getPrivateField(Object target, String name, Class<T> type) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return (T) field.get(target);
    }

    private static Object getField(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static void setPrivateField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    // Every QuicConnection field is confined to its own SelectorLoop
    // thread -- receive()/flush() and everything they touch (sendKeys,
    // sendPacketNumber, timerHandle, ...) are only ever safe to mutate or
    // read from that thread, or from a task marshalled onto it via
    // SelectorLoop.invokeLater (see its own javadoc: "If called from
    // this thread, the task is executed immediately. Otherwise, it is
    // queued"). A test that reflects into that state directly from the
    // JUnit thread instead -- as several in this file used to -- races
    // the loop thread's own concurrent handling of any still-in-flight
    // packet (a delayed ACK, a retransmission, handshake-tail traffic),
    // intermittently observing a stale/mutated value or corrupting a
    // collection two threads touched at once. Waits first for the
    // connection to have gone idle (no loss-detection timer armed, the
    // same signal QuicConnection's own scheduleLossDetectionTimer uses
    // to mean "nothing left to do"), then reads the level's current
    // outgoing packet number from inside a task run ON the loop thread,
    // so the read can't interleave with a concurrent real send there
    // incrementing the very counter being read.
    private static long waitForIdleAndReadSendPacketNumber(SelectorLoop loop, final QuicConnection connection,
            final EncryptionLevel level) throws Exception {
        waitForConnectionIdle(connection);
        final AtomicReference<Long> result = new AtomicReference<Long>();
        final AtomicReference<Exception> failure = new AtomicReference<Exception>();
        final CountDownLatch read = new CountDownLatch(1);
        loop.invokeLater(new Runnable() {
            @Override
            public void run() {
                try {
                    long[] sendPacketNumber = getPrivateField(connection, "sendPacketNumber", long[].class);
                    result.set(Long.valueOf(sendPacketNumber[level.ordinal()]));
                } catch (Exception e) {
                    failure.set(e);
                } finally {
                    read.countDown();
                }
            }
        });
        assertTrue("The packet-number read task should run on the loop thread within 5s",
                read.await(5, TimeUnit.SECONDS));
        if (failure.get() != null) {
            throw failure.get();
        }
        return result.get().longValue();
    }

    /**
     * RFC 9000 section 3.5: a peer STREAM FIN ends their send direction
     * but leaves this side's send direction open. {@link
     * ProtocolHandler#readFinished()} must fire on FIN (not the
     * argument-free {@link ProtocolHandler#disconnected()} reserved for
     * full closure), and the stream must stay open for sending until
     * this side closes in turn.
     */
    @Test
    public void testPeerFinInvokesReadFinishedAndKeepsStreamOpen() throws Exception {
        SelectorLoop loop = new SelectorLoop(0);
        loop.start();
        QuicEngine serverEngine = null;
        QuicEngine clientEngine = null;
        try {
            QuicTransportFactory serverFactory = new QuicTransportFactory();
            serverFactory.setApplicationProtocols(ALPN);
            serverFactory.setCertFile(certFile);
            serverFactory.setKeyFile(keyFile);
            serverFactory.start();

            final CountDownLatch readFinishedLatch = new CountDownLatch(1);
            final AtomicReference<Endpoint> serverStream = new AtomicReference<Endpoint>();
            final AtomicReference<Boolean> peerFinHandled = new AtomicReference<Boolean>(Boolean.FALSE);

            serverEngine = serverFactory.createServerEngine(
                    InetAddress.getLoopbackAddress(), 0,
                    new StreamAcceptHandler() {
                        @Override
                        public ProtocolHandler acceptStream(Endpoint stream) {
                            return new ProtocolHandler() {
                                @Override
                                public void connected(Endpoint endpoint) {
                                    serverStream.set(endpoint);
                                }

                                @Override
                                public void receive(ByteBuffer data) {
                                }

                                @Override
                                public void securityEstablished(SecurityInfo info) {
                                }

                                @Override
                                public void readFinished() {
                                    peerFinHandled.set(Boolean.TRUE);
                                    assertTrue("Stream must stay open for sending after peer FIN",
                                            serverStream.get().isOpen());
                                    serverStream.get().send(ByteBuffer.wrap(
                                            "pong".getBytes(StandardCharsets.US_ASCII)));
                                    readFinishedLatch.countDown();
                                }

                                @Override
                                public void disconnected() {
                                    if (!peerFinHandled.get().booleanValue()) {
                                        fail("Peer FIN must not invoke disconnected()");
                                    }
                                }

                                @Override
                                public void error(Exception cause) {
                                    fail("Unexpected stream error: " + cause);
                                }
                            };
                        }
                    }, loop);

            int port = ((InetSocketAddress) serverEngine.getLocalAddress()).getPort();

            QuicTransportFactory clientFactory = new QuicTransportFactory();
            clientFactory.setApplicationProtocols(ALPN);
            clientFactory.setVerifyPeer(false);
            clientFactory.start();

            final CountDownLatch clientConnected = new CountDownLatch(1);
            final CountDownLatch clientReceived = new CountDownLatch(1);

            clientEngine = clientFactory.connect(
                    InetAddress.getLoopbackAddress(), port,
                    new ProtocolHandler() {
                        @Override
                        public void connected(Endpoint endpoint) {
                            endpoint.send(ByteBuffer.wrap(
                                    "ping".getBytes(StandardCharsets.US_ASCII)));
                            endpoint.close();
                            clientConnected.countDown();
                        }

                        @Override
                        public void receive(ByteBuffer data) {
                            clientReceived.countDown();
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
                    }, loop, SERVER_NAME);

            assertTrue("Client should have connected within 5s",
                    clientConnected.await(5, TimeUnit.SECONDS));
            assertTrue("Server should receive peer FIN via readFinished within 5s",
                    readFinishedLatch.await(5, TimeUnit.SECONDS));
            assertTrue("Client should receive the server's post-FIN response within 5s",
                    clientReceived.await(5, TimeUnit.SECONDS));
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

    /**
     * RFC 9000 section 8.1: a server must not send more than 3x what it
     * has received from a peer whose address isn't yet validated.
     * Completes a real handshake (after which {@code addressValidated}
     * should already be true, checked as a sanity baseline), then
     * reflectively resets the server connection's amplification state to
     * simulate a not-yet-validated peer with only a small receive budget,
     * and has the client trigger a response far larger than 3x that
     * budget -- proving the server withholds it rather than sending an
     * amplified reply to a peer it hasn't confirmed owns that address.
     */
    @Test
    public void testAntiAmplificationLimitsUnvalidatedServerSending() throws Exception {
        SelectorLoop loop = new SelectorLoop(0);
        loop.start();
        QuicEngine serverEngine = null;
        QuicEngine clientEngine = null;
        try {
            QuicTransportFactory serverFactory = new QuicTransportFactory();
            serverFactory.setApplicationProtocols(ALPN);
            serverFactory.setCertFile(certFile);
            serverFactory.setKeyFile(keyFile);
            serverFactory.start();

            final int largeResponseSize = 4000;
            final CountDownLatch serverReceivedFin = new CountDownLatch(1);
            final AtomicReference<Endpoint> serverStreamEndpoint = new AtomicReference<Endpoint>();

            serverEngine = serverFactory.createServerEngine(
                    InetAddress.getLoopbackAddress(), 0,
                    new StreamAcceptHandler() {
                        @Override
                        public ProtocolHandler acceptStream(Endpoint stream) {
                            return new ProtocolHandler() {
                                @Override
                                public void connected(Endpoint endpoint) {
                                    serverStreamEndpoint.set(endpoint);
                                }

                                @Override
                                public void receive(ByteBuffer data) {
                                }

                                @Override
                                public void securityEstablished(SecurityInfo info) {
                                }

                                @Override
                                public void readFinished() {
                                    byte[] big = new byte[largeResponseSize];
                                    serverStreamEndpoint.get().send(ByteBuffer.wrap(big));
                                    serverStreamEndpoint.get().close();
                                    serverReceivedFin.countDown();
                                }

                                @Override
                                public void disconnected() {
                                }

                                @Override
                                public void error(Exception cause) {
                                    fail("Server stream error: " + cause);
                                }
                            };
                        }
                    }, loop);

            int port = ((InetSocketAddress) serverEngine.getLocalAddress()).getPort();

            QuicTransportFactory clientFactory = new QuicTransportFactory();
            clientFactory.setApplicationProtocols(ALPN);
            clientFactory.setVerifyPeer(false);
            clientFactory.start();

            final CountDownLatch clientConnected = new CountDownLatch(1);
            final AtomicReference<Endpoint> clientEndpoint = new AtomicReference<Endpoint>();
            final AtomicReference<Integer> clientReceivedBytes = new AtomicReference<Integer>(0);

            clientEngine = clientFactory.connect(
                    InetAddress.getLoopbackAddress(), port,
                    new ProtocolHandler() {
                        @Override
                        public void connected(Endpoint endpoint) {
                            clientEndpoint.set(endpoint);
                            clientConnected.countDown();
                        }

                        @Override
                        public void receive(ByteBuffer data) {
                            clientReceivedBytes.set(clientReceivedBytes.get() + data.remaining());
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
                    }, loop, SERVER_NAME);

            assertTrue("Client should have connected within 5s", clientConnected.await(5, TimeUnit.SECONDS));

            QuicConnection serverConnection = getOnlyServerConnection(serverEngine);
            // See waitForConnectionIdle's javadoc: clientConnected firing
            // doesn't guarantee the server's own handshake-tail bookkeeping
            // (addressValidated is set when the server processes the
            // client's Handshake-level packet, strictly earlier in the
            // exchange than HANDSHAKE_DONE -- see QuicConnection.receive
            // around the addressValidated assignment) has been observed by
            // this JUnit thread yet; reading it immediately after await()
            // can race it under load.
            waitForConnectionIdle(serverConnection);
            assertTrue("A real completed handshake should already have validated the client's address",
                    getPrivateField(serverConnection, "addressValidated", Boolean.class));

            // Simulate a connection that hasn't validated its peer yet and
            // has only received a small amount of data from it.
            long smallReceivedBudget = 20;
            setPrivateField(serverConnection, "addressValidated", Boolean.FALSE);
            setPrivateField(serverConnection, "amplificationBytesReceived", Long.valueOf(smallReceivedBudget));
            setPrivateField(serverConnection, "amplificationBytesSent", Long.valueOf(0L));

            IntegrationLoop.send(clientEndpoint.get(),
                    ByteBuffer.wrap("ping".getBytes(StandardCharsets.US_ASCII)));
            IntegrationLoop.close(clientEndpoint.get());
            // The server's readFinished() callback above calls send()/close()
            // synchronously, and both funnel through requestFlush()/flush()
            // on the same call stack -- so by the time this latch fires, the
            // gate has already been evaluated for the oversized response at
            // least once. Checking immediately (rather than after a sleep)
            // captures that moment, before any later retry/regrowth cycle
            // (each of which is separately gate-checked in its own right, so
            // the invariant below holds at any sampled instant, but a delay
            // risks accumulating enough legitimately-received bytes -- e.g.
            // the client's own ACKs -- to make the check trivially true
            // regardless of whether the first attempt was actually withheld).
            assertTrue("Server should still process the client's FIN and attempt its response",
                    serverReceivedFin.await(5, TimeUnit.SECONDS));

            long amplificationBytesReceived = getPrivateField(serverConnection, "amplificationBytesReceived", Long.class);
            long amplificationBytesSent = getPrivateField(serverConnection, "amplificationBytesSent", Long.class);
            assertTrue("Server must not send more than 3x what it has received from an unvalidated peer "
                    + "(sent=" + amplificationBytesSent + ", received=" + amplificationBytesReceived + ")",
                    amplificationBytesSent <= 3 * amplificationBytesReceived);
            assertTrue("The gate should have actually withheld the oversized response at least initially",
                    amplificationBytesSent < largeResponseSize);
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

    @SuppressWarnings("unchecked")
    private static QuicConnection getOnlyServerConnection(QuicEngine serverEngine) throws Exception {
        Map<String, QuicConnection> connections = getPrivateField(serverEngine, "connections", Map.class);
        return connections.values().iterator().next();
    }

    /**
     * RFC 9000 section 12.2: sends one real client Initial packet
     * (crafted with {@link QuicTestPeer}, since it already drives a real
     * Agent15 handshake -- production {@link QuicEngine}/{@link
     * QuicConnection} on the receiving end can't tell the difference from
     * a real client) at a real production server over a real raw socket,
     * then looks at the UDP datagrams that arrive back within a short
     * quiet period. The server's first flight (Initial ACK+CRYPTO and
     * Handshake CRYPTO) is larger than one datagram may be (RFC 9000
     * section 14: 1200 bytes until the path is known to carry more), so
     * it spans several -- but packed: packets of both levels share a
     * datagram wherever there is room, so every datagram but the last is
     * full, rather than each packet going out in a datagram of its own.
     * (The server's separate ACK-only Initial ahead of the flight, sent
     * because it supports more than one QUIC version, is not part of it.)
     */
    @Test
    public void testServerFirstFlightIsPackedIntoFullDatagrams() throws Exception {
        SelectorLoop loop = new SelectorLoop(0);
        loop.start();
        QuicEngine serverEngine = null;
        DatagramChannel clientChannel = null;
        try {
            QuicTransportFactory serverFactory = new QuicTransportFactory();
            serverFactory.setApplicationProtocols(ALPN);
            serverFactory.setCertFile(certFile);
            serverFactory.setKeyFile(keyFile);
            serverFactory.start();

            serverEngine = serverFactory.createServerEngine(
                    InetAddress.getLoopbackAddress(), 0,
                    new StreamAcceptHandler() {
                        @Override
                        public ProtocolHandler acceptStream(Endpoint stream) {
                            return null;
                        }
                    }, loop);
            InetSocketAddress serverAddress = (InetSocketAddress) serverEngine.getLocalAddress();

            byte[] clientInitialDcid = QuicHandshakeEndToEndTest.randomConnectionId();
            byte[] clientScid = QuicHandshakeEndToEndTest.randomConnectionId();
            TransportParameters clientParams = QuicHandshakeEndToEndTest.defaultTransportParameters(clientScid);
            QuicTestPeer client = QuicTestPeer.newClient(clientInitialDcid, clientParams);
            client.startHandshake(SERVER_NAME);
            byte[] clientInitialDatagram = client.buildPacket(EncryptionLevel.INITIAL,
                    clientInitialDcid, clientScid, false, false, 1200);

            clientChannel = DatagramChannel.open();
            clientChannel.send(ByteBuffer.wrap(clientInitialDatagram), serverAddress);

            List<Integer> sizes = datagramSizesWithinQuietPeriod(clientChannel, 500);
            assertFalse("The server should answer the client's Initial", sizes.isEmpty());
            for (int i = 0; i < sizes.size(); i++) {
                int size = sizes.get(i).intValue();
                assertTrue("Datagram " + i + " of " + sizes + " exceeds 1200 bytes (RFC 9000 section 14)",
                        size <= 1200);
                // A server that may select another QUIC version first sends
                // an ACK-only Initial in the client's version (RFC 9368
                // section 2.3), alone in its datagram and unpadded since it
                // is not ack-eliciting (RFC 9000 section 14.1); the flight
                // proper follows it.
                boolean versionAck = i == 0 && sizes.size() > 1 && size < 100;
                if (i < sizes.size() - 1 && !versionAck) {
                    assertTrue("Datagram " + i + " of " + sizes + " should be full: the flight's packets "
                            + "are coalesced (RFC 9000 section 12.2), not sent one per datagram",
                            size >= 1150);
                }
            }
        } finally {
            if (clientChannel != null) {
                clientChannel.close();
            }
            loop.shutdown();
            loop.awaitQuiesce(2000);
            if (serverEngine != null) {
                IntegrationLoop.close(serverEngine);
            }
        }
    }

    private static List<Integer> datagramSizesWithinQuietPeriod(DatagramChannel channel, long quietPeriodMs)
            throws IOException {
        channel.configureBlocking(false);
        Selector selector = Selector.open();
        try {
            channel.register(selector, SelectionKey.OP_READ);
            List<Integer> sizes = new ArrayList<Integer>();
            ByteBuffer buf = ByteBuffer.allocate(4096);
            while (true) {
                int ready = selector.select(quietPeriodMs);
                if (ready == 0) {
                    break;
                }
                selector.selectedKeys().clear();
                buf.clear();
                if (channel.receive(buf) != null) {
                    sizes.add(Integer.valueOf(buf.position()));
                }
            }
            return sizes;
        } finally {
            selector.close();
        }
    }

    /**
     * With {@link QuicTransportFactory#setRequireRetry} set, a real
     * client+server handshake driven purely through the production
     * classes must still complete (now with the extra Retry round trip)
     * and the resulting connection must be otherwise fully usable --
     * proving the client's Retry handling (integrity verification, token
     * echo, Initial key re-derivation, CRYPTO resend) and the server's
     * stateless token issuance/validation all interoperate correctly.
     */
    @Test
    public void testRetryHandshakeCompletesAndConnectionIsUsable() throws Exception {
        SelectorLoop loop = new SelectorLoop(0);
        loop.start();
        QuicEngine serverEngine = null;
        QuicEngine clientEngine = null;
        try {
            QuicTransportFactory serverFactory = new QuicTransportFactory();
            serverFactory.setApplicationProtocols(ALPN);
            serverFactory.setCertFile(certFile);
            serverFactory.setKeyFile(keyFile);
            serverFactory.setRequireRetry(true);
            serverFactory.start();

            final CountDownLatch serverReceivedFin = new CountDownLatch(1);
            final AtomicReference<byte[]> serverReceived = new AtomicReference<byte[]>();
            final AtomicReference<Endpoint> serverStreamEndpoint = new AtomicReference<Endpoint>();

            serverEngine = serverFactory.createServerEngine(
                    InetAddress.getLoopbackAddress(), 0,
                    new StreamAcceptHandler() {
                        @Override
                        public ProtocolHandler acceptStream(Endpoint stream) {
                            return new ProtocolHandler() {
                                @Override
                                public void connected(Endpoint endpoint) {
                                    serverStreamEndpoint.set(endpoint);
                                }

                                @Override
                                public void receive(ByteBuffer data) {
                                    byte[] bytes = new byte[data.remaining()];
                                    data.get(bytes);
                                    serverReceived.set(bytes);
                                }

                                @Override
                                public void securityEstablished(SecurityInfo info) {
                                }

                                @Override
                                public void readFinished() {
                                    Endpoint endpoint = serverStreamEndpoint.get();
                                    endpoint.send(ByteBuffer.wrap("pong".getBytes(StandardCharsets.US_ASCII)));
                                    endpoint.close();
                                    serverReceivedFin.countDown();
                                }

                                @Override
                                public void disconnected() {
                                }

                                @Override
                                public void error(Exception cause) {
                                    fail("Server stream error: " + cause);
                                }
                            };
                        }
                    }, loop);

            int port = ((InetSocketAddress) serverEngine.getLocalAddress()).getPort();

            QuicTransportFactory clientFactory = new QuicTransportFactory();
            clientFactory.setApplicationProtocols(ALPN);
            clientFactory.setVerifyPeer(false);
            clientFactory.start();

            final CountDownLatch clientReceivedFin = new CountDownLatch(1);
            final AtomicReference<byte[]> clientReceived = new AtomicReference<byte[]>();

            clientEngine = clientFactory.connect(
                    InetAddress.getLoopbackAddress(), port,
                    new ProtocolHandler() {
                        @Override
                        public void connected(Endpoint endpoint) {
                            endpoint.send(ByteBuffer.wrap("ping".getBytes(StandardCharsets.US_ASCII)));
                            endpoint.close();
                        }

                        @Override
                        public void receive(ByteBuffer data) {
                            byte[] bytes = new byte[data.remaining()];
                            data.get(bytes);
                            clientReceived.set(bytes);
                        }

                        @Override
                        public void securityEstablished(SecurityInfo info) {
                        }

                        @Override
                        public void readFinished() {
                            clientReceivedFin.countDown();
                        }

                        @Override
                        public void disconnected() {
                        }

                        @Override
                        public void error(Exception cause) {
                            fail("Client stream error: " + cause);
                        }
                    }, loop, SERVER_NAME);

            assertTrue("Server should have received the client's FIN within 5s (after the extra Retry round trip)",
                    serverReceivedFin.await(5, TimeUnit.SECONDS));
            assertTrue("Client should have received the server's FIN within 5s",
                    clientReceivedFin.await(5, TimeUnit.SECONDS));

            assertEquals("ping", new String(serverReceived.get(), StandardCharsets.US_ASCII));
            assertEquals("pong", new String(clientReceived.get(), StandardCharsets.US_ASCII));

            QuicConnection serverConnection = getOnlyServerConnection(serverEngine);
            assertTrue("A connection accepted via a validated Retry token should be marked address-validated",
                    getPrivateField(serverConnection, "addressValidated", Boolean.class));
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

    /**
     * With {@link QuicTransportFactory#setRequireRetry} set, a client
     * Initial carrying a garbage (not a real sealed) Retry Token must not
     * be accepted as a new connection -- the server should instead answer
     * with a fresh, well-formed Retry, exactly as it would for a client
     * with no token at all. Crafted with {@link QuicTestPeer} (a real
     * Agent15-driven handshake start), since only its Initial CRYPTO
     * content needs to be genuine -- the token field itself is the thing
     * under test and can't be produced legitimately without the server's
     * own secret key.
     */
    @Test
    public void testInvalidRetryTokenIsRejectedWithFreshRetry() throws Exception {
        SelectorLoop loop = new SelectorLoop(0);
        loop.start();
        QuicEngine serverEngine = null;
        DatagramChannel clientChannel = null;
        try {
            QuicTransportFactory serverFactory = new QuicTransportFactory();
            serverFactory.setApplicationProtocols(ALPN);
            serverFactory.setCertFile(certFile);
            serverFactory.setKeyFile(keyFile);
            serverFactory.setRequireRetry(true);
            serverFactory.start();

            serverEngine = serverFactory.createServerEngine(
                    InetAddress.getLoopbackAddress(), 0,
                    new StreamAcceptHandler() {
                        @Override
                        public ProtocolHandler acceptStream(Endpoint stream) {
                            return null;
                        }
                    }, loop);
            InetSocketAddress serverAddress = (InetSocketAddress) serverEngine.getLocalAddress();

            byte[] clientInitialDcid = QuicHandshakeEndToEndTest.randomConnectionId();
            byte[] clientScid = QuicHandshakeEndToEndTest.randomConnectionId();
            TransportParameters clientParams = QuicHandshakeEndToEndTest.defaultTransportParameters(clientScid);
            QuicTestPeer client = QuicTestPeer.newClient(clientInitialDcid, clientParams);
            client.startHandshake(SERVER_NAME);
            byte[] garbageToken = "not a real sealed retry token".getBytes(StandardCharsets.US_ASCII);
            byte[] clientInitialDatagram = client.buildPacket(EncryptionLevel.INITIAL,
                    clientInitialDcid, clientScid, garbageToken, false, false, 1200);

            clientChannel = DatagramChannel.open();
            clientChannel.send(ByteBuffer.wrap(clientInitialDatagram), serverAddress);

            clientChannel.configureBlocking(false);
            Selector selector = Selector.open();
            byte[] responseBytes;
            try {
                clientChannel.register(selector, SelectionKey.OP_READ);
                assertTrue("Server should have responded within 5s", selector.select(5000) > 0);
                ByteBuffer buf = ByteBuffer.allocate(2048);
                clientChannel.receive(buf);
                buf.flip();
                responseBytes = new byte[buf.remaining()];
                buf.get(responseBytes);
            } finally {
                selector.close();
            }

            int responsePacketType = (responseBytes[0] >>> 4) & 0x03;
            assertEquals("A garbage token should be rejected with a fresh Retry, not accepted",
                    org.bluezoo.gumdrop.quic.packet.LongHeaderCodec.TYPE_RETRY, responsePacketType);

            org.bluezoo.gumdrop.quic.packet.RetryPacket retry =
                    org.bluezoo.gumdrop.quic.packet.LongHeaderCodec.parseRetry(responseBytes);
            // RFC 9000 section 17.2.5.1: the Retry's own Destination
            // Connection ID must echo the client's Source Connection ID,
            // not the (unrelated) DCID the client's Initial used.
            assertArrayEquals(clientScid, retry.getDestinationConnectionId());
            assertTrue("The server's Retry must carry a genuine RFC 9001 section 5.8 integrity tag",
                    org.bluezoo.gumdrop.quic.packet.RetryIntegrityTag.verify(QuicVersion.V1, 
                            clientInitialDcid, retry.getPacketWithoutTag(), retry.getTag(), new CryptoServices()));

            @SuppressWarnings("unchecked")
            Map<String, QuicConnection> connections = getPrivateField(serverEngine, "connections", Map.class);
            assertTrue("No connection should have been accepted for an invalid Retry token", connections.isEmpty());
        } finally {
            if (clientChannel != null) {
                clientChannel.close();
            }
            loop.shutdown();
            loop.awaitQuiesce(2000);
            if (serverEngine != null) {
                IntegrationLoop.close(serverEngine);
            }
        }
    }

    /**
     * RFC 9000 section 9: passive/reactive connection migration. Completes
     * a real handshake and a ping/pong over the client's normal channel,
     * then simulates a NAT rebind by sending further real,
     * correctly-protected traffic for that same connection from a second,
     * independent local {@link DatagramChannel} bound to a different port
     * -- exactly what happens transparently, from the QUIC connection's
     * own point of view, when a client's networking stack rebinds: same
     * connection, same negotiated keys, just a different source address.
     * Proves the server detects the new address, validates it via
     * PATH_CHALLENGE/PATH_RESPONSE before switching {@code remoteAddress}
     * to it, and keeps delivering stream data once the new path is confirmed.
     */
    @Test
    public void testServerDetectsClientRebindAndValidatesNewPath() throws Exception {
        SelectorLoop loop = new SelectorLoop(0);
        loop.start();
        QuicEngine serverEngine = null;
        QuicEngine clientEngine = null;
        DatagramChannel rebindChannel = null;
        try {
            QuicTransportFactory serverFactory = new QuicTransportFactory();
            serverFactory.setApplicationProtocols(ALPN);
            serverFactory.setCertFile(certFile);
            serverFactory.setKeyFile(keyFile);
            serverFactory.start();

            final CountDownLatch serverReceivedRebindStream = new CountDownLatch(1);
            final AtomicReference<byte[]> serverReceivedRebindData = new AtomicReference<byte[]>();

            serverEngine = serverFactory.createServerEngine(
                    InetAddress.getLoopbackAddress(), 0,
                    new StreamAcceptHandler() {
                        @Override
                        public ProtocolHandler acceptStream(Endpoint stream) {
                            return new ProtocolHandler() {
                                @Override
                                public void connected(Endpoint endpoint) {
                                }

                                @Override
                                public void receive(ByteBuffer data) {
                                    byte[] bytes = new byte[data.remaining()];
                                    data.get(bytes);
                                    serverReceivedRebindData.set(bytes);
                                    // Close out this stream promptly, same as every
                                    // other test in this file does, rather than
                                    // leaving the connection open and idle for the
                                    // rest of the JVM's lifetime once this test returns.
                                    stream.close();
                                    serverReceivedRebindStream.countDown();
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
                            };
                        }
                    }, loop);

            InetSocketAddress serverAddress = (InetSocketAddress) serverEngine.getLocalAddress();

            QuicTransportFactory clientFactory = new QuicTransportFactory();
            clientFactory.setApplicationProtocols(ALPN);
            clientFactory.setVerifyPeer(false);
            clientFactory.start();

            final CountDownLatch clientConnected = new CountDownLatch(1);

            clientEngine = clientFactory.connect(
                    InetAddress.getLoopbackAddress(), serverAddress.getPort(),
                    new ProtocolHandler() {
                        @Override
                        public void connected(Endpoint endpoint) {
                            clientConnected.countDown();
                        }

                        @Override
                        public void receive(ByteBuffer data) {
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
                    }, loop, SERVER_NAME);

            assertTrue("Client should have connected within 5s", clientConnected.await(5, TimeUnit.SECONDS));

            QuicConnection clientConnection = getPrivateField(clientEngine, "clientConnection", QuicConnection.class);
            waitForConnectionIdle(clientConnection);

            // Reach into the real, negotiated key material and packet
            // number counter -- the only way to construct further packets
            // for this same connection that the server will actually
            // accept, exactly as a genuine rebinding client's own
            // networking stack would (same connection, same keys, just a
            // different local port).
            @SuppressWarnings("unchecked")
            Map<EncryptionLevel, PacketProtectionKeys> clientSendKeys =
                    getPrivateField(clientConnection, "sendKeys", Map.class);
            @SuppressWarnings("unchecked")
            Map<EncryptionLevel, PacketProtectionKeys> clientRecvKeys =
                    getPrivateField(clientConnection, "recvKeys", Map.class);
            PacketProtectionKeys clientToServerKeys = clientSendKeys.get(EncryptionLevel.ONE_RTT);
            PacketProtectionKeys serverToClientKeys = clientRecvKeys.get(EncryptionLevel.ONE_RTT);
            byte[] serverConnectionId = getPrivateField(clientConnection, "peerConnectionId", byte[].class);
            byte[] clientConnectionId = getPrivateField(clientConnection, "ourConnectionId", byte[].class);
            long[] clientSendPacketNumber = getPrivateField(clientConnection, "sendPacketNumber", long[].class);

            // From here on, every further packet for this connection is
            // forged by hand and sent from rebindChannel; clientEngine's
            // own channel is simply left idle (it has nothing to
            // proactively send -- an ACK-only packet from the server
            // isn't itself ack-eliciting, RFC 9000 section 13.2, so it
            // won't trigger a reply).
            rebindChannel = DatagramChannel.open();
            // An explicit loopback bind, not bind(null)'s wildcard address --
            // the server observes a datagram's concrete source address
            // (127.0.0.1:port), so the two must match for the address
            // comparison in QuicConnection.receive to work as intended.
            rebindChannel.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            rebindChannel.configureBlocking(false);
            InetSocketAddress rebindLocalAddress = (InetSocketAddress) rebindChannel.getLocalAddress();

            // A single real (correctly encrypted/header-protected) PING
            // packet, sent from the new local address -- decrypting
            // successfully with the connection's real 1-RTT keys is
            // exactly the proof the server needs that this isn't spoofed.
            silence(clientEngine);
            long pingPacketNumber = clientSendPacketNumber[EncryptionLevel.ONE_RTT.ordinal()]++;
            byte[] pingPacket = forgePingPacket(clientToServerKeys, serverConnectionId, pingPacketNumber);
            sendReliably(rebindChannel, pingPacket, serverAddress);

            byte[] challengeData = receivePathChallengeData(rebindChannel, serverToClientKeys,
                    clientConnectionId.length, 10000);
            assertTrue("Server should have sent a PATH_CHALLENGE to validate the new path", challengeData != null);

            long responsePacketNumber = clientSendPacketNumber[EncryptionLevel.ONE_RTT.ordinal()]++;
            final byte[] pathResponsePacket = forgePathResponsePacket(clientToServerKeys, serverConnectionId,
                    responsePacketNumber, challengeData);
            // A rebound client sends everything from its new address, so a
            // non-probing packet newer than any from the old one follows:
            // only that moves the connection (RFC 9000 section 9.3).
            final byte[] movedPingPacket = forgePingPacket(clientToServerKeys, serverConnectionId,
                    clientSendPacketNumber[EncryptionLevel.ONE_RTT.ordinal()]++);
            QuicConnection serverConnection = getOnlyServerConnection(serverEngine);
            final DatagramChannel migrationChannel = rebindChannel;
            final InetSocketAddress migrationTarget = serverAddress;
            InetSocketAddress switchedRemote = awaitMigrationTo(serverConnection, rebindLocalAddress,
                    new Runnable() {
                @Override
                public void run() {
                    try {
                        sendReliably(migrationChannel, pathResponsePacket, migrationTarget);
                        sendReliably(migrationChannel, movedPingPacket, migrationTarget);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            });
            assertEquals("The server should have switched to the validated new path",
                    rebindLocalAddress, switchedRemote);

            // Prove the connection still works over the newly-validated
            // path: a fresh client-initiated stream, sent from the same
            // new address, must be delivered normally.
            long streamPacketNumber = clientSendPacketNumber[EncryptionLevel.ONE_RTT.ordinal()]++;
            byte[] rebindStreamData = "still-works-after-migration".getBytes(StandardCharsets.US_ASCII);
            byte[] streamPacket = forgeStreamPacket(clientToServerKeys, serverConnectionId, streamPacketNumber,
                    4, 0, rebindStreamData);
            sendReliably(rebindChannel, streamPacket, serverAddress);

            assertTrue("Server should have delivered stream data sent over the new path within 10s",
                    serverReceivedRebindStream.await(10, TimeUnit.SECONDS));
            assertArrayEquals(rebindStreamData, serverReceivedRebindData.get());
        } finally {
            if (rebindChannel != null) {
                rebindChannel.close();
            }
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

    /**
     * A client that moves to an address the listener blocks is not sent
     * anything there: the server must not PATH_CHALLENGE (and so, once
     * answered, switch to) an address that the listener's allow and block
     * lists would have refused at the handshake. Same rebind as above, from
     * a port the listener refuses; the server sends no challenge to it.
     */
    @Test
    public void testServerDoesNotValidateAMigrationToABlockedAddress() throws Exception {
        SelectorLoop loop = new SelectorLoop(0);
        loop.start();
        QuicEngine serverEngine = null;
        QuicEngine clientEngine = null;
        DatagramChannel rebindChannel = null;
        try {
            QuicTransportFactory serverFactory = new QuicTransportFactory();
            serverFactory.setApplicationProtocols(ALPN);
            serverFactory.setCertFile(certFile);
            serverFactory.setKeyFile(keyFile);
            final AtomicReference<Integer> blockedPort = new AtomicReference<Integer>();
            serverFactory.setListener(new Listener() {
                @Override
                public String getDescription() {
                    return "migration-test";
                }

                @Override
                public boolean isAddressPermitted(SocketAddress address) {
                    Integer blocked = blockedPort.get();
                    return blocked == null || !(address instanceof InetSocketAddress)
                            || ((InetSocketAddress) address).getPort() != blocked.intValue();
                }
            });
            serverFactory.start();

            final CountDownLatch serverReceivedRebindStream = new CountDownLatch(1);
            final AtomicReference<byte[]> serverReceivedRebindData = new AtomicReference<byte[]>();

            serverEngine = serverFactory.createServerEngine(
                    InetAddress.getLoopbackAddress(), 0,
                    new StreamAcceptHandler() {
                        @Override
                        public ProtocolHandler acceptStream(Endpoint stream) {
                            return new ProtocolHandler() {
                                @Override
                                public void connected(Endpoint endpoint) {
                                }

                                @Override
                                public void receive(ByteBuffer data) {
                                    byte[] bytes = new byte[data.remaining()];
                                    data.get(bytes);
                                    serverReceivedRebindData.set(bytes);
                                    // Close out this stream promptly, same as every
                                    // other test in this file does, rather than
                                    // leaving the connection open and idle for the
                                    // rest of the JVM's lifetime once this test returns.
                                    stream.close();
                                    serverReceivedRebindStream.countDown();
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
                            };
                        }
                    }, loop);

            InetSocketAddress serverAddress = (InetSocketAddress) serverEngine.getLocalAddress();

            QuicTransportFactory clientFactory = new QuicTransportFactory();
            clientFactory.setApplicationProtocols(ALPN);
            clientFactory.setVerifyPeer(false);
            clientFactory.start();

            final CountDownLatch clientConnected = new CountDownLatch(1);

            clientEngine = clientFactory.connect(
                    InetAddress.getLoopbackAddress(), serverAddress.getPort(),
                    new ProtocolHandler() {
                        @Override
                        public void connected(Endpoint endpoint) {
                            clientConnected.countDown();
                        }

                        @Override
                        public void receive(ByteBuffer data) {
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
                    }, loop, SERVER_NAME);

            assertTrue("Client should have connected within 5s", clientConnected.await(5, TimeUnit.SECONDS));

            QuicConnection clientConnection = getPrivateField(clientEngine, "clientConnection", QuicConnection.class);
            waitForConnectionIdle(clientConnection);

            // Reach into the real, negotiated key material and packet
            // number counter -- the only way to construct further packets
            // for this same connection that the server will actually
            // accept, exactly as a genuine rebinding client's own
            // networking stack would (same connection, same keys, just a
            // different local port).
            @SuppressWarnings("unchecked")
            Map<EncryptionLevel, PacketProtectionKeys> clientSendKeys =
                    getPrivateField(clientConnection, "sendKeys", Map.class);
            @SuppressWarnings("unchecked")
            Map<EncryptionLevel, PacketProtectionKeys> clientRecvKeys =
                    getPrivateField(clientConnection, "recvKeys", Map.class);
            PacketProtectionKeys clientToServerKeys = clientSendKeys.get(EncryptionLevel.ONE_RTT);
            PacketProtectionKeys serverToClientKeys = clientRecvKeys.get(EncryptionLevel.ONE_RTT);
            byte[] serverConnectionId = getPrivateField(clientConnection, "peerConnectionId", byte[].class);
            byte[] clientConnectionId = getPrivateField(clientConnection, "ourConnectionId", byte[].class);
            long[] clientSendPacketNumber = getPrivateField(clientConnection, "sendPacketNumber", long[].class);

            // From here on, every further packet for this connection is
            // forged by hand and sent from rebindChannel; clientEngine's
            // own channel is simply left idle (it has nothing to
            // proactively send -- an ACK-only packet from the server
            // isn't itself ack-eliciting, RFC 9000 section 13.2, so it
            // won't trigger a reply).
            rebindChannel = DatagramChannel.open();
            // An explicit loopback bind, not bind(null)'s wildcard address --
            // the server observes a datagram's concrete source address
            // (127.0.0.1:port), so the two must match for the address
            // comparison in QuicConnection.receive to work as intended.
            rebindChannel.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            rebindChannel.configureBlocking(false);
            InetSocketAddress rebindLocalAddress = (InetSocketAddress) rebindChannel.getLocalAddress();

            // A single real (correctly encrypted/header-protected) PING
            // packet, sent from the new local address -- decrypting
            // successfully with the connection's real 1-RTT keys is
            // exactly the proof the server needs that this isn't spoofed.
            long pingPacketNumber = clientSendPacketNumber[EncryptionLevel.ONE_RTT.ordinal()]++;
            byte[] pingPacket = forgePingPacket(clientToServerKeys, serverConnectionId, pingPacketNumber);
            final CountDownLatch rejected = new CountDownLatch(1);
            QuicConnection.PathValidationRejectedObserver previous = QuicConnection.pathValidationRejectedObserver;
            QuicConnection.pathValidationRejectedObserver = new QuicConnection.PathValidationRejectedObserver() {
                @Override
                public void pathValidationRejected(QuicConnection connection, InetSocketAddress candidate) {
                    rejected.countDown();
                }
            };
            try {
                blockedPort.set(Integer.valueOf(rebindLocalAddress.getPort()));
                sendReliably(rebindChannel, pingPacket, serverAddress);
                byte[] challengeData = receivePathChallengeData(rebindChannel, serverToClientKeys,
                        clientConnectionId.length, 1500);
                assertNull("No PATH_CHALLENGE should be sent to a blocked address", challengeData);
                assertTrue("The candidate path should have been refused",
                        rejected.await(5, TimeUnit.SECONDS));
            } finally {
                QuicConnection.pathValidationRejectedObserver = previous;
            }
        } finally {
            if (rebindChannel != null) {
                rebindChannel.close();
            }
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

    /**
     * RFC 9000 section 8.2.4: an endpoint validating a candidate path
     * "MAY send multiple PATH_CHALLENGE frames to guard against packet
     * loss" -- a lost (or merely slow) first PATH_CHALLENGE and a
     * genuinely lost one are indistinguishable to the sender, which is
     * exactly why retry, not delivery confirmation, is the mechanism.
     * Ignores the first PATH_CHALLENGE the server sends (never replies
     * to it) and asserts a second, freshly-nonced one arrives on its
     * own, then completes migration by responding to that one --
     * proving the server actually retries rather than sending exactly
     * once and giving up silently.
     */
    @Test
    public void testServerRetransmitsPathChallengeWhenFirstIsIgnored() throws Exception {
        SelectorLoop loop = new SelectorLoop(0);
        loop.start();
        QuicEngine serverEngine = null;
        QuicEngine clientEngine = null;
        DatagramChannel rebindChannel = null;
        try {
            QuicTransportFactory serverFactory = new QuicTransportFactory();
            serverFactory.setApplicationProtocols(ALPN);
            serverFactory.setCertFile(certFile);
            serverFactory.setKeyFile(keyFile);
            serverFactory.start();

            final CountDownLatch serverReceivedRebindStream = new CountDownLatch(1);
            final AtomicReference<byte[]> serverReceivedRebindData = new AtomicReference<byte[]>();

            serverEngine = serverFactory.createServerEngine(
                    InetAddress.getLoopbackAddress(), 0,
                    new StreamAcceptHandler() {
                        @Override
                        public ProtocolHandler acceptStream(Endpoint stream) {
                            return new ProtocolHandler() {
                                @Override
                                public void connected(Endpoint endpoint) {
                                }

                                @Override
                                public void receive(ByteBuffer data) {
                                    byte[] bytes = new byte[data.remaining()];
                                    data.get(bytes);
                                    serverReceivedRebindData.set(bytes);
                                    stream.close();
                                    serverReceivedRebindStream.countDown();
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
                            };
                        }
                    }, loop);

            InetSocketAddress serverAddress = (InetSocketAddress) serverEngine.getLocalAddress();

            QuicTransportFactory clientFactory = new QuicTransportFactory();
            clientFactory.setApplicationProtocols(ALPN);
            clientFactory.setVerifyPeer(false);
            clientFactory.start();

            final CountDownLatch clientConnected = new CountDownLatch(1);

            clientEngine = clientFactory.connect(
                    InetAddress.getLoopbackAddress(), serverAddress.getPort(),
                    new ProtocolHandler() {
                        @Override
                        public void connected(Endpoint endpoint) {
                            clientConnected.countDown();
                        }

                        @Override
                        public void receive(ByteBuffer data) {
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
                    }, loop, SERVER_NAME);

            assertTrue("Client should have connected within 5s", clientConnected.await(5, TimeUnit.SECONDS));

            QuicConnection clientConnection = getPrivateField(clientEngine, "clientConnection", QuicConnection.class);
            waitForConnectionIdle(clientConnection);

            @SuppressWarnings("unchecked")
            Map<EncryptionLevel, PacketProtectionKeys> clientSendKeys =
                    getPrivateField(clientConnection, "sendKeys", Map.class);
            @SuppressWarnings("unchecked")
            Map<EncryptionLevel, PacketProtectionKeys> clientRecvKeys =
                    getPrivateField(clientConnection, "recvKeys", Map.class);
            PacketProtectionKeys clientToServerKeys = clientSendKeys.get(EncryptionLevel.ONE_RTT);
            PacketProtectionKeys serverToClientKeys = clientRecvKeys.get(EncryptionLevel.ONE_RTT);
            byte[] serverConnectionId = getPrivateField(clientConnection, "peerConnectionId", byte[].class);
            byte[] clientConnectionId = getPrivateField(clientConnection, "ourConnectionId", byte[].class);
            long[] clientSendPacketNumber = getPrivateField(clientConnection, "sendPacketNumber", long[].class);

            rebindChannel = DatagramChannel.open();
            rebindChannel.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            rebindChannel.configureBlocking(false);
            InetSocketAddress rebindLocalAddress = (InetSocketAddress) rebindChannel.getLocalAddress();

            silence(clientEngine);
            long pingPacketNumber = clientSendPacketNumber[EncryptionLevel.ONE_RTT.ordinal()]++;
            // Large enough that three times its size allows several
            // challenges and ACKs (RFC 9000 section 8.1).
            byte[] pingPacket = forgePingPacket(clientToServerKeys, serverConnectionId, pingPacketNumber, 200);
            sendReliably(rebindChannel, pingPacket, serverAddress);

            byte[] firstChallengeData = receivePathChallengeData(rebindChannel, serverToClientKeys,
                    clientConnectionId.length, 10000);
            assertTrue("Server should have sent an initial PATH_CHALLENGE to validate the new path",
                    firstChallengeData != null);
            // Deliberately not responding to firstChallengeData -- this
            // is the "ignored/lost" simulation.

            byte[] secondChallengeData = receivePathChallengeData(rebindChannel, serverToClientKeys,
                    clientConnectionId.length, 10000);
            assertTrue("Server should have retransmitted a PATH_CHALLENGE after not "
                    + "receiving a PATH_RESPONSE to the first one", secondChallengeData != null);
            assertFalse("The retransmitted PATH_CHALLENGE should use a fresh nonce, not repeat the first",
                    java.util.Arrays.equals(firstChallengeData, secondChallengeData));

            long responsePacketNumber = clientSendPacketNumber[EncryptionLevel.ONE_RTT.ordinal()]++;
            final byte[] pathResponsePacket = forgePathResponsePacket(clientToServerKeys, serverConnectionId,
                    responsePacketNumber, secondChallengeData);
            // A rebound client sends everything from its new address, so a
            // non-probing packet newer than any from the old one follows:
            // only that moves the connection (RFC 9000 section 9.3).
            final byte[] movedPingPacket = forgePingPacket(clientToServerKeys, serverConnectionId,
                    clientSendPacketNumber[EncryptionLevel.ONE_RTT.ordinal()]++);
            QuicConnection serverConnection = getOnlyServerConnection(serverEngine);
            final DatagramChannel migrationChannel = rebindChannel;
            final InetSocketAddress migrationTarget = serverAddress;
            InetSocketAddress switchedRemote = awaitMigrationTo(serverConnection, rebindLocalAddress,
                    new Runnable() {
                @Override
                public void run() {
                    try {
                        sendReliably(migrationChannel, pathResponsePacket, migrationTarget);
                        sendReliably(migrationChannel, movedPingPacket, migrationTarget);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            });
            assertEquals("The server should have switched to the validated new path "
                    + "after the retransmitted challenge was answered",
                    rebindLocalAddress, switchedRemote);

            long streamPacketNumber = clientSendPacketNumber[EncryptionLevel.ONE_RTT.ordinal()]++;
            byte[] rebindStreamData = "still-works-after-retransmit".getBytes(StandardCharsets.US_ASCII);
            byte[] streamPacket = forgeStreamPacket(clientToServerKeys, serverConnectionId, streamPacketNumber,
                    4, 0, rebindStreamData);
            sendReliably(rebindChannel, streamPacket, serverAddress);

            assertTrue("Server should have delivered stream data sent over the new path within 10s",
                    serverReceivedRebindStream.await(10, TimeUnit.SECONDS));
            assertArrayEquals(rebindStreamData, serverReceivedRebindData.get());
        } finally {
            if (rebindChannel != null) {
                rebindChannel.close();
            }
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

    /**
     * RFC 9000 section 8.2.4: "an endpoint SHOULD abandon path
     * validation based on a timer" -- if no PATH_RESPONSE ever arrives,
     * the server must give up (not migrate, not leak the attempt
     * forever) rather than leaving its entry in {@code
     * pathValidationAttempts} sitting with nothing left driving it.
     * Never responds to any PATH_CHALLENGE at all and asserts that,
     * after the validation deadline passes, the connection is still on
     * its original path and the migration-attempt state has actually
     * been cleared.
     */
    @Test
    public void testServerAbandonsMigrationAfterPathValidationTimeout() throws Exception {
        SelectorLoop loop = new SelectorLoop(0);
        loop.start();
        QuicEngine serverEngine = null;
        QuicEngine clientEngine = null;
        DatagramChannel rebindChannel = null;
        try {
            QuicTransportFactory serverFactory = new QuicTransportFactory();
            serverFactory.setApplicationProtocols(ALPN);
            serverFactory.setCertFile(certFile);
            serverFactory.setKeyFile(keyFile);
            serverFactory.start();

            serverEngine = serverFactory.createServerEngine(
                    InetAddress.getLoopbackAddress(), 0,
                    new StreamAcceptHandler() {
                        @Override
                        public ProtocolHandler acceptStream(Endpoint stream) {
                            return new ProtocolHandler() {
                                @Override
                                public void connected(Endpoint endpoint) {
                                }

                                @Override
                                public void receive(ByteBuffer data) {
                                    stream.close();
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
                            };
                        }
                    }, loop);

            InetSocketAddress serverAddress = (InetSocketAddress) serverEngine.getLocalAddress();

            QuicTransportFactory clientFactory = new QuicTransportFactory();
            clientFactory.setApplicationProtocols(ALPN);
            clientFactory.setVerifyPeer(false);
            clientFactory.start();

            final CountDownLatch clientConnected = new CountDownLatch(1);

            clientEngine = clientFactory.connect(
                    InetAddress.getLoopbackAddress(), serverAddress.getPort(),
                    new ProtocolHandler() {
                        @Override
                        public void connected(Endpoint endpoint) {
                            clientConnected.countDown();
                        }

                        @Override
                        public void receive(ByteBuffer data) {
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
                    }, loop, SERVER_NAME);

            assertTrue("Client should have connected within 5s", clientConnected.await(5, TimeUnit.SECONDS));

            QuicConnection clientConnection = getPrivateField(clientEngine, "clientConnection", QuicConnection.class);
            waitForConnectionIdle(clientConnection);

            @SuppressWarnings("unchecked")
            Map<EncryptionLevel, PacketProtectionKeys> clientSendKeys =
                    getPrivateField(clientConnection, "sendKeys", Map.class);
            @SuppressWarnings("unchecked")
            Map<EncryptionLevel, PacketProtectionKeys> clientRecvKeys =
                    getPrivateField(clientConnection, "recvKeys", Map.class);
            PacketProtectionKeys clientToServerKeys = clientSendKeys.get(EncryptionLevel.ONE_RTT);
            PacketProtectionKeys serverToClientKeys = clientRecvKeys.get(EncryptionLevel.ONE_RTT);
            byte[] serverConnectionId = getPrivateField(clientConnection, "peerConnectionId", byte[].class);
            byte[] clientConnectionId = getPrivateField(clientConnection, "ourConnectionId", byte[].class);
            long[] clientSendPacketNumber = getPrivateField(clientConnection, "sendPacketNumber", long[].class);
            QuicConnection serverConnection = getOnlyServerConnection(serverEngine);
            InetSocketAddress originalRemoteAddress =
                    getPrivateField(serverConnection, "remoteAddress", InetSocketAddress.class);

            rebindChannel = DatagramChannel.open();
            rebindChannel.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            rebindChannel.configureBlocking(false);

            InetSocketAddress candidateAddress = (InetSocketAddress) rebindChannel.getLocalAddress();
            final CountDownLatch abandoned = new CountDownLatch(1);
            QuicConnection.PathValidationAbandonedObserver previousAbandonObserver =
                    QuicConnection.pathValidationAbandonedObserver;
            QuicConnection.pathValidationAbandonedObserver =
                    new QuicConnection.PathValidationAbandonedObserver() {
                @Override
                public void pathValidationAbandoned(QuicConnection conn, InetSocketAddress addr) {
                    if (conn == serverConnection && candidateAddress.equals(addr)) {
                        abandoned.countDown();
                    }
                }
            };
            try {
                long pingPacketNumber = clientSendPacketNumber[EncryptionLevel.ONE_RTT.ordinal()]++;
                byte[] pingPacket = forgePingPacket(clientToServerKeys, serverConnectionId, pingPacketNumber);
                sendReliably(rebindChannel, pingPacket, serverAddress);

                byte[] challengeData = receivePathChallengeData(rebindChannel, serverToClientKeys,
                        clientConnectionId.length, 10000);
                assertTrue("Server should have sent a PATH_CHALLENGE to validate the new path",
                        challengeData != null);
                // Never respond -- simulates a PATH_RESPONSE that's lost
                // forever, or a candidate path that was never actually
                // reachable in both directions.

                assertTrue("Path validation should be abandoned within 15s",
                        abandoned.await(15, TimeUnit.SECONDS));
            } finally {
                QuicConnection.pathValidationAbandonedObserver = previousAbandonObserver;
            }

            InetSocketAddress finalRemote =
                    getPrivateField(serverConnection, "remoteAddress", InetSocketAddress.class);
            assertEquals("The server must not have migrated to the never-validated candidate path",
                    originalRemoteAddress, finalRemote);
            assertFalse("Sanity check: the candidate address really was different from the original",
                    candidateAddress.equals(originalRemoteAddress));
        } finally {
            if (rebindChannel != null) {
                rebindChannel.close();
            }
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

    /**
     * RFC 9000 section 9.3: multiple candidate addresses can legitimately
     * produce valid-looking traffic close together (the RFC's own example
     * is an off-path attacker duplicating packets to several addresses,
     * but a benign NAT re-numbering twice in quick succession looks the
     * same to the server). Forges PINGs from two different rebind
     * addresses back to back, before either's PATH_RESPONSE goes out, and
     * asserts the server validates both independently -- neither's
     * PATH_CHALLENGE is lost to the other -- then proves that completing
     * migration to one clears the other's now-moot attempt, so its
     * stale PATH_RESPONSE (using its own, no-longer-tracked nonce)
     * cannot pull the connection back once it's moved on.
     */
    @Test
    public void testConcurrentCandidatesBothValidateIndependently() throws Exception {
        SelectorLoop loop = new SelectorLoop(0);
        loop.start();
        QuicEngine serverEngine = null;
        QuicEngine clientEngine = null;
        DatagramChannel channelA = null;
        DatagramChannel channelB = null;
        try {
            QuicTransportFactory serverFactory = new QuicTransportFactory();
            serverFactory.setApplicationProtocols(ALPN);
            serverFactory.setCertFile(certFile);
            serverFactory.setKeyFile(keyFile);
            serverFactory.start();

            serverEngine = serverFactory.createServerEngine(
                    InetAddress.getLoopbackAddress(), 0,
                    new StreamAcceptHandler() {
                        @Override
                        public ProtocolHandler acceptStream(Endpoint stream) {
                            return new ProtocolHandler() {
                                @Override
                                public void connected(Endpoint endpoint) {
                                }

                                @Override
                                public void receive(ByteBuffer data) {
                                    stream.close();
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
                            };
                        }
                    }, loop);

            InetSocketAddress serverAddress = (InetSocketAddress) serverEngine.getLocalAddress();

            QuicTransportFactory clientFactory = new QuicTransportFactory();
            clientFactory.setApplicationProtocols(ALPN);
            clientFactory.setVerifyPeer(false);
            clientFactory.start();

            final CountDownLatch clientConnected = new CountDownLatch(1);

            clientEngine = clientFactory.connect(
                    InetAddress.getLoopbackAddress(), serverAddress.getPort(),
                    new ProtocolHandler() {
                        @Override
                        public void connected(Endpoint endpoint) {
                            clientConnected.countDown();
                        }

                        @Override
                        public void receive(ByteBuffer data) {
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
                    }, loop, SERVER_NAME);

            assertTrue("Client should have connected within 5s", clientConnected.await(5, TimeUnit.SECONDS));

            QuicConnection clientConnection = getPrivateField(clientEngine, "clientConnection", QuicConnection.class);
            waitForConnectionIdle(clientConnection);

            @SuppressWarnings("unchecked")
            Map<EncryptionLevel, PacketProtectionKeys> clientSendKeys =
                    getPrivateField(clientConnection, "sendKeys", Map.class);
            @SuppressWarnings("unchecked")
            Map<EncryptionLevel, PacketProtectionKeys> clientRecvKeys =
                    getPrivateField(clientConnection, "recvKeys", Map.class);
            PacketProtectionKeys clientToServerKeys = clientSendKeys.get(EncryptionLevel.ONE_RTT);
            PacketProtectionKeys serverToClientKeys = clientRecvKeys.get(EncryptionLevel.ONE_RTT);
            byte[] serverConnectionId = getPrivateField(clientConnection, "peerConnectionId", byte[].class);
            byte[] clientConnectionId = getPrivateField(clientConnection, "ourConnectionId", byte[].class);
            long[] clientSendPacketNumber = getPrivateField(clientConnection, "sendPacketNumber", long[].class);

            channelA = DatagramChannel.open();
            channelA.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            channelA.configureBlocking(false);
            channelB = DatagramChannel.open();
            channelB.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            channelB.configureBlocking(false);
            InetSocketAddress addressB = (InetSocketAddress) channelB.getLocalAddress();

            // Both PINGs go out before either response comes back, so
            // neither candidate has a chance to complete (and clear
            // pathValidationAttempts) before the other is even detected.
            silence(clientEngine);
            long pingA = clientSendPacketNumber[EncryptionLevel.ONE_RTT.ordinal()]++;
            sendReliably(channelA, forgePingPacket(clientToServerKeys, serverConnectionId, pingA), serverAddress);
            long pingB = clientSendPacketNumber[EncryptionLevel.ONE_RTT.ordinal()]++;
            sendReliably(channelB, forgePingPacket(clientToServerKeys, serverConnectionId, pingB), serverAddress);

            byte[] challengeA = receivePathChallengeData(channelA, serverToClientKeys,
                    clientConnectionId.length, 10000);
            assertTrue("Candidate A should have received its own PATH_CHALLENGE", challengeA != null);
            byte[] challengeB = receivePathChallengeData(channelB, serverToClientKeys,
                    clientConnectionId.length, 10000);
            assertTrue("Candidate B should have received its own PATH_CHALLENGE "
                    + "(must not have been evicted by A's validation)", challengeB != null);

            QuicConnection serverConnection = getOnlyServerConnection(serverEngine);

            // Respond to B first -- the server should migrate to B.
            long responseB = clientSendPacketNumber[EncryptionLevel.ONE_RTT.ordinal()]++;
            final byte[] responseBPacket = forgePathResponsePacket(clientToServerKeys, serverConnectionId,
                    responseB, challengeB);
            final DatagramChannel migrationChannelB = channelB;
            final InetSocketAddress migrationTarget = serverAddress;
            InetSocketAddress switchedToB = awaitMigrationTo(serverConnection, addressB, new Runnable() {
                @Override
                public void run() {
                    try {
                        sendReliably(migrationChannelB, responseBPacket, migrationTarget);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            });
            assertEquals("The server should have migrated to B", addressB, switchedToB);

            // A's response, sent afterward, uses A's own (now-stale)
            // challenge nonce -- its attempt was already cleared when B
            // won, so this must not pull the connection back to A.
            long responseA = clientSendPacketNumber[EncryptionLevel.ONE_RTT.ordinal()]++;
            final byte[] staleResponsePacket = forgePathResponsePacket(clientToServerKeys,
                    serverConnectionId, responseA, challengeA);
            final DatagramChannel staleChannelA = channelA;
            final InetSocketAddress staleTarget = serverAddress;
            awaitPacketProcessed(serverConnection, EncryptionLevel.ONE_RTT, responseA, new Runnable() {
                @Override
                public void run() {
                    try {
                        sendReliably(staleChannelA, staleResponsePacket, staleTarget);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            });
            InetSocketAddress finalRemote =
                    getPrivateField(serverConnection, "remoteAddress", InetSocketAddress.class);
            assertEquals("A's stale response must not re-migrate the connection -- should still be on B",
                    addressB, finalRemote);
        } finally {
            if (channelA != null) {
                channelA.close();
            }
            if (channelB != null) {
                channelB.close();
            }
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

    /**
     * RFC 9000 section 9.3: bounds how many candidate paths can be
     * validated concurrently (QuicConnection.MAX_CONCURRENT_PATH_VALIDATIONS),
     * so an attacker spoofing many distinct source addresses can't make
     * the server spend unbounded PATH_CHALLENGE traffic on unproven
     * addresses. Forges PINGs from one more distinct address than the
     * cap allows and asserts the extra one is simply never validated --
     * no PATH_CHALLENGE sent for it -- while every candidate within the
     * cap is.
     *
     * <p>Issue #356: this test uses real sockets and a real
     * {@code SelectorLoop} thread, and each candidate's RFC 9000 section
     * 8.2.4 abandon deadline ({@code max(3*PTO, 6*kInitialRtt)}, roughly
     * 2s here) is computed against the real wall clock -- so under severe
     * CPU contention, the deadline can elapse before the server's own
     * event loop gets scheduled to even send the first PATH_CHALLENGE,
     * independent of how generous {@link #receivePathChallengeData}'s own
     * timeout is on this test's side. Reproduced directly: running this
     * test while 12 busy-loop processes pinned all cores on a 10-core
     * machine stalled it for minutes; killing that load let three
     * back-to-back runs complete in under 3 seconds each. No code-level
     * race was found in the path-validation dispatch itself. A real fix
     * would mean driving this scenario through the deterministic
     * {@code QuicTestPeer} harness (as most of this file's other tests
     * do) instead of real timers -- a larger undertaking left for a
     * follow-up rather than attempted here.
     */
    @Test
    public void testConcurrentCandidatesCapEnforced() throws Exception {
        SelectorLoop loop = new SelectorLoop(0);
        loop.start();
        QuicEngine serverEngine = null;
        QuicEngine clientEngine = null;
        List<DatagramChannel> channels = new java.util.ArrayList<DatagramChannel>();
        try {
            QuicTransportFactory serverFactory = new QuicTransportFactory();
            serverFactory.setApplicationProtocols(ALPN);
            serverFactory.setCertFile(certFile);
            serverFactory.setKeyFile(keyFile);
            serverFactory.start();

            serverEngine = serverFactory.createServerEngine(
                    InetAddress.getLoopbackAddress(), 0,
                    new StreamAcceptHandler() {
                        @Override
                        public ProtocolHandler acceptStream(Endpoint stream) {
                            return new ProtocolHandler() {
                                @Override
                                public void connected(Endpoint endpoint) {
                                }

                                @Override
                                public void receive(ByteBuffer data) {
                                    stream.close();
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
                            };
                        }
                    }, loop);

            InetSocketAddress serverAddress = (InetSocketAddress) serverEngine.getLocalAddress();

            QuicTransportFactory clientFactory = new QuicTransportFactory();
            clientFactory.setApplicationProtocols(ALPN);
            clientFactory.setVerifyPeer(false);
            clientFactory.start();

            final CountDownLatch clientConnected = new CountDownLatch(1);

            clientEngine = clientFactory.connect(
                    InetAddress.getLoopbackAddress(), serverAddress.getPort(),
                    new ProtocolHandler() {
                        @Override
                        public void connected(Endpoint endpoint) {
                            clientConnected.countDown();
                        }

                        @Override
                        public void receive(ByteBuffer data) {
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
                    }, loop, SERVER_NAME);

            assertTrue("Client should have connected within 5s", clientConnected.await(5, TimeUnit.SECONDS));

            QuicConnection clientConnection = getPrivateField(clientEngine, "clientConnection", QuicConnection.class);
            waitForConnectionIdle(clientConnection);

            @SuppressWarnings("unchecked")
            Map<EncryptionLevel, PacketProtectionKeys> clientSendKeys =
                    getPrivateField(clientConnection, "sendKeys", Map.class);
            @SuppressWarnings("unchecked")
            Map<EncryptionLevel, PacketProtectionKeys> clientRecvKeys =
                    getPrivateField(clientConnection, "recvKeys", Map.class);
            PacketProtectionKeys clientToServerKeys = clientSendKeys.get(EncryptionLevel.ONE_RTT);
            PacketProtectionKeys serverToClientKeys = clientRecvKeys.get(EncryptionLevel.ONE_RTT);
            byte[] serverConnectionId = getPrivateField(clientConnection, "peerConnectionId", byte[].class);
            byte[] clientConnectionId = getPrivateField(clientConnection, "ourConnectionId", byte[].class);
            long[] clientSendPacketNumber = getPrivateField(clientConnection, "sendPacketNumber", long[].class);

            QuicConnection serverConnection = getOnlyServerConnection(serverEngine);
            int cap = getPrivateField(serverConnection, "MAX_CONCURRENT_PATH_VALIDATIONS", Integer.class);

            for (int i = 0; i < cap; i++) {
                DatagramChannel channel = DatagramChannel.open();
                channel.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
                channel.configureBlocking(false);
                channels.add(channel);

                long pingNumber = clientSendPacketNumber[EncryptionLevel.ONE_RTT.ordinal()]++;
                sendReliably(channel, forgePingPacket(clientToServerKeys, serverConnectionId, pingNumber),
                        serverAddress);

                byte[] challenge = receivePathChallengeData(channel, serverToClientKeys,
                        clientConnectionId.length, 10000);
                assertTrue("Candidate " + i + " (within the cap of " + cap + ") should have received a "
                        + "PATH_CHALLENGE", challenge != null);
            }

            @SuppressWarnings("unchecked")
            Map<InetSocketAddress, ?> attemptsAtCap =
                    getPrivateField(serverConnection, "pathValidationAttempts", Map.class);
            assertEquals("Should be validating exactly " + cap + " candidates concurrently",
                    cap, attemptsAtCap.size());

            // One more, distinct candidate address -- beyond the cap.
            DatagramChannel extraChannel = DatagramChannel.open();
            extraChannel.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            extraChannel.configureBlocking(false);
            channels.add(extraChannel);
            InetSocketAddress extraAddress = (InetSocketAddress) extraChannel.getLocalAddress();

            final CountDownLatch extraRejected = new CountDownLatch(1);
            QuicConnection.PathValidationRejectedObserver previousRejectObserver =
                    QuicConnection.pathValidationRejectedObserver;
            QuicConnection.pathValidationRejectedObserver =
                    new QuicConnection.PathValidationRejectedObserver() {
                @Override
                public void pathValidationRejected(QuicConnection conn, InetSocketAddress addr) {
                    if (conn == serverConnection && extraAddress.equals(addr)) {
                        extraRejected.countDown();
                    }
                }
            };
            try {
                long extraPingNumber = clientSendPacketNumber[EncryptionLevel.ONE_RTT.ordinal()]++;
                sendReliably(extraChannel, forgePingPacket(clientToServerKeys, serverConnectionId, extraPingNumber),
                        serverAddress);
                assertTrue("Extra path candidate should be rejected promptly when at the cap",
                        extraRejected.await(5, TimeUnit.SECONDS));
            } finally {
                QuicConnection.pathValidationRejectedObserver = previousRejectObserver;
            }

            @SuppressWarnings("unchecked")
            Map<InetSocketAddress, ?> attemptsAfterExtra =
                    getPrivateField(serverConnection, "pathValidationAttempts", Map.class);
            assertEquals("The cap should still hold -- the extra candidate must not have been added",
                    cap, attemptsAfterExtra.size());
            assertFalse("The extra candidate specifically must not be one of the tracked attempts",
                    attemptsAfterExtra.containsKey(extraAddress));

            // Secondary, corroborating check -- a working cap means
            // this will never arrive, not just arrive late, so a much
            // shorter bound than the other tests' 10s is fine, and
            // safely within the still-outstanding candidates' own
            // abandon deadlines.
            byte[] extraChallenge = receivePathChallengeData(extraChannel, serverToClientKeys,
                    clientConnectionId.length, 1000);
            assertTrue("The (cap+1)th candidate should NOT have been validated -- "
                    + "no PATH_CHALLENGE should have been sent for it", extraChallenge == null);
        } finally {
            for (DatagramChannel channel : channels) {
                channel.close();
            }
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

    /**
     * Regression test for issue #320: drainEligibleStreamChunks used to
     * copy the whole pendingStream map into an ArrayList and re-sort it
     * by priority on every call, an O(streams log streams) cost repeated
     * on essentially every flush regardless of whether the pending set
     * or any priority had actually changed since the last one. Queues
     * many streams' worth of data once, then calls the (now
     * incrementally-ordered) drain path many times, asserting the
     * cumulative cost stays far below what repeatedly re-sorting the
     * full set would take.
     */
    @Test(timeout = 30000)
    public void testStreamPriorityFlushCostDoesNotScaleWithPendingStreamCount() throws Exception {
        SelectorLoop loop = new SelectorLoop(0);
        loop.start();
        QuicEngine serverEngine = null;
        QuicEngine clientEngine = null;
        try {
            QuicTransportFactory serverFactory = new QuicTransportFactory();
            serverFactory.setApplicationProtocols(ALPN);
            serverFactory.setCertFile(certFile);
            serverFactory.setKeyFile(keyFile);
            serverFactory.start();

            serverEngine = serverFactory.createServerEngine(
                    InetAddress.getLoopbackAddress(), 0,
                    new StreamAcceptHandler() {
                        @Override
                        public ProtocolHandler acceptStream(Endpoint stream) {
                            return new ProtocolHandler() {
                                @Override
                                public void connected(Endpoint endpoint) {
                                }

                                @Override
                                public void receive(ByteBuffer data) {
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
                            };
                        }
                    }, loop);

            InetSocketAddress serverAddress = (InetSocketAddress) serverEngine.getLocalAddress();

            QuicTransportFactory clientFactory = new QuicTransportFactory();
            clientFactory.setApplicationProtocols(ALPN);
            clientFactory.setVerifyPeer(false);
            clientFactory.start();

            final CountDownLatch clientConnected = new CountDownLatch(1);
            clientEngine = clientFactory.connect(
                    InetAddress.getLoopbackAddress(), serverAddress.getPort(),
                    new ProtocolHandler() {
                        @Override
                        public void connected(Endpoint endpoint) {
                            clientConnected.countDown();
                        }

                        @Override
                        public void receive(ByteBuffer data) {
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
                    }, loop, SERVER_NAME);

            assertTrue("Client should have connected within 5s", clientConnected.await(5, TimeUnit.SECONDS));

            final QuicConnection clientConnection =
                    getPrivateField(clientEngine, "clientConnection", QuicConnection.class);

            // Every touch of clientConnection below (queueStreamData,
            // setStreamSendPriority, the reflective drain calls) must run
            // on loop's own thread, matching QuicConnection's
            // single-threaded-per-connection contract that every other
            // test in this file already follows for such calls -- calling
            // them directly from this (the JUnit) thread would race the
            // loop thread's own concurrent handling of the connection.
            final CountDownLatch done = new CountDownLatch(1);
            final AtomicReference<Long> elapsedMsRef = new AtomicReference<Long>();
            final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
            loop.invokeLater(new Runnable() {
                @Override
                public void run() {
                    try {
                        int streamCount = 20000;
                        byte[] payload = new byte[16];
                        // queueStreamData's own requestFlush() would
                        // otherwise synchronously drain-and-send each
                        // stream's chunk as it's queued (up to flow
                        // control), leaving far fewer than streamCount
                        // entries pending by the time the benchmark below
                        // runs -- suppressFlush (the same field receive()
                        // uses to batch side effects) holds everything
                        // queued until it's explicitly cleared.
                        setPrivateField(clientConnection, "suppressFlush", Boolean.TRUE);
                        for (int i = 0; i < streamCount; i++) {
                            // Client-initiated bidirectional stream IDs
                            // (RFC 9000 section 2.1: low two bits 0b00):
                            // 0, 4, 8, ...
                            long streamId = i * 4L;
                            clientConnection.queueStreamData(streamId, ByteBuffer.wrap(payload), false);
                            clientConnection.setStreamSendPriority(streamId, i % 8);
                        }
                        setPrivateField(clientConnection, "suppressFlush", Boolean.FALSE);

                        Method drainEligibleStreamChunks =
                                QuicConnection.class.getDeclaredMethod("drainEligibleStreamChunks", int.class);
                        drainEligibleStreamChunks.setAccessible(true);

                        long start = System.nanoTime();
                        int iterations = 200;
                        for (int i = 0; i < iterations; i++) {
                            drainEligibleStreamChunks.invoke(clientConnection, Integer.MAX_VALUE);
                        }
                        elapsedMsRef.set((System.nanoTime() - start) / 1000000);
                    } catch (Throwable t) {
                        failure.set(t);
                    } finally {
                        done.countDown();
                    }
                }
            });

            assertTrue("Priority-ordered drain benchmark should have finished within 30s",
                    done.await(30, TimeUnit.SECONDS));
            if (failure.get() != null) {
                throw new AssertionError("Benchmark failed", failure.get());
            }
            long elapsedMs = elapsedMsRef.get();
            int streamCount = 20000;
            int iterations = 200;
            assertTrue(iterations + " drainEligibleStreamChunks() calls against " + streamCount
                    + " pending streams took " + elapsedMs
                    + "ms -- expected an incrementally priority-ordered structure to keep this "
                    + "far below the cost of re-sorting the full pending set on every call",
                    elapsedMs < 800);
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

    /**
     * Sends a datagram on a non-blocking channel, retrying if the OS
     * declines it without error (a non-blocking {@link DatagramChannel#send}
     * returns 0 rather than blocking or throwing when its send buffer is
     * momentarily full -- rare on loopback, but real under the kind of
     * sustained concurrent load a full test-suite run produces) --
     * otherwise a silently dropped packet leaves the rest of the test
     * waiting out its full timeout for a reply that was never actually
     * requested.
     */
    private static void sendReliably(DatagramChannel channel, byte[] packet, java.net.SocketAddress target)
            throws IOException, InterruptedException {
        ByteBuffer buf = ByteBuffer.wrap(packet);
        for (int attempt = 0; attempt < 20; attempt++) {
            if (channel.send(buf, target) > 0) {
                return;
            }
            Thread.yield();
        }
        fail("Failed to send a " + packet.length + "-byte datagram to " + target + " after repeated retries");
    }

    private static byte[] forgeDatagramPacket(PacketProtectionKeys keys, byte[] destinationConnectionId,
            long packetNumber, byte[] payload) throws Exception {
        int pnLength = PacketNumberCodec.encodedLength(packetNumber, -1);
        byte[] header = ShortHeaderCodec.build(destinationConnectionId, false, packetNumber, pnLength);

        int frameBytes = QuicFrameWriter.datagramLength(payload.length);
        int paddingBytes = hpSamplePadding(pnLength, frameBytes);
        ByteBuffer plaintextBuf = ByteBuffer.allocate(frameBytes + paddingBytes);
        QuicFrameWriter.writeDatagram(plaintextBuf, payload);
        if (paddingBytes > 0) {
            QuicFrameWriter.writePadding(plaintextBuf, paddingBytes);
        }
        plaintextBuf.flip();
        byte[] plaintext = new byte[plaintextBuf.remaining()];
        plaintextBuf.get(plaintext);

        return sealShortHeaderPacket(keys, header, plaintext, packetNumber, destinationConnectionId.length, pnLength);
    }

    /**
     * Takes away the real client's socket before packets are forged from
     * another address: a rebound client has no old socket to go on
     * answering from, which would rightly bring the server back to it.
     */
    private static void silence(QuicEngine client) throws Exception {
        getPrivateField(client, "channel", DatagramChannel.class).close();
    }

    private static byte[] forgePingPacket(PacketProtectionKeys keys, byte[] destinationConnectionId, long packetNumber)
            throws Exception {
        return forgePingPacket(keys, destinationConnectionId, packetNumber, 0);
    }

    private static byte[] forgePingPacket(PacketProtectionKeys keys, byte[] destinationConnectionId, long packetNumber, int padding)
            throws Exception {
        int pnLength = PacketNumberCodec.encodedLength(packetNumber, -1);
        byte[] header = ShortHeaderCodec.build(destinationConnectionId, false, packetNumber, pnLength);

        int frameBytes = QuicFrameWriter.pingLength();
        int paddingBytes = Math.max(padding, hpSamplePadding(pnLength, frameBytes));
        ByteBuffer payload = ByteBuffer.allocate(frameBytes + paddingBytes);
        QuicFrameWriter.writePing(payload);
        if (paddingBytes > 0) {
            QuicFrameWriter.writePadding(payload, paddingBytes);
        }
        payload.flip();
        byte[] plaintext = new byte[payload.remaining()];
        payload.get(plaintext);

        return sealShortHeaderPacket(keys, header, plaintext, packetNumber, destinationConnectionId.length, pnLength);
    }

    private static byte[] forgePathResponsePacket(PacketProtectionKeys keys, byte[] destinationConnectionId,
            long packetNumber, byte[] data) throws Exception {
        int pnLength = PacketNumberCodec.encodedLength(packetNumber, -1);
        byte[] header = ShortHeaderCodec.build(destinationConnectionId, false, packetNumber, pnLength);

        int frameBytes = QuicFrameWriter.pathResponseLength();
        int paddingBytes = hpSamplePadding(pnLength, frameBytes);
        ByteBuffer payload = ByteBuffer.allocate(frameBytes + paddingBytes);
        QuicFrameWriter.writePathResponse(payload, data);
        if (paddingBytes > 0) {
            QuicFrameWriter.writePadding(payload, paddingBytes);
        }
        payload.flip();
        byte[] plaintext = new byte[payload.remaining()];
        payload.get(plaintext);

        return sealShortHeaderPacket(keys, header, plaintext, packetNumber, destinationConnectionId.length, pnLength);
    }

    // RFC 9001 section 5.4.2: the header-protection sample is taken 4
    // bytes after the packet number field and is SAMPLE_LENGTH bytes
    // long -- a small single-frame packet (PING, PATH_RESPONSE) doesn't
    // naturally carry enough ciphertext for that sample to exist without
    // padding, unlike a real STREAM frame's payload.
    private static int hpSamplePadding(int pnLength, int frameBytes) {
        return Math.max(0, 4 + QuicAeadAlgorithm.SAMPLE_LENGTH - pnLength - QuicAeadAlgorithm.TAG_LENGTH - frameBytes);
    }

    private static byte[] sealShortHeaderPacket(PacketProtectionKeys keys, byte[] header, byte[] plaintext,
            long packetNumber, int dcidLength, int pnLength) throws Exception {
        byte[] ciphertext = PacketProtection.seal(keys, packetNumber, header, plaintext);
        byte[] packet = new byte[header.length + ciphertext.length];
        System.arraycopy(header, 0, packet, 0, header.length);
        System.arraycopy(ciphertext, 0, packet, header.length, ciphertext.length);

        int pnOffset = ShortHeaderCodec.packetNumberOffset(dcidLength);
        byte[] sample = new byte[QuicAeadAlgorithm.SAMPLE_LENGTH];
        System.arraycopy(packet, pnOffset + 4, sample, 0, sample.length);
        byte[] mask = PacketProtection.headerProtectionMask(keys, sample);
        PacketProtection.xorFirstByte(packet, mask, false);
        PacketProtection.xorPacketNumberBytes(packet, pnOffset, pnLength, mask);

        return packet;
    }

    /**
     * Receives one datagram on {@code channel}, decrypts it as a
     * short-header 1-RTT packet with {@code recvKeys} (the same sequence
     * {@link QuicConnection#processPacket} follows, done by hand here
     * since this is the test's own receiving socket, not a production
     * connection), and returns the data of its PATH_CHALLENGE frame -- or
     * {@code null} if no datagram arrived within {@code timeoutMs} or it
     * carried no such frame.
     */
    private static byte[] receivePathChallengeData(DatagramChannel channel, PacketProtectionKeys recvKeys,
            int dcidLength, long timeoutMs) throws Exception {
        Selector selector = Selector.open();
        try {
            channel.register(selector, SelectionKey.OP_READ);
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            final AtomicReference<byte[]> result = new AtomicReference<byte[]>();
            while (result.get() == null) {
                long left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (left <= 0 || selector.select(left) == 0) {
                    return null;
                }
                selector.selectedKeys().clear();
                ByteBuffer buf = ByteBuffer.allocate(2048);
                if (channel.receive(buf) == null) {
                    return null;
                }
                buf.flip();
                byte[] packet = new byte[buf.remaining()];
                buf.get(packet);

                int pnOffset = ShortHeaderCodec.packetNumberOffset(dcidLength);
                byte[] sample = new byte[QuicAeadAlgorithm.SAMPLE_LENGTH];
                System.arraycopy(packet, pnOffset + 4, sample, 0, sample.length);
                byte[] mask = PacketProtection.headerProtectionMask(recvKeys, sample);
                PacketProtection.xorFirstByte(packet, mask, false);
                int pnLength = (packet[0] & 0x03) + 1;
                PacketProtection.xorPacketNumberBytes(packet, pnOffset, pnLength, mask);

                long truncatedPn = 0;
                for (int i = 0; i < pnLength; i++) {
                    truncatedPn = (truncatedPn << 8) | (packet[pnOffset + i] & 0xff);
                }
                long fullPacketNumber = PacketNumberCodec.decode(-1, truncatedPn, pnLength);

                int headerLength = pnOffset + pnLength;
                byte[] aad = java.util.Arrays.copyOfRange(packet, 0, headerLength);
                byte[] ciphertext = java.util.Arrays.copyOfRange(packet, headerLength, packet.length);
                byte[] plaintext = PacketProtection.open(recvKeys, fullPacketNumber, aad, ciphertext);

                new QuicFrameParser(new NoOpFrameHandler() {
                    @Override
                    public void pathChallengeFrameReceived(ByteBuffer data) {
                        byte[] bytes = new byte[data.remaining()];
                        data.get(bytes);
                        result.set(bytes);
                    }
                }).receive(ByteBuffer.wrap(plaintext));
            }
            return result.get();
        } finally {
            selector.close();
        }
    }

    /** A {@link QuicFrameHandler} whose every callback is a no-op, for tests that only care about one frame type. */
    private static class NoOpFrameHandler implements QuicFrameHandler {

        @Override
        public void paddingFrameReceived(int length) {
        }

        @Override
        public void pingFrameReceived() {
        }

        @Override
        public void ackFrameReceived(long largestAcknowledged, long ackDelay, long[][] ranges) {
        }

        @Override
        public void resetStreamFrameReceived(long streamId, long applicationErrorCode, long finalSize) {
        }

        @Override
        public void stopSendingFrameReceived(long streamId, long applicationErrorCode) {
        }

        @Override
        public void cryptoFrameReceived(long offset, ByteBuffer data) {
        }

        @Override
        public void newTokenFrameReceived(ByteBuffer token) {
        }

        @Override
        public void streamFrameReceived(long streamId, long offset, boolean fin, ByteBuffer data) {
        }

        @Override
        public void maxDataFrameReceived(long maximumData) {
        }

        @Override
        public void maxStreamDataFrameReceived(long streamId, long maximumStreamData) {
        }

        @Override
        public void maxStreamsFrameReceived(boolean bidirectional, long maximumStreams) {
        }

        @Override
        public void dataBlockedFrameReceived(long maximumData) {
        }

        @Override
        public void streamDataBlockedFrameReceived(long streamId, long maximumStreamData) {
        }

        @Override
        public void streamsBlockedFrameReceived(boolean bidirectional, long maximumStreams) {
        }

        @Override
        public void newConnectionIdFrameReceived(long sequenceNumber, long retirePriorTo,
                ByteBuffer connectionId, ByteBuffer statelessResetToken) {
        }

        @Override
        public void retireConnectionIdFrameReceived(long sequenceNumber) {
        }

        @Override
        public void pathChallengeFrameReceived(ByteBuffer data) {
        }

        @Override
        public void pathResponseFrameReceived(ByteBuffer data) {
        }

        @Override
        public void connectionCloseFrameReceived(boolean applicationError, long errorCode,
                long frameType, String reason) {
        }

        @Override
        public void handshakeDoneFrameReceived() {
        }

        @Override
        public void datagramFrameReceived(ByteBuffer data, int encodedLength) {
        }

        @Override public void ackFrequencyFrameReceived(long sequenceNumber, long ackElicitingThreshold, long requestedMaxAckDelay, long reorderingThreshold) { }
        @Override public void immediateAckFrameReceived() { }
        @Override
        public void frameError(String message) {
        }
    }
}
