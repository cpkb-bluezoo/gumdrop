/*
 * WebSocketClient.java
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

package org.bluezoo.gumdrop.websocket.client;

import org.bluezoo.gumdrop.http.HttpMethod;
import org.bluezoo.gumdrop.tls.KeystoreFormat;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.List;
import java.util.ResourceBundle;
import java.util.logging.Level;
import java.util.logging.Logger;

import javax.net.ssl.X509TrustManager;

import org.bluezoo.gumdrop.ClientEndpoint;
import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.Gumdrop;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.TcpTransportFactory;
import org.bluezoo.gumdrop.client.ClientConnect;
import org.bluezoo.gumdrop.client.ClientDefaults;
import org.bluezoo.gumdrop.dns.DnsMessage;
import org.bluezoo.gumdrop.dns.HttpsRecordEch;
import org.bluezoo.gumdrop.dns.DnsQueryCallback;
import org.bluezoo.gumdrop.dns.DnsResourceRecord;
import org.bluezoo.gumdrop.dns.DnsType;
import org.bluezoo.gumdrop.dns.client.DnsResolver;
import org.bluezoo.gumdrop.http.HttpStatus;
import org.bluezoo.gumdrop.http.HttpVersion;
import org.bluezoo.gumdrop.http.client.AltSvcCache;
import org.bluezoo.gumdrop.http.client.AltSvcListener;
import org.bluezoo.gumdrop.http.client.DefaultHttpResponseHandler;
import org.bluezoo.gumdrop.http.HttpClient;
import org.bluezoo.gumdrop.http.client.HttpClientHandler;
import org.bluezoo.gumdrop.http.client.HttpRequest;
import org.bluezoo.gumdrop.tls.TlsConfig;
import org.bluezoo.gumdrop.tls.ServerCredentials;
import org.bluezoo.gumdrop.websocket.MessageSizeLimit;
import org.bluezoo.gumdrop.websocket.PerMessageDeflateExtension;
import org.bluezoo.gumdrop.websocket.WebSocketConnection;
import org.bluezoo.gumdrop.websocket.WebSocketEventHandler;
import org.bluezoo.gumdrop.websocket.WebSocketExtension;
import org.bluezoo.gumdrop.websocket.WebSocketHandshake;
import org.bluezoo.gumdrop.websocket.WebSocketSession;

/**
 * High-level WebSocket client facade.
 *
 * <p>Provides a simple API for connecting to a WebSocket server. The
 * handler interface is the same {@link WebSocketEventHandler} used on the
 * server side, so application code can be reused in both roles.
 *
 * <h4>Basic Usage</h4>
 * <pre>{@code
 * WebSocketClient client = new WebSocketClient("echo.example.com", 443);
 * client.secure(true);
 * client.connect("/ws", new DefaultWebSocketEventHandler() {
 *
 *     public void opened(WebSocketSession session) {
 *         session.sendText("Hello!");
 *     }
 *
 *     public void textMessageReceived(WebSocketSession session,
 *                                     String message) {
 *         System.out.println("Received: " + message);
 *     }
 *
 *     public void closed(int code, String reason) {
 *         System.out.println("Closed: " + code);
 *     }
 *
 *     public void error(Throwable cause) {
 *         cause.printStackTrace();
 *     }
 * });
 * }</pre>
 *
 * <h4>With explicit SelectorLoop (server integration)</h4>
 * <pre>{@code
 * WebSocketClient client = new WebSocketClient(selectorLoop,
 *         "echo.example.com", 443);
 * }</pre>
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see <a href="https://tools.ietf.org/html/rfc6455">RFC 6455: The WebSocket Protocol</a>
 * @see WebSocketEventHandler
 * @see org.bluezoo.gumdrop.websocket.WebSocketSession
 */
public class WebSocketClient implements AltSvcListener {

    private static final Logger LOGGER =
            Logger.getLogger(WebSocketClient.class.getName());
    private static final ResourceBundle L10N =
            ResourceBundle.getBundle("org.bluezoo.gumdrop.websocket.L10N");

    private String host;
    private InetAddress hostAddress;
    private int port;
    private String socketPath;
    private SelectorLoop selectorLoop;
    private DnsResolver dnsResolver;

    // Configuration (set before connect)
    private final TlsConfig tls = new TlsConfig();
    private boolean secure;
    private String subprotocol;
    private boolean deflateEnabled = true;
    private long maxMessageSize = -1L;
    private EnumSet<HttpVersion> versions = EnumSet.of(
            HttpVersion.HTTP_3, HttpVersion.HTTP_2_0, HttpVersion.HTTP_1_1);
    private boolean h2WithPriorKnowledge;
    private long quicHandshakeTimeoutMs = HttpClient.DEFAULT_QUIC_HANDSHAKE_TIMEOUT_MS;
    private boolean dnsHttpsRecordEnabled = true;
    private byte[] dnsDiscoveredEchConfigList;
    private final List<WebSocketExtension> requestedExtensions = new ArrayList<>();

    // Internal transport components (created at connect time) -- TCP/H1.1/H2 path
    private TcpTransportFactory transportFactory;
    private ClientEndpoint clientEndpoint;
    private WebSocketClientProtocolHandler protocolHandler;
    private WebSocketConnection h2WebSocketConnection;

    // Internal transport components (created at connect time) -- HTTP/3 path
    private HttpClient httpClient;
    private WebSocketConnection h3WebSocketConnection;

    private Gumdrop gumdrop;

    /**
     * Creates a client for fluent dial configuration before {@link #connect}.
     */
    public WebSocketClient() {
        this.port = 443;
    }

    /**
     * Creates a WebSocket client for the given host and port.
     *
     * <p>DNS resolution is deferred until {@link #connect} is called.
     *
     * @param host the remote hostname or IP address
     * @param port the remote port
     */
    public WebSocketClient(String host, int port) {
        this(null, host, port);
    }

    /**
     * Creates a WebSocket client with an explicit selector loop.
     *
     * <p>Use this constructor when integrating with server-side code
     * that has its own selector loop management. DNS resolution is
     * deferred until {@link #connect} is called.
     *
     * @param selectorLoop the selector loop, or null to use a Gumdrop worker
     * @param host the remote hostname or IP address
     * @param port the remote port
     */
    public WebSocketClient(SelectorLoop selectorLoop, String host, int port) {
        this.selectorLoop = selectorLoop;
        this.host = host;
        this.hostAddress = null;
        this.port = port;
        this.socketPath = null;
    }

    /**
     * Creates a WebSocket client for the given address and port.
     *
     * @param host the remote host address
     * @param port the remote port
     */
    public WebSocketClient(InetAddress host, int port) {
        this(null, host, port);
    }

    /**
     * Creates a WebSocket client with an explicit selector loop and address.
     *
     * @param selectorLoop the selector loop, or null to use a Gumdrop worker
     * @param host the remote host address
     * @param port the remote port
     */
    public WebSocketClient(SelectorLoop selectorLoop, InetAddress host,
                           int port) {
        this.selectorLoop = selectorLoop;
        this.host = null;
        this.hostAddress = host;
        this.port = port;
        this.socketPath = null;
    }

    /**
     * Creates a WebSocket client for a UNIX domain socket, mirroring
     * {@link org.bluezoo.gumdrop.TcpListener#path(java.nio.file.Path)} on the server side.
     *
     * <p>Uses the next available worker loop from the global {@link
     * Gumdrop} instance. Incompatible with a version list permitting only HTTP/3
     * -- HTTP/3 is inherently QUIC/UDP and has no filesystem-socket
     * equivalent -- and with DNS/Alt-Svc transport negotiation, both
     * skipped entirely for a path-based client.
     *
     * @param socketPath the UNIX domain socket path
     */
    public WebSocketClient(String socketPath) {
        this(null, socketPath);
    }

    /**
     * Creates a WebSocket client for a UNIX domain socket with an
     * explicit selector loop.
     *
     * <p>Use this constructor when integrating with server-side code
     * that has its own selector loop management. See {@link
     * #WebSocketClient(String)} for the incompatibilities that apply to
     * every UNIX-domain-socket client.
     *
     * @param selectorLoop the selector loop, or null to use a Gumdrop worker
     * @param socketPath the UNIX domain socket path
     */
    public WebSocketClient(SelectorLoop selectorLoop, String socketPath) {
        if (socketPath == null) {
            throw new NullPointerException("socketPath");
        }
        this.selectorLoop = selectorLoop;
        this.host = null;
        this.hostAddress = null;
        this.port = -1;
        this.socketPath = socketPath;
    }

    // ===================================================================
    // Configuration (before connect)
    // ===================================================================

    /** @return this client */
    public WebSocketClient secure(boolean secure) {
        this.secure = secure;
        return this;
    }

    /**
     * Sets this client's TLS settings (certificates, trust, ECH and so on). The
     * settings are copied, so later changes to {@code source} are not seen.
     * Whether TLS is used at all is decided by {@link #secure(boolean)}.
     *
     * @param source the TLS configuration
     * @return this client
     */
    public WebSocketClient tls(TlsConfig source) {
        tls.copyFrom(source);
        return this;
    }

    /**
     * RFC 6455 section 4.1 - sets the WebSocket subprotocol to include in
     * the {@code Sec-WebSocket-Protocol} header during the handshake.
     *
     * @param subprotocol the subprotocol name (e.g. "graphql-ws")
     * @return this client
     */
    public WebSocketClient subprotocol(String subprotocol) {
        this.subprotocol = subprotocol;
        return this;
    }

    /**
     * RFC 7692 - enables or disables permessage-deflate for this client.
     * Enabled by default.
     *
     * @param enabled true to request permessage-deflate
     * @return this client
     */
    public WebSocketClient deflateEnabled(boolean enabled) {
        this.deflateEnabled = enabled;
        return this;
    }

    /**
     * Sets the largest assembled message, in bytes, this client accepts
     * before it closes the connection with code 1009 (RFC 6455 section
     * 7.4.1); 0 means unlimited. Connections default to {@link
     * WebSocketConnection#DEFAULT_MAX_MESSAGE_SIZE} (64 MB).
     *
     * @param maxBytes the limit in bytes
     * @return this client
     * @throws IllegalArgumentException if the size is negative
     */
    public WebSocketClient maxMessageSize(long maxBytes) {
        if (maxBytes < 0) {
            throw new IllegalArgumentException("maxBytes must not be negative");
        }
        this.maxMessageSize = maxBytes;
        return this;
    }

    /**
     * Sets the HTTP versions this client may use for the WebSocket
     * handshake, as {@link HttpClient#versions(HttpVersion...)} does for
     * requests. The default is HTTP/3, HTTP/2 and HTTP/1.1, negotiated
     * automatically: a DNS HTTPS record advertising "h3" (see {@link
     * #dnsHttpsRecordEnabled(boolean)}), then a cached Alt-Svc discovery
     * ({@link AltSvcCache}), then TCP, where HTTP/2 (RFC 8441 Extended
     * CONNECT) is offered via ALPN and the RFC 6455 HTTP/1.1 upgrade
     * handshake is the fallback. The {@link WebSocketEventHandler}/{@link
     * org.bluezoo.gumdrop.websocket.WebSocketSession} contract {@link
     * #connect} hands the application is identical whichever is used.
     *
     * <p>Permitting only {@code HTTP_3} (RFC 9220) skips discovery and uses
     * Extended CONNECT over QUIC directly. Leaving out {@code HTTP_3}
     * means QUIC is never tried; leaving out {@code HTTP_2_0} means
     * {@code h2} is not offered, so TCP connections use the HTTP/1.1
     * upgrade handshake.
     *
     * @param permitted the permitted versions
     * @return this client
     * @throws IllegalArgumentException if the list is invalid, see {@link
     *         HttpVersion#clientVersions}
     */
    public WebSocketClient versions(HttpVersion... permitted) {
        this.versions = HttpVersion.clientVersions(permitted);
        return this;
    }

    private boolean permitsH3() {
        return versions.contains(HttpVersion.HTTP_3);
    }

    private boolean permitsH2() {
        return versions.contains(HttpVersion.HTTP_2_0);
    }

    private boolean forcesH3() {
        return permitsH3() && !permitsH2() && !versions.contains(HttpVersion.HTTP_1_1);
    }

    /**
     * RFC 9113 section 3.3 - forces HTTP/2 over a cleartext (non-secure)
     * connection with no negotiation at all: the client sends the h2
     * connection preface immediately and assumes the server already
     * speaks h2, by prior arrangement (matching
     * {@link HttpClient#h2WithPriorKnowledge(boolean)}, the equivalent
     * setting for plain HTTP requests). Combined with
     * {@link #secure(boolean)}{@code (false)}, this is what enables
     * WebSocket-over-h2c: {@code onConnected} branches on the negotiated
     * version the same way as the TLS+ALPN path, so once the preface is
     * sent, RFC 8441 Extended CONNECT proceeds exactly as it would over a
     * secure h2 connection.
     *
     * <p>This is deliberately the <em>only</em> supported route to h2c.
     * The older HTTP/1.1-{@code Upgrade}-header bootstrap for h2c (RFC
     * 7540 section 3.2) is deprecated by RFC 9113 section 3.1 itself ("This usage was
     * never widely deployed and is deprecated by this document") and is
     * not implemented here for WebSocket: its first request must be a
     * plain HTTP/1.1 request distinct from the eventual Extended CONNECT,
     * which doesn't compose with also bootstrapping a WebSocket handshake
     * in the same exchange, and building it would mean investing in a
     * mechanism the current spec itself disclaims -- this class has no
     * WebSocket equivalent of {@link org.bluezoo.gumdrop.http.client
     * .HttpClientProtocolHandler#setH2cUpgradeEnabled} for that reason
     * and never will; prior knowledge is the supported cleartext path.
     *
     * <p>Has no effect when only HTTP/3 is permitted, or for secure
     * connections (which negotiate h2 via ALPN instead, see {@link
     * #versions(HttpVersion...)}). Requires {@code HTTP_2_0} to be
     * permitted.
     *
     * @param enabled true to force HTTP/2 over cleartext with no negotiation
     * @return this client
     */
    public WebSocketClient h2WithPriorKnowledge(boolean enabled) {
        this.h2WithPriorKnowledge = enabled;
        return this;
    }

    /**
     * Enables or disables DNS HTTPS-record discovery (RFC 9460) of HTTP/3
     * support, checked before connecting.
     *
     * <p>When enabled (the default), {@link #connect} queries an HTTPS
     * record for the target host via gumdrop's async {@link DnsResolver}
     * before choosing a transport; if it advertises "h3" ALPN support, the
     * connection uses Extended CONNECT over QUIC directly. This is the
     * first tier of automatic negotiation, checked ahead of the
     * {@link AltSvcCache}.
     *
     * @param enabled true to enable DNS HTTPS-record discovery
     * @return this client
     */
    public WebSocketClient dnsHttpsRecordEnabled(boolean enabled) {
        this.dnsHttpsRecordEnabled = enabled;
        return this;
    }

    /**
     * RFC 6455 section 9 - adds a custom extension to request during the handshake.
     *
     * @param extension the extension to request
     * @return this client
     */
    public WebSocketClient addExtension(WebSocketExtension extension) {
        this.requestedExtensions.add(extension);
        return this;
    }

    public WebSocketClient host(String host) {
        this.host = host;
        this.hostAddress = null;
        this.socketPath = null;
        return this;
    }

    public WebSocketClient host(InetAddress hostAddress) {
        if (hostAddress == null) {
            throw new NullPointerException("hostAddress");
        }
        this.hostAddress = hostAddress;
        this.host = null;
        this.socketPath = null;
        return this;
    }

    public WebSocketClient port(int port) {
        this.port = port;
        return this;
    }

    public WebSocketClient socketPath(String socketPath) {
        if (socketPath == null) {
            throw new NullPointerException("socketPath");
        }
        this.socketPath = socketPath;
        this.host = null;
        this.hostAddress = null;
        return this;
    }

    public WebSocketClient selectorLoop(SelectorLoop selectorLoop) {
        this.selectorLoop = selectorLoop;
        return this;
    }

    public WebSocketClient dnsResolver(DnsResolver dnsResolver) {
        this.dnsResolver = dnsResolver;
        return this;
    }

    // ===================================================================
    // Lifecycle
    // ===================================================================

    /**
     * RFC 6455 section 4.1 - connects to the WebSocket server and initiates the
     * client opening handshake. On a valid 101 Switching Protocols response,
     * the connection transitions to WebSocket mode and the handler receives
     * {@link WebSocketEventHandler#opened}.
     *
     * @param gumdrop the runtime this connection is made under
     * @param path the request path (e.g. "/ws" or "/chat")
     * @param eventHandler the handler to receive WebSocket events
     */
    public void connect(Gumdrop gumdrop, String path, WebSocketEventHandler eventHandler) {
        final WebSocketEventHandler handler = maxMessageSize >= 0
                ? new MessageSizeLimit(eventHandler, maxMessageSize) : eventHandler;
        this.gumdrop = gumdrop;
        if (socketPath == null && host == null && hostAddress == null) {
            handler.error(new IllegalStateException(
                    "host, host address, or socketPath is required"));
            return;
        }
        if (socketPath != null) {
            if (forcesH3()) {
                handler.error(new IOException(
                        "WebSocket-over-HTTP/3 is not supported over a UNIX domain socket"));
                return;
            }
            connectTcp(path, handler);
            return;
        }
        if (forcesH3()) {
            connectH3(path, handler, false);
            return;
        }
        discoverAndConnect(path, handler);
    }

    private DnsResolver effectiveResolver(SelectorLoop loop) {
        return dnsResolver != null ? dnsResolver : DnsResolver.forLoop(loop);
    }

    /**
     * Automatic transport negotiation, tier 1 (DNS HTTPS record) and tier 2
     * (cached Alt-Svc discovery), falling through to {@link #connectTcp}
     * (the RFC 6455 HTTP/1.1 upgrade handshake) when neither applies.
     *
     * <p>Skipped entirely -- straight to {@link #connectTcp} -- when there
     * is no hostname to query: a literal {@link InetAddress} was given at
     * construction, {@link #host} is itself a literal IP, or it's
     * {@code localhost} (matching {@link DnsResolver#resolve}'s own
     * loopback fast-path).
     */
    private void discoverAndConnect(final String path, final WebSocketEventHandler handler) {
        if (hostAddress != null || host == null) {
            connectTcp(path, handler);
            return;
        }
        if (!dnsHttpsRecordEnabled || ClientConnect.isUndiscoverableHost(host)) {
            // Skip only the DNS round trip -- the AltSvcCache tier is a
            // fast, in-memory lookup, worth checking even for localhost/
            // literal-IP targets.
            connectViaAltSvcCacheOrTcp(path, handler);
            return;
        }

        SelectorLoop loop = selectorLoop;
        if (loop == null) {
            loop = gumdrop.nextWorkerLoop();
        }
        if (loop == null) {
            connectTcp(path, handler);
            return;
        }

        DnsResolver resolver = effectiveResolver(loop);
        resolver.queryHTTPS(host, new DnsQueryCallback() {
            @Override
            public void onResponse(DnsMessage response) {
                byte[] echFromDns = HttpsRecordEch.firstEchConfigListFromAnswers(response.getAnswers());
                if (echFromDns != null) {
                    dnsDiscoveredEchConfigList = echFromDns;
                }
                for (DnsResourceRecord rr : response.getAnswers()) {
                    if (rr.getType() != DnsType.HTTPS || rr.isSVCBAliasForm()) {
                        continue;
                    }
                    if (permitsH3() && rr.getSVCBAlpnProtocols().contains("h3")) {
                        connectH3(path, handler, true);
                        return;
                    }
                }
                connectViaAltSvcCacheOrTcp(path, handler);
            }

            @Override
            public void onError(String error) {
                connectViaAltSvcCacheOrTcp(path, handler);
            }
        });
    }

    private void connectViaAltSvcCacheOrTcp(String path, WebSocketEventHandler handler) {
        if (permitsH3() && AltSvcCache.get(host, port) != null) {
            connectH3(path, handler, true);
            return;
        }
        connectTcp(path, handler);
    }


    /**
     * The TCP+TLS path, today's default behaviour before
     * {@link #discoverAndConnect} existed. Negotiates HTTP/2 via ALPN when
     * {@link #versions(HttpVersion...)} permits it (the default) and the
     * connection is secure, and uses RFC 8441 Extended CONNECT over it;
     * otherwise falls back to the RFC 6455 HTTP/1.1 upgrade handshake.
     * Both outcomes are decided from {@code onConnected}, once
     * {@code negotiatedVersion} is known (reliably true there for both
     * secure and cleartext connections, per
     * {@code HttpClientProtocolHandler.connected()}/{@code securityEstablished()}).
     *
     * @param path the request path (e.g. "/ws" or "/chat")
     * @param handler the handler to receive WebSocket events
     */
    private void connectTcp(String path, final WebSocketEventHandler handler) {
        final String key = WebSocketHandshake.generateKey();

        // RFC 6455 section 9 - build extension offer list
        final List<WebSocketExtension> allExtensions = buildExtensionOffers();
        final String extOffer = WebSocketHandshake.formatOffers(allExtensions);

        transportFactory = new TcpTransportFactory();
        TlsConfig effectiveTls = ClientConnect.prepareTls(secure, tls, transportFactory);
        ClientConnect.applyTcpClientEch(transportFactory, dnsDiscoveredEchConfigList, effectiveTls);
        // RFC 8441 rides the same TCP+TLS attempt as HTTP/1.1 -- offer h2
        // via ALPN (mirroring HttpClient.connectTcp's own offer) so the
        // already-negotiated version is known by the time onConnected
        // fires below, with no separate discovery tier needed the way h3
        // needs one. Prior knowledge (see setH2WithPriorKnowledge) is a
        // cleartext path and does not use ALPN.
        if (secure && permitsH2() && !h2WithPriorKnowledge) {
            transportFactory.setApplicationProtocols("h2", "http/1.1");
        }

        HttpClientHandler internalHandler = new HttpClientHandler() {

            @Override
            public void onConnected(Endpoint endpoint) {
                if (protocolHandler.getVersion() == HttpVersion.HTTP_2_0) {
                    // RFC 8441 section 4: must not attempt Extended CONNECT
                    // before knowing the server advertised support for it --
                    // which, unlike this onConnected callback itself, isn't
                    // known until the server's own (asynchronous) initial
                    // SETTINGS frame arrives.
                    protocolHandler.whenConnectProtocolKnown(new Runnable() {
                        @Override
                        public void run() {
                            if (!protocolHandler.isConnectProtocolEnabled()) {
                                handler.error(new IOException("Server does not support Extended CONNECT "
                                        + "(RFC 8441): SETTINGS_ENABLE_CONNECT_PROTOCOL was not advertised"));
                                return;
                            }
                            connectExtendedConnect(path, allExtensions, handler);
                        }
                    });
                    return;
                }
                // RFC 6455 section 4.1 -- classic HTTP/1.1 upgrade handshake
                HttpRequest request = protocolHandler.get(path, new UpgradeResponseHandler(handler));
                request.header("Upgrade", "websocket");
                request.header("Connection", "Upgrade");
                request.header("Sec-WebSocket-Version", "13");
                request.header("Sec-WebSocket-Key", key);
                if (subprotocol != null && !subprotocol.trim().isEmpty()) {
                    request.header("Sec-WebSocket-Protocol", subprotocol.trim());
                }
                if (extOffer != null && !extOffer.trim().isEmpty()) {
                    request.header("Sec-WebSocket-Extensions", extOffer.trim());
                }
                request.endMessage();
            }

            @Override
            public void onSecurityEstablished(SecurityInfo info) {
                // TLS handshake complete; connection proceeds to onConnected
            }

            @Override
            public void onError(Exception cause) {
                handler.error(cause);
            }

            @Override
            public void onDisconnected() {
                // Handled by WebSocketClientProtocolHandler.disconnected()
            }
        };

        // RFC 9110 section 7.2 / RFC 9113 section 8.3.1: a UNIX domain
        // socket has no hostname of its own -- "localhost" matches
        // HttpClient's own default for the same case (see its
        // connectTcp()), with the matching default port keeping the
        // Host header's port-suffix check from adding one.
        protocolHandler = (socketPath != null)
                ? new WebSocketClientProtocolHandler(
                        internalHandler, handler, "localhost", secure ? 443 : 80, secure)
                : new WebSocketClientProtocolHandler(
                        internalHandler, handler, cacheKeyHost(), port, secure);
        protocolHandler.setWebSocketKey(key);
        protocolHandler.setRequestedExtensions(allExtensions);

        protocolHandler.setH2Enabled(permitsH2());
        if (h2WithPriorKnowledge && permitsH2()) {
            protocolHandler.setH2WithPriorKnowledge(true);
        }
        // The HTTP/1.1-Upgrade-header h2c bootstrap has no WebSocket
        // equivalent -- always disabled, regardless of the permitted versions (which
        // only governs the TLS+ALPN path above); see
        // setH2WithPriorKnowledge's javadoc for why.
        protocolHandler.setH2cUpgradeEnabled(false);

        // Populate AltSvcCache for later connections to this origin (this
        // session itself never reactively upgrades mid-connection -- see
        // altSvcReceived).
        protocolHandler.setAltSvcListener(this);

        try {
            connectEndpointForTesting(protocolHandler);
        } catch (IOException e) {
            handler.error(e);
        }
    }

    /**
     * Test seam: creates the client endpoint for the configured target and
     * connects it to {@code ph}. Production behaviour opens a real socket;
     * unit tests override this to attach an in-memory endpoint instead.
     *
     * @param ph the protocol handler that receives the connection
     * @throws IOException if the endpoint cannot be created
     */
    void connectEndpointForTesting(WebSocketClientProtocolHandler ph)
            throws IOException {
        if (socketPath != null) {
            clientEndpoint = (selectorLoop != null)
                    ? new ClientEndpoint(transportFactory, selectorLoop, socketPath)
                    : new ClientEndpoint(transportFactory, socketPath);
        } else if (host != null) {
            if (selectorLoop != null) {
                clientEndpoint = new ClientEndpoint(
                        transportFactory, selectorLoop,
                        host, port);
            } else {
                clientEndpoint = new ClientEndpoint(
                        transportFactory, host, port);
            }
        } else {
            if (selectorLoop != null) {
                clientEndpoint = new ClientEndpoint(
                        transportFactory, selectorLoop,
                        hostAddress, port);
            } else {
                clientEndpoint = new ClientEndpoint(
                        transportFactory, hostAddress, port);
            }
        }
        if (dnsResolver != null) {
            clientEndpoint.setDnsResolver(dnsResolver);
        }
        clientEndpoint.connect(gumdrop, ph);
    }

    /**
     * RFC 6455 section 9 - builds the extension offer list from the requested
     * extensions plus permessage-deflate, if enabled. Shared by both the
     * HTTP/1.1 and HTTP/3 connect paths.
     */
    private List<WebSocketExtension> buildExtensionOffers() {
        List<WebSocketExtension> allExtensions = new ArrayList<>(requestedExtensions);
        if (deflateEnabled) {
            allExtensions.add(0, new PerMessageDeflateExtension());
        }
        return allExtensions;
    }

    /**
     * Populates {@link AltSvcCache} for later, separate {@code connect()}
     * calls (from this class or {@link HttpClient}) to the same origin.
     *
     * <p>Unlike {@link HttpClient}, this does not attempt a same-instance
     * reactive upgrade -- a WebSocket connection is one long-lived stream,
     * not a reusable request/response client, so there is no "next
     * request" on this instance to upgrade.
     *
     * @param value the raw Alt-Svc header value
     */
    @Override
    public void altSvcReceived(String value) {
        if (socketPath != null) {
            // Alt-Svc advertises an alternate network address/port for
            // this origin to upgrade to (typically HTTP/3) -- meaningless
            // for a UNIX-domain-socket-addressed origin, which has
            // neither a network address to cache one against nor a QUIC
            // upgrade path available at all (see the connect() guard).
            return;
        }
        AltSvcListener.H3Entry parsed = AltSvcListener.parseAltSvcH3(value);
        if (parsed == null) {
            return;
        }
        String altHost = parsed.hostLength > 0
                ? AltSvcListener.extractAltSvcHost(value, parsed.hostLength) : null;
        AltSvcCache.put(cacheKeyHost(), port, altHost, parsed.port, parsed.maxAgeSeconds);
    }

    private String cacheKeyHost() {
        return host != null ? host : hostAddress.getHostAddress();
    }

    /**
     * RFC 8441 - sends the Extended CONNECT request that bootstraps
     * WebSocket-over-HTTP/2 on the already-established (h2-negotiated)
     * connection, via {@link H2WebSocketResponseHandler}.
     *
     * <p>Builds the request through the same generic {@link HttpRequest}
     * API any other h2 request uses -- {@code :protocol} is just another
     * header from this layer's perspective (added before any regular
     * header, so it's HPACK-encoded in the correct pseudo-header position);
     * no dedicated stream-open method was needed in
     * {@code HttpClientProtocolHandler} for this.
     */
    private void connectExtendedConnect(String path,
            List<WebSocketExtension> allExtensions, final WebSocketEventHandler handler) {
        H2WebSocketResponseHandler responseHandler = new H2WebSocketResponseHandler(
                allExtensions, new H2WebSocketEventHandlerBridge(handler));
        HttpRequest request = protocolHandler.request(HttpMethod.CONNECT, path, responseHandler);
        responseHandler.bindRequest(request);
        request.header(":protocol", "websocket");
        if (subprotocol != null && !subprotocol.isEmpty()) {
            request.header("sec-websocket-protocol", subprotocol);
        }
        String extOffer = WebSocketHandshake.formatOffers(allExtensions);
        if (extOffer != null && !extOffer.isEmpty()) {
            request.header("sec-websocket-extensions", extOffer);
        }
        request.endHeaders();
    }

    /**
     * Forwards {@link WebSocketEventHandler} callbacks to the
     * application's handler, capturing the {@link WebSocketConnection}
     * once the upgrade completes -- the h2 counterpart of
     * {@link H3WebSocketEventHandlerBridge}.
     */
    private class H2WebSocketEventHandlerBridge implements WebSocketEventHandler {

        private final WebSocketEventHandler handler;

        H2WebSocketEventHandlerBridge(WebSocketEventHandler handler) {
            this.handler = handler;
        }

        @Override
        public void opened(WebSocketSession session) {
            if (session instanceof WebSocketConnection) {
                h2WebSocketConnection = (WebSocketConnection) session;
            }
            handler.opened(session);
        }

        @Override
        public void textMessageReceived(WebSocketSession session, String message) {
            handler.textMessageReceived(session, message);
        }

        @Override
        public void binaryMessageReceived(WebSocketSession session, ByteBuffer data) {
            handler.binaryMessageReceived(session, data);
        }

        @Override
        public void closed(int code, String reason) {
            handler.closed(code, reason);
        }

        @Override
        public void error(Throwable cause) {
            handler.error(cause);
        }
    }

    /**
     * Test seam: creates the internal client used for the HTTP/3 attempt.
     */
    HttpClient createH3ClientForTesting() {
        if (host != null) {
            return (selectorLoop != null)
                    ? new HttpClient(selectorLoop, host, port) : new HttpClient(host, port);
        }
        return (selectorLoop != null)
                ? new HttpClient(selectorLoop, hostAddress, port) : new HttpClient(hostAddress, port);
    }

    /** Gives up the HTTP/3 attempt, ahead of connecting over TCP instead. */
    private void abandonH3() {
        HttpClient abandoned = httpClient;
        httpClient = null;
        if (abandoned != null) {
            abandoned.close();
        }
    }

    /**
     * Sets how long an HTTP/3 attempt may take to establish. When discovery
     * chose HTTP/3 and TCP is permitted, the client then connects over TCP
     * instead; when only HTTP/3 is permitted, it reports an error. The
     * default is three seconds; 0 disables the deadline.
     *
     * @param ms the deadline in milliseconds
     * @return this client
     */
    public WebSocketClient quicHandshakeTimeoutMs(long ms) {
        if (ms < 0) {
            throw new IllegalArgumentException("ms must not be negative");
        }
        this.quicHandshakeTimeoutMs = ms;
        return this;
    }

    /**
     * RFC 9220 - connects and initiates the WebSocket handshake over
     * HTTP/3 Extended CONNECT, via an internally-managed {@link HttpClient}.
     */
    private void connectH3(String path, final WebSocketEventHandler handler, final boolean fallback) {
        final List<WebSocketExtension> allExtensions = buildExtensionOffers();

        httpClient = createH3ClientForTesting();
        httpClient.quicHandshakeTimeoutMs(quicHandshakeTimeoutMs);
        final AtomicBoolean h3Established = new AtomicBoolean(false);
        httpClient.versions(HttpVersion.HTTP_3);
        if (dnsResolver != null) {
            httpClient.dnsResolver(dnsResolver);
        }
        httpClient.tls(tls);
        httpClient.setDnsDiscoveredEchConfigList(dnsDiscoveredEchConfigList);

        httpClient.connect(gumdrop, new HttpClientHandler() {
            @Override
            public void onConnected(Endpoint endpoint) {
                h3Established.set(true);
            }

            @Override
            public void onSecurityEstablished(SecurityInfo info) {
                h3Established.set(true);
                httpClient.connectWebSocket(path, subprotocol, allExtensions,
                        new H3WebSocketEventHandlerBridge(handler));
            }

            @Override
            public void onError(Exception cause) {
                if (fallback && !h3Established.get()) {
                    abandonH3();
                    connectTcp(path, handler);
                    return;
                }
                handler.error(cause);
            }

            @Override
            public void onDisconnected() {
            }
        });
    }

    /**
     * Forwards {@link WebSocketEventHandler} callbacks to the
     * application's handler, capturing the {@link WebSocketConnection}
     * (the same object also implements {@code WebSocketSession}, exactly
     * like the server-side adapter) once the upgrade completes, so
     * {@link #isOpen}/{@link #close}/{@link #getConnection} work the same
     * way for the HTTP/3 path as they already do for HTTP/1.1's
     * {@code WebSocketClientProtocolHandler#getWebSocketConnection}.
     */
    private class H3WebSocketEventHandlerBridge implements WebSocketEventHandler {

        private final WebSocketEventHandler handler;

        H3WebSocketEventHandlerBridge(WebSocketEventHandler handler) {
            this.handler = handler;
        }

        @Override
        public void opened(WebSocketSession session) {
            if (session instanceof WebSocketConnection) {
                h3WebSocketConnection = (WebSocketConnection) session;
            }
            handler.opened(session);
        }

        @Override
        public void textMessageReceived(WebSocketSession session, String message) {
            handler.textMessageReceived(session, message);
        }

        @Override
        public void binaryMessageReceived(WebSocketSession session, ByteBuffer data) {
            handler.binaryMessageReceived(session, data);
        }

        @Override
        public void closed(int code, String reason) {
            handler.closed(code, reason);
        }

        @Override
        public void error(Throwable cause) {
            handler.error(cause);
        }
    }

    /**
     * Returns whether the WebSocket connection is open.
     *
     * @return true if connected and in WebSocket mode
     */
    public boolean isOpen() {
        WebSocketConnection conn = getConnection();
        return conn != null && conn.isOpen();
    }

    /**
     * Closes the WebSocket connection gracefully and deregisters from
     * Gumdrop's lifecycle tracking.
     *
     * <p>Sends a close frame with code 1000 (normal closure), then
     * shuts down the underlying transport.
     */
    public void close() {
        WebSocketConnection conn = getConnection();
        if (conn != null) {
            try {
                conn.close();
            } catch (IOException e) {
                LOGGER.log(Level.FINE, L10N.getString("fine.close_error"), e);
            }
        }
        if (protocolHandler != null) {
            protocolHandler.close();
        }
        if (clientEndpoint != null) {
            clientEndpoint.close();
        }
    }

    /**
     * Returns the underlying WebSocket connection, or null if the
     * upgrade has not yet completed.
     *
     * @return the WebSocket connection
     */
    WebSocketConnection getConnection() {
        if (h3WebSocketConnection != null) {
            return h3WebSocketConnection;
        }
        if (h2WebSocketConnection != null) {
            return h2WebSocketConnection;
        }
        if (protocolHandler != null) {
            return protocolHandler.getWebSocketConnection();
        }
        return null;
    }

    // -------------------------------------------------------------------------
    // Upgrade response handler
    // -------------------------------------------------------------------------

    /**
     * Minimal response handler for the upgrade request. In the normal
     * case, the 101 response is intercepted by
     * {@link WebSocketClientProtocolHandler#handleProtocolSwitch} before
     * any of these callbacks fire. This handler only exists to catch
     * non-101 responses (server refused the upgrade) and errors.
     */
    private static class UpgradeResponseHandler
            extends DefaultHttpResponseHandler {

        private final WebSocketEventHandler handler;

        UpgradeResponseHandler(WebSocketEventHandler handler) {
            this.handler = handler;
        }

        @Override
        public void status(int code) {
            HttpStatus status = HttpStatus.fromCode(code);
            if (status.isSuccess()) {
            // A 2xx response means the server did not upgrade
            handler.error(new IOException(
                    "Server did not upgrade to WebSocket: "
                    + status));
            } else {
            handler.error(new IOException(
                    "WebSocket upgrade failed: " + status));
            }
        }

        @Override
        public void failed(Exception ex) {
            handler.error(ex);
        }
    }
}
