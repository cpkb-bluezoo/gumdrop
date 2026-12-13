/*
 * DoQClientTransport.java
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

package org.bluezoo.gumdrop.dns.client;

import java.io.ByteArrayOutputStream;
import org.bluezoo.gumdrop.client.ClientDefaults;
import org.bluezoo.gumdrop.client.ClientConnect;
import org.bluezoo.gumdrop.tls.TlsConfig;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.ProtocolHandler;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.TimerHandle;
import org.bluezoo.gumdrop.dns.DnsMessage;
import org.bluezoo.gumdrop.dns.DnsTcpFraming;
import org.bluezoo.gumdrop.quic.QuicConnection;
import org.bluezoo.gumdrop.quic.QuicEngine;
import org.bluezoo.gumdrop.quic.QuicStreamEndpoint;
import org.bluezoo.gumdrop.quic.QuicTransportFactory;

/**
 * DNS-over-QUIC (DoQ) transport for DNS client queries.
 * RFC 9250 section 4.1: ALPN token is "doq".
 * RFC 9250 section 4.1.1: default port is 853.
 * RFC 9250 section 4.2: each query uses a separate bidirectional stream.
 * The client MUST indicate STREAM FIN after the query. All messages MUST
 * use 2-octet length framing (RFC 1035 section 4.2.2).
 * RFC 9250 section 4.2.1: Message ID MUST be set to 0 on DoQ.
 *
 * <p>RFC 9250 section 5.4: implementations MUST protect against traffic
 * analysis by padding messages. EDNS(0) padding (RFC 7830) is added,
 * aligning to 128-byte boundaries as recommended by RFC 8467.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see DnsClientTransport
 * @see <a href="https://www.rfc-editor.org/rfc/rfc9250">RFC 9250</a>
 */
public class DoQClientTransport implements DnsClientTransport {

    // RFC 9250 section 4.1.1
    private static final int DEFAULT_DOQ_PORT = 853;
    // RFC 9250 section 5.4: pad to 128-byte blocks
    private static final int PADDING_BLOCK_SIZE = 128;

    private QuicTransportFactory factory;
    private QuicEngine engine;
    private volatile boolean connected;
    private SelectorLoop loop;
    private DnsClientTransportHandler handler;
    private String pinnedCertFingerprint;
    private TlsConfig tls;
    private Path caFile;

    // Set from whichever of ConnectionAcceptedHandler/EarlyDataHandler
    // fires first (see open()) -- used to check isEstablished() so send()
    // can gate non-eligible-opcode queries behind full establishment (RFC
    // 9250 section 4.5) via QuicTransportFactory's shared SessionTicketCache/
    // 0-RTT machinery, the same as Http3ClientHandler does for HTTP methods.
    private QuicConnection quicConnection;
    // Queries deferred because their opcode isn't 0-RTT-eligible and the
    // connection isn't yet established -- drained once it is (see
    // connectionAccepted below). Only ever touched from the QuicConnection's
    // own SelectorLoop thread (both send() and connectionAccepted always run
    // there), so no synchronization needed.
    private final List<Runnable> deferredSends = new ArrayList<Runnable>();

    /** Test-only: invoked on the loop thread when the connection becomes usable. */
    public static volatile Runnable connectedObserver;

    private void markConnected(QuicConnection conn, boolean drainDeferred) {
        quicConnection = conn;
        boolean first;
        synchronized (deferredSends) {
            first = !connected;
            connected = true;
        }
        Runnable observer = connectedObserver;
        if (observer != null) {
            observer.run();
        }
        if (first && handler != null) {
            handler.onConnected();
        }
        if (drainDeferred) {
            runDeferredSends();
        }
    }

    /**
     * Pins the expected server certificate fingerprint instead of
     * relying on the platform CA trust store, e.g. to trust a private
     * or self-signed CA. Must be called before {@link #open}.
     *
     * @param fingerprint colon-separated hex with optional
     *                    "SHA-256:" prefix
     * @see org.bluezoo.gumdrop.TransportFactory#setPinnedCertFingerprint
     */
    public DoQClientTransport pinnedCertFingerprint(String fingerprint) {
        this.pinnedCertFingerprint = fingerprint;
        return this;
    }

    /**
     * Sets a CA certificate file to trust instead of the platform
     * default trust store. Must be called before {@link #open}.
     *
     * @param caFile the CA certificate file path
     * @see org.bluezoo.gumdrop.quic.QuicTransportFactory#setCaFile(Path)
     */
    public DoQClientTransport caFile(Path caFile) {
        this.caFile = caFile;
        return this;
    }

    /**
     * Sets the TLS settings for the QUIC connection (trust material, client
     * identity). Must be called before {@link #open}.
     *
     * @param tls the TLS configuration, or null for the JVM defaults
     */
    public DoQClientTransport tls(TlsConfig tls) {
        this.tls = tls;
        return this;
    }

    @Override
    public void open(InetAddress server, int port, SelectorLoop loop,
                     DnsClientTransportHandler handler) throws IOException {
        this.loop = loop;
        this.handler = handler;
        if (port <= 0) {
            port = DEFAULT_DOQ_PORT;
        }
        factory = new QuicTransportFactory();
        // RFC 9250 section 4.1: ALPN token "doq"
        factory.setApplicationProtocols("doq");
        // RFC 9250 section 4.5: enable early data for 0-RTT
        factory.setEarlyDataEnabled(true);
        if (tls != null) {
            TlsConfig effective = ClientDefaults.effectiveTls(tls);
            ClientConnect.applyToQuicFactory(effective, factory);
            if (!effective.isVerifyPeer()) {
                factory.setVerifyHostname(false);
            }
        }
        if (pinnedCertFingerprint != null) {
            factory.setPinnedCertFingerprint(pinnedCertFingerprint);
            // the pin identifies the server (RFC 8310 section 8.1)
            factory.setVerifyHostname(false);
        }
        if (caFile != null) {
            factory.setCaFile(caFile);
        }
        factory.start();
        engine = factory.connect(server, port,
                new QuicEngine.ConnectionAcceptedHandler() {
                    @Override
                    public void connectionAccepted(
                            QuicConnection conn) {
                        // Idempotent: may already have been set from
                        // earlyDataReady below -- either way, this is
                        // the signal that the connection is now (also)
                        // fully established, so anything deferred behind
                        // that can go out now.
                        markConnected(conn, true);
                    }

                    @Override
                    public void connectionFailed(Exception cause) {
                        synchronized (deferredSends) {
                            deferredSends.clear();
                        }
                        DoQClientTransport.this.handler.onError(cause);
                    }
                },
                new QuicEngine.EarlyDataHandler() {
                    @Override
                    public void earlyDataReady(QuicConnection conn) {
                        // RFC 9250 section 4.5: 0-RTT send keys are ready,
                        // well before the handshake completes -- let the
                        // caller start issuing QUERY/NOTIFY queries now;
                        // send() defers anything else until establishment.
                        markConnected(conn, false);
                    }
                },
                // The server's name if its address came with one, else the
                // address: the certificate has to carry it (RFC 9250
                // section 5.1)
                loop, server.isLoopbackAddress() ? server.getHostAddress()
                        : new InetSocketAddress(server, 0).getHostString());
    }

    private void runDeferredSends() {
        List<Runnable> pending;
        synchronized (deferredSends) {
            pending = new ArrayList<Runnable>(deferredSends);
            deferredSends.clear();
        }
        for (Runnable task : pending) {
            task.run();
        }
    }

    // RFC 9250 section 4.2: client selects a new bidirectional stream for
    // each query, sends the message, and indicates STREAM FIN.
    // RFC 9250 section 4.2: 2-octet length prefix required.
    // RFC 9250 section 4.2.1: Message ID MUST be set to 0.
    @Override
    public void send(ByteBuffer data) {
        synchronized (deferredSends) {
            if (!connected) {
                if (engine == null) {
                    handler.onError(new IOException("DoQ transport is not open"));
                    return;
                }
                // open() has returned but the handshake has not finished:
                // a resolver's first query arrives here
                defer(data);
                return;
            }
        }
        if (quicConnection != null && !quicConnection.isEstablished() && !isEarlyDataEligible(data)) {
            // RFC 9250 section 4.5: only QUERY/NOTIFY may ride 0-RTT --
            // snapshot now (the caller may reuse/refill data once this
            // call returns) and defer until the connection is fully
            // established, mirroring Http3ClientHandler's method-safety
            // gating for HTTP/3 requests.
            defer(data);
            return;
        }
        sendNow(data);
    }

    /** Keeps a copy of a query to send once the connection is established. */
    private void defer(ByteBuffer data) {
        final byte[] snapshot = new byte[data.remaining()];
        data.get(snapshot);
        synchronized (deferredSends) {
            deferredSends.add(new Runnable() {
                @Override
                public void run() {
                    sendNow(ByteBuffer.wrap(snapshot));
                }
            });
        }
    }

    // RFC 1035 section 4.1.1: the header's second byte is laid out as
    // QR(1) OPCODE(4) AA(1) TC(1) RD(1) -- checked directly against the
    // raw wire bytes since this runs before any DnsMessage parse.
    private static boolean isEarlyDataEligible(ByteBuffer data) {
        if (data.remaining() < 3) {
            return false;
        }
        int opcode = (data.get(data.position() + 2) >> 3) & 0x0F;
        return opcode == DnsMessage.OPCODE_QUERY || opcode == DnsMessage.OPCODE_NOTIFY;
    }

    private void sendNow(ByteBuffer data) {
        // RFC 9250 section 4.2.1: rewrite Message ID to 0 on the wire.
        // DnsResolver's pendingQueries map (RFC 1035 section 7.3
        // correlation) is keyed by the real, non-zero ID it allocated,
        // so that original ID is captured here and restored onto the
        // response in DoQStreamHandler.disconnected() below -- otherwise
        // every response would parse to ID 0 and never match any pending
        // query, regardless of which query it actually answers.
        int originalId = 0;
        if (data.remaining() >= 2) {
            int pos = data.position();
            originalId = ((data.get(pos) & 0xFF) << 8) | (data.get(pos + 1) & 0xFF);
            data.put(pos, (byte) 0);
            data.put(pos + 1, (byte) 0);
        }
        // RFC 9250 section 5.4: add EDNS(0) padding
        ByteBuffer padded = DnsMessage.padToBlockSize(data, PADDING_BLOCK_SIZE);
        int len = padded.remaining();
        ByteBuffer framed = ByteBuffer.allocate(2 + len);
        framed.putShort((short) len);
        framed.put(padded);
        framed.flip();
        engine.openStream(new DoQStreamHandler(handler, originalId, framed));
    }

    @Override
    public boolean isClosed() {
        QuicConnection conn = quicConnection;
        return conn != null && conn.isClosed();
    }

    @Override
    public TimerHandle scheduleTimer(long delayMs, Runnable callback) {
        return engine.scheduleTimer(delayMs, callback);
    }

    /**
     * Closes the QUIC engine. The engine belongs to its selector loop, so
     * the close (CONNECTION_CLOSE included) is handed to that loop and runs
     * on its thread; this method does not wait for it. An engine its loop
     * has already closed is left alone.
     */
    @Override
    public void close() {
        final QuicEngine toClose = engine;
        if (toClose == null || toClose.isClosing()) {
            return;
        }
        SelectorLoop loop = toClose.getSelectorLoop();
        if (loop == null) {
            toClose.close();
            return;
        }
        loop.invokeLater(new Runnable() {
            @Override
            public void run() {
                toClose.close();
            }
        });
    }

    /**
     * Handles a single DoQ response stream. Accumulates data until the
     * peer sends FIN ({@code disconnected}), then delivers the complete
     * response to the transport handler.
     */
    private static class DoQStreamHandler implements ProtocolHandler {

        /** Upper bound on total stream bytes (multi-message AXFR/IXFR). */
        private static final int MAX_STREAM_BYTES = 64 * 1024 * 1024;

        private final DnsClientTransportHandler handler;
        private final int originalId;
        private final ByteBuffer pendingQuery;
        private final ByteArrayOutputStream accumulator =
                new ByteArrayOutputStream(512);

        DoQStreamHandler(DnsClientTransportHandler handler, int originalId, ByteBuffer pendingQuery) {
            this.handler = handler;
            this.originalId = originalId;
            this.pendingQuery = pendingQuery;
        }

        @Override
        public void connected(Endpoint ep) {
            if (ep instanceof QuicStreamEndpoint) {
                ((QuicStreamEndpoint) ep).sendAndClose(pendingQuery);
            } else {
                ep.send(pendingQuery);
                ep.close();
            }
        }

        @Override
        public void securityEstablished(SecurityInfo info) {
        }

        @Override
        public void receive(ByteBuffer data) {
            int len = data.remaining();
            if (accumulator.size() + len > MAX_STREAM_BYTES) {
                handler.onError(new IOException(
                        "DoQ response stream too large"));
                return;
            }
            byte[] buf = new byte[len];
            data.get(buf);
            accumulator.write(buf, 0, buf.length);
        }

        @Override
        public void readFinished() {
            deliverAccumulatedResponse();
        }

        @Override
        public void disconnected() {
            deliverAccumulatedResponse();
        }

        private void deliverAccumulatedResponse() {
            if (accumulator.size() < 2) {
                return;
            }
            byte[] raw = accumulator.toByteArray();
            final List<byte[]> frames;
            try {
                frames = DnsTcpFraming.readAllFramedMessages(raw);
            } catch (IOException e) {
                handler.onError(e);
                return;
            }
            if (frames.isEmpty()) {
                return;
            }
            List<ByteBuffer> buffers = new ArrayList<ByteBuffer>(frames.size());
            for (int i = 0; i < frames.size(); i++) {
                byte[] msg = frames.get(i);
                if (msg.length >= 2) {
                    msg[0] = (byte) (originalId >> 8);
                    msg[1] = (byte) originalId;
                }
                buffers.add(ByteBuffer.wrap(msg));
            }
            if (buffers.size() == 1) {
                handler.onReceive(buffers.get(0));
            } else {
                handler.onReceiveSequence(buffers);
            }
        }

        @Override
        public void error(Exception cause) {
            handler.onError(cause);
        }
    }

}
