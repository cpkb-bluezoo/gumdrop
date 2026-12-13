/*
 * TcpEndpoint.java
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

package org.bluezoo.gumdrop;

import org.bluezoo.gumdrop.telemetry.ErrorCategory;
import org.bluezoo.gumdrop.telemetry.TelemetryConfig;
import org.bluezoo.gumdrop.telemetry.Trace;
import org.bluezoo.gumdrop.tls.HandshakeConfig;
import org.bluezoo.gumdrop.tls.Tls12HandshakeConfig;
import org.bluezoo.gumdrop.tls.TlsProtocolError;
import org.bluezoo.gumdrop.tls.TlsVersion;
import org.bluezoo.gumdrop.util.DirectByteBufferPool;
import org.bluezoo.gumdrop.telemetry.EventLogger;

import java.io.IOException;
import java.net.StandardSocketOptions;
import java.net.Socket;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.CancelledKeyException;
import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;
import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.ResourceBundle;
/**
 * TCP transport implementation of {@link Endpoint}.
 *
 * <p>This class provides TCP connection management with optional TLS,
 * either TLS 1.3 (via the in-tree {@link org.bluezoo.gumdrop.tls.TlsRecordEngine})
 * or TLS 1.2 (via {@link org.bluezoo.gumdrop.tls.Tls12RecordEngine}) --
 * the version is a deployment-time choice
 * ({@link org.bluezoo.gumdrop.tls.TlsVersion}), fixed for the life of a
 * given listener/connection, not negotiated at runtime. It delegates all
 * application events to an {@link ProtocolHandler} provided at
 * construction time. Protocol handlers never subclass this class.
 *
 * <p>Transparent TLS support:
 * <ul>
 * <li>{@link TlsRecordState}/{@link Tls12RecordState} intercepts inbound/outbound data automatically</li>
 * <li>The protocol handler's {@code receive()} always gets plaintext</li>
 * <li>The protocol handler's {@code send()} always accepts plaintext</li>
 * <li>STARTTLS is available via {@link #startTLS()}</li>
 * </ul>
 *
 * <p>All I/O and TLS processing occurs on the assigned SelectorLoop thread.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see Endpoint
 * @see ProtocolHandler
 */
public class TcpEndpoint implements Endpoint, ChannelHandler, TlsRecordState.Callback {

    private static final ResourceBundle L10N =
            ResourceBundle.getBundle("org.bluezoo.gumdrop.L10N");

    private static final Logger LOGGER =
            Logger.getLogger(TcpEndpoint.class.getName());

    private final Object telemetryLock = new Object();
    private TelemetryConfig standaloneTelemetry;

    private static final int DEFAULT_BUFFER_SIZE = 8192;

    // -- Transport state --

    private final ProtocolHandler handler;
    private TransportFactory factory;
    SocketChannel channel;
    private SelectionKey key;
    private SelectorLoop selectorLoop;

    // -- Admission accounting (server endpoints only) --
    // Set at accept time so the listener's connection counters and per-IP
    // rate limiter are released exactly once when this endpoint closes,
    // regardless of which close path fires.
    private Listener listener;
    private SocketAddress admissionAddress;
    private boolean admissionReleased;
    private final Object admissionLock = new Object();

    // -- Network I/O buffers --

    ByteBuffer netIn;
    /** Decrypted bytes the handler has not yet consumed (TLS only). */
    private ByteBuffer tlsPendingIn;
    ByteBuffer netOut;
    /**
     * Guards {@link #netOut} append, grow, socket write, and release.
     * Intentionally separate from {@link #tlsEngineLock} so
     * {@link SelectorLoop} can drain pending ciphertext to the socket
     * while record-layer decrypt/encrypt runs.
     */
    final Object netOutLock = new Object();

    /**
     * Guards TLS record-engine wrap/unwrap on this connection. The engine
     * is not safe for concurrent access; handshake offload still mutates
     * {@link org.bluezoo.gumdrop.tls.HandshakeEngine} on a crypto thread,
     * coordinated by {@link org.bluezoo.gumdrop.tls.HandshakeAsyncScheduler}.
     */
    final Object tlsEngineLock = new Object();
    volatile boolean closeRequested;

    // Bytes written to the socket; updated by the loop under netOutLock
    private volatile long socketBytesWritten;

    private boolean disconnectDelivered;

    // the peer's TLS close_notify has arrived
    private volatile boolean closeNotifyReceived;

    // Write-completion callback for backpressure support.
    // Invoked on the SelectorLoop thread after netOut has been fully drained.
    private Runnable writeCompleteCallback;

    private boolean readPaused;

    private int bufferSize;

    // -- TLS state --

    private boolean secure;
    private final HandshakeConfig config;
    private final Tls12HandshakeConfig config12;
    private final TlsVersion tlsVersionPolicy;
    private TlsRecordState tlsState;
    private Tls12RecordState tls12State;
    private NegotiatingTlsRecordState negotiatingTlsState;
    private long handshakeStartTime;

    // -- Transport-level establishment timeouts (server endpoints only) --
    // handshakeTimeout bounds TLS handshake completion; firstByteTimeout
    // bounds how long an established connection may stay silent before the
    // first inbound application data. Both defend every protocol against
    // slowloris / connect-and-stall file-descriptor exhaustion without the
    // protocol handler having to opt in.
    // The idle timeout: one timer, moved on when it fires, not one per read.
    // Starts from the listener's value when the connection is made; a
    // protocol may set its own with setIdleTimeout.
    private long idleTimeoutMs;
    private Endpoint.IdleHandler idleHandler;
    private TimerHandle idleTimerHandle;
    private long lastReadMs;
    private long lastWriteProgressMs;
    // Added to the clock by tests, to age a connection without waiting
    private long clockSkewMs;
    private TimerHandle handshakeTimeoutHandle;
    private TimerHandle firstByteTimeoutHandle;
    private final Runnable handshakeTimeoutRunnable = new Runnable() {
        @Override
        public void run() {
            onHandshakeTimeout();
        }
    };
    private final Runnable firstByteTimeoutRunnable = new Runnable() {
        @Override
        public void run() {
            onFirstByteTimeout();
        }
    };

    // -- PROXY protocol (server endpoints on a PROXY listener only) --
    // While proxyParser is non-null the connection is waiting for its PROXY
    // header: the protocol handler has not been connected, no establishment
    // timeouts are armed and the handler hears nothing, including of the
    // connection closing. Once the header is consumed the asserted addresses
    // replace the socket's in getRemoteAddress()/getLocalAddress().
    private ProxyProtocolParser proxyParser;
    private long proxyHeaderTimeoutMs;
    private TimerHandle proxyHeaderTimeoutHandle;
    private InetSocketAddress proxySource;
    private InetSocketAddress proxyDestination;
    private ProxyTlvs proxyTlvs;
    private final Runnable proxyHeaderTimeoutRunnable = new Runnable() {
        @Override
        public void run() {
            onProxyHeaderTimeout();
        }
    };

    // -- Lifecycle --

    private volatile boolean initialized;
    private volatile boolean closing;
    private volatile boolean outputDiscarded;
    private boolean clientMode;

    // -- Telemetry --

    private Trace trace;

    // -- Timestamps --

    private long timestampCreated;
    private long timestampLastActivity;
    private long timestampConnected;

    /**
     * Creates a TcpEndpoint for a plaintext connection.
     *
     * @param handler the protocol handler
     */
    public TcpEndpoint(ProtocolHandler handler) {
        this(handler, null, null, TlsVersion.TLS_1_3, false);
    }

    /**
     * Creates a TcpEndpoint with optional TLS 1.3.
     *
     * @param handler the protocol handler
     * @param config this endpoint's TLS configuration, or null for
     *               plaintext only
     * @param secure true if TLS should be active immediately
     */
    public TcpEndpoint(ProtocolHandler handler, HandshakeConfig config,
                       boolean secure) {
        this(handler, config, null, TlsVersion.TLS_1_3, secure);
    }

    /**
     * Creates a TcpEndpoint with TLS 1.2.
     *
     * @param handler the protocol handler
     * @param config12 this endpoint's TLS 1.2 configuration
     * @param secure true if TLS should be active immediately
     */
    public TcpEndpoint(ProtocolHandler handler, Tls12HandshakeConfig config12,
                       boolean secure) {
        this(handler, null, config12, TlsVersion.TLS_1_2, secure);
    }

    /**
     * Creates a TcpEndpoint with TLS version policy (negotiate, 1.3, or 1.2).
     */
    public TcpEndpoint(ProtocolHandler handler, HandshakeConfig config,
                       Tls12HandshakeConfig config12, TlsVersion tlsVersionPolicy,
                       boolean secure) {
        if (handler == null) {
            throw new NullPointerException("handler");
        }
        this.handler = handler;
        this.tlsVersionPolicy = (tlsVersionPolicy != null) ? tlsVersionPolicy : TlsVersion.NEGOTIATE;
        if (this.tlsVersionPolicy == TlsVersion.TLS_1_2) {
            this.config = null;
            this.config12 = config12;
        } else if (this.tlsVersionPolicy == TlsVersion.TLS_1_3) {
            this.config = config;
            this.config12 = null;
        } else {
            this.config = config;
            this.config12 = config12;
        }
        this.secure = secure;
        this.timestampCreated = System.currentTimeMillis();
        this.timestampLastActivity = this.timestampCreated;
    }

    // -- Initialization (called by TcpTransportFactory) --

    /**
     * Sets the transport factory that created this endpoint.
     */
    void setFactory(TransportFactory factory) {
        this.factory = factory;
    }

    /**
     * Returns the transport factory that created this endpoint, if any.
     *
     * @return the factory, or null
     */
    public TransportFactory getTransportFactory() {
        return factory;
    }

    /**
     * Sets the underlying socket channel.
     *
     * @param channel the socket channel
     */
    public void setChannel(SocketChannel channel) {
        this.channel = channel;
    }

    /**
     * Transfers the open socket channel to another {@link SelectorLoop}
     * registration without closing it. Used when a short-lived outbound
     * connect endpoint only establishes TCP (e.g. FTP active-mode data).
     *
     * @return the channel, or null if none was attached
     */
    public SocketChannel takeSocketChannelForHandoff() {
        SocketChannel ch = channel;
        if (ch == null) {
            return null;
        }
        channel = null;
        closing = true;
        if (key != null) {
            key.cancel();
            key = null;
        }
        cancelHandshakeTimeout();
        cancelFirstByteTimeout();
        cancelProxyHeaderTimeout();
        cancelIdleTimeout();
        cancelPartialInputTimeout();
        releaseBuffers();
        if (clientMode && selectorLoop != null) {
            Gumdrop gumdrop = selectorLoop.getGumdrop();
            if (gumdrop != null) {
                gumdrop.removeChannelHandler(this);
            }
        }
        return ch;
    }

    /**
     * Sets whether this is a client-initiated endpoint.
     */
    void setClientMode(boolean clientMode) {
        this.clientMode = clientMode;
    }

    /**
     * Returns whether this endpoint initiated the TCP connection (client).
     */
    public boolean isClientMode() {
        return clientMode;
    }

    /**
     * When {@code gumdrop.integration.log.level} is {@code FINE} or finer,
     * client TLS close/send paths log extra detail for integration debugging.
     */
    public static boolean integrationTlsTraceEnabled() {
        String prop = System.getProperty("gumdrop.integration.log.level");
        if (prop == null || prop.isEmpty()) {
            return false;
        }
        try {
            return Level.parse(prop.trim().toUpperCase(Locale.ROOT)).intValue()
                    <= Level.FINE.intValue();
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * Logs a formatted TLS trace line for client connections during integration runs.
     */
    void logIntegrationClientTls(Level level, String pattern, Object... args) {
        if (!clientMode || !integrationTlsTraceEnabled()) {
            return;
        }
        if (LOGGER.isLoggable(level)) {
            LOGGER.log(level, MessageFormat.format(pattern, args));
        }
    }

    /**
     * Associates this server endpoint with the listener that accepted it, so
     * that {@link Listener#connectionClosed(SocketAddress)} is invoked exactly
     * once when the connection closes. The remote address is captured here
     * because it is no longer retrievable once the channel has been closed.
     *
     * @param listener the accepting listener
     * @param remoteAddress the remote address at accept time
     */
    void setListener(Listener listener, SocketAddress remoteAddress) {
        this.listener = listener;
        this.admissionAddress = remoteAddress;
    }

    /**
     * Makes this server endpoint wait for a PROXY protocol header before
     * anything else happens: the following {@link #connected()} only arms
     * the header deadline, and the protocol handler is connected (and TLS
     * begins) once the header has been consumed. Called by the accept loop
     * before {@link #connected()} for a listener with PROXY protocol on.
     *
     * @param timeoutMs how long to wait for the complete header
     */
    void requireProxyHeader(long timeoutMs) {
        proxyParser = new ProxyProtocolParser();
        proxyHeaderTimeoutMs = timeoutMs;
    }

    /**
     * Initialises the endpoint after the channel has been set.
     *
     * @throws IOException if initialisation fails
     */
    public void init() throws IOException {
        if (channel == null) {
            bufferSize = DEFAULT_BUFFER_SIZE;
            netIn = DirectByteBufferPool.acquire(bufferSize);
            netOut = DirectByteBufferPool.acquire(bufferSize);
            initialized = true;
            timestampConnected = System.currentTimeMillis();
            return;
        }

        // channel.socket() has no legacy java.net.Socket view for a UNIX
        // domain socket channel (StandardProtocolFamily.UNIX) -- the JDK
        // throws UnsupportedOperationException rather than returning one,
        // since java.net.Socket is inherently an AF_INET/AF_INET6
        // abstraction. TCP_NODELAY (Nagle's algorithm) and a TCP receive
        // buffer size are both meaningless for a UNIX domain socket, so
        // skip this tuning entirely rather than trying to detect the
        // address family in advance -- the family isn't reliably knowable
        // here anyway for a not-yet-connected client-mode channel.
        Socket socket;
        try {
            socket = channel.socket();
            socket.setTcpNoDelay(true);
        } catch (UnsupportedOperationException e) {
            socket = null;
        }

        if ((config == null && config12 == null) || !secure) {
            bufferSize = (socket != null)
                    ? Math.max(DEFAULT_BUFFER_SIZE, socket.getReceiveBufferSize())
                    : DEFAULT_BUFFER_SIZE;
            timestampConnected = System.currentTimeMillis();
        }

        if (secure && tlsVersionPolicy == TlsVersion.NEGOTIATE && config != null && config12 != null) {
            handshakeStartTime = System.currentTimeMillis();
            negotiatingTlsState = new NegotiatingTlsRecordState(
                    config, config12, tlsVersionPolicy, this, this, clientMode);
            bufferSize = negotiatingTlsState.getBufferSize();
        } else if (secure && config != null) {
            handshakeStartTime = System.currentTimeMillis();
            tlsState = new TlsRecordState(config, this, this);
            bufferSize = tlsState.getBufferSize();
        } else if (secure && config12 != null) {
            handshakeStartTime = System.currentTimeMillis();
            tls12State = new Tls12RecordState(config12, this, this);
            bufferSize = tls12State.getBufferSize();
        }

        netIn = DirectByteBufferPool.acquire(bufferSize);
        netOut = DirectByteBufferPool.acquire(bufferSize);

        initialized = true;
        updateLastActivity();
    }

    // -- Endpoint implementation --

    @Override
    public void send(ByteBuffer data) {
        if (data == null) {
            close();
            return;
        }
        if (channel != null && !channel.isOpen()) {
            if (LOGGER.isLoggable(Level.FINE)) {
                String message = Gumdrop.L10N.getString("err.channel_closed");
                message = MessageFormat.format(message, channel);
                LOGGER.fine(message);
            }
            return;
        }
        updateLastActivity();
        if (negotiatingTlsState != null) {
            negotiatingTlsState.wrap(data);
        } else if (tlsState != null) {
            tlsState.wrap(data);
        } else if (tls12State != null) {
            tls12State.wrap(data);
        } else {
            appendToNetOut(data);
        }
    }

    @Override
    public boolean isOpen() {
        return channel != null && channel.isOpen() && !closing;
    }

    @Override
    public boolean isClosing() {
        return closing;
    }

    @Override
    public void close() {
        if (closing) {
            return;
        }
        logIntegrationClientTls(Level.INFO,
                "client TcpEndpoint.close netOutPending={0} remote={1}",
                pendingNetOutBytes(), getRemoteAddress());
        closing = true;
        closeRequested = true;
        if (negotiatingTlsState != null) {
            negotiatingTlsState.closeOutbound();
        } else if (tlsState != null) {
            tlsState.closeOutbound();
        } else if (tls12State != null) {
            tls12State.closeOutbound();
        }
        if (selectorLoop != null) {
            selectorLoop.requestWrite(this);
        }
    }

    @Override
    public void abort() {
        closing = true;
        closeRequested = true;
        doClose();
    }

    @Override
    public void closeWhenOutboundIdle() {
        if (closing) {
            return;
        }
        logIntegrationClientTls(Level.INFO,
                "client TcpEndpoint.closeWhenOutboundIdle netOutPending={0} remote={1}",
                pendingNetOutBytes(), getRemoteAddress());
        onWriteReady(new Runnable() {
            @Override
            public void run() {
                if (!closing) {
                    close();
                }
            }
        });
        if (selectorLoop != null) {
            selectorLoop.requestWrite(this);
        }
    }

    /**
     * Closes this endpoint because its loop is shutting down; runs on the
     * loop thread. Orderly: stops reading, then closes as {@link #close()}
     * does, so queued output and the TLS {@code close_notify} are flushed
     * before the socket goes. Abort, or an endpoint that cannot flush
     * (never registered, or still connecting): releases the socket now.
     */
    @Override
    public void closeForShutdown(boolean orderly) {
        SelectionKey k = key;
        boolean canFlush = orderly && k != null && channel != null
                && channel.isConnected();
        if (!canFlush) {
            closing = true;
            closeRequested = true;
            doClose();
            return;
        }
        if (closing) {
            // A close is already waiting for its output to drain; the
            // loop's hard deadline bounds it.
            return;
        }
        try {
            if (k.isValid()) {
                k.interestOps(k.interestOps() & ~SelectionKey.OP_READ);
            }
        } catch (CancelledKeyException e) {
            // closed concurrently; close() below finds nothing to flush
        }
        close();
    }

    @Override
    public SocketAddress getLocalAddress() {
        if (proxyDestination != null) {
            return proxyDestination;
        }
        if (channel == null) {
            return new java.net.InetSocketAddress("localhost", 0);
        }
        return channel.socket().getLocalSocketAddress();
    }

    @Override
    public SocketAddress getRemoteAddress() {
        if (proxySource != null) {
            return proxySource;
        }
        return getTransportPeerAddress();
    }

    @Override
    public SocketAddress getTransportPeerAddress() {
        if (channel == null) {
            return new java.net.InetSocketAddress("unknown", 0);
        }
        return channel.socket().getRemoteSocketAddress();
    }

    @Override
    public ProxyTlvs getProxyTlvs() {
        return proxyTlvs;
    }

    @Override
    public boolean isSecure() {
        return secure;
    }

    @Override
    public SecurityInfo getSecurityInfo() {
        if (!secure) {
            return NullSecurityInfo.INSTANCE;
        }
        if (negotiatingTlsState != null) {
            if (negotiatingTlsState.isTls13Active()) {
                return new HandshakeSecurityInfo(
                        negotiatingTlsState.getActiveTls13Engine(), config, handshakeStartTime);
            }
            return new Tls12SecurityInfo(
                    negotiatingTlsState.getActiveTls12Engine(), config12, handshakeStartTime);
        }
        if (config != null) {
            return new HandshakeSecurityInfo(tlsState.getEngine(), config, handshakeStartTime);
        }
        if (config12 != null) {
            return new Tls12SecurityInfo(tls12State.getEngine(), config12, handshakeStartTime);
        }
        return NullSecurityInfo.INSTANCE;
    }

    /**
     * Sets the name the peer of a later {@link #startTLS} must prove, when it
     * is not the host this client connected to; a tunnel through a proxy is
     * such a case. Call it before TLS starts.
     *
     * @param name the host name or address literal of the peer
     */
    public void setTlsPeerName(String name) {
        if (config != null) {
            config.setServerName(name);
        }
        if (config12 != null) {
            config12.setServerName(name);
        }
    }

    @Override
    public void startTLS() throws IOException {
        if (config == null && config12 == null) {
            throw new IOException("No TLS configuration available for STARTTLS");
        }
        if (negotiatingTlsState != null || tlsState != null || tls12State != null) {
            throw new IOException("TLS state already initialised");
        }
        if (secure) {
            throw new IOException("Endpoint is already secure");
        }
        if (deliveringPlaintext && netIn != null) {
            // Whatever followed the command that started TLS in the same
            // read was not protected by it, and may have been put there by
            // someone else: it is dropped, not parsed as if it were
            // (RFC 3207 section 4.2, RFC 4217, CVE-2011-0411)
            netIn.limit(netIn.position());
        }
        secure = true;
        handshakeStartTime = System.currentTimeMillis();
        if (tlsVersionPolicy == TlsVersion.NEGOTIATE && config != null && config12 != null) {
            negotiatingTlsState = new NegotiatingTlsRecordState(
                    config, config12, tlsVersionPolicy, this, this, clientMode);
            bufferSize = negotiatingTlsState.getBufferSize();
        } else if (config != null) {
            tlsState = new TlsRecordState(config, this, this);
            bufferSize = tlsState.getBufferSize();
        } else {
            tls12State = new Tls12RecordState(config12, this, this);
            bufferSize = tls12State.getBufferSize();
        }
        // For an in-band upgrade (STARTTLS/STLS) the client must drive the
        // handshake by emitting the ClientHello. At OP_CONNECT time
        // tlsState/tls12State did not yet exist, so SelectorLoop's
        // initiateClientTLSHandshake() was a no-op; kick it off now.
        // Servers wait for the ClientHello to arrive via the normal read path.
        if (clientMode) {
            if (negotiatingTlsState != null) {
                negotiatingTlsState.startClientHandshake();
            } else if (tlsState != null) {
                tlsState.startClientHandshake();
            } else {
                tls12State.startClientHandshake();
            }
        }
        // Bound the in-band upgrade handshake the same way as implicit TLS.
        armHandshakeTimeout();
    }

    @Override
    public SelectorLoop getSelectorLoop() {
        return selectorLoop;
    }

    @Override
    public void execute(Runnable task) {
        selectorLoop.invokeLater(task);
    }

    @Override
    public TimerHandle scheduleTimer(long delayMs, Runnable callback) {
        return selectorLoop.getTimer().schedule(this, delayMs, callback);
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
     * <p>The factory's configuration, else the loop's, else one of this
     * endpoint's own for an endpoint outside any runtime, as in tests.
     */
    @Override
    public TelemetryConfig getTelemetryConfig() {
        TelemetryConfig telemetry = factory != null ? factory.getTelemetryConfig() : null;
        if (telemetry != null) {
            return telemetry;
        }
        SelectorLoop loop = selectorLoop;
        if (loop != null) {
            return loop.getTelemetryConfig();
        }
        synchronized (telemetryLock) {
            if (standaloneTelemetry == null) {
                standaloneTelemetry = new TelemetryConfig();
            }
            return standaloneTelemetry;
        }
    }

    private EventLogger events() {
        return getTelemetryConfig().getLogger(TcpEndpoint.class, L10N);
    }

    // -- Flow control --

    @Override
    public void pauseRead() {
        if (readPaused) {
            return;
        }
        readPaused = true;
        if (selectorLoop != null) {
            selectorLoop.cancelRead(this);
        }
    }

    @Override
    public void resumeRead() {
        if (!readPaused) {
            return;
        }
        readPaused = false;
        if (selectorLoop != null) {
            selectorLoop.requestRead(this);
        }
    }

    @Override
    public void onWriteReady(Runnable callback) {
        this.writeCompleteCallback = callback;
    }

    @Override
    public int pendingWriteBytes() {
        return pendingNetOutBytes();
    }

    /**
     * Returns whether reading is currently paused on this endpoint.
     *
     * @return true if pauseRead has been called without a matching resumeRead
     */
    public boolean isReadPaused() {
        return readPaused;
    }

    // -- ChannelHandler implementation --

    @Override
    public Type getChannelType() {
        return Type.TCP;
    }

    @Override
    public SelectionKey getSelectionKey() {
        return key;
    }

    @Override
    public void setSelectionKey(SelectionKey key) {
        this.key = key;
    }

    @Override
    public void setSelectorLoop(SelectorLoop loop) {
        this.selectorLoop = loop;
        if (loop != null && netOut != null && netOut.position() > 0) {
            loop.requestWrite(this);
        }
    }

    // -- Package-private methods called by SelectorLoop --

    ByteBuffer getNetOut() {
        return netOut;
    }

    /**
     * Encrypts any application data held back so that what was sent in one
     * go leaves in as few TLS records as possible. The selector loop calls
     * this before it writes.
     */
    void flushOutbound() {
        if (negotiatingTlsState != null) {
            negotiatingTlsState.flushCorked();
        } else if (tlsState != null) {
            tlsState.flushCorked();
        } else if (tls12State != null) {
            tls12State.flushCorked();
        }
    }

    boolean hasPendingWrite() {
        return (netOut != null && netOut.position() > 0) || closeRequested;
    }

    @Override
    public long writtenBytes() {
        return socketBytesWritten;
    }

    void socketBytesWritten(int count) {
        socketBytesWritten += count;
        if (count > 0) {
            lastWriteProgressMs = clockMs();
        }
    }

    private int pendingNetOutBytes() {
        synchronized (netOutLock) {
            return netOut != null ? netOut.position() : 0;
        }
    }

    /**
     * Sets the callback to be invoked when the write buffer has been
     * fully drained by the SelectorLoop.
     *
     * <p>The callback runs on the SelectorLoop thread, so it is safe to
     * perform further I/O operations from within it.  Only one callback
     * may be registered at a time; setting a new one replaces the
     * previous one.
     *
     * @param callback the callback, or null to clear
     */
    public void setWriteCompleteCallback(Runnable callback) {
        this.writeCompleteCallback = callback;
    }

    /**
     * Returns the current write-complete callback, or null if none is set.
     */
    public Runnable getWriteCompleteCallback() {
        return writeCompleteCallback;
    }

    /**
     * Called by SelectorLoop after copying data into netIn.
     */
    final void processInbound() {
        updateLastActivity();
        lastReadMs = clockMs();
        if (proxyParser != null && !consumeProxyHeader()) {
            return;
        }
        if (negotiatingTlsState != null) {
            negotiatingTlsState.unwrap();
        } else if (tlsState != null) {
            tlsState.unwrap();
        } else if (tls12State != null) {
            tls12State.unwrap();
        } else {
            // First plaintext bytes have arrived: the connection is no longer
            // silent, so release the first-byte establishment timeout.
            cancelFirstByteTimeout();
            if (LOGGER.isLoggable(Level.FINEST)) {
                String message = Gumdrop.L10N.getString("info.received_plaintext");
                message = MessageFormat.format(message,
                        netIn.remaining(),
                        channel.socket().getRemoteSocketAddress());
                LOGGER.finest(message);
            }
            deliveringPlaintext = true;
            try {
                handler.receive(netIn);
            } finally {
                deliveringPlaintext = false;
            }
            netIn.compact();
            notePartialInput(netIn.position() > 0);
        }
    }

    // Whether the handler is being given plaintext from netIn: a call to
    // startTLS() now comes from a command in that very input
    private boolean deliveringPlaintext;

    /**
     * Feeds the start of {@link #netIn} to the PROXY header parser. Returns
     * true when the header is complete and the connection has been
     * released to its protocol handler (or TLS) with whatever followed the
     * header still in {@link #netIn}; false when more input is needed or the
     * connection was closed.
     */
    private boolean consumeProxyHeader() {
        boolean complete;
        try {
            complete = proxyParser.receive(netIn);
        } catch (IOException e) {
            events().warn("log.proxy_header_rejected")
                    .attr("peer", String.valueOf(getTransportPeerAddress()))
                    .attr("reason", e.getMessage()).emit();
            close();
            return false;
        }
        if (!complete) {
            netIn.compact();
            return false;
        }
        cancelProxyHeaderTimeout();
        proxySource = proxyParser.getSource();
        proxyDestination = proxyParser.getDestination();
        proxyTlvs = proxyParser.getTlvs();
        proxyParser = null;
        connected();
        if (closing || netIn == null) {
            return false;
        }
        if (!netIn.hasRemaining()) {
            netIn.compact();
            return false;
        }
        return true;
    }

    private void cancelProxyHeaderTimeout() {
        TimerHandle h = proxyHeaderTimeoutHandle;
        if (h != null) {
            proxyHeaderTimeoutHandle = null;
            h.cancel();
        }
    }

    private void onProxyHeaderTimeout() {
        if (closing || proxyParser == null) {
            return;
        }
        events().warn("log.proxy_header_timeout")
                .attr("peer", String.valueOf(getTransportPeerAddress()))
                .attr("timeout_ms", proxyHeaderTimeoutMs).emit();
        close();
    }

    /**
     * Prepares {@link #netIn} for a direct read from the socket channel,
     * avoiding an intermediate scratch buffer and the extra copy it implies.
     *
     * <p>The buffer is returned in write mode. When it is nearly full because
     * the handler has not yet consumed everything, it is grown (doubling,
     * bounded by the configured {@code maxNetInSize}) so a single read can
     * still pull a useful chunk. If the buffer is full and cannot grow within
     * that limit, an {@link IOException} is thrown so the connection is closed
     * gracefully instead of spinning on zero-length reads.
     *
     * @return {@link #netIn}, in write mode, with room to read into
     * @throws IOException if the input buffer would exceed its maximum size
     */
    final ByteBuffer prepareNetInForRead() throws IOException {
        if (netIn.remaining() >= DEFAULT_BUFFER_SIZE) {
            return netIn;
        }
        int maxSize = factory != null ? factory.getMaxNetInSize() : 0;
        int desiredCapacity = netIn.capacity() * 2;
        if (maxSize > 0 && desiredCapacity > maxSize) {
            desiredCapacity = maxSize;
        }
        if (desiredCapacity > netIn.capacity()) {
            ByteBuffer newBuf = DirectByteBufferPool.acquire(desiredCapacity);
            netIn.flip();
            newBuf.put(netIn);
            DirectByteBufferPool.release(netIn);
            netIn = newBuf;
        }
        if (netIn.remaining() == 0) {
            throw new IOException("Network input buffer exceeded maximum size ("
                    + maxSize + " bytes)");
        }
        return netIn;
    }

    final void appendToNetOut(ByteBuffer data) {
        boolean overflow = false;
        synchronized (netOutLock) {
            if (netOut == null || outputDiscarded) {
                // Connection is closing/closed; drop outbound data. The
                // buffer has already been released to the pool by doClose(),
                // or output has overflowed and nothing more may follow it.
                return;
            }
            int needed = data.remaining();
            int available = netOut.remaining();

            if (needed > available) {
                int required = netOut.position() + needed;
                int cap = getMaxNetOutSize();
                if (cap > 0 && required > cap) {
                    // The peer is not draining and we would have to buffer more
                    // than the configured ceiling off-heap. Refuse and close
                    // rather than growing without bound toward OOM.
                    overflow = true;
                } else {
                    int desired = Math.max(netOut.capacity() * 2, required);
                    if (cap > 0 && desired > cap) {
                        desired = cap;
                    }
                    ByteBuffer newBuf = DirectByteBufferPool.acquire(desired);
                    netOut.flip();
                    newBuf.put(netOut);
                    DirectByteBufferPool.release(netOut);
                    netOut = newBuf;
                }
            }
            if (!overflow) {
                netOut.put(data);
            }
        }
        if (overflow) {
            handleNetOutOverflow();
            return;
        }
        if (selectorLoop != null) {
            selectorLoop.requestWrite(this);
        }
    }

    /**
     * Returns the configured maximum outbound buffer size, or 0 if unlimited.
     * Package-private so {@link TlsRecordState} can enforce the same
     * ceiling on the encrypted output path.
     */
    int getMaxNetOutSize() {
        return factory != null ? factory.getMaxNetOutSize() : 0;
    }

    /**
     * Handles an outbound-buffer overflow: the peer is not reading fast enough
     * to keep the pending write buffer under its ceiling. Logs and closes the
     * connection. Called outside {@link #netOutLock}.
     */
    private void handleNetOutOverflow() {
        events().warn("warn.outbound_buffer_overflow")
                .attr("max_bytes", getMaxNetOutSize())
                .attr("peer", String.valueOf(getRemoteAddress())).emit();
        discardOutput();
        close();
    }

    /**
     * Abandons the output of a connection that has had to drop some of it.
     * Nothing queued or written afterwards is sent, so that no end marker
     * can follow the gap, and the connection is reset rather than ended, so
     * that the peer does not take what it has for all there was.
     */
    void discardOutput() {
        synchronized (netOutLock) {
            outputDiscarded = true;
            if (netOut != null) {
                netOut.clear();
            }
        }
        if (channel != null && channel.isOpen()) {
            try {
                channel.setOption(StandardSocketOptions.SO_LINGER, Integer.valueOf(0));
            } catch (IOException e) {
                // the close that follows is then an ordinary one
                LOGGER.log(Level.FINE, e.getMessage(), e);
            }
        }
    }

    boolean isOutputDiscarded() {
        return outputDiscarded;
    }

    // The handshake offloads of this endpoint's TLS states (at most one for
    // each TLS version that may be negotiated), and an end of stream that
    // is waiting for them: see handleEOF.
    private final List<TlsHandshakeAsyncOffload> tlsHandshakeOffloads =
            new ArrayList<TlsHandshakeAsyncOffload>(2);
    private boolean eofPending;

    void addTlsHandshakeOffload(TlsHandshakeAsyncOffload offload) {
        tlsHandshakeOffloads.add(offload);
    }

    private boolean tlsHandshakeWorkInFlight() {
        for (int i = 0; i < tlsHandshakeOffloads.size(); i++) {
            if (tlsHandshakeOffloads.get(i).isBusy()) {
                return true;
            }
        }
        return false;
    }

    /** Called on the loop thread when a batch of offloaded handshake work has finished. */
    void tlsHandshakeWorkIdle() {
        if (eofPending && !tlsHandshakeWorkInFlight()) {
            eofPending = false;
            handleEOF();
        }
    }

    void handleEOF() {
        if (tlsHandshakeWorkInFlight()) {
            // While a handshake message is being processed on a crypto
            // thread, the records that followed it wait to be parsed. The
            // peer may already have sent everything and closed: tearing the
            // connection down now would lose what it sent. Stop reading (the
            // socket would otherwise report end of stream continuously) and
            // finish when those records have been delivered.
            eofPending = true;
            SelectionKey k = key;
            if (k != null && k.isValid()) {
                try {
                    k.interestOps(k.interestOps() & ~SelectionKey.OP_READ);
                } catch (CancelledKeyException e) {
                    // already closed
                }
            }
            return;
        }
        try {
            deliverDisconnected();
        } finally {
            try {
                endTrace();
            } finally {
                doClose();
            }
        }
    }

    void handleReadError(IOException e) {
        try {
            String msg = e.getMessage();
            ErrorCategory category = ErrorCategory.IO_ERROR;
            if (msg != null && (msg.contains("reset") ||
                    msg.contains("Broken pipe"))) {
                category = ErrorCategory.CONNECTION_LOST;
                if (LOGGER.isLoggable(Level.FINE)) {
                    Object sa = channel.socket().getRemoteSocketAddress();
                    LOGGER.fine(MessageFormat.format(L10N.getString("log.client_disconnected_0"), sa));
                }
            } else if (LOGGER.isLoggable(Level.WARNING)) {
                events().warn("err.read")
                        .attr("peer", String.valueOf(channel.socket().getRemoteSocketAddress()))
                        .thrown(e).emit();
            }
            if (trace != null && trace.getRootSpan() != null) {
                trace.getRootSpan().recordException(e, category);
            }
            deliverError(e);
        } finally {
            try {
                endTrace();
            } finally {
                doClose();
            }
        }
    }

    void handleWriteError(IOException e) {
        try {
            String msg = e.getMessage();
            ErrorCategory category = ErrorCategory.IO_ERROR;
            if (msg != null && (msg.contains("Broken pipe") ||
                    msg.contains("reset"))) {
                category = ErrorCategory.CONNECTION_LOST;
                if (LOGGER.isLoggable(Level.FINE)) {
                    Object sa = channel.socket().getRemoteSocketAddress();
                    LOGGER.fine(MessageFormat.format(L10N.getString("log.client_disconnected_0_1"), sa));
                }
            } else if (LOGGER.isLoggable(Level.WARNING)) {
                events().warn("err.write")
                        .attr("peer", String.valueOf(channel.socket().getRemoteSocketAddress()))
                        .thrown(e).emit();
            }
            if (trace != null && trace.getRootSpan() != null) {
                trace.getRootSpan().recordException(e, category);
            }
            deliverError(e);
        } finally {
            try {
                endTrace();
            } finally {
                doClose();
            }
        }
    }

    void handleConnectError(IOException e) {
        try {
            if (trace != null && trace.getRootSpan() != null) {
                ErrorCategory category = ErrorCategory.fromException(e);
                if (category == ErrorCategory.INTERNAL_ERROR ||
                        category == ErrorCategory.UNKNOWN) {
                    category = ErrorCategory.CONNECTION_ERROR;
                }
                trace.getRootSpan().recordException(e, category);
            }
            deliverError(e);
        } finally {
            try {
                endTrace();
            } finally {
                doClose();
            }
        }
    }

    /**
     * Called by {@link SelectorLoop} when dispatching this endpoint's I/O
     * throws an unchecked exception. Surfaces the failure to the protocol
     * handler and tears the connection down so the worker loop can continue
     * serving other registrations.
     */
    void handleDispatchError(Exception e) {
        try {
            events().warn("log.tcp_dispatch_error")
                    .attr("peer", channel != null
                            ? String.valueOf(channel.socket().getRemoteSocketAddress()) : null)
                    .thrown(e).emit();
            if (trace != null && trace.getRootSpan() != null) {
                trace.getRootSpan().recordException(e,
                        ErrorCategory.INTERNAL_ERROR);
            }
            deliverError(e);
        } finally {
            try {
                endTrace();
            } finally {
                doClose();
            }
        }
    }

    /**
     * Called by SelectorLoop when OP_CONNECT completes.
     */
    void connected() {
        if (proxyParser != null) {
            // Waiting for the PROXY header: nothing is connected, and no
            // other timeout runs, until it has been read.
            if (proxyHeaderTimeoutMs > 0 && proxyHeaderTimeoutHandle == null) {
                proxyHeaderTimeoutHandle = scheduleTimer(
                        proxyHeaderTimeoutMs, proxyHeaderTimeoutRunnable);
            }
            return;
        }
        // Arm establishment timeouts for server endpoints. Secure endpoints
        // first bound the handshake; plaintext endpoints bound the wait for
        // the first inbound bytes. Client endpoints (listener == null) manage
        // their own timeouts.
        if (secure) {
            armHandshakeTimeout();
        } else {
            armFirstByteTimeout();
        }
        if (listener != null) {
            // the listener's idle timeout, until the protocol sets another
            setIdleTimeout(listener.getIdleTimeoutMs(), null);
        }
        handler.connected(this);
    }

    // -- Idle timeout --

    private long clockMs() {
        return System.nanoTime() / 1000000L + clockSkewMs;
    }

    /** Package-private, only ever called by tests. */
    void advanceClockForTesting(long ms) {
        clockSkewMs += ms;
    }

    @Override
    public void setIdleTimeout(long timeoutMs, Endpoint.IdleHandler handler) {
        cancelIdleTimeout();
        idleTimeoutMs = timeoutMs;
        idleHandler = handler;
        if (timeoutMs <= 0 || closing) {
            return;
        }
        long now = clockMs();
        lastReadMs = now;
        lastWriteProgressMs = now;
        idleTimerHandle = scheduleTimer(timeoutMs, idleCheckRunnable);
    }

    @Override
    public void touchIdle() {
        long now = clockMs();
        lastReadMs = now;
        lastWriteProgressMs = now;
    }

    private final Runnable idleCheckRunnable = new Runnable() {
        @Override
        public void run() {
            checkIdle();
        }
    };

    private void cancelIdleTimeout() {
        TimerHandle h = idleTimerHandle;
        if (h != null) {
            idleTimerHandle = null;
            h.cancel();
        }
    }

    /** Runs when the idle timer fires; package-private for tests. */
    void checkIdle() {
        idleTimerHandle = null;
        if (closing || idleTimeoutMs <= 0) {
            return;
        }
        Endpoint.IdleHandler h = idleHandler;
        long now = clockMs();
        if (h != null && h.isBusy()) {
            lastReadMs = now;
            lastWriteProgressMs = now;
        }
        long last = lastReadMs;
        if ((h == null || h.countsWrites()) && lastWriteProgressMs > last) {
            last = lastWriteProgressMs;
        }
        long remaining = last + idleTimeoutMs - now;
        if (remaining > 0) {
            idleTimerHandle = scheduleTimer(remaining, idleCheckRunnable);
            return;
        }
        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(MessageFormat.format(
                    Gumdrop.L10N.getString("log.idle_timeout"),
                    idleTimeoutMs, getRemoteAddress()));
        }
        expire(h);
    }

    private void expire(Endpoint.IdleHandler h) {
        if (h != null) {
            h.idleExpired();
        } else if (pendingNetOutBytes() > 0) {
            // not reading what it was sent: close() would wait for it
            abort();
        } else {
            close();
        }
    }

    // -- Partial input timeout --
    //
    // Input that the handler has left unconsumed is the start of a token (a
    // command line, a frame) that has not been completed. The listener's
    // read timeout bounds how long that may go on, counted from the first
    // byte of it and not moved by the bytes that follow, so a client that
    // sends a command a byte at a time cannot hold the connection with it
    // however often it writes (the idle timeout is moved by every read).

    private long partialSinceMs;
    private TimerHandle partialInputHandle;

    private final Runnable partialInputRunnable = new Runnable() {
        @Override
        public void run() {
            checkPartialInput();
        }
    };

    private void notePartialInput(boolean leftover) {
        if (!leftover) {
            cancelPartialInputTimeout();
            return;
        }
        if (partialSinceMs != 0L || closing || listener == null) {
            return;
        }
        long t = listener.getReadTimeoutMs();
        if (t > 0) {
            partialSinceMs = clockMs();
            partialInputHandle = scheduleTimer(t, partialInputRunnable);
        }
    }

    private void cancelPartialInputTimeout() {
        partialSinceMs = 0L;
        TimerHandle h = partialInputHandle;
        if (h != null) {
            partialInputHandle = null;
            h.cancel();
        }
    }

    /** Runs when the partial input timer fires; package-private for tests. */
    void checkPartialInput() {
        partialInputHandle = null;
        if (closing || partialSinceMs == 0L || listener == null) {
            return;
        }
        long t = listener.getReadTimeoutMs();
        Endpoint.IdleHandler h = idleHandler;
        long now = clockMs();
        if (t <= 0) {
            partialSinceMs = 0L;
            return;
        }
        if (readPaused || (h != null && h.isBusy())) {
            // not reading, or not waiting on the peer: not the peer's fault
            partialSinceMs = now;
        }
        long remaining = partialSinceMs + t - now;
        if (remaining > 0) {
            partialInputHandle = scheduleTimer(remaining, partialInputRunnable);
            return;
        }
        partialSinceMs = 0L;
        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(MessageFormat.format(
                    Gumdrop.L10N.getString("log.partial_input_timeout"),
                    t, getRemoteAddress()));
        }
        expire(h);
    }

    private void armHandshakeTimeout() {
        if (listener == null) {
            return;
        }
        long t = listener.getConnectionTimeoutMs();
        if (t > 0 && handshakeTimeoutHandle == null) {
            handshakeTimeoutHandle = scheduleTimer(t, handshakeTimeoutRunnable);
        }
    }

    private void armFirstByteTimeout() {
        if (listener == null) {
            return;
        }
        long t = listener.getReadTimeoutMs();
        if (t > 0 && firstByteTimeoutHandle == null) {
            firstByteTimeoutHandle = scheduleTimer(t, firstByteTimeoutRunnable);
        }
    }

    private void cancelHandshakeTimeout() {
        TimerHandle h = handshakeTimeoutHandle;
        if (h != null) {
            handshakeTimeoutHandle = null;
            h.cancel();
        }
    }

    private void cancelFirstByteTimeout() {
        TimerHandle h = firstByteTimeoutHandle;
        if (h != null) {
            firstByteTimeoutHandle = null;
            h.cancel();
        }
    }

    private void onHandshakeTimeout() {
        if (closing) {
            return;
        }
        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(MessageFormat.format(L10N.getString("log.tls_handshake_timeout_after_0_ms_closing_1"), (listener != null ? listener.getConnectionTimeoutMs() : 0), getRemoteAddress()));
        }
        close();
    }

    private void onFirstByteTimeout() {
        if (closing) {
            return;
        }
        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(MessageFormat.format(L10N.getString("log.read_timeout_waiting_for_first_data_after_0_ms_c"), (listener != null ? listener.getReadTimeoutMs() : 0), getRemoteAddress()));
        }
        close();
    }

    /**
     * Initiates the TLS handshake for client connections.
     */
    void initiateClientTLSHandshake() {
        if (!clientMode) {
            return;
        }
        if (negotiatingTlsState != null) {
            negotiatingTlsState.startClientHandshake();
        } else if (tlsState != null) {
            tlsState.startClientHandshake();
        } else if (tls12State != null) {
            tls12State.startClientHandshake();
        }
    }

    private void deliverError(Exception e) {
        if (proxyParser != null) {
            return;
        }
        handler.error(e);
    }

    void deliverDisconnected() {
        if (disconnectDelivered) {
            return;
        }
        disconnectDelivered = true;
        if (proxyParser != null) {
            // never connected to the handler, so it has nothing to be told
            return;
        }
        try {
            handler.disconnected();
        } catch (Exception e) {
            events().warn("log.error_in_disconnected_handler").thrown(e).emit();
            if (trace != null && trace.getRootSpan() != null) {
                trace.getRootSpan().recordException(e);
            }
        }
    }

    void closeNotifyReceived() {
        closeNotifyReceived = true;
    }

    @Override
    public boolean isInputTruncated() {
        return isSecure() && !closeNotifyReceived;
    }

    void doClose() {
        deliverDisconnected();
        endTrace();
        try {
            if (channel != null) {
                channel.close();
            }
        } catch (IOException e) {
            events().warn("err.close").attr("what", "socket channel").thrown(e).emit();
        }
        if (key != null) {
            key.cancel();
        }
        cancelHandshakeTimeout();
        cancelFirstByteTimeout();
        cancelIdleTimeout();
        cancelPartialInputTimeout();
        releaseBuffers();
        releaseAdmission();
        if (clientMode && selectorLoop != null) {
            Gumdrop gumdrop = selectorLoop.getGumdrop();
            if (gumdrop != null) {
                gumdrop.removeChannelHandler(this);
            }
        }
    }

    /**
     * Releases this endpoint's admission accounting on the accepting listener.
     * Idempotent and thread-safe: only the first call notifies the listener,
     * so the connection counters stay balanced even though {@link #doClose}
     * may run more than once via distinct error paths.
     */
    private void releaseAdmission() {
        Listener l;
        SocketAddress addr;
        synchronized (admissionLock) {
            if (admissionReleased || listener == null) {
                return;
            }
            admissionReleased = true;
            l = listener;
            addr = admissionAddress;
        }
        l.connectionClosed(addr);
    }

    /**
     * Returns the pooled direct network buffers. Idempotent: the fields are
     * nulled so a second close (which can happen via multiple error paths)
     * does not release a buffer twice. netOut is released under netOutLock so
     * it cannot race with a concurrent {@link #appendToNetOut} or
     * {@link TlsRecordState#wrap} on another thread.
     */
    private void releaseBuffers() {
        ByteBuffer in = netIn;
        if (in != null) {
            netIn = null;
            DirectByteBufferPool.release(in);
        }
        synchronized (netOutLock) {
            ByteBuffer out = netOut;
            if (out != null) {
                netOut = null;
                DirectByteBufferPool.release(out);
            }
        }
    }

    private void endTrace() {
        if (trace != null) {
            trace.end();
        }
    }

    private void updateLastActivity() {
        timestampLastActivity = System.currentTimeMillis();
    }

    // -- TlsRecordState.Callback implementation --

    @Override
    public final void onApplicationData(ByteBuffer data) {
        // First decrypted application data: release the post-handshake
        // first-byte establishment timeout.
        cancelFirstByteTimeout();
        ByteBuffer input = data;
        if (tlsPendingIn != null) {
            // Bytes the handler left unconsumed from the previous record
            // come first, as with plaintext reads (ProtocolHandler.receive).
            input = ByteBuffer.allocate(tlsPendingIn.remaining() + data.remaining());
            input.put(tlsPendingIn);
            input.put(data);
            input.flip();
            tlsPendingIn = null;
        }
        handler.receive(input);
        notePartialInput(input.hasRemaining());
        if (input.hasRemaining()) {
            int maxSize = factory != null ? factory.getMaxNetInSize() : 0;
            if (maxSize > 0 && input.remaining() > maxSize) {
                handler.error(new IOException("Application input buffer exceeded maximum size ("
                        + maxSize + " bytes)"));
                return;
            }
            tlsPendingIn = ByteBuffer.allocate(input.remaining());
            tlsPendingIn.put(input);
            tlsPendingIn.flip();
        }
    }

    @Override
    public final void onHandshakeComplete(String protocol) {
        if (timestampConnected == 0) {
            timestampConnected = System.currentTimeMillis();
        }
        // Handshake finished within its bound; now bound the wait for the
        // first application data over the established secure channel.
        cancelHandshakeTimeout();
        armFirstByteTimeout();
        SecurityInfo info;
        if (negotiatingTlsState != null) {
            info = negotiatingTlsState.isTls13Active()
                    ? new HandshakeSecurityInfo(
                            negotiatingTlsState.getActiveTls13Engine(), config, handshakeStartTime)
                    : new Tls12SecurityInfo(
                            negotiatingTlsState.getActiveTls12Engine(), config12, handshakeStartTime);
        } else {
            info = (tlsState != null)
                    ? new HandshakeSecurityInfo(tlsState.getEngine(), config, handshakeStartTime)
                    : new Tls12SecurityInfo(tls12State.getEngine(), config12, handshakeStartTime);
        }
        handler.securityEstablished(info);
    }

    @Override
    public final void onClosed() {
        doClose();
    }

    @Override
    public final void onProtocolError(TlsProtocolError error) {
        events().warn("log.tls_protocol_error")
                .attr("peer", String.valueOf(getRemoteAddress()))
                .attr("error", String.valueOf(error)).emit();
        handler.error(new javax.net.ssl.SSLException(error.toString()));
        if (error.isFromPeer() || selectorLoop == null || pendingNetOutBytes() == 0) {
            // The peer is already tearing down, or there is nothing queued.
            doClose();
            return;
        }
        // RFC 8446 section 6.2: the fatal alert the record engine queued
        // for this failure has to reach the peer, so the socket closes
        // when the output has drained rather than straight away.
        closing = true;
        closeRequested = true;
        selectorLoop.requestWrite(this);
    }

    // -- Timestamps --

    /**
     * Returns the creation timestamp.
     *
     * @return milliseconds since epoch
     */
    public long getTimestampCreated() {
        return timestampCreated;
    }

    /**
     * Returns the last activity timestamp.
     *
     * @return milliseconds since epoch
     */
    public long getTimestampLastActivity() {
        return timestampLastActivity;
    }

    /**
     * Returns the idle time in milliseconds.
     *
     * @return milliseconds since last activity
     */
    public long getIdleTimeMs() {
        return System.currentTimeMillis() - timestampLastActivity;
    }
}
