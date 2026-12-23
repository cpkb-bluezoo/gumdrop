/*
 * QuicEngine.java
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
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.SocketOption;
import java.net.StandardSocketOptions;
import java.net.StandardProtocolFamily;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectionKey;

import org.bluezoo.gumdrop.Listener;
import org.bluezoo.gumdrop.crypto.CryptoServices;
import java.util.ArrayList;
import java.util.List;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.ResourceBundle;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

import javax.net.ssl.X509TrustManager;

import org.bluezoo.gumdrop.ChannelHandler;
import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.MultiplexedEndpoint;
import org.bluezoo.gumdrop.NullSecurityInfo;
import org.bluezoo.gumdrop.ProtocolHandler;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.StreamAcceptHandler;
import org.bluezoo.gumdrop.TimerHandle;
import org.bluezoo.gumdrop.telemetry.TelemetryConfig;
import org.bluezoo.gumdrop.telemetry.Trace;
import org.bluezoo.gumdrop.ratelimit.RateLimiter;
import org.bluezoo.gumdrop.quic.cid.ConnectionIdEntry;
import org.bluezoo.gumdrop.quic.cid.ConnectionIdKey;
import org.bluezoo.gumdrop.quic.cid.QuicLbConfig;
import org.bluezoo.gumdrop.quic.cid.StatelessResetToken;
import org.bluezoo.gumdrop.quic.packet.LongHeaderCodec;
import org.bluezoo.gumdrop.quic.packet.LongHeaderInvariants;
import org.bluezoo.gumdrop.quic.packet.LongHeaderPrefix;
import org.bluezoo.gumdrop.quic.packet.NewToken;
import org.bluezoo.gumdrop.quic.packet.PacketProtectionException;
import org.bluezoo.gumdrop.quic.packet.QuicVersion;
import org.bluezoo.gumdrop.quic.packet.RetryIntegrityTag;
import org.bluezoo.gumdrop.quic.packet.RetryToken;
import org.bluezoo.gumdrop.quic.packet.StatelessResetPacket;
import org.bluezoo.gumdrop.quic.packet.TransportParameters;
import org.bluezoo.gumdrop.quic.packet.VersionNegotiationPacket;
import org.bluezoo.gumdrop.quic.tls.QuicTlsClientEngine;
import org.bluezoo.gumdrop.quic.tls.QuicTlsServerEngine;
import org.bluezoo.gumdrop.tls.ServerCredentials;
import org.bluezoo.gumdrop.tls.ServerCredentialsResolver;
import org.bluezoo.gumdrop.telemetry.EventLogger;

/**
 * One UDP socket multiplexing many {@link QuicConnection}s.
 *
 * <p>Demultiplexes received datagrams by destination connection ID
 * (parsed via {@link LongHeaderCodec}/fixed-length short-header
 * assumption -- see {@link #CONNECTION_ID_LENGTH}), and accepts new
 * server-side connections by constructing a {@link QuicTlsServerEngine}
 * + {@link QuicConnection} pair for each.
 *
 * <p>Sending is synchronous ({@link #requestFlush} calls
 * {@link QuicConnection#flush} directly rather than deferring to
 * {@code OP_WRITE}) except while {@link #onReadable} is reading a batch of
 * datagrams: each connection with something to send then does so once, at
 * the end of the batch, so that one datagram can carry the replies to
 * many. A
 * datagram send that the OS declines because its own send buffer is
 * momentarily full is treated exactly like ordinary network loss: this
 * engine does not retry it, relying on {@link org.bluezoo.gumdrop.quic.recovery.LossDetector}'s
 * retransmission to recover it, the same as any other dropped packet.
 *
 * <p>QUIC versions 1 and 2 (RFC 9369) are supported, subject to
 * {@link QuicTransportFactory#setVersions}. A server answers a datagram
 * of any other version with a Version Negotiation packet advertising
 * the configured versions (RFC 9000 section 6.1), provided the datagram is at least
 * {@link #MIN_INITIAL_DATAGRAM_SIZE} bytes -- smaller ones are dropped
 * silently (section 5.2) -- and never answers a Version Negotiation
 * packet itself. At most {@link #VERSION_NEGOTIATION_MAX_PER_SECOND}
 * are sent per second; further triggers within that second are dropped.
 * The reply is always smaller than the datagram that triggers it, so it
 * cannot amplify.
 *
     * <p>When {@link QuicTransportFactory#isRequireRetry} is set (the
     * default on {@code Http3Listener} and {@code DoQListener}), a new
     * client Initial with no valid Retry Token is answered with a stateless
     * Retry packet (RFC 9000 section 8.1.2) instead of being accepted --
 * see {@link #sendRetry} and {@link RetryToken}.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public final class QuicEngine implements ChannelHandler, MultiplexedEndpoint {

    private static final Logger LOGGER = Logger.getLogger(QuicEngine.class.getName());

    private EventLogger events() {
        return getTelemetryConfig().getLogger(QuicEngine.class, L10N);
    }
    private static final ResourceBundle L10N =
            ResourceBundle.getBundle("org.bluezoo.gumdrop.quic.L10N");

    /** RFC 9000 section 5.1: the fixed length this implementation uses for every connection ID it generates. */
    static final int CONNECTION_ID_LENGTH = 20;

    /** RFC 9000 section 14.1: the minimum size of a datagram that can initiate a connection. */
    static final int MIN_INITIAL_DATAGRAM_SIZE = 1200;

    /** Cap on Version Negotiation responses per second (RFC 9000 section 6.1 permits rate limiting). */
    static final int VERSION_NEGOTIATION_MAX_PER_SECOND = 100;

    private long versionNegotiationWindowStartNanos;
    private int versionNegotiationSentInWindow;

    /** How long a Retry Token remains valid, bounding replay of a captured token. */
    private static final long RETRY_TOKEN_MAX_AGE_MILLIS = 30_000;

    /** The least time between two counts of the connections that have not proved their address. */
    private static final long RETRY_SCAN_INTERVAL_MILLIS = 1000L;

    /** Fallback TTL for stateless reset eligibility when max_idle_timeout is zero. */
    private static final long RESET_ELIGIBLE_FALLBACK_MS = 30_000;

    /**
     * Test-only: invoked on the loop thread when a connection is registered
     * under a new connection ID.
     */
    static volatile ConnectionRegisteredObserver connectionRegisteredObserver;

    /** @see #connectionRegisteredObserver */
    interface ConnectionRegisteredObserver {
        void connectionRegistered(QuicEngine engine, QuicConnection connection);
    }

    /** Per-source-address cap on outbound stateless resets (RFC 9000 section 10.3.3). */
    private static final int RESET_RATE_LIMIT_MAX = 10;
    private static final long RESET_RATE_LIMIT_WINDOW_MS = 1_000;

    private final QuicTransportFactory factory;

    // Test seam: a server is free to choose a connection ID of its own
    // for the Initial that follows a Retry rather than reusing the
    // Retry's, and some do; a client must adopt whichever it sends (RFC
    // 9000 section 7.2). Off by default, which keeps the behaviour the
    // comment in acceptConnection describes.
    boolean freshConnectionIdAfterRetry;
    private final boolean serverMode;
    private final byte[] connectionIdStaticKey;
    private final CryptoServices crypto;

    // Non-null only for a channel-backed engine (see init(DatagramChannel))
    // -- used solely by onReadable()'s pull-based receive, which only
    // ever runs for an engine actually registered with a SelectorLoop's
    // Selector. A path-backed engine (init(QuicDatagramPath)) has
    // packets pushed to it instead, via receivePathDatagram, and never
    // has onReadable() called at all.
    private DatagramChannel channel;
    // Always non-null once init() has been called, regardless of which
    // overload -- every send, the local address, isOpen(), and close()
    // all go through this rather than channel directly (issue #392).
    private QuicDatagramPath path;
    // RFC 9000 section 9: further local paths datagrams arrive on or leave
    // by -- a server's preferred_address sockets, a client's socket for a
    // migration. Those with a channel of their own are read in onReadable.
    private final List<QuicDatagramPath> additionalPaths = new ArrayList<QuicDatagramPath>();
    // the most datagrams read from one channel before anything else gets a turn
    private static final int MAX_DATAGRAMS_PER_READ = 64;
    // connections to flush once the current batch of datagrams has been read
    private final List<QuicConnection> deferred = new ArrayList<QuicConnection>();
    private boolean batching;
    private final List<DatagramChannel> additionalChannels = new ArrayList<DatagramChannel>();
    private final List<QuicDatagramPath> additionalChannelPaths = new ArrayList<QuicDatagramPath>();
    private AdditionalPathOpener additionalPathOpener;
    private SelectionKey selectionKey;
    private SelectorLoop selectorLoop;
    private ByteBuffer recvBuf;

    private final Map<ConnectionIdKey, QuicConnection> connections = new HashMap<ConnectionIdKey, QuicConnection>();
    private final Map<ConnectionIdKey, Long> resetEligibleUntil = new HashMap<ConnectionIdKey, Long>();
    private final Map<String, RateLimiter> resetRateLimiters = new HashMap<String, RateLimiter>();
    private QuicConnection clientConnection;

    private StreamAcceptHandler streamAcceptHandler;
    private ConnectionAcceptedHandler connectionAcceptedHandler;
    private Trace trace;
    private TelemetryConfig standaloneTelemetry;
    private boolean closing;
    // Retry on demand: whether this engine is asking every new client
    // without a valid token for a Retry because unvalidated connections have
    // piled up, when that was last true, and when they were last counted
    private boolean retryPressured;
    private long retryPressureAt;
    private boolean retryScanned;
    private long retryScanAt;
    // the time source of the Retry-on-demand count, replaceable by a test
    private Clock clock = new Clock() {
        @Override
        public long currentTimeMillis() {
            return System.currentTimeMillis();
        }
    };
    // False once the engine has been told to stop admitting new
    // connections (graceful shutdown): existing connections carry on.
    private boolean admitting = true;

    // the other engines on this address, or null if this one has it alone
    private QuicEngineGroup group;

    void setGroup(QuicEngineGroup group) {
        this.group = group;
    }

    QuicEngine(QuicTransportFactory factory, boolean serverMode) {
        this.factory = factory;
        this.serverMode = serverMode;
        this.connectionIdStaticKey = factory.getConnectionIdStaticKey();
        this.crypto = factory.getCryptoServices();
    }

    /**
     * Returns the services this engine's connections draw their
     * cryptography and random numbers from: the factory's, and through it
     * the runtime's.
     *
     * @return the services
     */
    CryptoServices getCryptoServices() {
        return crypto;
    }

    void init(DatagramChannel channel) {
        this.channel = channel;
        this.path = new DatagramChannelPath(channel, factory.isEcnEnabled());
        this.recvBuf = ByteBuffer.allocateDirect(65535);
    }

    /**
     * Initializes this engine to send and receive over {@code path}
     * instead of a {@code DatagramChannel} (issue #392). The caller is
     * responsible for also calling {@link #setSelectorLoop} -- there is
     * no channel here for a {@link SelectorLoop} to register -- and for
     * feeding received packets to {@link #receivePathDatagram}.
     *
     * @param path the datagram path
     */
    void init(QuicDatagramPath path) {
        this.path = path;
    }

    /**
     * Opens the local path a client migrates from (RFC 9000 section 9),
     * in place of a new datagram socket; set by tests and by engines
     * whose datagrams do not travel over sockets of their own.
     */
    interface AdditionalPathOpener {
        QuicDatagramPath open(InetAddress remote, InetSocketAddress local) throws IOException;
    }

    void setAdditionalPathOpener(AdditionalPathOpener opener) {
        this.additionalPathOpener = opener;
    }

    /** The path this engine was created with. */
    QuicDatagramPath getPrimaryPath() {
        return path;
    }

    /**
     * Registers a further path datagrams for this engine's connections
     * may arrive on and leave by.
     */
    void addPath(QuicDatagramPath additional) {
        additionalPaths.add(additional);
    }

    /**
     * Registers a further bound channel this engine reads, such as a
     * socket at a server's preferred_address. The caller registers the
     * channel with the selector loop, naming this engine as its handler.
     */
    void addListeningChannel(DatagramChannel additional) {
        QuicDatagramPath additionalPath = new DatagramChannelPath(additional, factory.isEcnEnabled());
        additionalChannels.add(additional);
        additionalChannelPaths.add(additionalPath);
        additionalPaths.add(additionalPath);
    }

    /**
     * Opens a new local path towards {@code remote} for a connection
     * about to migrate: a fresh unbound datagram socket, read by this
     * engine, or whatever the {@link AdditionalPathOpener} provides.
     *
     * @return the path, or null if this engine cannot open paths
     */
    QuicDatagramPath openAdditionalPath(InetAddress remote, InetSocketAddress local) throws IOException {
        if (additionalPathOpener != null) {
            QuicDatagramPath opened = additionalPathOpener.open(remote, local);
            if (opened != null) {
                additionalPaths.add(opened);
            }
            return opened;
        }
        if (channel == null || selectorLoop == null) {
            return null;
        }
        DatagramChannel dc = DatagramChannel.open(remote instanceof Inet6Address
                ? StandardProtocolFamily.INET6 : StandardProtocolFamily.INET);
        boolean bound = false;
        try {
            factory.configureSocket(dc);
            dc.bind(local);
            bound = true;
        } finally {
            if (!bound) {
                dc.close();
            }
        }
        addListeningChannel(dc);
        selectorLoop.registerDatagram(dc, this);
        return additionalChannelPaths.get(additionalChannelPaths.size() - 1);
    }

    /** Closes a path that no connection will use again. */
    void closeAdditionalPath(QuicDatagramPath closing) {
        if (!additionalPaths.remove(closing)) {
            return;
        }
        int i = additionalChannelPaths.indexOf(closing);
        if (i >= 0) {
            additionalChannelPaths.remove(i);
            additionalChannels.remove(i);
        }
        try {
            closing.close();
        } catch (IOException e) {
            events().warn("warn.close_channel_failed").thrown(e).emit();
        }
    }

    QuicTransportFactory getFactory() {
        return factory;
    }

    /**
     * Called when a new QUIC connection has been accepted (server) or a
     * client connection's handshake has completed (client).
     */
    public interface ConnectionAcceptedHandler {

        /**
         * @param connection the newly accepted or completed connection
         */
        void connectionAccepted(QuicConnection connection);

        /**
         * Client-only: the connection failed or was closed by the peer
         * before it could be established, so {@link #connectionAccepted}
         * will not be called. Not called for a connection this side closes
         * without an error.
         *
         * @param cause why
         */
        default void connectionFailed(Exception cause) {
        }
    }

    /**
     * Client-only: called once 0-RTT send keys become available for a
     * connection attempt (RFC 9001 section 4.6.1) -- well before the
     * handshake otherwise completes -- so the caller can open a stream
     * and queue eligible data immediately. Only fires when {@link
     * QuicTransportFactory#isEarlyDataEnabled()} is set and a cached
     * session ticket was found for the destination (see {@link
     * SessionTicketCache}); never fires otherwise.
     */
    public interface EarlyDataHandler {

        /**
         * @param connection the connection now able to send 0-RTT data
         */
        void earlyDataReady(QuicConnection connection);
    }

    @Override
    public void setStreamAcceptHandler(StreamAcceptHandler handler) {
        this.streamAcceptHandler = handler;
        for (QuicConnection conn : connections.values()) {
            conn.setStreamAcceptHandler(handler);
        }
    }

    /**
     * Registers a handler to be notified when a new connection is
     * accepted (server) or a client connection's handshake completes.
     *
     * @param handler the handler
     */
    public void setConnectionAcceptedHandler(ConnectionAcceptedHandler handler) {
        this.connectionAcceptedHandler = handler;
    }

    // -- ChannelHandler --

    @Override
    public Type getChannelType() {
        return Type.QUIC;
    }

    @Override
    public SelectionKey getSelectionKey() {
        return selectionKey;
    }

    @Override
    public void setSelectionKey(SelectionKey key) {
        this.selectionKey = key;
    }

    @Override
    public SelectorLoop getSelectorLoop() {
        return selectorLoop;
    }

    @Override
    public void setSelectorLoop(SelectorLoop loop) {
        this.selectorLoop = loop;
    }

    // -- Datagram I/O --

    /**
     * Called by {@link SelectorLoop} when the underlying socket has a
     * datagram ready to read.
     */
    public void onReadable() {
        batching = true;
        try {
            if (channel != null) {
                readBatch(channel, path);
            }
            for (int i = 0; i < additionalChannels.size(); i++) {
                readBatch(additionalChannels.get(i), additionalChannelPaths.get(i));
            }
        } finally {
            batching = false;
            sendDeferred();
        }
    }

    // The limit leaves timers and other channels their turn: the selector
    // reports readiness again while more datagrams wait.
    private void readBatch(DatagramChannel from, QuicDatagramPath via) {
        int count = 0;
        while (count < MAX_DATAGRAMS_PER_READ && from.isOpen() && readOne(from, via)) {
            count++;
        }
    }

    // False if there was nothing to read
    private boolean readOne(DatagramChannel from, QuicDatagramPath via) {
        recvBuf.clear();
        InetSocketAddress source;
        int ecn = 0;
        EcnReceiver receiver = via instanceof DatagramChannelPath
                ? ((DatagramChannelPath) via).ecnReceiver : null;
        try {
            if (receiver != null && from.isOpen()) {
                source = receiver.receive(recvBuf);
                ecn = receiver.getEcn();
            } else {
                source = (InetSocketAddress) from.receive(recvBuf);
            }
        } catch (IOException e) {
            events().warn("warn.recv_error").thrown(e).emit();
            return false;
        }
        if (source == null) {
            return false;
        }
        recvBuf.flip();
        if (!recvBuf.hasRemaining()) {
            return true;
        }
        byte[] bytes = new byte[recvBuf.remaining()];
        recvBuf.get(bytes);
        receiveDatagram(bytes, source, via, ecn);
        return true;
    }

    /**
     * Delivers a datagram received over this engine's {@link
     * QuicDatagramPath} when that path is not a {@code DatagramChannel}
     * registered with a {@link SelectorLoop} -- so nothing would ever
     * otherwise call {@link #onReadable} -- e.g. an RFC 9298 CONNECT-UDP
     * client's {@code datagramReceived} callback, handing this engine the
     * tunnelled bytes it just received (issue #392).
     *
     * <p>Always dispatches onto this engine's own {@link SelectorLoop}
     * thread via {@link SelectorLoop#invokeLater} before processing,
     * regardless of which thread calls this method -- the same thread
     * affinity every other entry point into this engine's connections
     * already requires ({@link SelectorLoop#invokeLater}'s own contract
     * runs the task immediately if already called from that thread, so
     * this costs nothing extra when it is).
     *
     * @param bytes the received packet bytes
     * @param source the address the packet is considered to have come from
     */
    public void receivePathDatagram(final byte[] bytes, final InetSocketAddress source) {
        receivePathDatagram(bytes, source, path);
    }

    // This engine's socket was chosen for a datagram of another engine's
    // connection, as happens once a peer has changed address. The owner
    // takes it as arrived on its own socket for the same local address.
    private void passOn(final QuicEngine owner, final byte[] bytes, final InetSocketAddress source,
            QuicDatagramPath via, final int ecn) {
        final int further = via == path ? -1 : additionalPaths.indexOf(via);
        SelectorLoop loop = owner.getSelectorLoop();
        loop.invokeLater(new Runnable() {
            @Override
            public void run() {
                if (!owner.isClosing()) {
                    owner.receiveDatagram(bytes, source,
                            further < 0 ? owner.path : owner.additionalPaths.get(further), ecn);
                }
            }
        });
    }

    private void addConnectionId(ConnectionIdKey key, QuicConnection connection) {
        connections.put(key, connection);
        if (group != null) {
            group.register(key, this);
        }
    }

    /**
     * As {@link #receivePathDatagram(byte[], InetSocketAddress)}, for a
     * datagram that arrived on one of the engine's further paths.
     *
     * @param via the path it arrived on (see {@link #addPath})
     */
    public void receivePathDatagram(final byte[] bytes, final InetSocketAddress source, final QuicDatagramPath via) {
        receivePathDatagram(bytes, source, via, 0);
    }

    /**
     * As {@link #receivePathDatagram(byte[], InetSocketAddress,
     * QuicDatagramPath)}, for a path that knows the ECN field of the
     * datagram's IP header, which is then reported to the peer.
     *
     * @param ecn the field: 0 not ECN-capable, 1 ECT(1), 2 ECT(0),
     *            3 congestion experienced
     */
    public void receivePathDatagram(final byte[] bytes, final InetSocketAddress source, final QuicDatagramPath via,
            final int ecn) {
        selectorLoop.invokeLater(new Runnable() {
            @Override
            public void run() {
                receiveDatagram(bytes, source, via, ecn);
            }
        });
    }


    private void receiveDatagram(byte[] bytes, InetSocketAddress source, QuicDatagramPath via, int ecn) {
        if (bytes.length == 0) {
            // an empty datagram has no header to dispatch on (onReadable
            // already drops them, but path datagrams arrive here directly)
            return;
        }
        boolean longHeader = (bytes[0] & 0x80) != 0;
        byte[] dcid;
        LongHeaderPrefix prefix = null;
        QuicVersion version = null;
        if (longHeader) {
            LongHeaderInvariants invariants;
            try {
                invariants = LongHeaderCodec.parseInvariants(bytes);
            } catch (IllegalArgumentException e) {
                return;
            }
            if (invariants.getVersion() == 0) {
                // A Version Negotiation packet is only meaningful to the
                // client connection attempt it answers; a server must
                // never respond to one (RFC 9000 section 6.1).
                if (!serverMode) {
                    QuicConnection attempt = connections.get(
                            new ConnectionIdKey(invariants.getDestinationConnectionId()));
                    if (attempt != null) {
                        attempt.receive(ByteBuffer.wrap(bytes), source, via, ecn);
                    }
                }
                return;
            }
            version = supportedVersion(invariants.getVersion());
            if (version == null) {
                if (serverMode && bytes.length >= MIN_INITIAL_DATAGRAM_SIZE) {
                    sendVersionNegotiation(invariants, source, via);
                }
                return;
            }
            try {
                prefix = LongHeaderCodec.parsePrefix(bytes);
            } catch (IllegalArgumentException e) {
                return;
            }
            dcid = prefix.getDestinationConnectionId();
        } else {
            int dcidLength = shortHeaderDcidLength(bytes);
            if (bytes.length < 1 + dcidLength) {
                return;
            }
            dcid = java.util.Arrays.copyOfRange(bytes, 1, 1 + dcidLength);
        }

        ConnectionIdKey key = new ConnectionIdKey(dcid);
        QuicConnection conn = connections.get(key);
        if (conn == null && group != null) {
            QuicEngine owner = group.ownerOf(key);
            if (owner != null && owner != this) {
                passOn(owner, bytes, source, via, ecn);
                return;
            }
        }
        if (conn == null) {
            // An Initial addressed to a connection ID this server chose for a
            // connection it has since closed is a late packet for that
            // connection, not a new client: accepting it would create a
            // phantom connection claiming the old ID (RFC 9000 section 10.3
            // stateless reset applies instead).
            if (serverMode && prefix != null && prefix.getPacketType() == LongHeaderCodec.TYPE_INITIAL
                    && !isResetEligible(dcid)) {
                if (!admitting) {
                    // Shutting down: a new client is not admitted. The
                    // Initial is dropped, so the client's retransmissions
                    // find nobody home and it fails over to another server.
                    return;
                }
                Listener listener = factory.getListener();
                if (listener != null && !listener.acceptConnection(source)) {
                    // Refused before anything is sent, a Retry included
                    return;
                }
                byte[] token = prefix.getToken();
                // RFC 9000 section 8.1.3: a token from an earlier connection
                // validates the address. One that fails counts as none.
                boolean knownAddress = issuesNewTokens() && NewToken.isValid(factory.getAddressTokenKey(), token,
                        source.getAddress(), version, System.currentTimeMillis(), factory.getNewTokenLifetimeMs(),
                        crypto);
                if ((factory.isRequireRetry() || updateRetryPressure(clock.currentTimeMillis())) && !knownAddress) {
                    byte[] originalDcid = null;
                    // any other kind of token counts as none
                    if (RetryToken.isRetryToken(token)) {
                        originalDcid = RetryToken.unseal(factory.getAddressTokenKey(), token, source.getAddress(),
                                RETRY_TOKEN_MAX_AGE_MILLIS, crypto);
                        if (originalDcid == null) {
                            refuseToken(version, prefix.getSourceConnectionId(), dcid, source, via);
                            return;
                        }
                    }
                    if (originalDcid == null) {
                        sendRetry(version, prefix.getSourceConnectionId(), dcid, source, via);
                        return;
                    }
                    conn = acceptConnection(dcid, prefix.getSourceConnectionId(), source, originalDcid, dcid, true,
                            version);
                } else {
                    conn = acceptConnection(dcid, prefix.getSourceConnectionId(), source, dcid, null, knownAddress,
                            version);
                }
                if (conn == null) {
                    return;
                }
            } else {
                if (isMisrouted(dcid)) {
                    // QUIC-LB: the ID decodes to another server, so a
                    // balancer misrouted it. A reset would kill a
                    // connection that is alive elsewhere.
                    return;
                }
                if (tryHandleStatelessResetForPeer(bytes, source)) {
                    return;
                }
                trySendStatelessReset(dcid, bytes, source, via);
                return;
            }
        }
        conn.receive(ByteBuffer.wrap(bytes), source, via, ecn);
        if (conn.isClosed() && clientConnection == conn) {
            clientConnection = null;
        }
    }

    /**
     * Called by {@link SelectorLoop} when the socket is writable again
     * -- a no-op, since sends happen synchronously and immediately (see
     * the class documentation); nothing is ever left queued waiting for
     * this.
     */
    public void onWritable() {
    }

    /**
     * Accepts a new server-side connection from a client's Initial packet.
     *
     * @param clientDcid the Destination Connection ID of the Initial
     *        packet that triggered this accept -- for a post-Retry
     *        Initial, this is the connection ID the server chose as the
     *        Retry packet's Source Connection ID
     * @param clientScid the client's Source Connection ID
     * @param source the client's address
     * @param originalDcidForParams the value to advertise as
     *        {@code original_destination_connection_id}: the client's
     *        very first (pre-Retry) Initial packet's Destination
     *        Connection ID, or {@code clientDcid} itself when no Retry
     *        occurred
     * @param retrySourceConnectionId the value to advertise as
     *        {@code retry_source_connection_id}, or {@code null} if this
     *        connection did not follow a Retry
     * @param addressValidated whether the peer's address is already
     *        considered validated (a validated Retry token proves it
     *        without a Handshake round trip)
     * @param version the QUIC version of the client's Initial packet
     * @return the new connection, or {@code null} if no server
     *         certificate is configured
     */
    private QuicConnection acceptConnection(byte[] clientDcid, byte[] clientScid, InetSocketAddress source,
            byte[] originalDcidForParams, byte[] retrySourceConnectionId, boolean addressValidated,
            QuicVersion version) {
        // Following a Retry, this connection's own connection ID is kept
        // as the one in the Retry packet's Source Connection ID field
        // (== clientDcid, since the client echoes it
        // back as its post-Retry Initial's own DCID) -- the client
        // learned that ID as its peer's connection ID from the Retry
        // itself and, being stateless, won't be told a different one
        // now, so minting a fresh random ID here would leave the client
        // addressing every future packet to an ID this connection was
        // never actually registered under.
        byte[] serverScid = retrySourceConnectionId != null && !freshConnectionIdAfterRetry
                ? retrySourceConnectionId : generateServerConnectionId();
        InetSocketAddress local = getLocalSocketAddress();
        TransportParameters localParams = factory.buildTransportParameters(serverScid, true);
        localParams.setOriginalDestinationConnectionId(originalDcidForParams);
        if (retrySourceConnectionId != null) {
            localParams.setRetrySourceConnectionId(retrySourceConnectionId);
        }

        QuicConnection conn = new QuicConnection(this, true, local, source, serverScid, clientScid, clientDcid,
                localParams, connectionIdStaticKey, version, false);
        conn.setAcceptedAtMillis(clock.currentTimeMillis());
        if (addressValidated) {
            conn.markAddressValidated();
        }
        if (factory.hasPreferredAddress()) {
            // RFC 9000 section 9.6: the client reaches us at the preferred
            // address under a connection ID of its own (sequence number 1).
            ConnectionIdEntry preferred = conn.mintPreferredAddressConnectionId();
            localParams.setPreferredAddress(factory.getPreferredAddressIpv4(), factory.getPreferredAddressIpv6(),
                    preferred.getConnectionId(), preferred.getStatelessResetToken());
            registerConnectionId(preferred.getConnectionId(), conn);
        }
        ServerCredentials serverCredentials = factory.getServerCredentials();
        ServerCredentialsResolver serverCredentialsResolver =
                factory.getServerCredentialsResolver();
        if (serverCredentials == null && serverCredentialsResolver == null) {
            events().warn("warn.no_server_cert").emit();
            return null;
        }
        QuicTlsServerEngine tlsEngine = new QuicTlsServerEngine(crypto, serverCredentials,
                serverCredentialsResolver, localParams, conn,
                factory.isEarlyDataEnabled(), factory.getApplicationProtocols(),
                factory.getCipherSuites(), factory.isNeedClientAuth(),
                factory.getTrustManager());
        tlsEngine.setNamedGroups(factory.getNamedGroups());
        tlsEngine.setVersionPolicy(version, factory.getVersions());
        factory.applyEchServerSettings(tlsEngine);
        tlsEngine.setTicketKeys(factory.getTicketKeys());
        conn.setTlsEngine(tlsEngine);

        if (connectionAcceptedHandler != null) {
            connectionAcceptedHandler.connectionAccepted(conn);
        } else if (streamAcceptHandler != null) {
            conn.setStreamAcceptHandler(streamAcceptHandler);
        }
        registerConnectionId(serverScid, conn);
        // RFC 9000 section 7.2: until the client has seen a packet from
        // this server it keeps addressing Initial packets to its own
        // chosen Destination Connection ID, so a retransmitted Initial
        // must be routed to this connection, not accepted as a new one.
        // (After a Retry that ID is the server's own, registered above.)
        addConnectionId(new ConnectionIdKey(clientDcid), conn);
        Listener listener = factory.getListener();
        if (listener != null) {
            // The address is kept: the connection may migrate from it
            conn.setAdmittedFrom(source);
            listener.connectionOpened(source);
        }
        return conn;
    }

    void registerConnectionId(byte[] connectionId, QuicConnection connection) {
        addConnectionId(new ConnectionIdKey(connectionId), connection);
        ConnectionRegisteredObserver observer = connectionRegisteredObserver;
        if (observer != null) {
            observer.connectionRegistered(this, connection);
        }
    }

    void unregisterConnectionId(byte[] connectionId) {
        ConnectionIdKey key = new ConnectionIdKey(connectionId);
        connections.remove(key);
        if (group != null) {
            group.unregister(key, this);
        }
    }

    void markResetEligible(byte[] connectionId) {
        long ttl = factory.getMaxIdleTimeout();
        if (ttl <= 0) {
            ttl = RESET_ELIGIBLE_FALLBACK_MS;
        }
        markResetEligible(connectionId, System.currentTimeMillis() + ttl);
    }

    void markResetEligible(byte[] connectionId, long expiryMillis) {
        resetEligibleUntil.put(new ConnectionIdKey(connectionId), Long.valueOf(expiryMillis));
    }

    void onConnectionClosed(QuicConnection connection) {
        if (!connections.containsValue(connection)) {
            return;
        }
        for (byte[] connectionId : connection.getOurConnectionIds()) {
            markResetEligible(connectionId);
        }
        removeConnection(connection);
        releaseAdmission(connection);
        QuicServerMetrics m = getMetrics();
        if (m != null && connection.isServerSide()) {
            m.connectionClosed();
        }
    }

    /**
     * Whether a client that is already connected may move to this address.
     * The listener's allow and block lists were applied to the address it
     * connected from; they apply to the address it moves to as well.
     */
    boolean isMigrationPermitted(InetSocketAddress address) {
        Listener listener = factory.getListener();
        return listener == null || listener.isAddressPermitted(address);
    }

    private void releaseAdmission(QuicConnection connection) {
        InetSocketAddress source = connection.getAdmittedFrom();
        if (source != null) {
            connection.setAdmittedFrom(null);
            factory.getListener().connectionClosed(source);
        }
    }

    private void removeConnection(QuicConnection connection) {
        Iterator<Map.Entry<ConnectionIdKey, QuicConnection>> it = connections.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<ConnectionIdKey, QuicConnection> entry = it.next();
            if (entry.getValue() == connection) {
                if (group != null) {
                    group.unregister(entry.getKey(), this);
                }
                it.remove();
            }
        }
    }

    private boolean isResetEligible(byte[] connectionId) {
        ConnectionIdKey key = new ConnectionIdKey(connectionId);
        Long expiry = resetEligibleUntil.get(key);
        if (expiry == null) {
            return false;
        }
        if (System.currentTimeMillis() > expiry.longValue()) {
            resetEligibleUntil.remove(key);
            return false;
        }
        return true;
    }

    private boolean tryHandleStatelessResetForPeer(byte[] datagram, InetSocketAddress source) {
        if (datagram.length < StatelessResetPacket.MIN_DATAGRAM_LENGTH) {
            return false;
        }
        for (QuicConnection conn : new ArrayList<QuicConnection>(connections.values())) {
            if (conn.isClosed() || !source.equals(conn.getRemoteAddress())) {
                continue;
            }
            if (conn.handleIncomingStatelessResetDatagram(datagram)) {
                if (clientConnection == conn) {
                    clientConnection = null;
                }
                return true;
            }
        }
        return false;
    }

    private void trySendStatelessReset(byte[] dcid, byte[] received, InetSocketAddress source, QuicDatagramPath via) {
        if (received.length < StatelessResetPacket.MIN_DATAGRAM_LENGTH || !isResetEligible(dcid)
                || (factory.getQuicLbConfig() != null && !isOwnLbConnectionId(dcid))) {
            return;
        }
        String sourceKey = source.getAddress().getHostAddress();
        RateLimiter limiter = resetRateLimiters.get(sourceKey);
        if (limiter == null) {
            limiter = new RateLimiter(RESET_RATE_LIMIT_MAX, RESET_RATE_LIMIT_WINDOW_MS);
            resetRateLimiters.put(sourceKey, limiter);
        }
        if (!limiter.tryAcquire()) {
            return;
        }
        byte[] token = StatelessResetToken.generate(connectionIdStaticKey, dcid, crypto);
        byte[] reset = StatelessResetPacket.build(received.length, token, crypto.secureRandom());
        if (reset == null) {
            return;
        }
        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(L10N.getString("fine.stateless_reset_sent"));
        }
        sendTo(via, source, reset);
        QuicServerMetrics m = getMetrics();
        if (m != null) {
            m.statelessResetSent();
        }
    }

    // RFC 9000 section 8.1.2: the client accepts only one Retry, so an
    // invalid Retry token is answered by closing the connection. No state
    // is kept for it.
    private void refuseToken(QuicVersion version, byte[] clientScid, byte[] dcid, InetSocketAddress source,
            QuicDatagramPath via) {
        try {
            sendTo(via, source, QuicConnection.initialClose(version, clientScid, dcid,
                    QuicConnection.TRANSPORT_ERROR_INVALID_TOKEN, "invalid Retry token", crypto));
        } catch (PacketProtectionException e) {
            events().warn("warn.quic_datagram_error")
                    .attr("remote_address", String.valueOf(source))
                    .thrown(e).emit();
        }
    }

    /**
     * Sends a stateless Retry packet (RFC 9000 section 8.1.2) in response
     * to a client Initial that arrived with no (valid) Retry Token, when
     * {@link QuicTransportFactory#isRequireRetry} is set. No connection
     * state is created -- the token carries everything needed to validate
     * the client's follow-up Initial statelessly.
     *
     * @param clientScid the Source Connection ID of the client's Initial
     *        packet -- becomes this Retry packet's own Destination
     *        Connection ID (RFC 9000 section 17.2.5.1)
     * @param version the QUIC version of the Initial packet being
     *        answered; a Retry is sent in the same version (RFC 9369 section 4)
     * @param originalClientDcid the Destination Connection ID of the
     *        client's Initial packet (its own chosen, pre-Retry DCID) --
     *        sealed into the token and used as the integrity tag's
     *        associated data (RFC 9001 section 5.8), but not itself a
     *        field of the Retry packet
     * @param source the client's address
     */
    private void sendRetry(QuicVersion version, byte[] clientScid, byte[] originalClientDcid, InetSocketAddress source,
            QuicDatagramPath via) {
        byte[] retryScid = generateServerConnectionId();
        byte[] token = RetryToken.seal(factory.getAddressTokenKey(), originalClientDcid, source.getAddress(),
                System.currentTimeMillis(), crypto);
        byte[] withoutTag = LongHeaderCodec.buildRetryWithoutTag(version, clientScid, retryScid, token);
        byte[] tag = RetryIntegrityTag.compute(version, originalClientDcid, withoutTag, crypto);
        byte[] packet = new byte[withoutTag.length + tag.length];
        System.arraycopy(withoutTag, 0, packet, 0, withoutTag.length);
        System.arraycopy(tag, 0, packet, withoutTag.length, tag.length);
        sendTo(via, source, packet);
        QuicServerMetrics m = getMetrics();
        if (m != null) {
            m.retrySent();
        }
    }

    /**
     * Returns the versions this engine speaks, most preferred first.
     */
    QuicVersion[] getSupportedVersions() {
        return factory.getVersions();
    }

    private QuicVersion supportedVersion(int wireValue) {
        QuicVersion[] versions = factory.getVersions();
        for (int i = 0; i < versions.length; i++) {
            if (versions[i].getWireValue() == wireValue) {
                return versions[i];
            }
        }
        return null;
    }

    private int[] supportedWireValues() {
        QuicVersion[] versions = factory.getVersions();
        int[] values = new int[versions.length];
        for (int i = 0; i < values.length; i++) {
            values[i] = versions[i].getWireValue();
        }
        return values;
    }

    /**
     * Answers a datagram of an unsupported version with a stateless
     * Version Negotiation packet advertising every configured version
     * (RFC 9000 section 6.1), subject to {@link #VERSION_NEGOTIATION_MAX_PER_SECOND}.
     */
    private void sendVersionNegotiation(LongHeaderInvariants invariants, InetSocketAddress source,
            QuicDatagramPath via) {
        long now = System.nanoTime();
        if (now - versionNegotiationWindowStartNanos >= 1_000_000_000L) {
            versionNegotiationWindowStartNanos = now;
            versionNegotiationSentInWindow = 0;
        }
        if (versionNegotiationSentInWindow >= VERSION_NEGOTIATION_MAX_PER_SECOND) {
            return;
        }
        versionNegotiationSentInWindow++;
        sendTo(via, source, VersionNegotiationPacket.build(invariants.getSourceConnectionId(),
                invariants.getDestinationConnectionId(), supportedWireValues(),
                crypto.secureRandom().nextInt()));
        QuicServerMetrics m = getMetrics();
        if (m != null) {
            m.versionNegotiationSent();
        }
    }

    /**
     * Sends a raw packet to an address with no associated
     * {@link QuicConnection} -- used for stateless Retry, where no
     * connection exists yet to hang a normal {@link #sendPacket} call off of.
     *
     * @param address the destination address
     * @param packet the raw packet bytes
     */
    void sendTo(SocketAddress address, byte[] packet) {
        sendTo(path, address, packet);
    }

    /**
     * Sends a raw packet by a given path, or the primary one for null.
     */
    void sendTo(QuicDatagramPath via, SocketAddress address, byte[] packet) {
        QuicDatagramPath by = via != null ? via : path;
        if (by == null || !by.isOpen()) {
            return;
        }
        try {
            markEcn(by, false);
            by.send(address, ByteBuffer.wrap(packet));
        } catch (IOException e) {
            logDatagramSendFailure(L10N.getString("warn.send_retry_failed"), e);
        }
    }

    /**
     * Opens a client connection with a {@link ProtocolHandler} that will
     * receive an auto-opened first stream once the handshake completes.
     *
     * @param remote the server address
     * @param handler the handler for the auto-opened first stream, may be null
     * @param serverName the SNI server name
     */
    void connectTo(InetSocketAddress remote, ProtocolHandler handler, String serverName) {
        connectTo(remote, handler, null, serverName);
    }

    /**
     * Opens a client connection, notifying {@code connHandler} once the
     * handshake completes instead of auto-opening a stream.
     *
     * @param remote the server address
     * @param handler the handler for the auto-opened first stream, may be null
     * @param connHandler notified once the handshake completes, may be null
     * @param serverName the SNI server name
     */
    void connectTo(InetSocketAddress remote, ProtocolHandler handler, ConnectionAcceptedHandler connHandler,
            String serverName) {
        connectTo(remote, handler, connHandler, null, serverName);
    }

    /**
     * Opens a client connection, notifying {@code connHandler} once the
     * handshake completes instead of auto-opening a stream, and {@code
     * earlyDataHandler} if 0-RTT (RFC 9001 section 4.6.1) becomes
     * available first.
     *
     * <p>Looks up {@link SessionTicketCache} for {@code serverName} (or
     * {@code remote}'s address if {@code serverName} is null, e.g. DoQ)
     * before starting the handshake, and presents any cached ticket --
     * this is the one and only place session tickets are consulted. The
     * ticket resumes the session via PSK; 0-RTT is additionally offered
     * only if {@link QuicTransportFactory#isEarlyDataEnabled()} is set
     * and the ticket allows it. No ticket cached means an ordinary
     * handshake.
     *
     * @param remote the server address
     * @param handler the handler for the auto-opened first stream, may be null
     * @param connHandler notified once the handshake completes, may be null
     * @param earlyDataHandler notified once 0-RTT send keys are ready, may be null
     * @param serverName the SNI server name, or null (e.g. DoQ)
     */
    void connectTo(InetSocketAddress remote, ProtocolHandler handler, ConnectionAcceptedHandler connHandler,
            EarlyDataHandler earlyDataHandler, String serverName) {
        QuicVersion[] configured = factory.getVersions();
        QuicVersion start = QuicVersion.originalVersion(configured);
        SessionTicketCache.Entry cached = null;
        String host = (serverName != null) ? serverName : remote.getAddress().getHostAddress();
        cached = SessionTicketCache.get(host, remote.getPort());
        // RFC 9369 section 5: a ticket is only good for the QUIC version
        // of the connection that issued it, so that is the version to
        // start in.
        if (cached != null && !isConfigured(cached.getVersion())) {
            cached = null;
        }
        if (cached != null) {
            start = cached.getVersion();
        }
        // likewise a token from NEW_TOKEN; a ticket, if there is one,
        // decides which version that is
        QuicTokenStore.Token token = takeToken(host, remote.getPort(),
                cached != null ? new QuicVersion[] { start } : configured);
        if (token != null) {
            start = token.getVersion();
        }
        startClientAttempt(remote, handler, connHandler, earlyDataHandler, serverName, start, false, cached, token);
    }

    private QuicTokenStore.Token takeToken(String host, int port, QuicVersion[] versions) {
        QuicTokenStore store = factory.getTokenStore();
        return store == null ? null : store.take(tokenKey(host, port), versions);
    }

    private static String tokenKey(String host, int port) {
        return host.toLowerCase(Locale.ROOT) + ":" + port;
    }

    private boolean isConfigured(QuicVersion version) {
        QuicVersion[] configured = factory.getVersions();
        for (int i = 0; i < configured.length; i++) {
            if (configured[i] == version) {
                return true;
            }
        }
        return false;
    }

    /**
     * Starts a new attempt after a Version Negotiation packet made
     * {@code previous} give up (RFC 9368 section 2.1): a fresh connection,
     * with a fresh ClientHello, in {@code version}. The application's
     * handlers move over to it.
     */
    void restartClientAttempt(QuicConnection previous, QuicVersion version) {
        InetSocketAddress remote = previous.getRemoteSocketAddress();
        String serverName = previous.getServerName();
        String host = (serverName != null) ? serverName : remote.getAddress().getHostAddress();
        startClientAttempt(remote, previous.getClientHandler(),
                previous.getClientConnectionAcceptedHandler(), previous.getEarlyDataHandler(),
                serverName, version, true, null,
                takeToken(host, remote.getPort(), new QuicVersion[] { version }));
    }

    private void startClientAttempt(InetSocketAddress remote, ProtocolHandler handler,
            ConnectionAcceptedHandler connHandler, EarlyDataHandler earlyDataHandler, String serverName,
            QuicVersion startVersion, boolean afterVersionNegotiation, SessionTicketCache.Entry cached,
            QuicTokenStore.Token token) {
        byte[] clientScid = generateConnectionId();
        byte[] clientInitialDcid = generateConnectionId();
        InetSocketAddress local = getLocalSocketAddress();
        TransportParameters localParams = factory.buildTransportParameters(clientScid);
        // RFC 9368 section 3: the versions this first flight is compatible with.
        localParams.setVersionInformation(startVersion.getWireValue(),
                QuicVersion.availableVersions(startVersion, factory.getVersions()));

        QuicConnection conn = new QuicConnection(this, false, local, remote, clientScid, clientInitialDcid,
                clientInitialDcid, localParams, connectionIdStaticKey, startVersion, afterVersionNegotiation);
        QuicTlsClientEngine tlsEngine = new QuicTlsClientEngine(crypto, localParams, conn,
                factory.getApplicationProtocols(), factory.getNamedGroups(), factory.getCipherSuites());
        factory.applyEchClientSettings(tlsEngine);
        X509TrustManager trustManager = factory.getTrustManager();
        tlsEngine.setTrustManager(trustManager);
        // what the factory is configured with as its own certificate is what
        // this client offers a server that asks for one
        tlsEngine.setClientCredentials(factory.getServerCredentials());
        if (!factory.isVerifyHostnameEnabled()) {
            tlsEngine.setVerifyHostname(false);
        }
        conn.setTlsEngine(tlsEngine);
        String host = (serverName != null) ? serverName : remote.getAddress().getHostAddress();
        conn.useTokens(factory.getTokenStore(), tokenKey(host, remote.getPort()), token);
        if (connHandler != null) {
            conn.setClientConnectionAcceptedHandler(connHandler);
        }
        if (handler != null) {
            conn.setClientHandler(handler);
        }
        if (earlyDataHandler != null) {
            conn.setEarlyDataHandler(earlyDataHandler);
        }
        if (cached != null) {
            tlsEngine.presentSessionTicket(cached.toTicket());
            conn.seedRememberedTransportParameters(cached.toTransportParameters());
        }
        clientConnection = conn;
        registerConnectionId(clientScid, conn);

        try {
            conn.startHandshake(serverName);
        } catch (IOException e) {
            if (handler != null) {
                handler.error(e);
            }
            if (connHandler != null) {
                connHandler.connectionFailed(e);
            }
            return;
        }
        conn.flush();
    }

    void requestFlush(QuicConnection connection) {
        if (!batching) {
            connection.flush();
        } else if (!connection.flushDeferred) {
            connection.flushDeferred = true;
            deferred.add(connection);
        }
    }

    private void sendDeferred() {
        // batching is over, so anything a flush gives rise to is immediate
        for (int i = 0; i < deferred.size(); i++) {
            QuicConnection connection = deferred.get(i);
            if (connection.flushDeferred) {
                connection.flushDeferred = false;
                connection.flush();
            }
        }
        deferred.clear();
    }

    // Returns false only if the system refused the datagram.
    boolean sendPacket(QuicConnection connection, byte[] packet) {
        return sendPacket(connection, packet, false);
    }

    boolean sendPacket(QuicConnection connection, byte[] packet, boolean ecnMark) {
        QuicDatagramPath by = connection.getSendPath();
        if (by == null) {
            by = path;
        }
        if (by == null || !by.isOpen()) {
            return true;
        }
        try {
            markEcn(by, ecnMark);
            int sent = by.send(connection.getRemoteAddress(), ByteBuffer.wrap(packet));
            if (sent == 0) {
                LOGGER.fine(L10N.getString("fine.datagram_send_would_block"));
            }
        } catch (IOException e) {
            logDatagramSendFailure(L10N.getString("warn.send_packet_failed"), e);
            return false;
        }
        return true;
    }

    boolean isEcnAvailable(QuicConnection connection) {
        QuicDatagramPath by = connection.getSendPath();
        if (by == null) {
            by = path;
        }
        return factory.isEcnEnabled() && by != null && by.isOpen() && by.supportsEcn();
    }

    // The marking belongs to the socket, which connections share: it is set
    // before every datagram.
    private void markEcn(QuicDatagramPath by, boolean mark) {
        if (!by.supportsEcn()) {
            return;
        }
        try {
            by.setEcnMarking(mark);
        } catch (IOException e) {
            // goes unmarked, and validation then stops the marking
            LOGGER.log(Level.FINE, e.getMessage(), e);
        }
    }

    private boolean datagramPathOpen() {
        return path != null && path.isOpen();
    }

    private void logDatagramSendFailure(String message, IOException e) {
        if (e instanceof ClosedChannelException || closing || !datagramPathOpen()) {
            if (LOGGER.isLoggable(Level.FINE)) {
                LOGGER.log(Level.FINE, message, e);
            }
            return;
        }
        LOGGER.log(Level.WARNING, message, e);
    }

    private InetSocketAddress getLocalSocketAddress() {
        return (InetSocketAddress) path.getLocalAddress();
    }

    /**
     * Mints a connection ID this process issues as a server: routable
     * under the QUIC-LB configuration when there is one, otherwise
     * opaque random. Client-role IDs use {@link #generateConnectionId}.
     */
    private byte[] generateServerConnectionId() {
        QuicLbConfig lb = factory.getQuicLbConfig();
        if (lb != null) {
            return lb.generate(crypto.secureRandom());
        }
        return generateConnectionId();
    }

    // Created on first use, once the factory has its telemetry configuration
    private QuicServerMetrics metrics;
    private boolean metricsResolved;

    /**
     * Returns the aggregate metrics of a server engine, or null for a
     * client engine or when metrics are not enabled.
     */
    QuicServerMetrics getMetrics() {
        if (!metricsResolved) {
            metricsResolved = true;
            TelemetryConfig config = factory.getTelemetryConfig();
            if (serverMode && config != null && config.isMetricsEnabled()) {
                metrics = new QuicServerMetrics(config);
            }
        }
        return metrics;
    }

    /** Returns the configured application protocols, comma separated, or null. */
    String getApplicationProtocols() {
        return factory.getApplicationProtocols();
    }

    // Not with QUIC-LB: a token would let an Initial under a connection ID
    // of the client's choosing create state, which Retry is there to prevent.
    boolean issuesNewTokens() {
        return factory.getNewTokenLifetimeMs() > 0 && factory.getQuicLbConfig() == null;
    }

    byte[] sealNewToken(InetAddress clientAddress, QuicVersion version) {
        return NewToken.seal(factory.getAddressTokenKey(), clientAddress, version, System.currentTimeMillis(),
                crypto);
    }

    /** Returns whether to send ACK_FREQUENCY and IMMEDIATE_ACK frames. */
    boolean isPathMtuDiscoveryEnabled() {
        return factory.isPathMtuDiscoveryEnabled();
    }

    boolean isAckFrequencyEnabled() {
        return factory.isAckFrequencyEnabled();
    }

    /** Returns the active QUIC-LB configuration, or {@code null}. */
    QuicLbConfig getQuicLbConfig() {
        return factory.getQuicLbConfig();
    }

    /**
     * Returns the destination connection ID length of a short header
     * packet: the QUIC-LB configured length when this server has a
     * configuration, otherwise {@link #CONNECTION_ID_LENGTH}.
     */
    private int shortHeaderDcidLength(byte[] datagram) {
        if (!serverMode || datagram.length < 2) {
            return CONNECTION_ID_LENGTH;
        }
        QuicLbConfig lb = factory.quicLbConfigFor(datagram[1]);
        if (lb == null) {
            lb = factory.getQuicLbConfig();
            if (lb == null) {
                return CONNECTION_ID_LENGTH;
            }
        }
        return lb.getConnectionIdLength();
    }

    /**
     * Whether a destination connection ID that is not registered decodes
     * to a different QUIC-LB server (or to no known configuration).
     */
    private boolean isMisrouted(byte[] dcid) {
        if (!serverMode || factory.getQuicLbConfig() == null) {
            return false;
        }
        return !isOwnLbConnectionId(dcid);
    }

    private boolean isOwnLbConnectionId(byte[] dcid) {
        if (dcid.length == 0) {
            return false;
        }
        QuicLbConfig lb = factory.quicLbConfigFor(dcid[0]);
        return lb != null && lb.isOwn(dcid);
    }

    private byte[] generateConnectionId() {
        byte[] id = new byte[CONNECTION_ID_LENGTH];
        crypto.nextBytes(id);
        return id;
    }

    // -- MultiplexedEndpoint --

    @Override
    public Endpoint openStream(ProtocolHandler handler) {
        if (clientConnection == null) {
            throw new IllegalStateException("No active QUIC connection (client mode)");
        }
        return clientConnection.openStream(handler);
    }

    @Override
    public Endpoint openUnidirectionalStream(ProtocolHandler handler) {
        if (clientConnection == null) {
            throw new IllegalStateException("No active QUIC connection (client mode)");
        }
        return clientConnection.openUnidirectionalStream(handler);
    }

    // -- Endpoint --

    @Override
    public void send(ByteBuffer data) {
        if (clientConnection == null) {
            throw new IllegalStateException("No active QUIC connection (client mode)");
        }
        clientConnection.queueStreamData(0, data, false);
    }

    @Override
    public boolean isOpen() {
        return path != null && path.isOpen() && !closing;
    }

    @Override
    public boolean isClosing() {
        return closing;
    }

    /**
     * Stops this server engine admitting new connections: Initial packets
     * from new clients are dropped from now on, while established
     * connections carry on until they close. The first step of a graceful
     * shutdown. Loop thread only.
     */
    public void stopAdmitting() {
        admitting = false;
    }

    /** A source of the time in milliseconds, so that a test can move it. */
    interface Clock {
        long currentTimeMillis();
    }

    void setClock(Clock clock) {
        this.clock = clock;
    }

    /**
     * Whether this engine is asking every new client without a valid token
     * for a Retry because connections that never prove their address have
     * piled up (see {@link QuicTransportFactory#setRetryStaleLimit}).
     *
     * @return true while it is
     */
    public boolean isRetryPressured() {
        return retryPressured;
    }

    /**
     * Counts the connections that have not proved their address within the
     * configured age, at most once a second, and decides whether to ask for
     * Retry. A real client proves its address a round trip after its first
     * Initial and one at a forged address never does, so a pile of the
     * latter is the mark of a flood of forged Initial packets. Retry stays
     * on until the count has been below the limit for the hold time.
     */
    private boolean updateRetryPressure(long now) {
        int limit = factory.getRetryStaleLimit();
        if (limit == 0) {
            retryPressured = false;
            return false;
        }
        if (retryScanned && now >= retryScanAt && now - retryScanAt < RETRY_SCAN_INTERVAL_MILLIS) {
            return retryPressured;
        }
        retryScanned = true;
        retryScanAt = now;
        long age = factory.getRetryStaleAfterMs();
        Set<QuicConnection> counted = new HashSet<QuicConnection>();
        int stale = 0;
        // a connection is registered under several IDs, and counts once
        for (QuicConnection conn : connections.values()) {
            if (counted.add(conn) && !conn.isClosed() && !conn.isAddressProved()
                    && now - conn.getAcceptedAtMillis() >= age) {
                stale++;
            }
        }
        if (stale >= limit) {
            if (!retryPressured) {
                events().warn("warn.retry_pressure_on")
                        .attr("stale", stale)
                        .attr("age_ms", age).emit();
            }
            retryPressured = true;
            retryPressureAt = now;
        } else if (retryPressured && now - retryPressureAt >= factory.getRetryHoldMs()) {
            retryPressured = false;
            events().info("info.retry_pressure_off")
                    .attr("hold_ms", factory.getRetryHoldMs()).emit();
        }
        return retryPressured;
    }

    /**
     * Closes this engine, sending CONNECTION_CLOSE on every connection.
     * Loop thread only, like every other operation on an engine.
     */
    @Override
    public void close() {
        close(true);
    }

    /**
     * Closes this engine because its loop is shutting down; runs on the
     * loop thread. Orderly sends CONNECTION_CLOSE on every connection, an
     * abort tears each connection down locally without telling the peer.
     */
    @Override
    public void closeForShutdown(boolean orderly) {
        close(orderly);
    }

    private void close(boolean sendGoodbyes) {
        if (closing) {
            return;
        }
        closing = true;
        // Snapshot rather than iterate: closing a connection removes it from
        // the map.
        for (QuicConnection conn : new ArrayList<QuicConnection>(connections.values())) {
            if (sendGoodbyes) {
                conn.close();
            } else {
                conn.abort();
            }
            releaseAdmission(conn);
        }
        if (group != null) {
            for (ConnectionIdKey key : connections.keySet()) {
                group.unregister(key, this);
            }
        }
        connections.clear();
        if (path != null) {
            try {
                path.close();
            } catch (IOException e) {
                events().warn("warn.close_channel_failed").thrown(e).emit();
            }
        }
        for (QuicDatagramPath additional : additionalPaths) {
            try {
                additional.close();
            } catch (IOException e) {
                events().warn("warn.close_channel_failed").thrown(e).emit();
            }
        }
        if (selectionKey != null) {
            selectionKey.cancel();
        }
    }

    @Override
    public SocketAddress getLocalAddress() {
        return getLocalSocketAddress();
    }

    @Override
    public SocketAddress getRemoteAddress() {
        return clientConnection != null ? clientConnection.getRemoteAddress() : new InetSocketAddress("unknown", 0);
    }

    @Override
    public boolean isSecure() {
        return true;
    }

    @Override
    public SecurityInfo getSecurityInfo() {
        return clientConnection != null ? clientConnection.getSecurityInfo() : NullSecurityInfo.INSTANCE;
    }

    @Override
    public void startTLS() throws IOException {
        throw new UnsupportedOperationException("QUIC connections are always secure");
    }

    @Override
    public void pauseRead() {
        // Flow control is per-stream in QUIC; there is no connection-wide read to pause.
    }

    @Override
    public void resumeRead() {
    }

    @Override
    public void onWriteReady(Runnable callback) {
        // Write-ready notification is per-stream in QUIC (QuicStreamEndpoint.onWriteReady).
    }

    @Override
    public Trace getTrace() {
        return trace;
    }

    @Override
    public void setTrace(Trace trace) {
        this.trace = trace;
    }

    /**
     * {@inheritDoc}
     *
     * <p>The factory's configuration, else one of this engine's own for
     * an engine outside any runtime, as in tests.
     */
    @Override
    public synchronized TelemetryConfig getTelemetryConfig() {
        TelemetryConfig telemetry = factory.getTelemetryConfig();
        if (telemetry != null) {
            return telemetry;
        }
        if (standaloneTelemetry == null) {
            standaloneTelemetry = new TelemetryConfig();
        }
        return standaloneTelemetry;
    }

    @Override
    public void execute(Runnable task) {
        selectorLoop.invokeLater(task);
    }

    // ChannelHandler and Endpoint both declare scheduleTimer -- one as a
    // default, one as abstract -- so an explicit override is required to
    // resolve which wins (ChannelHandler's, which is what every other
    // caller in this class already relies on).
    @Override
    public TimerHandle scheduleTimer(long delayMs, Runnable callback) {
        return ChannelHandler.super.scheduleTimer(delayMs, callback);
    }

    /**
     * The default {@link QuicDatagramPath}, backing every engine created
     * via {@link #init(DatagramChannel)} -- a bound kernel UDP socket,
     * exactly what every {@code QuicEngine} used before issue #392.
     */
    private static final class DatagramChannelPath implements QuicDatagramPath {

        private final DatagramChannel channel;
        private boolean marking;

        // null where the codepoints of what arrives cannot be read
        final EcnReceiver ecnReceiver;

        // The channel is bound, and nothing has been read from it: a peer
        // checks that its first marks are reported.
        DatagramChannelPath(DatagramChannel channel, boolean ecn) {
            this.channel = channel;
            this.ecnReceiver = ecn ? EcnReceiver.open(channel) : null;
        }

        @Override
        public int send(SocketAddress address, ByteBuffer packet) throws IOException {
            return channel.send(packet, address);
        }

        @Override
        public boolean supportsEcn() {
            return channel.supportedOptions().contains(StandardSocketOptions.IP_TOS);
        }

        @Override
        public void setEcnMarking(boolean mark) throws IOException {
            if (mark == marking) {
                return;
            }
            // the low two bits are the ECN field: ECT(0) is binary 10
            int tos = channel.getOption(StandardSocketOptions.IP_TOS).intValue();
            channel.setOption(StandardSocketOptions.IP_TOS, Integer.valueOf((tos & ~3) | (mark ? 2 : 0)));
            marking = mark;
        }

        @Override
        public boolean supportsMtuProbing() {
            SocketOption<Boolean> dontFragment = QuicTransportFactory.dontFragmentOption();
            try {
                return dontFragment != null && channel.supportedOptions().contains(dontFragment)
                        && Boolean.TRUE.equals(channel.getOption(dontFragment));
            } catch (IOException e) {
                return false;
            }
        }

        @Override
        public SocketAddress getLocalAddress() {
            try {
                return channel.getLocalAddress();
            } catch (IOException e) {
                return new InetSocketAddress("localhost", 0);
            }
        }

        @Override
        public boolean isOpen() {
            return channel.isOpen();
        }

        @Override
        public void close() throws IOException {
            if (ecnReceiver != null) {
                ecnReceiver.release();
            }
            channel.close();
        }
    }
}
