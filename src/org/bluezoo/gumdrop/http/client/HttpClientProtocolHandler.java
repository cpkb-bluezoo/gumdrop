/*
 * HttpClientProtocolHandler.java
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

package org.bluezoo.gumdrop.http.client;

import org.bluezoo.gumdrop.http.HeaderFields;
import org.bluezoo.gumdrop.dns.client.HostsFile;
import org.bluezoo.util.ByteArrays;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.MessageFormat;
import java.util.Set;
import java.util.HashSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ResourceBundle;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.TcpEndpoint;
import org.bluezoo.gumdrop.ProtocolHandler;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.TimerHandle;
import org.bluezoo.gumdrop.http.Header;
import org.bluezoo.gumdrop.http.ContentEncoding;
import org.bluezoo.gumdrop.http.HttpStatus;
import org.bluezoo.gumdrop.http.HttpUtils;
import org.bluezoo.gumdrop.http.HttpVersion;
import org.bluezoo.gumdrop.http.h2.H2FlowControl;
import org.bluezoo.gumdrop.http.h2.H2FrameHandler;
import org.bluezoo.gumdrop.http.h2.H2Parser;
import org.bluezoo.gumdrop.http.h2.H2Writer;
import org.bluezoo.gumdrop.http.hpack.Decoder;
import org.bluezoo.gumdrop.http.hpack.Encoder;
import org.bluezoo.gumdrop.http.FieldSectionAdapter;
import org.bluezoo.gumdrop.http.HeaderFieldHandler;
import org.bluezoo.gumdrop.http.HttpError;
import org.bluezoo.gumdrop.http.HttpMessageHandler;
import org.bluezoo.gumdrop.http.HttpMessageRecorder;
import org.bluezoo.gumdrop.http.HttpMethod;
import org.bluezoo.gumdrop.http.h1.Http1Parser;
import org.bluezoo.gumdrop.mime.ContentDisposition;
import org.bluezoo.gumdrop.mime.ContentType;
import org.bluezoo.gumdrop.http.HeaderCollector;
import org.bluezoo.gumdrop.telemetry.Trace;
import org.bluezoo.gumdrop.util.ByteBufferPool;
import org.bluezoo.gumdrop.telemetry.EventLogger;
import org.bluezoo.gumdrop.telemetry.TelemetryConfig;

/**
 * HTTP client endpoint handler that manages protocol-level communication
 * for HTTP/1.1 (RFC 9112) and HTTP/2 (RFC 9113, obsoletes RFC 7540).
 *
 * <p>Implements {@link ProtocolHandler} and {@link H2FrameHandler}, storing
 * an {@link Endpoint} field set in {@link #connected(Endpoint)} and delegating
 * all I/O to the endpoint.
 *
 * <p>HTTP/2 connection startup follows RFC 9113 section 3:
 * <ul>
 *   <li>TLS with ALPN "h2" (section 3.2) via {@link #securityEstablished}</li>
 *   <li>Prior knowledge over cleartext (section 3.3) via {@link #connected}</li>
 *   <li>h2c upgrade from HTTP/1.1 (section 3.1, deprecated by RFC 9113 but
 *       intentionally retained) via {@link #completeH2cUpgrade()}</li>
 * </ul>
 *
 * <p>HTTP/2 framing, stream multiplexing, flow control, and HPACK header
 * compression use the shared {@code h2} and {@code hpack} packages.
 * Header encoding/decoding uses RFC 7541 (HPACK).
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
@SuppressWarnings("removal") // uses value classes that are deprecated for removal
public class HttpClientProtocolHandler extends HttpClientConnectionOps
        implements ProtocolHandler, H2FrameHandler {

    private static final ResourceBundle L10N =
        ResourceBundle.getBundle("org.bluezoo.gumdrop.http.client.L10N");
    private static final Logger LOGGER = Logger.getLogger(HttpClientProtocolHandler.class.getName());

    private EventLogger events() {
        // before the handler is connected, events go to a configuration of its own
        TelemetryConfig telemetry = endpoint != null ? endpoint.getTelemetryConfig() : new TelemetryConfig();
        return telemetry.getLogger(HttpClientProtocolHandler.class, L10N);
    }

    private static final ByteBuffer EMPTY_BUFFER = ByteBuffer.allocate(0);

    private final HttpClientHandler handler;
    private final String host;
    private final int port;
    private final boolean secure;

    protected Endpoint endpoint;
    private HttpVersion negotiatedVersion;
    private volatile boolean open;

    // Set by closeWhenIdle() -- an alternative transport (HTTP/3 via
    // Alt-Svc) is already available for new requests, but this
    // connection must not be torn down while any stream it already
    // accepted is still in flight (or merely queued -- see
    // pendingRequests below): closing out from under one aborts it via
    // failAllStreams()/responseHandler.failed(...), and for a
    // non-idempotent request a caller that retries on connection
    // failure could then re-issue it -- over the new connection -- as a
    // genuine duplicate. Consulted (via maybeCloseWhenIdle) at every
    // point a stream is removed from activeStreams that represents a
    // real completion, not the auth-retry path's own remove-then-
    // immediately-resend-on-this-same-connection sequence.
    private boolean closePending;
    private boolean goawaySent;
    private boolean transportCloseScheduled;

    // h2c upgrade state
    private boolean h2Enabled = true;
    private boolean h2cUpgradeEnabled = true;
    private boolean h2cUpgradeAttempted;
    private boolean h2cUpgradeInFlight;
    private HttpStream h2cUpgradeRequest;
    private boolean h2WithPriorKnowledge = false;

    /** When true, add {@code Accept-Encoding: br, gzip, deflate} if absent. */
    private boolean sendAcceptEncodingHeader = ContentEncoding.isContentCodingEnabled();

    /** When true, decode {@code Content-Encoding} on response bodies. */
    private boolean decodeResponseContentCoding = ContentEncoding.isContentCodingEnabled();

    /** When true, compress request bodies per {@code Content-Encoding}. */
    private boolean encodeRequestBodyContentCoding = ContentEncoding.isContentCodingEnabled();

    // Active streams
    protected final Map<Integer, HttpStream> activeStreams = new ConcurrentHashMap<Integer, HttpStream>();
    private final Map<HttpStream, Integer> streamIdByRequest = new ConcurrentHashMap<HttpStream, Integer>();
    private int nextStreamId = 1;

    // RFC 9113 section 5.1.2: requests queued when activeStreams.size()
    // reaches the server-advertised SETTINGS_MAX_CONCURRENT_STREAMS
    private final ArrayDeque<PendingRequest> pendingRequests = new ArrayDeque<>();

    // HTTP/2
    private H2Parser h2Parser;
    private H2Writer h2Writer;
    private H2FlowControl h2FlowControl;
    private final H2FlowControl.DataReceivedResult h2DataResult =
            new H2FlowControl.DataReceivedResult();
    private Decoder hpackDecoder;
    private Encoder hpackEncoder;

    // HTTP/2 settings
    // The server's SETTINGS limit what we send. They never change what we
    // accept: frames up to the protocol default, a decoder table of the
    // default size and header sections up to maxResponseHeaderSize.
    // Size of our encoder's dynamic table, which we cap at the default
    private int encoderTableSize = DEFAULT_HEADER_TABLE_SIZE;
    private int maxConcurrentStreams = 100;
    private int initialWindowSize = 65535;
    private int peerMaxFrameSize = 16384;
    private int peerMaxHeaderListSize = 8192;
    private boolean serverPushEnabled = true;
    // RFC 8441 section 3: whether the server advertised support for the
    // extended CONNECT method (WebSocket-over-HTTP/2) -- consulted by
    // WebSocketClient.connectExtendedConnect (via isConnectProtocolEnabled)
    // before ever sending an Extended CONNECT request, per section 4:
    // "If a client were to use the provisions of the extended CONNECT
    // method... without first receiving a SETTINGS_ENABLE_CONNECT_PROTOCOL
    // parameter, a non-supporting peer would detect a malformed request
    // and generate a stream error."
    private boolean serverEnablesConnectProtocol;
    // Whether the server's initial SETTINGS frame -- and so
    // serverEnablesConnectProtocol -- has arrived yet; see
    // whenConnectProtocolKnown.
    private boolean initialSettingsReceived;
    private final List<Runnable> connectProtocolCallbacks = new ArrayList<Runnable>();

    // RFC 9113 section 6.8: highest server-initiated (even) stream ID seen
    private int highestServerStreamId = 0;

    // Header block in progress (RFC 9113 section 4.3): the END_STREAM flag
    // of the HEADERS frame that opened it, and, for a PUSH_PROMISE, the
    // promised stream. A CONTINUATION frame carries the id of the stream
    // that opened the block (never the promised stream), so neither can be
    // recovered from it.
    private boolean continuationEndStream;
    private int continuationPromisedStreamId;
    private ByteBuffer headerBlockBuffer;

    // HTTP/1.1 parsing state
    protected HttpStream currentStream;
    protected ParseState parseState = ParseState.IDLE;
    private HttpStatus responseStatus;
    private List<Header> responseHeaders;
    private boolean discardingBody;
    private String pendingAuthChallenge;
    private boolean pendingProxyAuth;

    // Set once a fatal parse error (a malformed or oversized response) has
    // already reported failure and closed the connection; stops receive()
    // from feeding the parser anything further in the meantime.
    private boolean fatalParseError;
    // The buffer passed to the current receive() call, exposed so a
    // subclass hook invoked synchronously from deep within this same call
    // stack (e.g. WebSocketClientProtocolHandler.handleProtocolSwitch(),
    // called when the headers of a 101 response have been read) can drain
    // whatever pipelined bytes remain beyond what the parser has consumed
    // so far -- there is no persistent accumulation buffer to inspect.
    protected ByteBuffer currentReceiveBuffer;
    protected enum ParseState {
        IDLE, STATUS_LINE,
        /** HTTP/2 connection preface sent; awaiting the peer's first SETTINGS (ALPN h2, prior knowledge, or post-h2c-101). Not cleartext h2c upgrade in flight. */
        HTTP2_AWAITING_SETTINGS,
        HTTP2
    }

    // Authentication
    private volatile String username;
    private volatile String password;
    private boolean authRetryPending;

    // Alt-Svc discovery
    private AltSvcListener altSvcListener;
    private boolean altSvcNotified;

    // RFC 9113 section 9.1: configurable idle connection timeout
    private long idleTimeoutMs;
    private TimerHandle idleTimeoutHandle;

    /** Trace context for automatic traceparent propagation. */
    private Trace traceContext;

    // RFC 9112 section 5: maximum response header size (bytes)
    private int maxResponseHeaderSize = 1024 * 1024;

    private static final int DEFAULT_HEADER_TABLE_SIZE = 4096;
    // the most field lines accepted in a response header section
    private static final int MAX_RESPONSE_FIELD_COUNT = 1000;

    /**
     * Creates an HTTP client endpoint handler.
     *
     * @param handler the handler to receive connection events
     * @param host the target host
     * @param port the target port
     * @param secure whether this is a secure (TLS) connection
     */
    public HttpClientProtocolHandler(HttpClientHandler handler,
                                     String host, int port,
                                     boolean secure) {
        this.handler = handler;
        this.host = host;
        this.port = port;
        this.secure = secure;
    }

    /**
     * Sets the trace context for automatic traceparent propagation on
     * outbound requests. When set, the traceparent header is added to
     * each request unless the caller has already set it.
     *
     * @param trace the trace to propagate, or null to disable
     */
    public void setTraceContext(Trace trace) {
        this.traceContext = trace;
    }

    /**
     * Sets a listener for Alt-Svc header discovery.
     *
     * @param listener the listener, or null to disable
     */
    public void setAltSvcListener(AltSvcListener listener) {
        this.altSvcListener = listener;
    }

    // -------------------------------------------------------------------------
    // ProtocolHandler implementation
    // -------------------------------------------------------------------------

    // RFC 9113 section 3.3: prior knowledge over cleartext;
    // RFC 9113 section 3.1: h2c upgrade (deprecated but intentionally retained)
    @Override
    public void connected(Endpoint ep) {
        this.endpoint = ep;

        if (!secure) {
            open = true;
            if (h2WithPriorKnowledge) {
                negotiatedVersion = HttpVersion.HTTP_2_0;
                initializeHTTP2();
                sendConnectionPreface();
                parseState = ParseState.HTTP2_AWAITING_SETTINGS;
                LOGGER.fine(MessageFormat.format(L10N.getString("debug.h2_prior_knowledge_connected"), host, port));
            } else {
                negotiatedVersion = HttpVersion.HTTP_1_1;
                if (h2cUpgradeEnabled) {
                    LOGGER.fine(MessageFormat.format(L10N.getString("debug.http11_h2c_upgrade_pending"), host, port));
                } else {
                    LOGGER.fine(MessageFormat.format(L10N.getString("debug.http11_connected"), host, port));
                }
            }
            // RFC 9113 section 9.1: start idle timer
            resetIdleTimeout();
            if (Boolean.getBoolean("gumdrop.http.debug")) {
                events().info("info.debug_connected")
                        .attr("host", host)
                        .attr("port", port).emit();
            }
            if (handler != null) {
                handler.onConnected(ep);
            }
            if (Boolean.getBoolean("gumdrop.http.debug")) {
                events().info("info.debug_on_connected_returned").emit();
            }
        }
        // For secure connections, wait for securityEstablished()
    }

    // RFC 9113 section 3.2: ALPN negotiation with "h2" token
    @Override
    public void securityEstablished(SecurityInfo info) {
        open = true;
        String alpn = info.getApplicationProtocol();
        if ("h2".equals(alpn)) {
            // RFC 9113 section 9.2.2: validate cipher suite for TLS 1.2
            if (isBlockedH2CipherSuite(info)) {
                String cipher = info.getCipherSuite();
                String blocked = MessageFormat.format(
                        L10N.getString("warn.blocked_h2_cipher_suite_client"), cipher);
                events().warn("warn.blocked_h2_cipher_suite_client")
                        .attr("cipher_suite", cipher).emit();
                // No HTTP/2 connection exists yet (no preface sent, no writer),
                // so there is nothing to GOAWAY: report the failure and close
                close();
                if (handler != null) {
                    handler.onError(new IOException(blocked));
                }
                return;
            }
            negotiatedVersion = HttpVersion.HTTP_2_0;
            initializeHTTP2();
            parseState = ParseState.HTTP2_AWAITING_SETTINGS;
            LOGGER.fine(MessageFormat.format(L10N.getString("debug.h2_alpn_connected"), host, port));
            // Defer the connection preface and application callbacks to the
            // next loop tick so any handshake ciphertext still being wrapped
            // to netOut completes before the first application-data records.
            final SecurityInfo establishedInfo = info;
            endpoint.getSelectorLoop().invokeLater(new Runnable() {
                @Override
                public void run() {
                    if (!open) {
                        return;
                    }
                    sendConnectionPreface();
                    resetIdleTimeout();
                    if (handler != null) {
                        handler.onConnected(endpoint);
                        handler.onSecurityEstablished(establishedInfo);
                    }
                }
            });
            return;
        } else {
            negotiatedVersion = HttpVersion.HTTP_1_1;
            LOGGER.fine(MessageFormat.format(L10N.getString("debug.http11_connected"), host, port));
        }
        // RFC 9113 section 9.1: start idle timer after TLS handshake
        resetIdleTimeout();
        if (handler != null) {
            handler.onConnected(endpoint);
            handler.onSecurityEstablished(info);
        }
    }

    // RFC 9113 section 9.2.2: TLS 1.2 connections MUST use an AEAD
    // cipher suite; non-AEAD (CBC-mode) suites are blocklisted.
    // TLS 1.3 only defines AEAD suites, so the check is unnecessary.
    static boolean isBlockedH2CipherSuite(SecurityInfo info) {
        String protocol = info.getProtocol();
        if (protocol == null || protocol.startsWith("TLSv1.3")) {
            return false;
        }
        String cipher = info.getCipherSuite();
        if (cipher == null) {
            return false;
        }
        // AEAD suites contain GCM, CCM, or CHACHA20 in their name
        return !cipher.contains("GCM")
                && !cipher.contains("CCM")
                && !cipher.contains("CHACHA20");
    }

    @Override
    org.bluezoo.gumdrop.TimerHandle scheduleTimer(long delayMs, Runnable callback) {
        return endpoint != null ? endpoint.scheduleTimer(delayMs, callback) : null;
    }

    @Override
    public void receive(ByteBuffer data) {
        if (Boolean.getBoolean("gumdrop.http.debug")) {
            events().info("info.debug_receive")
                    .attr("remaining", data.remaining())
                    .attr("parse_state", String.valueOf(parseState)).emit();
        }
        // RFC 9113 section 9.1: reset idle timer on activity
        resetIdleTimeout();

        if (isHttp2State()) {
            processHTTP2Response(data);
            return;
        }
        Http1Parser parser = responseParser();
        currentReceiveBuffer = data;
        while (data.hasRemaining()) {
            if (fatalParseError) {
                return;
            }
            int positionBefore = data.position();
            parser.receive(data);
            if (isHttp2State()) {
                if (data.hasRemaining()) {
                    processHTTP2Response(data);
                }
                return;
            }
            if (isExternallyHandled()) {
                // A subclass hook (e.g. WebSocketClientProtocolHandler's
                // handleProtocolSwitch()) took over during this same call.
                // Bytes after the switching response's headers belong to
                // the new protocol: re-dispatch them so the subclass's
                // receive() consumes them.
                if (data.hasRemaining()) {
                    receive(data);
                }
                return;
            }
            if (data.position() == positionBefore) {
                return;
            }
        }
    }

    private boolean isHttp2State() {
        return negotiatedVersion == HttpVersion.HTTP_2_0
                || parseState == ParseState.HTTP2_AWAITING_SETTINGS
                || parseState == ParseState.HTTP2;
    }

    /**
     * Returns true if a subclass has taken over handling of the
     * connection's raw bytes outside this class's own state machine (e.g.
     * WebSocket mode after a protocol switch), so {@link #receive} should
     * stop looping for the remainder of the current call. Mirrors the
     * server-side {@code HttpProtocolHandler}'s {@code case WEBSOCKET:}
     * dispatch, but the client's base {@code ParseState} enum has no such
     * state of its own - subclasses that divert must override this.
     */
    protected boolean isExternallyHandled() {
        return false;
    }

    @Override
    public void disconnected() {
        open = false;
        logIntegrationClientState(Level.WARNING, "disconnected", null);

        // a response that runs until the connection closes ends here, unless
        // TLS cannot say that the server meant it to end: then it may have
        // been cut off, and the request fails below
        boolean truncated = endpoint != null && endpoint.isInputTruncated();
        if (responseParser != null && !fatalParseError && !isHttp2State() && !truncated) {
            responseParser.close();
        }
        Exception disconnectException = new IOException(L10N.getString(
                truncated ? "err.connection_truncated" : "err.connection_disconnected"));
        failAllStreams(disconnectException);

        if (handler != null) {
            handler.onDisconnected();
        }
    }

    @Override
    public void error(Exception cause) {
        open = false;
        logIntegrationClientState(Level.WARNING, "error", cause);

        failAllStreams(cause);

        if (handler != null) {
            handler.onError(cause);
        }
    }

    private void failAllStreams(Exception cause) {
        for (HttpStream request : activeStreams.values()) {
            HttpResponseHandler responseHandler = request.getHandler();
            if (responseHandler != null) {
                try {
                    responseHandler.failed(cause);
                } catch (Exception e) {
                    events().warn("warn.error_notifying_handler").thrown(e).emit();
                }
            }
        }
        activeStreams.clear();
        streamIdByRequest.clear();
        for (PendingRequest pending : pendingRequests) {
            HttpResponseHandler responseHandler = pending.request.getHandler();
            if (responseHandler != null) {
                try {
                    responseHandler.failed(cause);
                } catch (Exception e) {
                    events().warn("warn.error_notifying_handler").thrown(e).emit();
                }
            }
        }
        pendingRequests.clear();
    }

    // RFC 9113 section 9.1: reset idle timer on activity
    private void resetIdleTimeout() {
        cancelIdleTimeout();
        if (idleTimeoutMs > 0 && endpoint != null) {
            idleTimeoutHandle = endpoint.scheduleTimer(idleTimeoutMs, new Runnable() {
                @Override
                public void run() {
                    if (LOGGER.isLoggable(Level.FINE)) {
                        LOGGER.fine(MessageFormat.format(L10N.getString("debug.idle_timeout_closing"), idleTimeoutMs));
                    }
                    if (negotiatedVersion == HttpVersion.HTTP_2_0) {
                        sendGoaway(H2FrameHandler.ERROR_NO_ERROR, "idle timeout");
                    } else {
                        close();
                    }
                }
            });
        }
    }

    private void cancelIdleTimeout() {
        if (idleTimeoutHandle != null) {
            idleTimeoutHandle.cancel();
            idleTimeoutHandle = null;
        }
    }

    // -------------------------------------------------------------------------
    // Extension hooks
    // -------------------------------------------------------------------------

    /**
     * Supplies the receiver for the events of a 101 Switching Protocols
     * response that is not an h2c upgrade. When it returns a handler, the
     * response's events (status, reason, fields) are replayed to it, followed
     * by {@link HttpMessageHandler#endHeaders()}, before
     * {@link #handleProtocolSwitch(HttpStatus)} is called. A subclass returns
     * a small handler that keeps just the fields it needs to decide whether
     * to take the switch (the {@code Upgrade} token, for example).
     *
     * <p>A fresh handler, or one reset for the purpose, should be returned
     * each time: it is asked for once per 101 response.
     *
     * @return the receiver for the response events, or null (the default) if
     *         the subclass needs none
     */
    protected HttpMessageHandler protocolSwitchEvents() {
        return null;
    }

    /**
     * Called when a 101 Switching Protocols response is received that is
     * not an h2c upgrade. Subclasses can override this to handle
     * protocol switches (e.g. WebSocket, RFC 6455).
     *
     * <p>Per RFC 9110 section 15.2.2, the server switches to the protocol
     * defined by the response Upgrade header. The response's events have
     * already been delivered to the handler returned by
     * {@link #protocolSwitchEvents()}, if there is one, which is where a
     * subclass learns what the response said. When this method returns
     * {@code true}, the caller assumes the protocol switch has been fully
     * handled and the HTTP parsing state machine will not process the
     * response further. The subclass is responsible for managing all
     * subsequent data on the connection.
     *
     * @param status the response status (always 101)
     * @return true if the switch was handled, false to log a warning
     */
    protected boolean handleProtocolSwitch(HttpStatus status) {
        return false;
    }

    // -------------------------------------------------------------------------
    // Request Factory Methods
    // -------------------------------------------------------------------------

    /**
     * Creates a GET request for the specified path.
     *
     * @param path the request path
     * @param handler receives the response
     * @return the request
     */
    public HttpRequest get(String path, HttpResponseHandler handler) {
        return createRequest(HttpMethod.GET, path, handler);
    }

    /** Creates a POST request; see {@link #get(String, HttpResponseHandler)}. */
    public HttpRequest post(String path, HttpResponseHandler handler) {
        return createRequest(HttpMethod.POST, path, handler);
    }

    /** Creates a PUT request; see {@link #get(String, HttpResponseHandler)}. */
    public HttpRequest put(String path, HttpResponseHandler handler) {
        return createRequest(HttpMethod.PUT, path, handler);
    }

    /** Creates a DELETE request; see {@link #get(String, HttpResponseHandler)}. */
    public HttpRequest delete(String path, HttpResponseHandler handler) {
        return createRequest(HttpMethod.DELETE, path, handler);
    }

    /** Creates a HEAD request; see {@link #get(String, HttpResponseHandler)}. */
    public HttpRequest head(String path, HttpResponseHandler handler) {
        return createRequest(HttpMethod.HEAD, path, handler);
    }

    /** Creates an OPTIONS request; see {@link #get(String, HttpResponseHandler)}. */
    public HttpRequest options(String path, HttpResponseHandler handler) {
        return createRequest(HttpMethod.OPTIONS, path, handler);
    }

    /** Creates a PATCH request; see {@link #get(String, HttpResponseHandler)}. */
    public HttpRequest patch(String path, HttpResponseHandler handler) {
        return createRequest(HttpMethod.PATCH, path, handler);
    }

    /**
     * Creates a request with the given method.
     *
     * @param method the request method
     * @param path the request path
     * @param handler receives the response
     * @return the request
     */
    public HttpRequest request(HttpMethod method, String path, HttpResponseHandler handler) {
        return createRequest(method, path, handler);
    }

    // -------------------------------------------------------------------------
    // Authentication
    // -------------------------------------------------------------------------

    /**
     * Sets credentials for HTTP authentication.
     *
     * @param username the username
     * @param password the password
     */
    public void credentials(String username, String password) {
        this.username = username;
        this.password = password;
    }

    /**
     * Clears any configured credentials.
     */
    public void clearCredentials() {
        this.username = null;
        this.password = null;
    }

    // -------------------------------------------------------------------------
    // Connection State
    // -------------------------------------------------------------------------

    /**
     * Returns true if the connection is open and can accept new requests.
     *
     * @return true if the connection is open
     */
    public boolean isOpen() {
        return open && endpoint != null && endpoint.isOpen();
    }

    /**
     * Returns the negotiated HTTP version, or null if not yet connected.
     *
     * @return the HTTP version, or null if not yet known
     */
    public HttpVersion getVersion() {
        return negotiatedVersion;
    }

    /**
     * RFC 8441 section 3: returns whether the server has advertised
     * {@code SETTINGS_ENABLE_CONNECT_PROTOCOL = 1}, i.e. whether it is
     * safe to send an Extended CONNECT request (WebSocket-over-HTTP/2)
     * on this connection. Only meaningful once the server's initial
     * SETTINGS frame has been received; false beforehand.
     *
     * @return true if the server supports Extended CONNECT
     */
    public boolean isConnectProtocolEnabled() {
        return serverEnablesConnectProtocol;
    }

    /**
     * Runs {@code task} once the server's initial SETTINGS frame has been
     * received -- and so {@link #isConnectProtocolEnabled()} reflects its
     * real, final value rather than the pre-SETTINGS default of {@code
     * false} -- running immediately if that has already happened.
     *
     * <p>{@link #connected}/{@link #securityEstablished} fire {@code
     * onConnected} as soon as the connection preface is sent, which is
     * before the server's own SETTINGS frame can possibly have arrived;
     * a caller that needs to know whether Extended CONNECT (RFC 8441) is
     * safe to attempt must wait for this callback rather than checking
     * {@link #isConnectProtocolEnabled()} directly from {@code
     * onConnected}.
     *
     * @param task the task to run once the server's support is known
     */
    public void whenConnectProtocolKnown(Runnable task) {
        if (initialSettingsReceived) {
            task.run();
        } else {
            connectProtocolCallbacks.add(task);
        }
    }

    /**
     * Requests shutdown on the selector loop so an in-flight response
     * completion on this thread can finish before {@link #close()} runs.
     */
    public void requestShutdown() {
        if (endpoint != null && endpoint.getSelectorLoop() != null) {
            endpoint.getSelectorLoop().invokeLater(new Runnable() {
                @Override
                public void run() {
                    closeWhenIdle();
                }
            });
        } else {
            closeWhenIdle();
        }
    }

    /**
     * Closes the connection gracefully.
     */
    public void close() {
        shutdown(true);
    }

    private void shutdown(boolean abortStreams) {
        open = false;
        cancelIdleTimeout();
        if (abortStreams) {
            failAllStreams(new IOException(L10N.getString("err.connection_closed")));
        }
        scheduleTransportClose();
    }

    /**
     * Closes the transport on the selector loop so any response still
     * being decrypted or framed can be delivered before GOAWAY /
     * {@code close_notify} is sent.
     */
    private void scheduleTransportClose() {
        if (transportCloseScheduled) {
            return;
        }
        logIntegrationClientState(Level.INFO, "scheduleTransportClose", null);
        transportCloseScheduled = true;
        Runnable task = new Runnable() {
            @Override
            public void run() {
                closeTransport();
            }
        };
        if (endpoint != null && endpoint.getSelectorLoop() != null) {
            endpoint.getSelectorLoop().invokeLater(task);
        } else {
            task.run();
        }
    }

    private void closeTransport() {
        if (negotiatedVersion == HttpVersion.HTTP_2_0 && h2Writer != null && !goawaySent) {
            goawaySent = true;
            logIntegrationClientState(Level.INFO, "sending GOAWAY before transport close", null);
            try {
                h2Writer.writeGoaway(highestServerStreamId,
                        H2FrameHandler.ERROR_NO_ERROR,
                        ByteBuffer.allocate(0));
                h2Writer.flush();
            } catch (IOException e) {
                events().warn("warn.error_sending_goaway").thrown(e).emit();
            }
        }
        closeEndpointTransport();
    }

    private void closeEndpointTransport() {
        logIntegrationClientState(Level.INFO, "closeEndpointTransport", null);
        try {
            if (endpoint != null) {
                endpoint.close();
            }
        } catch (Exception e) {
            LOGGER.log(Level.FINE, L10N.getString("debug.error_closing_connection"), e);
        }
    }

    /**
     * Runs {@code task} on this connection's {@link SelectorLoop} when the
     * caller is on another thread (e.g. JUnit or an application thread).
     *
     * @return true if the task was queued and the caller should return
     */
    private boolean runOnSelectorLoop(Runnable task) {
        if (endpoint == null || endpoint.getSelectorLoop() == null) {
            return false;
        }
        SelectorLoop loop = endpoint.getSelectorLoop();
        if (Thread.currentThread() == loop.getThread()) {
            return false;
        }
        loop.invokeLater(task);
        return true;
    }

    private void logIntegrationClientState(Level level, String event, Exception cause) {
        if (!TcpEndpoint.integrationTlsTraceEnabled()) {
            return;
        }
        if (!LOGGER.isLoggable(level)) {
            return;
        }
        String remote = endpoint != null ? String.valueOf(endpoint.getRemoteAddress()) : "null";
        String msg = MessageFormat.format(
                "HTTP client {0}: remote={1} version={2} parseState={3} activeStreams={4} pendingRequests={5}",
                event, remote, negotiatedVersion, parseState,
                activeStreams.size(), pendingRequests.size());
        if (cause != null) {
            LOGGER.log(level, msg, cause);
        } else {
            LOGGER.log(level, msg);
        }
    }

    /**
     * Closes this connection once every stream it has already accepted
     * -- active or merely queued behind {@code SETTINGS_MAX_CONCURRENT_STREAMS}
     * -- has finished, rather than immediately. Intended for when an
     * alternative transport has become available (HTTP/3 via Alt-Svc)
     * and new requests are already being routed there: this connection
     * must still be allowed to finish whatever it already committed to,
     * since closing out from under a still-in-flight request aborts it
     * with an error, and a caller that retries a non-idempotent request
     * on connection failure could then re-issue it -- over the new
     * connection -- as a genuine duplicate.
     */
    public void closeWhenIdle() {
        if (activeStreams.isEmpty() && pendingRequests.isEmpty()) {
            shutdown(false);
        } else {
            closePending = true;
        }
    }

    // Consulted after a stream is removed from activeStreams for a
    // genuine completion (normal finish, cancellation, reset, or a
    // failed send) -- never after the auth-retry path's own remove, since
    // that immediately re-sends on this same connection rather than
    // freeing it up. Checked after any pending-request draining that
    // completion may have triggered, so a queued request that just took
    // the newly-freed slot correctly counts as "still busy," not idle.
    private void maybeCloseWhenIdle() {
        if (closePending && activeStreams.isEmpty() && pendingRequests.isEmpty()) {
            closePending = false;
            shutdown(false);
        }
    }

    /**
     * Enables or disables HTTP/2 via ALPN for TLS connections.
     *
     * @param enabled true to offer HTTP/2 in ALPN negotiation
     */
    public void setH2Enabled(boolean enabled) {
        this.h2Enabled = enabled;
    }

    /**
     * Enables or disables h2c (HTTP/2 over cleartext) upgrade attempts.
     *
     * <p>RFC 9113 section 3.1 deprecates this mechanism, but it is
     * intentionally retained.
     *
     * @param enabled true to enable h2c upgrade attempts
     */
    public void setH2cUpgradeEnabled(boolean enabled) {
        this.h2cUpgradeEnabled = enabled;
        if (enabled) {
            h2cUpgradeAttempted = false;
        }
    }

    /**
     * Enables or disables HTTP/2 with prior knowledge.
     *
     * <p>Per RFC 9113 section 3.3, the client sends the connection preface
     * immediately without negotiation.
     *
     * @param enabled true to use HTTP/2 with prior knowledge
     */
    public void setH2WithPriorKnowledge(boolean enabled) {
        this.h2WithPriorKnowledge = enabled;
    }

    /**
     * Sets the maximum response header size in bytes.
     * If a response exceeds this limit, the connection is closed
     * with an error (RFC 9112 section 5).
     *
     * @param bytes maximum header size; default is 1 MB
     */
    public void setMaxResponseHeaderSize(int bytes) {
        this.maxResponseHeaderSize = bytes;
        if (hpackDecoder != null) {
            hpackDecoder.setMaxHeaderListSize(bytes);
        }
    }

    /**
     * Returns the maximum response header size in bytes.
     */
    public int getMaxResponseHeaderSize() {
        return maxResponseHeaderSize;
    }

    /**
     * Sets the idle connection timeout in milliseconds.
     * When positive, the connection is closed with GOAWAY after
     * the specified period of inactivity (RFC 9113 section 9.1).
     *
     * @param ms timeout in milliseconds, 0 to disable
     */
    public void setIdleTimeoutMs(long ms) {
        this.idleTimeoutMs = ms;
    }

    /**
     * Returns the idle connection timeout in milliseconds.
     */
    public long getIdleTimeoutMs() {
        return idleTimeoutMs;
    }

    // -------------------------------------------------------------------------
    // Request creation and sending
    // -------------------------------------------------------------------------

    private HttpRequest createRequest(HttpMethod method, String path, HttpResponseHandler handler) {
        if (!isOpen()) {
            throw new IllegalStateException(L10N.getString("err.connection_not_open"));
        }
        if (method == null) {
            throw new IllegalArgumentException(L10N.getString("err.invalid_request_method"));
        }
        validateRequestLine(method.name(), path);
        return new HttpStream(this, method.name(), path, handler);
    }

    // RFC 9112 section 3: the request line is written verbatim, so a method
    // that is not a token or a request-target containing whitespace or control
    // characters (CR, LF, SP, NUL...) would let a caller smuggle a second
    // request or header lines onto the connection
    private static void validateRequestLine(String method, String path) {
        if (method == null || method.isEmpty()) {
            throw new IllegalArgumentException(L10N.getString("err.invalid_request_method"));
        }
        for (int i = 0; i < method.length(); i++) {
            char c = method.charAt(i);
            if (c <= 0x20 || c >= 0x7f || "\"(),/:;<=>?@[\\]{}".indexOf(c) >= 0) {
                throw new IllegalArgumentException(L10N.getString("err.invalid_request_method"));
            }
        }
        if (path == null || path.isEmpty()) {
            throw new IllegalArgumentException(L10N.getString("err.invalid_request_target"));
        }
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c <= 0x20 || c == 0x7f) {
                throw new IllegalArgumentException(L10N.getString("err.invalid_request_target"));
            }
        }
    }

    // -------------------------------------------------------------------------
    // HttpClientConnectionOps implementation
    // -------------------------------------------------------------------------

    // RFC 9113 section 5.1.1: client-initiated streams use odd IDs
    @Override
    public void sendRequest(HttpStream request, boolean hasBody) {
        // RFC 9113 section 5.1.2: do not exceed the server's
        // SETTINGS_MAX_CONCURRENT_STREAMS for HTTP/2 connections
        if (negotiatedVersion == HttpVersion.HTTP_2_0
                && activeStreams.size() >= maxConcurrentStreams) {
            pendingRequests.add(new PendingRequest(request, hasBody));
            return;
        }

        dispatchRequest(request, hasBody);
    }

    private void dispatchRequest(HttpStream request, boolean hasBody) {
        if (negotiatedVersion != HttpVersion.HTTP_2_0
                && runOnSelectorLoop(new Runnable() {
                    @Override
                    public void run() {
                        dispatchRequest(request, hasBody);
                    }
                })) {
            return;
        }
        int streamId = nextStreamId;
        nextStreamId += 2;

        activeStreams.put(streamId, request);
        streamIdByRequest.put(request, streamId);
        if (h2FlowControl != null) {
            h2FlowControl.openStream(streamId);
        }
        currentStream = request;

        if (negotiatedVersion == HttpVersion.HTTP_2_0) {
            sendHTTP2Request(request, streamId, hasBody);
        } else {
            sendHTTP11Request(request, hasBody);
        }
        if (pausedResponses.contains(request)) {
            applyResponsePause(request, true);
        }
    }

    // requests whose response the application has paused
    private final Set<HttpStream> pausedResponses = new HashSet<HttpStream>();

    @Override
    void setResponsePaused(final HttpStream request, final boolean paused) {
        if (runOnSelectorLoop(new Runnable() {
            @Override
            public void run() {
                setResponsePaused(request, paused);
            }
        })) {
            return;
        }
        boolean changed = paused ? pausedResponses.add(request) : pausedResponses.remove(request);
        if (changed && endpoint != null) {
            applyResponsePause(request, paused);
        }
    }

    // RFC 9113 section 6.9: a paused stream is given no more window, so the
    // other streams carry on; HTTP/1.1 has only the connection to stop
    private void applyResponsePause(HttpStream request, boolean paused) {
        if (negotiatedVersion == HttpVersion.HTTP_2_0) {
            int streamId = findStreamId(request);
            if (streamId < 0 || h2FlowControl == null) {
                return;     // not sent yet: applied when it is
            }
            if (paused) {
                h2FlowControl.pauseStream(streamId);
                return;
            }
            int increment = h2FlowControl.resumeStream(streamId);
            if (increment > 0) {
                try {
                    h2Writer.writeWindowUpdate(streamId, increment);
                    h2Writer.flush();
                } catch (IOException e) {
                    events().warn("warn.error_sending_window_update").thrown(e).emit();
                }
            }
            return;
        }
        if (currentStream != request) {
            return;
        }
        if (paused) {
            // silence is expected while nothing is being read
            cancelIdleTimeout();
            endpoint.pauseRead();
        } else {
            resetIdleTimeout();
            endpoint.resumeRead();
        }
    }

    private PendingRequest waitingForStream(HttpStream request) {
        for (PendingRequest pending : pendingRequests) {
            if (pending.request == request) {
                return pending;
            }
        }
        return null;
    }

    // whether the request has no stream and there is none to give it now
    private boolean mustWaitForStream(HttpStream request) {
        return negotiatedVersion == HttpVersion.HTTP_2_0
                && !streamIdByRequest.containsKey(request)
                && (activeStreams.size() >= maxConcurrentStreams
                        || waitingForStream(request) != null);
    }

    @Override
    public int sendRequestBody(final HttpStream request, ByteBuffer data) {
        if (data == null) {
            return 0;
        }
        PendingRequest waiting = waitingForStream(request);
        if (waiting != null) {
            // the piece the request object was holding back: it takes no
            // more while it waits, and does not use this one again
            final ByteBuffer held = data;
            waiting.deferred.add(new Runnable() {
                @Override
                public void run() {
                    sendRequestBody(request, held);
                }
            });
            return held.remaining();
        }
        if (negotiatedVersion == HttpVersion.HTTP_2_0) {
            return sendHTTP2Data(request, data);
        }
        if (endpoint != null && endpoint.getSelectorLoop() != null
                && Thread.currentThread() != endpoint.getSelectorLoop().getThread()) {
            // what has been taken is the caller's again, so copy it
            final ByteBuffer copy = ByteBuffer.allocate(data.remaining());
            copy.put(data);
            copy.flip();
            handedOver.addAndGet(copy.remaining());
            endpoint.getSelectorLoop().invokeLater(new Runnable() {
                @Override
                public void run() {
                    handedOver.addAndGet(-copy.remaining());
                    sendHTTP11Data(request, copy);
                }
            });
            return copy.capacity();
        }
        return sendHTTP11Data(request, data);
    }

    // how much request body may be waiting to go
    private static final int REQUEST_BODY_WINDOW = 256 * 1024;

    // body taken on other threads and not yet given to the connection
    private final AtomicInteger handedOver = new AtomicInteger();

    @Override
    int requestBodyRoom(HttpStream request) {
        if (endpoint == null) {
            return Integer.MAX_VALUE;
        }
        if (mustWaitForStream(request)) {
            return 0;
        }
        return Math.max(0, REQUEST_BODY_WINDOW - endpoint.pendingWriteBytes()
                - handedOver.get() - request.unsentBody.get());
    }

    // requests waiting for room
    private final Map<HttpStream, Runnable> writableCallbacks =
            new LinkedHashMap<HttpStream, Runnable>();
    private final Runnable writable = new Runnable() {
        @Override
        public void run() {
            // not those whose data flow control is still holding back
            List<Runnable> ready = new ArrayList<Runnable>();
            for (Iterator<Map.Entry<HttpStream, Runnable>> it =
                    writableCallbacks.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<HttpStream, Runnable> entry = it.next();
                if (entry.getKey().unsentBody.get() == 0
                        && waitingForStream(entry.getKey()) == null) {
                    ready.add(entry.getValue());
                    it.remove();
                }
            }
            for (Runnable callback : ready) {
                callback.run();
            }
        }
    };

    @Override
    void onWritable(final HttpStream request, final Runnable callback) {
        if (runOnSelectorLoop(new Runnable() {
            @Override
            public void run() {
                onWritable(request, callback);
            }
        })) {
            return;
        }
        if (callback == null) {
            writableCallbacks.remove(request);
            return;
        }
        writableCallbacks.put(request, callback);
        if (request.unsentBody.get() == 0 && waitingForStream(request) == null) {
            whenOutputDrained();
        }
        // otherwise, once the data held for this request has been framed
    }

    private void whenOutputDrained() {
        if (endpoint.pendingWriteBytes() > 0) {
            endpoint.onWriteReady(writable);
        } else {
            // nothing is waiting to be sent, so the transport will not call;
            // a timer does, and not from inside this call
            endpoint.scheduleTimer(0, writable);
        }
    }

    // some of the data held for a request has been framed
    private void framed(AtomicInteger unsent, int bytes) {
        if (unsent != null && unsent.addAndGet(-bytes) == 0
                && !writableCallbacks.isEmpty()) {
            whenOutputDrained();
        }
    }

    @Override
    void endRequestWithTrailers(HttpStream request, List<Header> trailers) {
        if (runOnSelectorLoop(new Runnable() {
            @Override
            public void run() {
                endRequestWithTrailers(request, trailers);
            }
        })) {
            return;
        }
        PendingRequest waiting = waitingForStream(request);
        if (waiting != null) {
            waiting.deferred.add(new Runnable() {
                @Override
                public void run() {
                    endRequestWithTrailers(request, trailers);
                }
            });
            return;
        }
        if (request.getRequestContentCoding() != null) {
            // finish the content coding; the trailers end the stream
            sendRequestBodyEncoded(request, ByteBuffer.allocate(0), true);
        }
        if (negotiatedVersion == HttpVersion.HTTP_2_0) {
            sendHTTP2Trailers(request, trailers);
        } else {
            sendHTTP11Trailers(trailers);
        }
    }

    @Override
    public void sendLastRequestBody(HttpStream request, ByteBuffer data) {
        if (runOnSelectorLoop(new Runnable() {
            @Override
            public void run() {
                sendLastRequestBody(request, data);
            }
        })) {
            return;
        }
        PendingRequest waiting = waitingForStream(request);
        if (waiting != null) {
            final ByteBuffer held = data;
            waiting.deferred.add(new Runnable() {
                @Override
                public void run() {
                    sendLastRequestBody(request, held);
                }
            });
            return;
        }
        if (request.getRequestContentCoding() != null) {
            sendRequestBodyEncoded(request, data, true);
            if (negotiatedVersion == HttpVersion.HTTP_2_0) {
                endHTTP2Data(request);
            } else {
                endHTTP11Data(request);
            }
            return;
        }
        if (negotiatedVersion == HttpVersion.HTTP_2_0) {
            // the last DATA frame carries END_STREAM
            int streamId = findStreamId(request);
            if (streamId < 0) {
                events().warn("warn.unknown_stream_data").emit();
                return;
            }
            request.unsentBody.addAndGet(data.remaining());
            sendData(streamId, data, true, request.unsentBody);
            return;
        }
        sendHTTP11Data(request, data);
        endHTTP11Data(request);
    }

    @Override
    public int sendRequestBodyEncoded(HttpStream request, ByteBuffer data, boolean end) {
        if (data == null) {
            data = ByteBuffer.allocate(0);
        }
        PendingRequest waiting = waitingForStream(request);
        if (waiting != null) {
            final ByteBuffer held = data;
            final boolean last = end;
            waiting.deferred.add(new Runnable() {
                @Override
                public void run() {
                    sendRequestBodyEncoded(request, held, last);
                }
            });
            return held.remaining();
        }
        int plainBytes = data.remaining();
        try {
            ContentEncoding.Encoder encoder = request.getOrCreateRequestContentEncoder();
            if (encoder == null) {
                return 0;
            }
            encoder.write(data, end);
            flushRequestEncoded(request, encoder);
            if (end) {
                request.closeRequestContentEncoder();
            }
        } catch (ContentEncoding.ContentEncodingException e) {
            HttpResponseHandler responseHandler = request.getHandler();
            if (responseHandler != null) {
                responseHandler.failed(new IOException(e.getMessage(), e));
            }
            return 0;
        }
        return plainBytes;
    }

    private void flushRequestEncoded(HttpStream request, ContentEncoding.Encoder encoder)
            throws ContentEncoding.ContentEncodingException {
        ByteBuffer encoded;
        while ((encoded = encoder.readEncoded()) != null) {
            if (negotiatedVersion == HttpVersion.HTTP_2_0) {
                sendHTTP2Data(request, encoded);
            } else {
                sendHTTP11Data(request, encoded);
            }
        }
    }

    @Override
    public void endRequestBody(HttpStream request) {
        if (runOnSelectorLoop(new Runnable() {
            @Override
            public void run() {
                endRequestBody(request);
            }
        })) {
            return;
        }
        PendingRequest waiting = waitingForStream(request);
        if (waiting != null) {
            waiting.deferred.add(new Runnable() {
                @Override
                public void run() {
                    endRequestBody(request);
                }
            });
            return;
        }
        if (request.getRequestContentCoding() != null) {
            sendRequestBodyEncoded(request, ByteBuffer.allocate(0), true);
            if (negotiatedVersion == HttpVersion.HTTP_2_0) {
                endHTTP2Data(request);
            } else {
                endHTTP11Data(request);
            }
            return;
        }
        if (negotiatedVersion == HttpVersion.HTTP_2_0) {
            endHTTP2Data(request);
        } else {
            endHTTP11Data(request);
        }
    }

    @Override
    public void cancelRequest(HttpStream request) {
        if (pausedResponses.remove(request) && endpoint != null
                && negotiatedVersion != HttpVersion.HTTP_2_0) {
            applyResponsePause(request, false);
        }
        // Also check the pending queue before active streams
        for (Iterator<PendingRequest> it = pendingRequests.iterator();
                it.hasNext(); ) {
            if (it.next().request == request) {
                it.remove();
            }
        }

        Integer streamId = streamIdByRequest.remove(request);

        if (streamId != null) {
            activeStreams.remove(streamId);

            if (negotiatedVersion == HttpVersion.HTTP_2_0) {
                sendHTTP2Reset(streamId);
            }

            HttpResponseHandler responseHandler = request.getHandler();
            if (responseHandler != null) {
                responseHandler.failed(new CancellationException("Request cancelled"));
            }
            drainPendingRequests();
        }
        maybeCloseWhenIdle();
    }

    // -------------------------------------------------------------------------
    // HTTP/1.1 implementation
    // -------------------------------------------------------------------------

    // RFC 3986 section 3.2.2 / RFC 9110 section 7.2: an IPv6 literal must be
    // bracketed in the Host header / :authority pseudo-header, or the colons
    // are ambiguous with the port separator -- "::1:8080" cannot be parsed
    // back into address and port, so the server correctly rejects it.
    private String formatHost() {
        if (host.indexOf('[') >= 0) {
            return host;
        }
        if (HostsFile.parseLiteralIPv6(host) != null) {
            return "[" + host + "]";
        }
        return host;
    }

    // RFC 9112 section 3.1: request-line = method SP request-target SP HTTP-version
    // RFC 9112 section 3.2 / RFC 9110 section 7.2: Host header required
    private void sendHTTP11Request(HttpStream request, boolean hasBody) {
        if (Boolean.getBoolean("gumdrop.http.debug")) {
            events().info("info.debug_send_http11_request")
                    .attr("method", request.getMethod())
                    .attr("path", request.getPath()).emit();
        }
        StringBuilder sb = new StringBuilder();

        // RFC 9112 section 3.1: request-line
        sb.append(request.getMethod());
        sb.append(" ");
        sb.append(request.getPath());
        sb.append(" HTTP/1.1\r\n");

        // RFC 9112 section 6.2: no Content-Length with Transfer-Encoding
        if (HeaderFields.containsName(request.getHeaders(), "Transfer-Encoding")) {
            HeaderFields.removeAll(request.getHeaders(), "Content-Length");
        }

        // RFC 9110 section 7.2: Host header
        String hostHeader = formatHost();
        if ((secure && port != 443) || (!secure && port != 80)) {
            hostHeader = hostHeader + ":" + port;
        }
        sb.append("Host: ");
        sb.append(hostHeader);
        sb.append("\r\n");

        if (traceContext != null && !HeaderFields.containsName(request.getHeaders(), "traceparent")) {
            String traceparent = traceContext.getTraceparent();
            if (traceparent != null) {
                sb.append("traceparent: ");
                sb.append(traceparent);
                sb.append("\r\n");
            }
        }

        applyDefaultAcceptEncoding(request);

        List<Header> headers = request.getHeaders();
        for (Header header : headers) {
            sb.append(header.getName());
            sb.append(": ");
            sb.append(header.getValue());
            sb.append("\r\n");
        }

        // RFC 9113 section 3.1: h2c upgrade (deprecated but intentionally retained)
        boolean attemptingH2cUpgrade = false;
        if (h2cUpgradeEnabled && !h2cUpgradeAttempted && !h2cUpgradeInFlight && !secure) {
            sb.append("Connection: Upgrade, HTTP2-Settings\r\n");
            sb.append("Upgrade: h2c\r\n");
            sb.append("HTTP2-Settings: ");
            sb.append(createHTTP2SettingsHeaderValue());
            sb.append("\r\n");
            h2cUpgradeInFlight = true;
            h2cUpgradeAttempted = true;
            h2cUpgradeRequest = request;
            attemptingH2cUpgrade = true;
        } else if (!HeaderFields.containsName(headers, "Connection")) {
            // RFC 9112 section 9.6: persistent connections via Connection header
            sb.append("Connection: keep-alive\r\n");
        }

        // RFC 9112 section 7.1: chunked transfer coding for request body
        if (hasBody && !HeaderFields.containsName(headers, "Content-Length") && !HeaderFields.containsName(headers, "Transfer-Encoding")) {
            sb.append("Transfer-Encoding: chunked\r\n");
            HeaderFields.add(request.getHeaders(), "Transfer-Encoding", "chunked");
        }

        sb.append("\r\n");

        byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
        endpoint.send(ByteBuffer.wrap(bytes));

        parseState = ParseState.STATUS_LINE;
        responseStatus = null;
        responseHeaders = new ArrayList<Header>();
        h1Events.clear();
        // RFC 9112 section 6.3: a response to HEAD, or to a successful
        // CONNECT, is read accordingly
        responseParser().expectResponseTo(HttpMethod.of(request.getMethod()));

        if (attemptingH2cUpgrade) {
            LOGGER.fine(MessageFormat.format(L10N.getString("debug.sent_http11_h2c_upgrade"), request.getMethod(), request.getPath()));
        } else {
            LOGGER.fine(MessageFormat.format(L10N.getString("debug.sent_http11_request"), request.getMethod(), request.getPath()));
        }
    }

    // RFC 9113 section 3.1: Base64url-encoded SETTINGS payload (no padding)
    private String createHTTP2SettingsHeaderValue() {
        ByteBuffer payload = ByteBuffer.allocate(6);
        payload.put((byte) 0x00);
        payload.put((byte) 0x02);
        payload.put((byte) 0x00);
        payload.put((byte) 0x00);
        payload.put((byte) 0x00);
        payload.put((byte) 0x00);
        payload.flip();
        byte[] settingsBytes = new byte[payload.remaining()];
        payload.get(settingsBytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(settingsBytes);
    }

    // RFC 9112 section 7.1: chunked transfer coding for request body data
    private int sendHTTP11Data(HttpStream request, ByteBuffer data) {
        int bytes = data.remaining();
        if (bytes == 0) {
            // A zero-length chunk is the chunked terminator (RFC 9112
            // section 7.1): an empty write must not end the body early
            return 0;
        }

        if (HeaderFields.containsName(request.getHeaders(), "Transfer-Encoding")) {
            String chunkHeader = Integer.toHexString(bytes) + "\r\n";
            endpoint.send(ByteBuffer.wrap(chunkHeader.getBytes(StandardCharsets.US_ASCII)));
            endpoint.send(data);
            endpoint.send(ByteBuffer.wrap("\r\n".getBytes(StandardCharsets.US_ASCII)));
        } else {
            endpoint.send(data);
        }

        return bytes;
    }

    // RFC 9112 section 7.1: final zero-length chunk terminates body
    private void endHTTP11Data(HttpStream request) {
        if (HeaderFields.containsName(request.getHeaders(), "Transfer-Encoding")) {
            endpoint.send(ByteBuffer.wrap("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII)));
        }
    }

    // RFC 9112 section 7.1.2: the last chunk is followed by trailer fields
    private void sendHTTP11Trailers(List<Header> trailers) {
        StringBuilder sb = new StringBuilder("0\r\n");
        for (Header trailer : trailers) {
            sb.append(trailer.getName()).append(": ").append(trailer.getValue()).append("\r\n");
        }
        sb.append("\r\n");
        endpoint.send(ByteBuffer.wrap(sb.toString().getBytes(StandardCharsets.ISO_8859_1)));
    }

    // -------------------------------------------------------------------------
    // HTTP/2 Request Sending
    // -------------------------------------------------------------------------

    private void sendHTTP2Request(HttpStream request, int streamId, boolean hasBody) {
        try {
            ByteBuffer headerBlock = encodeRequestHeaders(request);

            final int fStreamId = streamId;
            final boolean fHasBody = hasBody;
            endpoint.getSelectorLoop().invokeLater(new SendHeadersTask(fStreamId, headerBlock, fHasBody, request));
        } catch (IOException e) {
            events().warn("warn.error_encoding_h2_request_headers").thrown(e).emit();
            HttpResponseHandler responseHandler = request.getHandler();
            if (responseHandler != null) {
                try {
                    responseHandler.failed(e);
                } catch (Exception ex) {
                    events().warn("warn.error_in_response_handler").thrown(ex).emit();
                }
            }
            activeStreams.remove(streamId);
            streamIdByRequest.remove(request);
            maybeCloseWhenIdle();
        }
    }

    private int sendHTTP2Data(HttpStream request, ByteBuffer data) {
        int streamId = findStreamId(request);
        if (streamId < 0) {
            events().warn("warn.unknown_stream_data").emit();
            return 0;
        }

        int written = data.remaining();
        if (written == 0) {
            return 0;
        }

        request.unsentBody.addAndGet(written);
        sendData(streamId, data, false, request.unsentBody);
        return written;
    }

    // Consumes data. On the connection's thread it is framed, or copied to
    // wait for the flow-control window, before this returns; from any other
    // it is copied to cross over.
    private void sendData(int streamId, ByteBuffer data, boolean endStream,
            AtomicInteger unsent) {
        SelectorLoop loop = endpoint.getSelectorLoop();
        if (Thread.currentThread() == loop.getThread()) {
            new SendDataTask(streamId, data, endStream, unsent, false).run();
            data.position(data.limit());
            return;
        }
        ByteBuffer copy = ByteBufferPool.acquire(data.remaining());
        copy.put(data);
        copy.flip();
        loop.invokeLater(new SendDataTask(streamId, copy, endStream, unsent, true));
    }

    // RFC 9113 section 8.1: trailers are a final HEADERS frame ending the
    // stream. They are encoded where they are written, so the HPACK table
    // sees header blocks in the order they go out.
    private void sendHTTP2Trailers(HttpStream request, List<Header> trailers) {
        int streamId = findStreamId(request);
        if (streamId < 0) {
            return;
        }
        endpoint.getSelectorLoop().invokeLater(new SendTrailersTask(streamId, trailers, request));
    }

    private void endHTTP2Data(HttpStream request) {
        int streamId = findStreamId(request);
        if (streamId < 0) {
            return;
        }

        final int fStreamId = streamId;
        endpoint.getSelectorLoop().invokeLater(new SendDataTask(fStreamId, EMPTY_BUFFER.duplicate(), true, null, false));
    }

    private void sendHTTP2Reset(int streamId) {
        sendRstStream(streamId, H2FrameHandler.ERROR_CANCEL);
    }

    // RFC 9113 section 8.3.1: request pseudo-headers (:method, :scheme,
    // :authority, :path) before regular headers;
    // RFC 9113 section 8.2.2: connection-specific headers MUST NOT appear
    private ByteBuffer encodeRequestHeaders(HttpStream request) throws IOException {
        applyDefaultAcceptEncoding(request);
        List<Header> headerList = new ArrayList<Header>();

        // RFC 9113 section 8.3.1: required request pseudo-headers
        headerList.add(new Header(":method", request.getMethod()));
        headerList.add(new Header(":scheme", secure ? "https" : "http"));
        headerList.add(new Header(":authority", formatHost() + ":" + port));
        headerList.add(new Header(":path", request.getPath()));

        if (traceContext != null) {
            List<Header> reqHeaders = request.getHeaders();
            if (reqHeaders == null || !HeaderFields.containsName(reqHeaders, "traceparent")) {
                String traceparent = traceContext.getTraceparent();
                if (traceparent != null) {
                    headerList.add(new Header("traceparent", traceparent));
                }
            }
        }

        List<Header> headers = request.getHeaders();
        if (headers != null) {
            // a body encoded here no longer has the length the caller counted
            boolean keepContentLength = request.getRequestContentCoding() == null;
            for (Header header : headers) {
                String name = header.getName().toLowerCase();
                // RFC 9113 section 8.2.2: strip HTTP/1 framing headers
                // (Connection, Keep-Alive, Proxy-Connection, Transfer-Encoding,
                // Upgrade, TE other than "trailers"), which a server must reject.
                // Content-Length is allowed (section 8.1.1), and some servers
                // require it of a request with a body
                String headerValue = header.getValue();
                boolean length = keepContentLength && "content-length".equals(name);
                if ("host".equals(name)
                        || (!length && HttpVersion.isHttp1FramingHeader(name, headerValue))) {
                    continue;
                }
                headerList.add(new Header(name, header.getValue()));
            }
        }

        // Large enough first time: encoding changes the dynamic table, so a
        // block cannot be encoded again after running out of space
        ByteBuffer buffer = ByteBufferPool.acquire(encodedSizeBound(headerList));
        hpackEncoder.encode(buffer, headerList);

        buffer.flip();
        return buffer;
    }

    private int findStreamId(HttpStream request) {
        Integer streamId = streamIdByRequest.get(request);
        return streamId != null ? streamId.intValue() : -1;
    }

    /**
     * Completes the h2c upgrade after receiving 101 Switching Protocols.
     *
     * <p>RFC 9113 section 3.1 deprecates the h2c upgrade mechanism, but
     * we intentionally retain support for it.
     */
    private void completeH2cUpgrade() {
        negotiatedVersion = HttpVersion.HTTP_2_0;
        h2cUpgradeInFlight = false;

        initializeHTTP2();
        sendConnectionPreface();

        if (h2cUpgradeRequest != null) {
            activeStreams.put(1, h2cUpgradeRequest);
            streamIdByRequest.put(h2cUpgradeRequest, 1);
            if (h2FlowControl != null) {
                h2FlowControl.openStream(1);
            }
            nextStreamId = 3;
        }
        h2cUpgradeRequest = null;

        parseState = ParseState.HTTP2_AWAITING_SETTINGS;

        LOGGER.fine(MessageFormat.format(L10N.getString("debug.h2_preface_h2c_complete"), host, port));
    }

    // -------------------------------------------------------------------------
    // Response parsing
    // -------------------------------------------------------------------------

    // -- HTTP/1.x responses (RFC 9112), parsed by Http1Parser --

    private Http1Parser responseParser;
    private final ResponseEvents responseEvents = new ResponseEvents();
    // The events of the response being parsed, held until the client has
    // decided what to do with it (authentication, protocol switch), then
    // replayed to the handler
    private final HttpMessageRecorder h1Events = new HttpMessageRecorder();

    private Http1Parser responseParser() {
        if (responseParser == null) {
            responseParser = Http1Parser.forResponses(responseEvents);
            responseParser.setMaxStartLineLength(maxResponseHeaderSize);
            responseParser.setMaxFieldLineLength(maxResponseHeaderSize);
            responseParser.setMaxFieldCount(MAX_RESPONSE_FIELD_COUNT);
            responseParser.setFieldTap(responseEvents);
        }
        return responseParser;
    }

    /** A parse failure: the connection can no longer be trusted. */
    private void reportParseError(HttpError error, String detail) {
        fatalParseError = true;
        if (error == HttpError.FIELD_SECTION_TOO_LARGE || error == HttpError.URI_TOO_LONG) {
            events().warn("warn.response_header_too_large")
                    .attr("max_response_header_size", maxResponseHeaderSize).emit();
            failAllStreams(new IOException("Response header too large"));
        } else {
            events().warn("warn.invalid_response").attr("detail", detail).emit();
            failAllStreams(new IOException(MessageFormat.format(
                    L10N.getString("err.invalid_response"), detail)));
        }
        close();
    }

    /**
     * Receives the events of the HTTP/1.x response being parsed and carries
     * out the client's part: it keeps the status and fields, handles the
     * responses the client answers itself (a protocol switch, an interim
     * response, an authentication challenge), and hands the rest to the
     * response handler, as the message events and as the older callbacks.
     *
     * <p>It is also the parser's field tap, which supplies the fields as sent,
     * original case and exact text, for the header list the client works
     * from.
     */
    private final class ResponseEvents implements HttpMessageHandler, HeaderFieldHandler {

        /** Set once the header section has ended: further fields are trailers. */
        private boolean headersDone;
        private HttpVersion responseVersion;
        /** The response is a 1xx interim response, which is not delivered. */
        private boolean interim;
        /** Body content has been given to the handler (so its end must be too). */
        private boolean bodyStarted;
        /** Octets of field lines so far in the header section. */
        private int headerBytes;

        private HttpResponseHandler handler() {
            return currentStream != null ? currentStream.getHandler() : null;
        }

        private String text(ByteBuffer b) {
            byte[] octets = new byte[b.remaining()];
            b.duplicate().get(octets);
            return new String(octets, StandardCharsets.ISO_8859_1);
        }

        // the tap: the field as it was sent
        @Override
        public void field(ByteBuffer name, ByteBuffer value) {
            if (headersDone) {
                return;
            }
            // RFC 9112 section 5: protect against unbounded header growth;
            // maxResponseHeaderSize bounds the whole section
            headerBytes += name.remaining() + value.remaining() + 4;
            if (headerBytes > maxResponseHeaderSize) {
                responseParser.handOff();
                reportParseError(HttpError.FIELD_SECTION_TOO_LARGE, "response header section too large");
                return;
            }
            try {
                responseHeaders.add(Header.ofOctets(name, value));
            } catch (IllegalArgumentException e) {
                // the parser has already refused a field like this
            }
        }

        @Override public void method(HttpMethod method) { }
        @Override public void target(ByteBuffer target) { }
        @Override public void scheme(ByteBuffer scheme) { }
        @Override public void authority(ByteBuffer authority) { h1Events.authority(authority); }
        @Override public void protocol(ByteBuffer protocol) { }
        @Override public void version(HttpVersion version) {
            responseVersion = version;
            h1Events.version(version);
        }

        @Override
        public void status(int code) {
            responseStatus = HttpStatus.fromCode(code);
            h1Events.status(code);
        }

        @Override public void reason(ByteBuffer phrase) { h1Events.reason(phrase); }
        @Override public void contentType(ContentType c) { h1Events.contentType(c); }
        @Override public void contentDisposition(ContentDisposition d) { h1Events.contentDisposition(d); }
        @Override public void longHeader(String name, long value) { h1Events.longHeader(name, value); }
        @Override public void dateHeader(String name, java.time.Instant value) { h1Events.dateHeader(name, value); }

        @Override
        public void header(String name, ByteBuffer value) {
            if (!headersDone) {
                h1Events.header(name, value);
                return;
            }
            // a trailer field, after the body
            HttpResponseHandler responseHandler = handler();
            if (responseHandler == null || discardingBody || omitContentEncodingHeader(name)) {
                return;
            }
            if (currentStream.isMessageEvents()) {
                responseHandler.header(name, value.asReadOnlyBuffer());
            }
        }

        @Override
        public void endHeaders() {
            headersDone = true;
            HttpStatus status = responseStatus;

            // RFC 9112 section 6.1: only chunked is decoded here, and in an
            // HTTP/1.0 message Transfer-Encoding means the framing is wrong
            String coding = HeaderFields.getCombinedValue(responseHeaders, "Transfer-Encoding");
            if (coding != null && (responseVersion == HttpVersion.HTTP_1_0
                    || !HttpUtils.isChunkedTransferEncoding(coding))) {
                reportParseError(HttpError.UNSUPPORTED_TRANSFER_CODING,
                        "unsupported transfer coding in response");
                return;
            }

            // RFC 9110 section 15.2.2: 101 Switching Protocols
            if (status == HttpStatus.SWITCHING_PROTOCOLS) {
                if (h2cUpgradeInFlight) {
                    String upgrade = HeaderFields.getValue(responseHeaders, "upgrade");
                    if (upgrade != null && upgrade.equalsIgnoreCase("h2c")) {
                        LOGGER.fine(L10N.getString("debug.h2c_upgrade_accepted"));
                        responseParser.handOff();
                        completeH2cUpgrade();
                        return;
                    }
                    h2cUpgradeInFlight = false;
                }
                HttpMessageHandler switchEvents = protocolSwitchEvents();
                if (switchEvents != null) {
                    h1Events.replay(switchEvents);
                    switchEvents.endHeaders();
                }
                if (handleProtocolSwitch(status)) {
                    // the bytes that follow the headers belong to the new
                    // protocol: receive() hands them to the subclass
                    responseParser.handOff();
                    return;
                }
                // a 101 nothing asked for: the bytes that follow are in a
                // protocol this client does not speak
                events().warn("warn.unexpected_101_response").emit();
                h1Events.clear();
                responseParser.handOff();
                reportParseError(HttpError.MALFORMED, "unexpected 101 Switching Protocols");
                return;
            }
            if (h2cUpgradeInFlight) {
                LOGGER.fine(L10N.getString("debug.h2c_upgrade_declined"));
                h2cUpgradeInFlight = false;
                h2cUpgradeRequest = null;
            }

            // RFC 9110 section 15.2: discard 1xx interim responses
            if (status.isInformational()) {
                interim = true;
                h1Events.clear();
                return;
            }

            if (status == HttpStatus.UNAUTHORIZED
                    && username != null && password != null && !authRetryPending) {
                String wwwAuth = selectChallenge(responseHeaders, "www-authenticate");
                if (wwwAuth != null && canAnswerChallenge(wwwAuth)) {
                    pendingAuthChallenge = wwwAuth;
                    pendingProxyAuth = false;
                    discardingBody = true;
                    h1Events.clear();
                    return;
                }
            }

            // RFC 9110 section 11.7.1: 407 Proxy Authentication Required
            if (status == HttpStatus.PROXY_AUTHENTICATION_REQUIRED
                    && username != null && password != null && !authRetryPending) {
                String proxyAuth = selectChallenge(responseHeaders, "proxy-authenticate");
                if (proxyAuth != null && canAnswerChallenge(proxyAuth)) {
                    pendingAuthChallenge = proxyAuth;
                    pendingProxyAuth = true;
                    discardingBody = true;
                    h1Events.clear();
                    return;
                }
            }

            authRetryPending = false;

            HttpResponseHandler responseHandler = handler();
            if (responseHandler != null) {
                if (omitContentEncodingHeader("content-encoding")) {
                    h1Events.removeFields("content-encoding");
                }
                currentStream.setMessageEvents();
                h1Events.replay(responseHandler);
                prepareInboundResponseDecoding(currentStream, responseHeaders);
            }
            h1Events.clear();

            if (!altSvcNotified && altSvcListener != null) {
                String altSvc = HeaderFields.getValue(responseHeaders, "alt-svc");
                if (altSvc != null) {
                    altSvcNotified = true;
                    altSvcListener.altSvcReceived(altSvc);
                }
            }
        }

        @Override
        public void bodyContent(ByteBuffer data) {
            if (discardingBody || interim) {
                return;
            }
            HttpResponseHandler responseHandler = handler();
            if (responseHandler == null) {
                return;
            }
            bodyStarted = true;
            ByteBuffer bodyData = ByteBufferPool.acquire(data.remaining());
            bodyData.put(data);
            bodyData.flip();
            try {
                feedResponseBody(currentStream, bodyData);
            } finally {
                ByteBufferPool.release(bodyData);
            }
        }

        @Override
        public void endMessage() {
            boolean wasBody = bodyStarted;
            bodyStarted = false;
            headersDone = false;
            headerBytes = 0;
            if (interim) {
                interim = false;
                // the final response follows
                responseHeaders = new ArrayList<Header>();
                responseStatus = null;
                return;
            }
            if (discardingBody) {
                completeBodyDiscard();
                return;
            }
            if (wasBody) {
                finishResponseBody(currentStream);
            }
            completeResponse();
        }

        @Override
        public void error(HttpError error, String detail) {
            reportParseError(error, detail);
        }

        @Override
        public void failed(Exception cause) {
            // transport failures reach the client through disconnected()/error()
        }
    }

    // RFC 9112 section 9.3: persistent connection ready for reuse after response
    private void completeResponse() {
        if (currentStream != null && pausedResponses.remove(currentStream)) {
            // the next response on this connection is to be read
            applyResponsePause(currentStream, false);
        }
        HttpResponseHandler responseHandler = null;
        if (currentStream != null) {
            responseHandler = currentStream.getHandler();
        }

        // RFC 9112 section 9.6: Connection: close means the server
        // will close after this response - do not reuse
        boolean serverClose = responseHeaders != null
                && "close".equalsIgnoreCase(HeaderFields.getValue(responseHeaders, "connection"));

        boolean currentStreamWasMessageEvents = currentStream != null && currentStream.isMessageEvents();
        Integer streamId = currentStream != null ? streamIdByRequest.remove(currentStream) : null;
        if (streamId != null) {
            activeStreams.remove(streamId);
        }
        currentStream = null;
        parseState = ParseState.IDLE;

        if (responseHandler != null) {
            if (Boolean.getBoolean("gumdrop.http.debug")) {
                events().info("info.debug_calling_handler_close").emit();
            }
            if (currentStreamWasMessageEvents) {
                responseHandler.endMessage();
            }
            if (Boolean.getBoolean("gumdrop.http.debug")) {
                events().info("info.debug_handler_close_returned").emit();
            }
        }

        if (serverClose) {
            LOGGER.fine(L10N.getString("debug.connection_close_closing"));
            close();
        } else {
            LOGGER.fine(L10N.getString("debug.response_complete"));
            maybeCloseWhenIdle();
        }
    }

    private void processHTTP2Response(ByteBuffer data) {
        h2Parser.receive(data);
    }

    // -------------------------------------------------------------------------
    // Authentication
    // -------------------------------------------------------------------------

    // RFC 9110 section 11.6.1 / 11.7.1: authentication retry for
    // 401 (WWW-Authenticate) and 407 (Proxy-Authenticate)
    // A challenge this client cannot answer (unsupported scheme, unusable
    // Digest parameters) must reach the response handler as an ordinary
    // error response: swallowing it would leave the connection waiting
    // for a retry that is never sent
    private boolean canAnswerChallenge(String challenge) {
        if (currentStream == null || !currentStream.canResend()) {
            return false;
        }
        String authHeader = computeAuthorization(challenge, currentStream.getMethod(),
                currentStream.getPath());
        return authHeader != null;
    }

    private boolean attemptAuthentication(String challenge) {
        if (currentStream == null) {
            return false;
        }

        String scheme = parseAuthScheme(challenge);
        String authHeader = computeAuthorization(challenge, currentStream.getMethod(),
                currentStream.getPath());

        if (authHeader != null) {
            authRetryPending = true;

            HttpStream retryStream = new HttpStream(this, currentStream.getMethod(), currentStream.getPath(),
                    currentStream.getHandler());

            for (Header h : currentStream.getHeaders()) {
                retryStream.header(h.getName(), h.getValue());
            }

            // RFC 9110 section 11.6.2 / 11.7.2
            String headerName = pendingProxyAuth ? "Proxy-Authorization" : "Authorization";
            retryStream.header(headerName, authHeader);

            HttpResponseHandler responseHandler = currentStream.getHandler();

            Integer oldStreamId = streamIdByRequest.remove(currentStream);
            if (oldStreamId != null) {
                activeStreams.remove(oldStreamId);
            }

            currentStream = null;

            retryStream.sendWithoutBody();

            LOGGER.fine(MessageFormat.format(L10N.getString("debug.auth_retry_scheme"), scheme));
            return true;
        }

        return false;
    }

    /**
     * Picks the challenge to answer when a server sends several (RFC 9110
     * section 11.6.1 lets it offer one per scheme or algorithm): a Digest
     * challenge with an algorithm this client accepts, else Basic, else the
     * first. A Digest challenge for MD5 is never selected.
     */
    private String selectChallenge(List<Header> headers, String name) {
        List<String> values = HeaderFields.getValues(headers, name);
        if (values.isEmpty()) {
            return null;
        }
        String basic = null;
        for (String value : values) {
            String scheme = parseAuthScheme(value);
            if ("digest".equalsIgnoreCase(scheme) && isAcceptedDigestAlgorithm(
                    parseDirective(value, "algorithm"))) {
                return value;
            }
            if (basic == null && "basic".equalsIgnoreCase(scheme)) {
                basic = value;
            }
        }
        return basic != null ? basic : values.get(0);
    }

    /**
     * RFC 7616 algorithms this client will answer. MD5 and MD5-sess are
     * refused as insecure, and so is an absent algorithm, which the RFC
     * defines to mean MD5.
     */
    private static boolean isAcceptedDigestAlgorithm(String algorithm) {
        return "SHA-256".equalsIgnoreCase(algorithm)
                || "SHA-256-sess".equalsIgnoreCase(algorithm);
    }

    private String computeAuthorization(String challenge, String method, String path) {
        String scheme = parseAuthScheme(challenge);
        if ("basic".equalsIgnoreCase(scheme)) {
            return computeBasicAuth();
        }
        if ("digest".equalsIgnoreCase(scheme)) {
            return computeDigestAuth(challenge, method, path);
        }
        return null;
    }

    /**
     * Returns the Authorization (or Proxy-Authorization) value to retry an
     * HTTP/2 request with when its response is a 401/407 challenge this
     * client can answer, or null if the response is to be delivered as is.
     * Requests that carried a body are not retried (see
     * {@link HttpStream#canResend}).
     */
    private String h2AuthorizationFor(HttpStream stream, HttpStatus status, List<Header> headers) {
        if (username == null || password == null || stream.isAuthRetry()) {
            return null;
        }
        String challenge;
        if (status == HttpStatus.UNAUTHORIZED) {
            challenge = selectChallenge(headers, "www-authenticate");
        } else if (status == HttpStatus.PROXY_AUTHENTICATION_REQUIRED) {
            challenge = selectChallenge(headers, "proxy-authenticate");
        } else {
            return null;
        }
        if (challenge == null) {
            return null;
        }
        if (!stream.canResend()) {
            return null;
        }
        return computeAuthorization(challenge, stream.getMethod(), stream.getPath());
    }

    // Re-sends a challenged HTTP/2 request on a new stream with credentials
    private void retryH2WithAuthorization(HttpStream stream) {
        HttpStream retry = new HttpStream(this, stream.getMethod(), stream.getPath(),
                stream.getHandler());
        for (Header h : stream.getHeaders()) {
            retry.header(h.getName(), h.getValue());
        }
        String headerName = stream.isPendingAuthorizationProxy()
                ? "Proxy-Authorization" : "Authorization";
        retry.header(headerName, stream.getPendingAuthorization());
        retry.markAuthRetry();
        retry.sendWithoutBody();
    }

    private String parseAuthScheme(String wwwAuthenticate) {
        int space = wwwAuthenticate.indexOf(' ');
        if (space > 0) {
            return wwwAuthenticate.substring(0, space);
        }
        return wwwAuthenticate;
    }

    // RFC 7617: HTTP Basic Authentication
    private String computeBasicAuth() {
        String credentials = username + ":" + password;
        String encoded = Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8));
        return "Basic " + encoded;
    }

    // RFC 7616: HTTP Digest Access Authentication
    // Supports SHA-256 and SHA-256-sess only; MD5 challenges are refused
    private String computeDigestAuth(String wwwAuthenticate, String method, String uri) {
        String realm = parseDirective(wwwAuthenticate, "realm");
        String nonce = parseDirective(wwwAuthenticate, "nonce");
        String qop = parseDirective(wwwAuthenticate, "qop");
        String opaque = parseDirective(wwwAuthenticate, "opaque");
        String algorithm = parseDirective(wwwAuthenticate, "algorithm");
        String userhashStr = parseDirective(wwwAuthenticate, "userhash");
        boolean userhash = "true".equalsIgnoreCase(userhashStr);

        if (realm == null || nonce == null) {
            events().warn("warn.invalid_digest_challenge").emit();
            return null;
        }

        // RFC 7616 treats an absent algorithm as MD5. MD5 is insecure and
        // is never answered, whether named or implied.
        if (!isAcceptedDigestAlgorithm(algorithm)) {
            events().warn("warn.unsupported_digest_algorithm")
                    .attr("algorithm", algorithm == null ? "MD5" : algorithm).emit();
            return null;
        }

        // Canonical spelling, so the "-sess" test below is case-safe
        algorithm = "SHA-256-sess".equalsIgnoreCase(algorithm) ? "SHA-256-sess" : "SHA-256";

        // RFC 7616 section 3.4: "SHA-256-sess" -> "SHA-256"
        String digestName = algorithm.replace("-sess", "");

        try {
            MessageDigest md = MessageDigest.getInstance(digestName);

            // RFC 7616 section 3.4.4: if userhash is true, the username
            // sent is H(username:realm) instead of the cleartext username
            String displayUsername = username;
            if (userhash) {
                md.reset();
                displayUsername = ByteArrays.toHexString(
                        md.digest((username + ":" + realm)
                                .getBytes(StandardCharsets.UTF_8)));
            }

            md.reset();
            String ha1Input = username + ":" + realm + ":" + password;
            String ha1 = ByteArrays.toHexString(md.digest(ha1Input.getBytes(StandardCharsets.UTF_8)));

            String cnonce = null;
            if (algorithm.endsWith("-sess")) {
                cnonce = generateCnonce();
                md.reset();
                String sessInput = ha1 + ":" + nonce + ":" + cnonce;
                ha1 = ByteArrays.toHexString(md.digest(sessInput.getBytes(StandardCharsets.UTF_8)));
            }

            md.reset();
            String ha2Input = method + ":" + uri;
            String ha2 = ByteArrays.toHexString(md.digest(ha2Input.getBytes(StandardCharsets.UTF_8)));

            String response;
            String nc = "00000001";
            if (cnonce == null) {
                cnonce = generateCnonce();
            }

            if (qop != null && (qop.contains("auth") || qop.contains("auth-int"))) {
                md.reset();
                String responseInput = ha1 + ":" + nonce + ":" + nc + ":" + cnonce + ":auth:" + ha2;
                response = ByteArrays.toHexString(md.digest(responseInput.getBytes(StandardCharsets.UTF_8)));
            } else {
                md.reset();
                String responseInput = ha1 + ":" + nonce + ":" + ha2;
                response = ByteArrays.toHexString(md.digest(responseInput.getBytes(StandardCharsets.UTF_8)));
            }

            StringBuilder auth = new StringBuilder("Digest ");
            auth.append("username=\"");
            auth.append(displayUsername);
            auth.append("\", ");
            auth.append("realm=\"");
            auth.append(realm);
            auth.append("\", ");
            auth.append("nonce=\"");
            auth.append(nonce);
            auth.append("\", ");
            auth.append("uri=\"");
            auth.append(uri);
            auth.append("\", ");
            auth.append("response=\"");
            auth.append(response);
            auth.append("\"");

            if (qop != null) {
                auth.append(", qop=auth");
                auth.append(", nc=");
                auth.append(nc);
                auth.append(", cnonce=\"");
                auth.append(cnonce);
                auth.append("\"");
            }
            if (opaque != null) {
                auth.append(", opaque=\"");
                auth.append(opaque);
                auth.append("\"");
            }
            // RFC 7616 section 3.4: algorithm MUST be present when not MD5
            auth.append(", algorithm=");
            auth.append(algorithm);
            if (userhash) {
                auth.append(", userhash=true");
            }

            return auth.toString();

        } catch (NoSuchAlgorithmException e) {
            events().warn("warn.unsupported_digest_algorithm").attr("algorithm", algorithm).emit();
            return null;
        }
    }

    private String parseDirective(String header, String directive) {
        String search = directive + "=";
        int pos = header.toLowerCase().indexOf(search.toLowerCase());
        if (pos < 0) {
            return null;
        }

        pos += search.length();
        if (pos >= header.length()) {
            return null;
        }

        if (header.charAt(pos) == '"') {
            pos++;
            int end = header.indexOf('"', pos);
            if (end > pos) {
                return header.substring(pos, end);
            }
            return null;
        } else {
            int end = pos;
            while (end < header.length() && header.charAt(end) != ',' && header.charAt(end) != ' ') {
                end++;
            }
            return header.substring(pos, end);
        }
    }

    private String generateCnonce() {
        byte[] bytes = new byte[8];
        ThreadLocalRandom.current().nextBytes(bytes);
        return ByteArrays.toHexString(bytes);
    }

    private void completeBodyDiscard() {
        discardingBody = false;
        if (pendingAuthChallenge != null) {
            String challenge = pendingAuthChallenge;
            pendingAuthChallenge = null;
            attemptAuthentication(challenge);
        }
    }

    /**
     * Returns the host.
     *
     * @return the host
     */
    public String getHost() {
        return host;
    }

    /**
     * Returns the port.
     *
     * @return the port
     */
    public int getPort() {
        return port;
    }

    // -------------------------------------------------------------------------
    // HTTP/2 Initialization
    // -------------------------------------------------------------------------

    // RFC 9113 section 3.4: initialize HTTP/2 connection state
    private void initializeHTTP2() {
        h2Parser = new H2Parser(this);
        h2Writer = new H2Writer(new ConnectionChannel());
        h2FlowControl = new H2FlowControl();
        hpackDecoder = new Decoder(DEFAULT_HEADER_TABLE_SIZE,
                maxResponseHeaderSize);
        hpackEncoder = new Encoder(encoderTableSize, peerMaxHeaderListSize);
    }

    // RFC 9113 section 3.4: client connection preface starts with
    // the 24-octet magic string followed by a SETTINGS frame
    private void sendConnectionPreface() {
        byte[] prefaceBytes = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
        endpoint.send(ByteBuffer.wrap(prefaceBytes));

        endpoint.getSelectorLoop().invokeLater(new SendSettingsTask());
    }

    // -------------------------------------------------------------------------
    // H2FrameHandler Implementation
    // -------------------------------------------------------------------------

    // RFC 9113 section 6.1: DATA frame reception
    @Override
    public void dataFrameReceived(int streamId, boolean endStream, ByteBuffer data) {
        HttpStream stream = activeStreams.get(streamId);
        if (stream == null) {
            events().warn("warn.data_for_unknown_stream").attr("stream_id", streamId).emit();
            sendRstStream(streamId, H2FrameHandler.ERROR_STREAM_CLOSED);
            return;
        }

        int dataLength = data.remaining();

        try {
            if (stream.getPendingAuthorization() == null) {
                feedResponseBody(stream, data);
            }
        } catch (Exception e) {
            events().warn("warn.error_in_response_handler").thrown(e).emit();
        }

        // RFC 9113 section 6.9: receive-side flow control accounting;
        // send WINDOW_UPDATE to replenish the server's send window
        if (h2FlowControl != null && dataLength > 0) {
            h2FlowControl.onDataReceived(streamId, dataLength, h2DataResult);
            try {
                if (h2DataResult.connectionIncrement > 0) {
                    h2Writer.writeWindowUpdate(0, h2DataResult.connectionIncrement);
                }
                if (h2DataResult.streamIncrement > 0) {
                    h2Writer.writeWindowUpdate(streamId, h2DataResult.streamIncrement);
                }
                if (h2DataResult.connectionIncrement > 0 || h2DataResult.streamIncrement > 0) {
                    h2Writer.flush();
                }
            } catch (IOException e) {
                events().warn("warn.error_sending_window_update").thrown(e).emit();
            }
        }

        if (endStream) {
            completeStream(stream, streamId);
        }
    }

    @Override
    public void headersFrameReceived(int streamId, boolean endStream, boolean endHeaders,
            int streamDependency, boolean exclusive, int weight,
            ByteBuffer headerBlockFragment) {
        HttpStream stream = activeStreams.get(streamId);
        if (stream == null) {
            events().warn("warn.headers_for_unknown_stream").attr("stream_id", streamId).emit();
            sendRstStream(streamId, H2FrameHandler.ERROR_STREAM_CLOSED);
            return;
        }

        if (!appendHeaderBlockFragment(streamId, headerBlockFragment)) {
            return;
        }

        if (endHeaders) {
            processHeaders(stream, streamId, endStream);
        } else {
            continuationEndStream = endStream;
        }
    }

    // RFC 9113 section 5.3: priority signaling is deprecated
    @Override
    public void priorityFrameReceived(int streamId, int streamDependency,
            boolean exclusive, int weight) {
    }

    @Override
    public void priorityUpdateFrameReceived(int prioritizedStreamId, String fieldValue) {
        // RFC 9218 section 7.1: a server MUST NOT send PRIORITY_UPDATE.
        sendGoaway(H2FrameHandler.ERROR_PROTOCOL_ERROR);
        close();
    }

    @Override
    public void rstStreamFrameReceived(int streamId, int errorCode) {
        HttpStream stream = activeStreams.remove(streamId);
        if (stream != null) {
            streamIdByRequest.remove(stream);
            HttpResponseHandler responseHandler = stream.getHandler();
            if (responseHandler != null) {
                try {
                    String errorName = H2FrameHandler.errorToString(errorCode);
                    String msg = MessageFormat.format(L10N.getString("err.stream_reset"), errorName);
                    responseHandler.failed(new IOException(msg));
                } catch (Exception e) {
                    events().warn("warn.error_in_response_handler").thrown(e).emit();
                }
            }
            drainPendingRequests();
        }
        maybeCloseWhenIdle();
    }

    // RFC 9113 section 6.5: SETTINGS frame reception
    @Override
    public void settingsFrameReceived(boolean ack, Map<Integer, Integer> settings) {
        if (parseState == ParseState.HTTP2_AWAITING_SETTINGS) {
            parseState = ParseState.HTTP2;
            LOGGER.fine(L10N.getString("debug.h2_handshake_complete"));
        }

        if (!ack) {
            // RFC 9113 section 6.5.2: process peer's settings
            for (Map.Entry<Integer, Integer> entry : settings.entrySet()) {
                int identifier = entry.getKey();
                int value = entry.getValue();
                switch (identifier) {
                    case H2FrameHandler.SETTINGS_HEADER_TABLE_SIZE:
                        // RFC 7541 Section 6.3: dynamic table size update
                        // a setting is unsigned: negative here means very large
                        encoderTableSize = value < 0 ? DEFAULT_HEADER_TABLE_SIZE
                                : Math.min(value, DEFAULT_HEADER_TABLE_SIZE);
                        break;
                    case H2FrameHandler.SETTINGS_ENABLE_PUSH:
                        serverPushEnabled = (value == 1);
                        break;
                    case H2FrameHandler.SETTINGS_MAX_CONCURRENT_STREAMS:
                        maxConcurrentStreams = value;
                        break;
                    case H2FrameHandler.SETTINGS_INITIAL_WINDOW_SIZE:
                        // RFC 9113 section 6.9.2: adjust all stream send windows
                        initialWindowSize = value;
                        if (h2FlowControl != null) {
                            if (h2FlowControl.onSettingsInitialWindowSize(value)) {
                                // RFC 9113 section 6.9.2: overflow is FLOW_CONTROL_ERROR
                                sendGoaway(H2FrameHandler.ERROR_FLOW_CONTROL_ERROR,
                                        "SETTINGS_INITIAL_WINDOW_SIZE overflow");
                                close();
                                return;
                            }
                        }
                        break;
                    case H2FrameHandler.SETTINGS_MAX_FRAME_SIZE:
                        peerMaxFrameSize = value;
                        break;
                    case H2FrameHandler.SETTINGS_MAX_HEADER_LIST_SIZE:
                        peerMaxHeaderListSize = value < 0 ? Integer.MAX_VALUE : value;
                        break;
                    case H2FrameHandler.SETTINGS_ENABLE_CONNECT_PROTOCOL:
                        serverEnablesConnectProtocol = (value == 1);
                        break;
                }
            }
            if (hpackEncoder != null) {
                hpackEncoder.setHeaderTableSize(encoderTableSize);
                hpackEncoder.setMaxHeaderListSize(peerMaxHeaderListSize);
            }
            if (!initialSettingsReceived) {
                initialSettingsReceived = true;
                List<Runnable> pending = new ArrayList<Runnable>(connectProtocolCallbacks);
                connectProtocolCallbacks.clear();
                for (Runnable task : pending) {
                    task.run();
                }
            }
            // RFC 9113 section 6.5: ACK peer's SETTINGS
            sendSettingsAck();
        }
    }

    // RFC 9113 section 6.6: PUSH_PROMISE reception
    @Override
    public void pushPromiseFrameReceived(int streamId, int promisedStreamId,
            boolean endHeaders, ByteBuffer headerBlockFragment) {
        // RFC 9113 section 8.4: refuse server push if disabled
        if (!serverPushEnabled) {
            sendRstStream(promisedStreamId, H2FrameHandler.ERROR_REFUSED_STREAM);
            return;
        }

        // Track highest server-initiated stream ID for GOAWAY
        if (promisedStreamId > highestServerStreamId) {
            highestServerStreamId = promisedStreamId;
        }

        if (!appendHeaderBlockFragment(promisedStreamId, headerBlockFragment)) {
            return;
        }

        if (endHeaders) {
            processPushPromise(streamId, promisedStreamId);
        } else {
            continuationPromisedStreamId = promisedStreamId;
        }
    }

    private void processPushPromise(int associatedStreamId, int promisedStreamId) {
        if (headerBlockBuffer == null) {
            sendRstStream(promisedStreamId, H2FrameHandler.ERROR_REFUSED_STREAM);
            return;
        }

        headerBlockBuffer.flip();
        // the promised request as message events, held until the block is
        // known to be well formed
        final HttpMessageRecorder promised = new HttpMessageRecorder();
        final FieldSectionAdapter adapter = new FieldSectionAdapter(promised,
                HttpVersion.HTTP_2_0, FieldSectionAdapter.Kind.REQUEST);
        try {
            hpackDecoder.decode(headerBlockBuffer, adapter);
        } catch (IOException e) {
            events().warn("warn.hpack_decode_push_promise").thrown(e).emit();
            sendGoaway(H2FrameHandler.ERROR_COMPRESSION_ERROR,
                    "HPACK decode error in PUSH_PROMISE");
            return;
        } finally {
            headerBlockBuffer = null;
        }
        if (!adapter.finish()) {
            // RFC 9113 section 8.1.1: a malformed message is a stream error.
            // The block was decoded in full, so the HPACK state is intact.
            sendRstStream(promisedStreamId, H2FrameHandler.ERROR_PROTOCOL_ERROR);
            return;
        }

        HttpStream associatedStream = activeStreams.get(associatedStreamId);
        HttpResponseHandler responseHandler = (associatedStream != null)
                ? associatedStream.getHandler() : null;
        if (responseHandler == null) {
            sendRstStream(promisedStreamId, H2FrameHandler.ERROR_REFUSED_STREAM);
            return;
        }

        HttpResponseHandler pushed = null;
        final String[] requestLine = new String[2];
        try {
            PushPromiseHandler promiseHandler = responseHandler.pushPromise();
            if (promiseHandler != null) {
                promised.replay(promiseHandler);
                promiseHandler.endMessage();
                pushed = promiseHandler.pushedResponse();
            }
        } catch (Exception e) {
            events().warn("warn.error_push_promise_callback").thrown(e).emit();
        }
        if (pushed == null) {
            sendRstStream(promisedStreamId, H2FrameHandler.ERROR_REFUSED_STREAM);
            return;
        }

        // the request line, for the stream that will carry the response
        promised.replay(new PushPromiseHandler() {
            @Override public void method(HttpMethod method) {
                requestLine[0] = method.toString();
            }
            @Override public void target(ByteBuffer target) {
                requestLine[1] = StandardCharsets.ISO_8859_1.decode(target).toString();
            }
            @Override public HttpResponseHandler pushedResponse() {
                return null;
            }
        });
        HttpStream promisedStream = new HttpStream(HttpClientProtocolHandler.this,
                requestLine[0] != null ? requestLine[0] : "GET",
                requestLine[1] != null ? requestLine[1] : "/");
        promisedStream.attachPushedResponseHandler(pushed);
        activeStreams.put(promisedStreamId, promisedStream);
        streamIdByRequest.put(promisedStream, promisedStreamId);
        if (h2FlowControl != null) {
            h2FlowControl.openStream(promisedStreamId);
        }
    }

    // RFC 9113 section 6.7: PING must be ACK'd with identical payload
    @Override
    public void pingFrameReceived(boolean ack, long opaqueData) {
        if (!ack) {
            try {
                h2Writer.writePing(opaqueData, true);
                h2Writer.flush();
            } catch (IOException e) {
                events().warn("warn.error_sending_ping_ack").thrown(e).emit();
            }
        }
    }

    // RFC 9113 section 6.8: GOAWAY initiates graceful shutdown;
    // streams with IDs greater than lastStreamId were not processed
    @Override
    public void goawayFrameReceived(int lastStreamId, int errorCode, ByteBuffer debugData) {
        events().info("info.goaway_received")
                .attr("last_stream_id", lastStreamId)
                .attr("error", H2FrameHandler.errorToString(errorCode)).emit();

        for (Map.Entry<Integer, HttpStream> entry : activeStreams.entrySet()) {
            if (entry.getKey() > lastStreamId) {
                HttpStream stream = activeStreams.remove(entry.getKey());
                if (stream != null) {
                    HttpResponseHandler responseHandler = stream.getHandler();
                    if (responseHandler != null) {
                        try {
                            responseHandler.failed(new IOException(L10N.getString("err.connection_closed_by_server")));
                        } catch (Exception e) {
                            events().warn("warn.error_in_response_handler").thrown(e).emit();
                        }
                    }
                }
            }
        }

        close();
    }

    // RFC 9113 section 6.9: WINDOW_UPDATE frame reception
    @Override
    public void windowUpdateFrameReceived(int streamId, int windowSizeIncrement) {
        if (h2FlowControl == null) {
            return;
        }
        boolean overflow = h2FlowControl.onWindowUpdate(streamId, windowSizeIncrement);
        // RFC 9113 section 6.9.1: window exceeding 2^31-1 is a flow-control error
        if (overflow) {
            if (streamId == 0) {
                sendGoaway(H2FrameHandler.ERROR_FLOW_CONTROL_ERROR,
                        "connection-level flow-control window overflow");
                close();
            } else {
                sendRstStream(streamId, H2FrameHandler.ERROR_FLOW_CONTROL_ERROR);
            }
            return;
        }
        if (streamId == 0) {
            for (Integer sid : new ArrayList<Integer>(h2PendingData.keySet())) {
                drainPendingData(sid);
            }
        } else {
            drainPendingData(streamId);
        }
    }

    @Override
    public void continuationFrameReceived(int streamId, boolean endHeaders,
            ByteBuffer headerBlockFragment) {
        if (continuationPromisedStreamId != 0) {
            if (!appendHeaderBlockFragment(streamId, headerBlockFragment)) {
                return;
            }
            if (endHeaders) {
                int promisedStreamId = continuationPromisedStreamId;
                continuationPromisedStreamId = 0;
                processPushPromise(streamId, promisedStreamId);
            }
            return;
        }
        HttpStream stream = activeStreams.get(streamId);
        if (stream == null) {
            events().warn("warn.continuation_for_unknown_stream")
                    .attr("stream_id", streamId).emit();
            return;
        }

        if (!appendHeaderBlockFragment(streamId, headerBlockFragment)) {
            return;
        }

        if (endHeaders) {
            boolean endStream = continuationEndStream;
            continuationEndStream = false;
            processHeaders(stream, streamId, endStream);
        }
    }

    // RFC 9113 section 5.4: connection errors -> GOAWAY, stream errors -> RST_STREAM
    @Override
    public void frameError(int errorCode, int streamId, String message) {
        events().warn("warn.h2_frame_error")
                .attr("message", message)
                .attr("error", H2FrameHandler.errorToString(errorCode) + ", stream=" + streamId).emit();

        // RFC 9113 section 4.2: an oversized frame is a connection error.
        // The parser cannot get past it, so the connection must be closed.
        if (errorCode == H2FrameHandler.ERROR_FRAME_SIZE_ERROR) {
            sendGoaway(errorCode, message);
            close();
        } else if (streamId == 0) {
            sendGoaway(errorCode, message);
        } else {
            sendRstStream(streamId, errorCode);
        }
    }

    // -------------------------------------------------------------------------
    // HTTP/2 Helper Methods
    // -------------------------------------------------------------------------

    // Upper bound of an HPACK block: Huffman coding is used only when it is
    // shorter, and each field adds at most a few length and index octets
    private static int encodedSizeBound(List<Header> headers) {
        int size = 16;
        for (Header header : headers) {
            size += header.getName().length() + header.getValue().length() + 16;
        }
        return size;
    }

    /**
     * Adds a fragment to the header block being received. Returns false,
     * having closed the connection, if the block is over our limit.
     */
    private boolean appendHeaderBlockFragment(int streamId, ByteBuffer fragment) {
        int held = headerBlockBuffer == null ? 0 : headerBlockBuffer.position();
        if (fragment.remaining() > maxResponseHeaderSize - held) {
            headerBlockBuffer = null;
            sendGoaway(H2FrameHandler.ERROR_ENHANCE_YOUR_CALM,
                    "header block exceeds maximum response header size");
            close();
            return false;
        }
        if (headerBlockBuffer == null) {
            headerBlockBuffer = ByteBuffer.allocate(Math.max(4096, fragment.remaining()));
        }
        if (headerBlockBuffer.remaining() < fragment.remaining()) {
            int newCapacity = headerBlockBuffer.capacity() * 2 + fragment.remaining();
            ByteBuffer newBuffer = ByteBuffer.allocate(newCapacity);
            headerBlockBuffer.flip();
            newBuffer.put(headerBlockBuffer);
            headerBlockBuffer = newBuffer;
        }
        headerBlockBuffer.put(fragment);
        return true;
    }

    // RFC 7541: HPACK decode; RFC 9113 section 4.3: decompression failure
    // is a connection error of type COMPRESSION_ERROR
    private void processHeaders(HttpStream stream, int streamId, boolean endStream) {
        if (headerBlockBuffer == null) {
            return;
        }

        headerBlockBuffer.flip();
        final HeaderCollector collected = new HeaderCollector();
        // the field section as message events, held until the response is
        // known to be one the handler is to see
        final boolean trailers = stream.isResponseHeadersReceived();
        final FieldSectionAdapter adapter = new FieldSectionAdapter(stream.responseEvents(),
                HttpVersion.HTTP_2_0,
                trailers ? FieldSectionAdapter.Kind.TRAILERS : FieldSectionAdapter.Kind.RESPONSE,
                collected);
        stream.responseEvents().clear();

        try {
            hpackDecoder.decode(headerBlockBuffer, adapter);
        } catch (IOException e) {
            events().warn("warn.hpack_decode_error").thrown(e).emit();
            sendGoaway(H2FrameHandler.ERROR_COMPRESSION_ERROR,
                    "HPACK decode error");
            return;
        } finally {
            headerBlockBuffer = null;
        }
        boolean accepted = adapter.finish();
        if (!accepted || collected.isMalformed()) {
            // RFC 9113 section 8.1.1: a field that is not valid field syntax
            // makes the response malformed, a stream error. The block was
            // decoded in full, so the HPACK state is intact.
            stream.responseEvents().clear();
            failMalformedResponse(stream, streamId);
            return;
        }
        final List<Header> headers = HeaderFields.collected(collected);
        if (trailers) {
            // fields after the body: given to the handler as further fields
            HttpResponseHandler trailerHandler = stream.getHandler();
            if (trailerHandler != null && stream.isMessageEvents()) {
                try {
                    stream.responseEvents().replay(trailerHandler);
                } catch (Exception e) {
                    events().warn("warn.error_in_response_handler").thrown(e).emit();
                }
            }
            stream.responseEvents().clear();
            if (endStream) {
                completeStream(stream, streamId);
            }
            return;
        }

        String statusStr = HeaderFields.getValue(headers, ":status");
        if (statusStr != null) {
            int statusCode;
            try {
                statusCode = Integer.parseInt(statusStr);
            } catch (NumberFormatException e) {
                statusCode = -1;
            }
            if (statusCode < 100 || statusCode > 599) {
                // RFC 9113 section 8.3.2: :status is a three-digit code; a
                // response that does not carry one is malformed (section 8.1.1)
                failMalformedResponse(stream, streamId);
                return;
            }
            HttpStatus status = HttpStatus.fromCode(statusCode);
            if (status.isInformational() && !endStream) {
                // RFC 9113 section 8.1: interim (1xx) responses precede the
                // final response and are not delivered to the handler
                stream.responseEvents().clear();
                return;
            }
            stream.setResponseHeadersReceived();
            String authorization = h2AuthorizationFor(stream, status, headers);
            if (authorization != null) {
                // Answer the challenge: discard this response (the handler
                // never sees it) and retry once its stream has ended.
                stream.setPendingAuthorization(authorization,
                        status == HttpStatus.PROXY_AUTHENTICATION_REQUIRED);
                if (endStream) {
                    completeStream(stream, streamId);
                }
                return;
            }
            HttpResponseHandler responseHandler = stream.getHandler();
            if (responseHandler != null) {
                try {
                    if (omitContentEncodingHeader("content-encoding")) {
                        stream.responseEvents().removeFields("content-encoding");
                    }
                    stream.setMessageEvents();
                    stream.responseEvents().replay(responseHandler);
                    stream.responseEvents().clear();
                    prepareInboundResponseDecoding(stream, headers);
                } catch (Exception e) {
                    events().warn("warn.error_in_response_handler").thrown(e).emit();
                }
            }

            if (!altSvcNotified && altSvcListener != null) {
                String altSvc = HeaderFields.getValue(headers, "alt-svc");
                if (altSvc != null) {
                    altSvcNotified = true;
                    altSvcListener.altSvcReceived(altSvc);
                }
            }
        }

        if (endStream) {
            completeStream(stream, streamId);
        }
    }

    private void failMalformedResponse(HttpStream stream, int streamId) {
        sendRstStream(streamId, H2FrameHandler.ERROR_PROTOCOL_ERROR);
        activeStreams.remove(streamId);
        streamIdByRequest.remove(stream);
        if (h2FlowControl != null) {
            h2FlowControl.closeStream(streamId);
        }
        PendingData removed = h2PendingData.remove(streamId);
        if (removed != null) {
            releasePendingData(removed);
        }
        HttpResponseHandler responseHandler = stream.getHandler();
        if (responseHandler != null) {
            try {
                responseHandler.failed(new IOException(L10N.getString("err.invalid_response_status")));
            } catch (Exception e) {
                events().warn("warn.error_in_response_handler").thrown(e).emit();
            }
        }
        drainPendingRequests();
        maybeCloseWhenIdle();
    }

    private void completeStream(HttpStream stream, int streamId) {
        pausedResponses.remove(stream);
        activeStreams.remove(streamId);
        streamIdByRequest.remove(stream);
        if (h2FlowControl != null) {
            h2FlowControl.closeStream(streamId);
        }
        PendingData removed = h2PendingData.remove(streamId);
        if (removed != null) {
            releasePendingData(removed);
        }
        if (stream.getPendingAuthorization() != null) {
            retryH2WithAuthorization(stream);
            drainPendingRequests();
            maybeCloseWhenIdle();
            return;
        }
        finishResponseBody(stream);
        HttpResponseHandler responseHandler = stream.getHandler();
        if (responseHandler != null) {
            try {
                if (stream.isMessageEvents()) {
                    responseHandler.endMessage();
                }
            } catch (Exception e) {
                events().warn("warn.error_in_response_handler").thrown(e).emit();
            }
        }
        drainPendingRequests();
        maybeCloseWhenIdle();
    }

    public void setSendAcceptEncodingHeader(boolean sendAcceptEncodingHeader) {
        this.sendAcceptEncodingHeader = sendAcceptEncodingHeader;
    }

    public void setDecodeResponseContentCoding(boolean decodeResponseContentCoding) {
        this.decodeResponseContentCoding = decodeResponseContentCoding;
    }

    public void setEncodeRequestBodyContentCoding(boolean encodeRequestBodyContentCoding) {
        this.encodeRequestBodyContentCoding = encodeRequestBodyContentCoding;
    }

    @Override
    public boolean isEncodeRequestBodyContentCoding() {
        return encodeRequestBodyContentCoding;
    }

    private void applyDefaultAcceptEncoding(HttpStream request) {
        if (!sendAcceptEncodingHeader) {
            return;
        }
        List<Header> headers = request.getHeaders();
        if (headers != null && !HeaderFields.containsName(headers, "Accept-Encoding")) {
            HeaderFields.add(headers, "Accept-Encoding", "br, gzip, deflate");
        }
    }

    private void prepareInboundResponseDecoding(HttpStream stream, List<Header> headers) {
        if (!decodeResponseContentCoding || stream == null || headers == null) {
            return;
        }
        ContentEncoding.Coding coding = ContentEncoding.parseContentEncoding(
                HeaderFields.getValue(headers, "content-encoding"));
        if (coding != null) {
            stream.setInboundResponseDecoder(coding);
        }
    }

    private boolean omitContentEncodingHeader(String name) {
        return decodeResponseContentCoding
                && name != null
                && "content-encoding".equalsIgnoreCase(name);
    }

    private void feedResponseBody(HttpStream stream, ByteBuffer data) {
        if (stream == null) {
            return;
        }
        HttpResponseHandler responseHandler = stream.getHandler();
        if (responseHandler == null) {
            if (data != null) {
                data.position(data.limit());
            }
            return;
        }
        if (!decodeResponseContentCoding || stream.getInboundResponseDecoder() == null) {
            if (data != null && data.hasRemaining()) {
                if (stream.isMessageEvents()) {
                    responseHandler.bodyContent(data.asReadOnlyBuffer());
                }
            }
            return;
        }
        try {
            stream.getInboundResponseDecoder().write(data, false);
            stream.drainInboundResponseDecoded(responseHandler);
        } catch (ContentEncoding.ContentEncodingException e) {
            stream.clearMessageEvents();
            responseHandler.failed(new IOException(e.getMessage(), e));
        }
    }

    private void finishResponseBody(HttpStream stream) {
        if (stream == null) {
            return;
        }
        HttpResponseHandler responseHandler = stream.getHandler();
        if (responseHandler == null) {
            return;
        }
        if (!decodeResponseContentCoding || stream.getInboundResponseDecoder() == null) {
            return;
        }
        try {
            stream.finishInboundResponseDecoded(responseHandler);
        } catch (ContentEncoding.ContentEncodingException e) {
            stream.clearMessageEvents();
            responseHandler.failed(new IOException(e.getMessage(), e));
        }
    }

    // RFC 9113 section 5.1.2: dispatch queued requests when capacity
    // becomes available after a stream completes
    private void drainPendingRequests() {
        while (!pendingRequests.isEmpty()
                && activeStreams.size() < maxConcurrentStreams) {
            PendingRequest pending = pendingRequests.poll();
            if (pending != null) {
                dispatchRequest(pending.request, pending.hasBody);
                for (Runnable task : pending.deferred) {
                    task.run();
                }
                if (writableCallbacks.containsKey(pending.request)
                        && pending.request.unsentBody.get() == 0) {
                    whenOutputDrained();
                }
            }
        }
    }

    private void sendSettingsAck() {
        endpoint.getSelectorLoop().invokeLater(new SendSettingsAckTask());
    }

    private void sendRstStream(int streamId, int errorCode) {
        endpoint.getSelectorLoop().invokeLater(new SendRstStreamTask(streamId, errorCode));
    }

    private void sendGoaway(int errorCode) {
        sendGoaway(errorCode, null);
    }

    // RFC 9113 section 6.8: GOAWAY with optional UTF-8 debug data
    void sendGoaway(int errorCode, String debugMessage) {
        final int fLastStreamId = highestServerStreamId;
        byte[] debugData = (debugMessage != null)
                ? debugMessage.getBytes(StandardCharsets.UTF_8)
                : new byte[0];

        endpoint.getSelectorLoop().invokeLater(
                new SendGoawayTask(fLastStreamId, errorCode, debugData));
    }

    // -------------------------------------------------------------------------
    // WritableByteChannel Adapter for H2Writer
    // -------------------------------------------------------------------------

    private class ConnectionChannel implements WritableByteChannel {

        private boolean open = true;

        @Override
        public int write(ByteBuffer src) {
            if (!open) {
                return 0;
            }
            int written = src.remaining();
            if (written > 0) {
                ByteBuffer copy = ByteBufferPool.acquire(written);
                copy.put(src);
                copy.flip();
                endpoint.send(copy);
            }
            return written;
        }

        @Override
        public boolean isOpen() {
            return open;
        }

        @Override
        public void close() {
            open = false;
        }
    }

    // -------------------------------------------------------------------------
    // HTTP/2 DATA helpers
    // -------------------------------------------------------------------------

    /**
     * Writes DATA frames, splitting at peerMaxFrameSize when necessary.
     */
    // RFC 9113 section 4.2: split DATA payloads exceeding SETTINGS_MAX_FRAME_SIZE
    private void writeDataFrames(int streamId, ByteBuffer buf, boolean endStream)
            throws IOException {
        while (buf.remaining() > peerMaxFrameSize) {
            int savedLimit = buf.limit();
            buf.limit(buf.position() + peerMaxFrameSize);
            ByteBuffer slice = buf.slice();
            buf.position(buf.position() + peerMaxFrameSize);
            buf.limit(savedLimit);
            h2Writer.writeData(streamId, slice, false, 0);
        }
        h2Writer.writeData(streamId, buf, endStream, 0);
        h2Writer.flush();
    }

    // -- Pending data queue for flow-control blocked streams --

    private static class PendingData {
        final ArrayDeque<ByteBuffer> buffers = new ArrayDeque<ByteBuffer>();
        boolean endStream;
        // trailer fields to send once the queued DATA has gone
        List<Header> trailers;
        HttpStream trailersRequest;
        AtomicInteger unsent;

        void enqueue(ByteBuffer data, boolean fin) {
            if (data.hasRemaining()) {
                ByteBuffer copy = ByteBufferPool.acquire(data.remaining());
                copy.put(data);
                copy.flip();
                buffers.add(copy);
            }
            if (fin) {
                endStream = true;
            }
        }

        boolean isEmpty() {
            return buffers.isEmpty();
        }

        void reset() {
            while (!buffers.isEmpty()) {
                ByteBufferPool.release(buffers.poll());
            }
            endStream = false;
            trailers = null;
            trailersRequest = null;
            unsent = null;
        }
    }

    private static final int MAX_POOLED_PENDING = 32;
    private final Map<Integer, PendingData> h2PendingData =
            new LinkedHashMap<Integer, PendingData>();
    private final ArrayDeque<PendingData> pendingDataPool =
            new ArrayDeque<PendingData>();

    private PendingData acquirePendingData() {
        PendingData pd = pendingDataPool.poll();
        return pd != null ? pd : new PendingData();
    }

    private void releasePendingData(PendingData pd) {
        pd.reset();
        if (pendingDataPool.size() < MAX_POOLED_PENDING) {
            pendingDataPool.add(pd);
        }
    }

    private void queuePendingData(int streamId, ByteBuffer remaining, boolean endStream,
            AtomicInteger unsent) {
        PendingData pending = h2PendingData.get(streamId);
        if (pending == null) {
            pending = acquirePendingData();
            h2PendingData.put(streamId, pending);
        }
        if (unsent != null) {
            pending.unsent = unsent;
        }
        pending.enqueue(remaining, endStream);
    }

    // RFC 9113 section 6.9: drain queued DATA when send window opens
    private void drainPendingData(int streamId) {
        PendingData pending = h2PendingData.get(streamId);
        if (pending == null) {
            return;
        }
        int available = h2FlowControl.availableSendWindow(streamId);
        while (available > 0 && !pending.isEmpty()) {
            ByteBuffer head = pending.buffers.peek();
            int headRemaining = head.remaining();
            int toSend = Math.min(peerMaxFrameSize, Math.min(available, headRemaining));
            if (toSend >= headRemaining) {
                pending.buffers.poll();
                h2FlowControl.consumeSendWindow(streamId, headRemaining);
                available -= headRemaining;
                boolean fin = pending.endStream && pending.isEmpty();
                try {
                    h2Writer.writeData(streamId, head, fin, 0);
                    h2Writer.flush();
                    framed(pending.unsent, headRemaining);
                } catch (IOException e) {
                    events().warn("warn.error_draining_pending_data").thrown(e).emit();
                    return;
                } finally {
                    ByteBufferPool.release(head);
                }
            } else {
                h2FlowControl.consumeSendWindow(streamId, toSend);
                available -= toSend;
                int savedLimit = head.limit();
                head.limit(head.position() + toSend);
                ByteBuffer slice = head.slice();
                head.position(head.position() + toSend);
                head.limit(savedLimit);
                try {
                    h2Writer.writeData(streamId, slice, false, 0);
                    h2Writer.flush();
                    framed(pending.unsent, toSend);
                } catch (IOException e) {
                    events().warn("warn.error_draining_pending_data").thrown(e).emit();
                    return;
                }
            }
        }
        if (pending.isEmpty()) {
            h2PendingData.remove(streamId);
            if (pending.trailers != null) {
                writeTrailers(streamId, pending.trailers, pending.trailersRequest);
            }
            releasePendingData(pending);
        }
    }

    // -------------------------------------------------------------------------
    // HTTP/2 Frame Sending Tasks
    // -------------------------------------------------------------------------

    // RFC 9113 section 4.3 / 6.2: sends HEADERS frame, fragmenting
    // the header block into CONTINUATION frames if it exceeds
    // SETTINGS_MAX_FRAME_SIZE
    private class SendHeadersTask implements Runnable {
        private final int streamId;
        private final ByteBuffer headerBlock;
        private final boolean hasBody;
        private final HttpStream request;

        SendHeadersTask(int streamId, ByteBuffer headerBlock, boolean hasBody, HttpStream request) {
            this.streamId = streamId;
            this.headerBlock = headerBlock;
            this.hasBody = hasBody;
            this.request = request;
        }

        @Override
        public void run() {
            try {
                boolean endStream = !hasBody;
                int length = headerBlock.remaining();
                if (length <= peerMaxFrameSize) {
                    h2Writer.writeHeaders(streamId, headerBlock, endStream, true, 0, 0, 0, false);
                } else {
                    int savedLimit = headerBlock.limit();
                    headerBlock.limit(headerBlock.position() + peerMaxFrameSize);
                    ByteBuffer fragment = headerBlock.slice();
                    headerBlock.limit(savedLimit);
                    headerBlock.position(headerBlock.position() + peerMaxFrameSize);
                    h2Writer.writeHeaders(streamId, fragment, endStream, false, 0, 0, 0, false);
                    length -= peerMaxFrameSize;
                    while (length > peerMaxFrameSize) {
                        headerBlock.limit(headerBlock.position() + peerMaxFrameSize);
                        fragment = headerBlock.slice();
                        headerBlock.limit(savedLimit);
                        headerBlock.position(headerBlock.position() + peerMaxFrameSize);
                        h2Writer.writeContinuation(streamId, fragment, false);
                        length -= peerMaxFrameSize;
                    }
                    h2Writer.writeContinuation(streamId, headerBlock, true);
                }
                h2Writer.flush();
            } catch (IOException e) {
                events().warn("warn.error_sending_h2_request").thrown(e).emit();
                HttpResponseHandler responseHandler = request.getHandler();
                if (responseHandler != null) {
                    try {
                        responseHandler.failed(e);
                    } catch (Exception ex) {
                        events().warn("warn.error_in_response_handler").thrown(ex).emit();
                    }
                }
                activeStreams.remove(streamId);
                streamIdByRequest.remove(request);
                maybeCloseWhenIdle();
            } finally {
                ByteBufferPool.release(headerBlock);
            }
        }
    }

    // RFC 9113 section 6.9: sends DATA frame, respecting both
    // SETTINGS_MAX_FRAME_SIZE (section 4.2) and flow control windows;
    // queues excess data for later drain on WINDOW_UPDATE
    private class SendTrailersTask implements Runnable {
        private final int streamId;
        private final List<Header> trailers;
        private final HttpStream request;

        SendTrailersTask(int streamId, List<Header> trailers, HttpStream request) {
            this.streamId = streamId;
            this.trailers = trailers;
            this.request = request;
        }

        @Override
        public void run() {
            // Trailers go after any DATA still waiting for flow-control
            // window; they are written when that has drained
            PendingData pending = h2PendingData.get(streamId);
            if (pending != null) {
                pending.trailers = trailers;
                pending.trailersRequest = request;
                return;
            }
            writeTrailers(streamId, trailers, request);
        }
    }

    private void writeTrailers(int streamId, List<Header> trailers, HttpStream request) {
        try {
            List<Header> list = new ArrayList<Header>();
            for (Header trailer : trailers) {
                String name = trailer.getName().toLowerCase();
                if (HttpVersion.isHttp1FramingHeader(name, trailer.getValue())) {
                    continue;
                }
                list.add(new Header(name, trailer.getValue()));
            }
            ByteBuffer block = ByteBufferPool.acquire(encodedSizeBound(list));
            hpackEncoder.encode(block, list);
            block.flip();
            int length = block.remaining();
            if (length <= peerMaxFrameSize) {
                h2Writer.writeHeaders(streamId, block, true, true, 0, 0, 0, false);
            } else {
                int savedLimit = block.limit();
                block.limit(block.position() + peerMaxFrameSize);
                ByteBuffer fragment = block.slice();
                block.limit(savedLimit);
                block.position(block.position() + peerMaxFrameSize);
                h2Writer.writeHeaders(streamId, fragment, true, false, 0, 0, 0, false);
                length -= peerMaxFrameSize;
                while (length > peerMaxFrameSize) {
                    block.limit(block.position() + peerMaxFrameSize);
                    fragment = block.slice();
                    block.limit(savedLimit);
                    block.position(block.position() + peerMaxFrameSize);
                    h2Writer.writeContinuation(streamId, fragment, false);
                    length -= peerMaxFrameSize;
                }
                h2Writer.writeContinuation(streamId, block, true);
            }
            h2Writer.flush();
        } catch (IOException e) {
            events().warn("warn.error_sending_h2_request").thrown(e).emit();
            HttpResponseHandler responseHandler = request.getHandler();
            if (responseHandler != null) {
                try {
                    responseHandler.failed(e);
                } catch (Exception ex) {
                    events().warn("warn.error_in_response_handler").thrown(ex).emit();
                }
            }
        }
    }

    private class SendDataTask implements Runnable {
        private final int streamId;
        private final ByteBuffer data;
        private final boolean endStream;

        // the request's count of body not yet framed, if this is body
        private final AtomicInteger unsent;

        // whether data is a copy of ours, to go back to the pool
        private final boolean pooled;

        SendDataTask(int streamId, ByteBuffer data, boolean endStream,
                AtomicInteger unsent, boolean pooled) {
            this.pooled = pooled;
            this.unsent = unsent;
            this.streamId = streamId;
            this.data = data;
            this.endStream = endStream;
        }

        @Override
        public void run() {
            try {
                // The end-of-stream marker (empty data) must queue behind any
                // earlier data still waiting for flow-control window, or the
                // stream would be ended before that data is sent
                if (h2FlowControl != null
                        && (data.hasRemaining()
                                || (endStream && h2PendingData.containsKey(streamId)))) {
                    if (h2PendingData.containsKey(streamId)) {
                        queuePendingData(streamId, data, endStream, unsent);
                        return;
                    }
                    ByteBuffer remaining = data;
                    while (remaining.hasRemaining()) {
                        int window = h2FlowControl.availableSendWindow(streamId);
                        if (window <= 0) {
                            break;
                        }
                        int toSend = Math.min(peerMaxFrameSize, Math.min(window, remaining.remaining()));
                        h2FlowControl.consumeSendWindow(streamId, toSend);
                        int savedLimit = remaining.limit();
                        remaining.limit(remaining.position() + toSend);
                        ByteBuffer slice = remaining.slice();
                        remaining.position(remaining.position() + toSend);
                        remaining.limit(savedLimit);
                        boolean fin = endStream && !remaining.hasRemaining();
                        h2Writer.writeData(streamId, slice, fin, 0);
                        h2Writer.flush();
                        framed(unsent, toSend);
                    }
                    if (remaining.hasRemaining()) {
                        queuePendingData(streamId, remaining, endStream, unsent);
                    }
                } else {
                    int length = data.remaining();
                    writeDataFrames(streamId, data, endStream);
                    framed(unsent, length);
                }
            } catch (IOException e) {
                events().warn(endStream ? "warn.error_ending_h2_stream" : "warn.error_sending_h2_data")
                        .thrown(e).emit();
            } finally {
                if (pooled) {
                    ByteBufferPool.release(data);
                }
            }
        }
    }

    private class SendSettingsTask implements Runnable {
        @Override
        public void run() {
            try {
                Map<Integer, Integer> settings = new LinkedHashMap<Integer, Integer>();
                settings.put(H2FrameHandler.SETTINGS_NO_RFC7540_PRIORITIES, 1);
                h2Writer.writeSettings(settings);
                h2Writer.flush();
            } catch (IOException e) {
                events().warn("warn.error_sending_h2_preface").thrown(e).emit();
                close();
            }
        }
    }

    private class SendSettingsAckTask implements Runnable {
        @Override
        public void run() {
            try {
                h2Writer.writeSettingsAck();
                h2Writer.flush();
            } catch (IOException e) {
                events().warn("warn.error_sending_settings_ack").thrown(e).emit();
            }
        }
    }

    private class SendRstStreamTask implements Runnable {
        private final int streamId;
        private final int errorCode;

        SendRstStreamTask(int streamId, int errorCode) {
            this.streamId = streamId;
            this.errorCode = errorCode;
        }

        @Override
        public void run() {
            try {
                h2Writer.writeRstStream(streamId, errorCode);
                h2Writer.flush();
            } catch (IOException e) {
                events().warn("warn.error_sending_rst_stream").thrown(e).emit();
            }
        }
    }

    private class SendGoawayTask implements Runnable {
        private final int lastStreamId;
        private final int errorCode;
        private final byte[] debugData;

        SendGoawayTask(int lastStreamId, int errorCode, byte[] debugData) {
            this.lastStreamId = lastStreamId;
            this.errorCode = errorCode;
            this.debugData = debugData;
        }

        // RFC 9113 section 6.8: GOAWAY carries last-stream-ID,
        // error code, and optional opaque debug data
        @Override
        public void run() {
            try {
                h2Writer.writeGoaway(lastStreamId, errorCode,
                        ByteBuffer.wrap(debugData));
                h2Writer.flush();
            } catch (IOException e) {
                events().warn("warn.error_sending_goaway").thrown(e).emit();
            } finally {
                goawaySent = true;
                closeEndpointTransport();
            }
        }
    }

    private static class PendingRequest {
        final HttpStream request;
        final boolean hasBody;
        // body and end written while waiting, to follow the header section
        final List<Runnable> deferred = new ArrayList<Runnable>();

        PendingRequest(HttpStream request, boolean hasBody) {
            this.request = request;
            this.hasBody = hasBody;
        }
    }
}
