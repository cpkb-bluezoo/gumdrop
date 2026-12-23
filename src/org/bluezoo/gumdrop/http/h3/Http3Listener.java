/*
 * Http3Listener.java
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

package org.bluezoo.gumdrop.http.h3;

import org.bluezoo.gumdrop.util.CidrNetwork;
import java.text.MessageFormat;
import java.util.Arrays;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.ResourceBundle;
import java.util.Set;

import org.bluezoo.gumdrop.Gumdrop;
import org.bluezoo.gumdrop.ProtocolHandler;
import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.TcpListener;
import org.bluezoo.gumdrop.TransportFactory;
import org.bluezoo.gumdrop.http.ContentEncoding;
import org.bluezoo.gumdrop.http.server.Http2Listener;
import org.bluezoo.gumdrop.http.server.HstsPolicy;
import org.bluezoo.gumdrop.http.server.HttpAuthenticationProvider;
import org.bluezoo.gumdrop.http.server.HttpStreamHandler;
import org.bluezoo.gumdrop.http.server.HttpServerMetrics;
import org.bluezoo.gumdrop.TlsConfigSupport;
import org.bluezoo.gumdrop.http.server.HttpTlsConfig;
import org.bluezoo.gumdrop.quic.QuicConnection;
import org.bluezoo.gumdrop.quic.QuicEngine;
import org.bluezoo.gumdrop.quic.QuicTransportFactory;
import org.bluezoo.gumdrop.quic.cid.QuicLbConfig;
import org.bluezoo.gumdrop.tls.TlsConfig;
import org.bluezoo.gumdrop.telemetry.EventLogger;

/**
 * QUIC transport listener for HTTP/3 connections.
 *
 * <p>Pair with {@link Http2Listener} for the recommended production stack
 * (HTTPS + HTTP/3 on the same port). It creates a
 * {@link QuicTransportFactory} with ALPN "h3" (RFC 9114 section 3.1),
 * binds to the configured UDP port, and installs an
 * {@link Http3ServerHandler} on each new QUIC connection to dispatch
 * requests to the gumdrop {@link org.bluezoo.gumdrop.http.server.HttpRequestHandler}
 * API.
 *
 * <p>Per RFC 9114 section 3, HTTP/3 runs exclusively over QUIC
 * (RFC 9000) with mandatory TLS 1.3 (RFC 9001). Retry-based address
 * validation (RFC 9000 section 8.1.2) is asked for when connections that
 * never prove their address pile up, as forged Initial packets leave them
 * (see {@link #retryStaleLimit}); set {@code require-retry} to {@code true}
 * to ask for it of every new client, which costs a first connection a round
 * trip. A listener with QUIC-LB configured requires it unless told
 * otherwise.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see Http3ServerHandler
 * @see H3Stream
 */
public class Http3Listener extends TcpListener
        implements QuicEngine.ConnectionAcceptedHandler {

    private EventLogger events() {
        return eventTelemetry().getLogger(Http3Listener.class, L10N);
    }
    private static final ResourceBundle L10N =
            ResourceBundle.getBundle("org.bluezoo.gumdrop.http.h3.L10N");

    private static final int HTTP3_DEFAULT_PORT = 443;

    private int port = -1;

    private HttpStreamHandler streamHandler;
    private HttpAuthenticationProvider authenticationProvider;
    private HttpServerMetrics metrics;
    private SelectorLoop selectorLoop;
    // the worker loops to spread connections over; zero for the default
    private int loopCount;
    private static final int DEFAULT_MAX_LOOPS = 16;
    // set when the application names a loop, which then serves everything
    private boolean loopChosen;
    private boolean addSecurityHeaders = true;

    private boolean hstsEnabled;
    private long hstsMaxAge = HstsPolicy.DEFAULT_MAX_AGE_SECONDS;
    private boolean hstsIncludeSubDomains;
    private boolean hstsPreload;

    /**
     * Whether to compress response bodies when the handler opts in and the
     * client sends {@code Accept-Encoding}. Default: true.
     */
    private boolean compressResponses = ContentEncoding.isContentCodingEnabled();

    private Path certFile;
    private Path keyFile;

    // RFC 9000 section 8.1.2: Retry-based address validation. Unset, the
    // engine asks for it only while connections that never prove their
    // address pile up (see the retry-stale settings), and always with
    // QUIC-LB; true asks every new client, false never does.
    private Boolean requireRetry;
    private boolean disableActiveMigration;
    private boolean pathMtuDiscovery = true;
    private boolean ecn = true;
    private String congestionControl = "cubic";
    private Path addressTokenKeyFile;
    private long newTokenLifetimeMs = -1;
    private int retryStaleLimit = -1;
    private long retryStaleAfterMs = -1;
    private long retryHoldMs = -1;

    // draft-ietf-quic-load-balancers-21: routable connection IDs. Active
    // when a server ID is configured (here or via QUIC_LB_SERVER_ID).
    private int quicLbConfigId = 0;
    private String quicLbServerId;
    private int quicLbServerIdLength = -1;
    private int quicLbNonceLength = 8;
    private Path quicLbCidKeyFile;
    private boolean quicLbFirstOctetEncodesCidLength;

    // RFC 9000 section 18: configurable QUIC transport parameters
    private long quicMaxIdleTimeout = -1;
    private long requestHeaderTimeoutMs = 30000L;
    private long responseStallTimeoutMs = 60000L;
    private long quicMaxData = -1;
    private long quicMaxStreamDataBidiLocal = -1;
    private long quicMaxStreamDataBidiRemote = -1;
    private long quicMaxStreamDataUni = -1;
    private long quicMaxStreamsBidi = -1;
    private long quicMaxStreamsUni = -1;

    private final List<QuicEngine> engines =
            new ArrayList<QuicEngine>();

    @Override
    public String getDescription() {
        return "h3";
    }

    @Override
    public int getPort() {
        return port;
    }

    /**
     * Sets the UDP port. Returns {@code this} for fluent configuration.
     */
    public Http3Listener port(int port) {
        this.port = port;
        return this;
    }

    @Override
    public Http3Listener bindWildcard() {
        super.bindWildcard();
        return this;
    }

    @Override
    public Http3Listener addresses(InetAddress... addrs) {
        super.addresses(addrs);
        return this;
    }

    @Override
    public Http3Listener secure(boolean flag) {
        super.secure(flag);
        return this;
    }

    @Override
    public Http3Listener tls(TlsConfig tls) {
        super.tls(tls);
        return this;
    }

    @Override
    public Http3Listener maxConnections(int max) {
        super.maxConnections(max);
        return this;
    }

    @Override
    public Http3Listener maxConnectionsPerIP(int max) {
        super.maxConnectionsPerIP(max);
        return this;
    }

    @Override
    public Http3Listener rateLimit(String rateLimit) {
        super.rateLimit(rateLimit);
        return this;
    }

    @Override
    public Http3Listener maxAuthFailures(int max) {
        super.maxAuthFailures(max);
        return this;
    }

    @Override
    public Http3Listener authLockoutTimeMs(long lockoutMs) {
        super.authLockoutTimeMs(lockoutMs);
        return this;
    }

    @Override
    public Http3Listener allowedNetworks(List<CidrNetwork> allowedNetworks) {
        super.allowedNetworks(allowedNetworks);
        return this;
    }

    @Override
    public Http3Listener blockedNetworks(List<CidrNetwork> blockedNetworks) {
        super.blockedNetworks(blockedNetworks);
        return this;
    }

    @Override
    public Http3Listener name(String name) {
        super.name(name);
        return this;
    }

    @Override
    public Http3Listener maxNetInSize(int size) {
        super.maxNetInSize(size);
        return this;
    }

    @Override
    public Http3Listener maxNetOutSize(int size) {
        super.maxNetOutSize(size);
        return this;
    }

    @Override
    public Http3Listener idleTimeoutMs(long idleTimeoutMs) {
        super.idleTimeoutMs(idleTimeoutMs);
        return this;
    }

    @Override
    public Http3Listener readTimeoutMs(long readTimeoutMs) {
        super.readTimeoutMs(readTimeoutMs);
        return this;
    }

    @Override
    public Http3Listener connectionTimeoutMs(long connectionTimeoutMs) {
        super.connectionTimeoutMs(connectionTimeoutMs);
        return this;
    }

    @Override
    public Http3Listener maxDtlsPeers(int max) {
        super.maxDtlsPeers(max);
        return this;
    }

    /**
     * Sets the file holding the key that Retry and NEW_TOKEN address
     * validation tokens are sealed with (32 bytes, or 64 hexadecimal
     * digits). Servers sharing a key accept each other's tokens, and keep
     * accepting them after a restart. Without one a random key is made.
     * XML: {@code address-token-key-file}
     *
     * @param file the key file
     * @return this
     */
    public Http3Listener addressTokenKeyFile(Path file) {
        this.addressTokenKeyFile = file;
        return this;
    }

    /**
     * Sets how long a token sent to a client in a NEW_TOKEN frame lets it
     * connect again without a Retry. Zero sends none. Default one day.
     * XML: {@code new-token-lifetime-ms}
     *
     * @param millis the lifetime in milliseconds
     * @return this
     */
    public Http3Listener newTokenLifetimeMs(long millis) {
        this.newTokenLifetimeMs = millis;
        return this;
    }

    /**
     * Sets the congestion control algorithm: {@code cubic} (the default),
     * {@code reno} or {@code bbr}.
     * XML: {@code congestion-control}
     *
     * @param algorithm the name
     * @return this
     *
     * <p>Any other name fails the listener's start.
     */
    public Http3Listener congestionControl(String algorithm) {
        this.congestionControl = algorithm;
        return this;
    }

    /**
     * Sets whether datagrams are marked for explicit congestion
     * notification. On by default. XML: {@code ecn}
     *
     * @param ecn false to send them unmarked
     * @return this
     */
    public Http3Listener ecn(boolean ecn) {
        this.ecn = ecn;
        return this;
    }

    /**
     * Sets whether connections probe their path for a datagram size above
     * 1200 bytes. Default {@code true}.
     * XML: {@code path-mtu-discovery}
     *
     * @param enabled the new state
     * @return this
     */
    public Http3Listener pathMtuDiscovery(boolean enabled) {
        this.pathMtuDiscovery = enabled;
        return this;
    }

    /**
     * Sets whether clients are asked not to migrate to a new address
     * ({@code disable_active_migration}, RFC 9000 section 18.2). A change
     * of address the client did not choose, such as a NAT rebinding, is
     * still followed. Default {@code false}.
     * XML: {@code disable-active-migration}
     *
     * @param disable whether to send the parameter
     * @return this
     */
    public Http3Listener disableActiveMigration(boolean disable) {
        this.disableActiveMigration = disable;
        return this;
    }

    /**
     * Returns whether clients are asked not to migrate.
     *
     * @return true if {@code disable_active_migration} is sent
     */
    public boolean isDisableActiveMigration() {
        return disableActiveMigration;
    }

    /**
     * Sets whether RFC 9000 Retry-based address validation is required of
     * every new client, which costs a first connection a round trip. Unset,
     * a Retry is asked for only while connections that never prove their
     * address pile up (see {@link #retryStaleLimit}), and always when
     * QUIC-LB is configured; {@code false} is refused with QUIC-LB.
     * XML: {@code require-retry}
     *
     * @param requireRetry whether to send Retry to every unvalidated Initial
     * @return this
     */
    public Http3Listener requireRetry(boolean requireRetry) {
        this.requireRetry = Boolean.valueOf(requireRetry);
        return this;
    }

    /**
     * Sets how many connections that have not proved their address make
     * this listener ask for a Retry although {@link #requireRetry} is off.
     * Zero never does. XML: {@code retry-stale-limit}
     *
     * @param limit the number of stale connections
     * @return this
     * @see QuicTransportFactory#setRetryStaleLimit
     */
    public Http3Listener retryStaleLimit(int limit) {
        this.retryStaleLimit = limit;
        return this;
    }

    /**
     * Sets how long after it began a connection must still be unvalidated
     * to count towards {@link #retryStaleLimit}. XML: {@code retry-stale-after-ms}
     *
     * @param millis the age in milliseconds
     * @return this
     * @see QuicTransportFactory#setRetryStaleAfterMs
     */
    public Http3Listener retryStaleAfterMs(long millis) {
        this.retryStaleAfterMs = millis;
        return this;
    }

    /**
     * Sets how long this listener keeps asking for Retry once the count of
     * stale connections last reached the limit. XML: {@code retry-hold-ms}
     *
     * @param millis the time in milliseconds
     * @return this
     * @see QuicTransportFactory#setRetryHoldMs
     */
    public Http3Listener retryHoldMs(long millis) {
        this.retryHoldMs = millis;
        return this;
    }

    /**
     * Sets the PEM certificate chain file for QUIC TLS 1.3.
     *
     * @param path the PEM file path
     */
    protected void setCertFile(Path path) {
        this.certFile = path;
    }

    /**
     * Sets the PEM private key file for QUIC TLS 1.3.
     *
     * @param path the PEM file path
     */
    protected void setKeyFile(Path path) {
        this.keyFile = path;
    }

    /**
     * Sets the stream handler for this endpoint.
     *
     * @param streamHandler the stream handler, or null
     * @return this
     */
    public Http3Listener streamHandler(HttpStreamHandler streamHandler) {
        this.streamHandler = streamHandler;
        return this;
    }

    public HttpStreamHandler getStreamHandler() {
        return streamHandler;
    }

    /**
     * Sets the authentication provider for this endpoint.
     *
     * @param provider the authentication provider, or null to disable
     * @return this
     */
    public Http3Listener authenticationProvider(
            HttpAuthenticationProvider provider) {
        this.authenticationProvider = provider;
        return this;
    }

    /**
     * Sets whether to add default security headers to responses.
     * XML property: {@code add-security-headers}
     * @return this
     */
    public Http3Listener addSecurityHeaders(boolean addSecurityHeaders) {
        this.addSecurityHeaders = addSecurityHeaders;
        return this;
    }

    /**
     * Returns whether default security headers are added to responses.
     */
    public boolean getAddSecurityHeaders() {
        return addSecurityHeaders;
    }

    public Http3Listener hstsPolicy(HstsPolicy hstsPolicy) {
        if (hstsPolicy == null || !hstsPolicy.isEnabled()) {
            hstsEnabled = false;
            return this;
        }
        hstsEnabled = true;
        hstsMaxAge = hstsPolicy.getMaxAgeSeconds();
        hstsIncludeSubDomains = hstsPolicy.isIncludeSubDomains();
        hstsPreload = hstsPolicy.isPreload();
        return this;
    }

    public HstsPolicy getHstsPolicy() {
        return buildHstsPolicy();
    }

    /** XML property: {@code hsts-enabled} */
    public Http3Listener hstsEnabled(boolean enabled) {
        hstsEnabled = enabled;
        return this;
    }

    public boolean isHstsEnabled() {
        return hstsEnabled;
    }

    /** XML property: {@code hsts-max-age} */
    public Http3Listener hstsMaxAge(long maxAgeSeconds) {
        if (maxAgeSeconds < 0) {
            throw new IllegalArgumentException("max-age must be non-negative");
        }
        hstsMaxAge = maxAgeSeconds;
        return this;
    }

    /** XML property: {@code hsts-include-subdomains} */
    public Http3Listener hstsIncludeSubDomains(boolean includeSubDomains) {
        hstsIncludeSubDomains = includeSubDomains;
        return this;
    }

    /** XML property: {@code hsts-preload} */
    public Http3Listener hstsPreload(boolean preload) {
        hstsPreload = preload;
        return this;
    }

    public String getStrictTransportSecurityHeaderValue() {
        return buildHstsPolicy().headerValue();
    }

    private HstsPolicy buildHstsPolicy() {
        if (!hstsEnabled) {
            return HstsPolicy.disabled();
        }
        return HstsPolicy.enabled(hstsMaxAge)
                .includeSubDomains(hstsIncludeSubDomains)
                .preload(hstsPreload);
    }

    /**
     * Sets whether response body compression is allowed when handlers opt in.
     * XML property: {@code compress-responses}
     * @return this
     */
    public Http3Listener compressResponses(boolean compressResponses) {
        this.compressResponses = compressResponses;
        return this;
    }

    public boolean getCompressResponses() {
        return compressResponses;
    }

    /**
     * Returns the authentication provider for this endpoint.
     *
     * @return the authentication provider, or null if not configured
     */
    public HttpAuthenticationProvider getAuthenticationProvider() {
        return authenticationProvider;
    }

    /**
     * Returns the metrics for this endpoint, or null if telemetry is
     * not enabled.
     *
     * @return the HTTP server metrics
     */
    public HttpServerMetrics getMetrics() {
        return metrics;
    }

    /**
     * Returns the SelectorLoop used for QUIC datagram I/O.
     *
     * @return the selector loop, or null if not yet assigned
     */
    public SelectorLoop getSelectorLoop() {
        return selectorLoop;
    }

    /**
     * Sets how many of the runtime's worker loops serve this listener, each
     * with a socket of its own sharing the port. The default is one for each
     * processor, up to 16: more loops than that wake for less work each
     * time, which costs processor time without serving more. No more are
     * used than the runtime has, and only one where the system cannot share
     * a port between sockets (other than Linux) or a
     * {@linkplain #selectorLoop loop has been named}.
     *
     * @param count the number of loops, at least 1
     * @return this
     * @throws IllegalArgumentException if the count is less than 1
     */
    public Http3Listener loops(int count) {
        if (count < 1) {
            throw new IllegalArgumentException(MessageFormat.format(
                    L10N.getString("err.loop_count"), Integer.valueOf(count)));
        }
        this.loopCount = count;
        return this;
    }

    /**
     * Sets the SelectorLoop used for QUIC datagram I/O. Without this,
     * connections are spread over all the runtime's worker loops where the
     * system can share a port between sockets (Linux), and are served by
     * one of them otherwise.
     *
     * @param loop the selector loop
     * @return this
     */
    public Http3Listener selectorLoop(SelectorLoop loop) {
        this.selectorLoop = loop;
        this.loopChosen = loop != null;
        return this;
    }

    /**
     * Returns whether this listener requires Retry-based address
     * validation (RFC 9000 section 8.1.2).
     *
     * @return true if Retry is required of every new client; false by
     *         default, when it is asked for only while forged addresses pile up
     */
    public boolean isRequireRetry() {
        return requireRetry != null && requireRetry.booleanValue();
    }

    // -- QUIC-LB (draft-ietf-quic-load-balancers-21) --

    /**
     * Sets the QUIC-LB config id, 0 to 6. Default 0.
     * XML: {@code quic-lb-config-id}
     * @return this
     */
    public Http3Listener quicLbConfigId(int configId) { this.quicLbConfigId = configId; return this; }

    /**
     * Sets this replica's QUIC-LB server ID as hexadecimal. It differs on
     * every replica, so it is normally injected from outside; when unset,
     * the {@code QUIC_LB_SERVER_ID} environment variable is used. Setting
     * either turns QUIC-LB connection ID encoding on.
     * XML: {@code quic-lb-server-id}
     * @return this
     */
    public Http3Listener quicLbServerId(String hex) { this.quicLbServerId = hex; return this; }

    /**
     * Sets the QUIC-LB server ID length in octets. Optional; when set it
     * must equal the length of the server ID.
     * XML: {@code quic-lb-server-id-length}
     * @return this
     */
    public Http3Listener quicLbServerIdLength(int length) { this.quicLbServerIdLength = length; return this; }

    /**
     * Sets the QUIC-LB nonce length in octets, at least 4. Default 8.
     * XML: {@code quic-lb-nonce-length}
     * @return this
     */
    public Http3Listener quicLbNonceLength(int length) { this.quicLbNonceLength = length; return this; }

    /**
     * Sets the file holding the 16-octet QUIC-LB key (raw or 32 hex
     * digits). Without a key the server ID is sent in plaintext.
     * XML: {@code quic-lb-cid-key-file}
     * @return this
     */
    public Http3Listener quicLbCidKeyFile(Path path) { this.quicLbCidKeyFile = path; return this; }

    /**
     * Sets whether the first octet of each connection ID self-describes
     * its length. Default false.
     * XML: {@code quic-lb-first-octet-encodes-cid-length}
     * @return this
     */
    public Http3Listener quicLbFirstOctetEncodesCidLength(boolean encodes) {
        this.quicLbFirstOctetEncodesCidLength = encodes;
        return this;
    }

    /**
     * Fluent form of the QUIC-LB settings.
     *
     * @param configId the config id, 0 to 6
     * @param serverId this replica's server ID
     * @param nonceLength the nonce length, at least 4
     * @param key the 16-octet key, or {@code null} for plaintext IDs
     * @param encodesLength whether the first octet encodes the ID length
     */
    public Http3Listener quicLb(int configId, byte[] serverId, int nonceLength, byte[] key, boolean encodesLength) {
        this.quicLbConfigId = configId;
        this.quicLbServerId = org.bluezoo.util.ByteArrays.toHexString(serverId);
        this.quicLbNonceLength = nonceLength;
        this.quicLbKey = key == null ? null : key.clone();
        this.quicLbFirstOctetEncodesCidLength = encodesLength;
        return this;
    }

    private byte[] quicLbKey;

    private QuicLbConfig buildQuicLbConfig() throws IOException {
        String serverId = quicLbServerId;
        if (serverId == null || serverId.isEmpty()) {
            serverId = System.getenv("QUIC_LB_SERVER_ID");
        }
        if (serverId == null || serverId.isEmpty()) {
            return null;
        }
        byte[] id = org.bluezoo.util.ByteArrays.toByteArray(serverId);
        if (quicLbServerIdLength >= 0 && quicLbServerIdLength != id.length) {
            throw new IllegalArgumentException("quic-lb-server-id-length " + quicLbServerIdLength
                    + " does not match the server ID length " + id.length);
        }
        byte[] key = quicLbKey;
        if (quicLbCidKeyFile != null) {
            byte[] raw = java.nio.file.Files.readAllBytes(quicLbCidKeyFile);
            if (raw.length == QuicLbConfig.KEY_LENGTH) {
                key = raw;
            } else {
                key = org.bluezoo.util.ByteArrays.toByteArray(new String(raw, java.nio.charset.StandardCharsets.US_ASCII).trim());
            }
        }
        if (Boolean.FALSE.equals(requireRetry)) {
            throw new IllegalStateException("QUIC-LB requires require-retry, so that the first Initial, "
                    + "whose connection ID the client chose, creates no connection state");
        }
        return new QuicLbConfig(quicLbConfigId, id, quicLbNonceLength, key, quicLbFirstOctetEncodesCidLength);
    }

    // -- RFC 9000 section 18: QUIC transport parameter setters --

    /**
     * How long a client may take to send the header section of a request.
     * @return the timeout in milliseconds, or 0 for no timeout
     */
    public long getRequestHeaderTimeoutMs() { return requestHeaderTimeoutMs; }

    /**
     * Sets how long a client may take to send the header section of a
     * request, counted from the opening of its stream. A request that takes
     * longer is reset. XML property name: {@code request-header-timeout-ms}
     * @param requestHeaderTimeoutMs timeout in milliseconds, 0 to disable
     * @return this
     */
    public Http3Listener requestHeaderTimeoutMs(long requestHeaderTimeoutMs) {
        this.requestHeaderTimeoutMs = requestHeaderTimeoutMs;
        return this;
    }

    /**
     * How long unsent response data may make no progress.
     * @return the timeout in milliseconds, or 0 for no timeout
     */
    public long getResponseStallTimeoutMs() { return responseStallTimeoutMs; }

    /**
     * Sets how long unsent response data may make no progress, because the
     * client is not reading it or not opening its flow control window. The
     * response is then reset. XML property name:
     * {@code response-stall-timeout-ms}
     * @param responseStallTimeoutMs timeout in milliseconds, 0 to disable
     * @return this
     */
    public Http3Listener responseStallTimeoutMs(long responseStallTimeoutMs) {
        this.responseStallTimeoutMs = responseStallTimeoutMs;
        return this;
    }

    /** XML: {@code quic-max-idle-timeout} (milliseconds) */
    public Http3Listener quicMaxIdleTimeout(long ms) { this.quicMaxIdleTimeout = ms; return this; }
    /** XML: {@code quic-max-data} (bytes) */
    public Http3Listener quicMaxData(long bytes) { this.quicMaxData = bytes; return this; }
    /** XML: {@code quic-max-stream-data-bidi-local} (bytes) */
    public Http3Listener quicMaxStreamDataBidiLocal(long bytes) { this.quicMaxStreamDataBidiLocal = bytes; return this; }
    /** XML: {@code quic-max-stream-data-bidi-remote} (bytes) */
    public Http3Listener quicMaxStreamDataBidiRemote(long bytes) { this.quicMaxStreamDataBidiRemote = bytes; return this; }
    /** XML: {@code quic-max-stream-data-uni} (bytes) */
    public Http3Listener quicMaxStreamDataUni(long bytes) { this.quicMaxStreamDataUni = bytes; return this; }
    /** XML: {@code quic-max-streams-bidi} (count) */
    public Http3Listener quicMaxStreamsBidi(long count) { this.quicMaxStreamsBidi = count; return this; }
    /** XML: {@code quic-max-streams-uni} (count) */
    public Http3Listener quicMaxStreamsUni(long count) { this.quicMaxStreamsUni = count; return this; }

    // -- Lifecycle --

    @Override
    public boolean requiresTcpAccept() {
        return false;
    }

    // RFC 9114 section 3.1 - ALPN protocol identifier "h3"
    @Override
    protected TransportFactory createTransportFactory() {
        QuicTransportFactory factory = new QuicTransportFactory();
        factory.setApplicationProtocols("h3");
        if (certFile != null) {
            factory.setCertFile(certFile);
        }
        if (keyFile != null) {
            factory.setKeyFile(keyFile);
        }
        factory.setRequireRetry(isRequireRetry());
        if (retryStaleLimit >= 0) {
            factory.setRetryStaleLimit(retryStaleLimit);
        }
        if (retryStaleAfterMs >= 0) {
            factory.setRetryStaleAfterMs(retryStaleAfterMs);
        }
        if (retryHoldMs >= 0) {
            factory.setRetryHoldMs(retryHoldMs);
        }
        factory.setDisableActiveMigration(disableActiveMigration);
        factory.setPathMtuDiscoveryEnabled(pathMtuDiscovery);
        factory.setEcnEnabled(ecn);
        factory.setCongestionControlName(congestionControl);
        if (addressTokenKeyFile != null) {
            factory.setAddressTokenKeyFile(addressTokenKeyFile);
        }
        if (newTokenLifetimeMs >= 0) {
            factory.setNewTokenLifetimeMs(newTokenLifetimeMs);
        }
        factory.setListener(this);
        try {
            QuicLbConfig lbConfig = buildQuicLbConfig();
            factory.setQuicLbConfig(lbConfig);
            if (lbConfig != null && requireRetry == null) {
                // the first Initial of a balanced server, whose connection
                // ID the client chose, must create no connection state
                factory.setRequireRetry(true);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read quic-lb-cid-key-file", e);
        }
        // RFC 9000 section 18: apply configured transport parameters
        if (quicMaxIdleTimeout >= 0) { factory.setMaxIdleTimeout(quicMaxIdleTimeout); }
        if (quicMaxData >= 0) { factory.setMaxData(quicMaxData); }
        if (quicMaxStreamDataBidiLocal >= 0) { factory.setMaxStreamDataBidiLocal(quicMaxStreamDataBidiLocal); }
        if (quicMaxStreamDataBidiRemote >= 0) { factory.setMaxStreamDataBidiRemote(quicMaxStreamDataBidiRemote); }
        if (quicMaxStreamDataUni >= 0) { factory.setMaxStreamDataUni(quicMaxStreamDataUni); }
        if (quicMaxStreamsBidi >= 0) { factory.setMaxStreamsBidi(quicMaxStreamsBidi); }
        if (quicMaxStreamsUni >= 0) { factory.setMaxStreamsUni(quicMaxStreamsUni); }
        return factory;
    }

    @Override
    public void start(Gumdrop gumdrop) {
        if (port <= 0) {
            port = HTTP3_DEFAULT_PORT;
        }
        super.start(gumdrop);
        if (isMetricsEnabled()) {
            metrics = new HttpServerMetrics(getTelemetryConfig());
        }
        // Unlike TCP-accept listeners (which register with the accept
        // loop lazily and don't actually bind until Gumdrop.start()
        // runs), this listener binds a UDP socket right here - but
        // Gumdrop.addListener() calls start(gumdrop) immediately, even for
        // a standalone listener added before Gumdrop.start(), at which
        // point the worker-loop pool nextWorkerLoop() depends on
        // hasn't been allocated yet. Defer the QUIC bind in that case;
        // Gumdrop.start() calls start(gumdrop) again for exactly this
        // scenario once workerLoops exists (issue #106).
        if (gumdrop == null || !gumdrop.isStarted()) {
            return;
        }
        if (selectorLoop == null) {
            selectorLoop = gumdrop.nextWorkerLoop();
        }
        if (selectorLoop == null) {
            throw new IllegalStateException(
                    "SelectorLoop must be set before starting "
                            + "Http3Listener");
        }
        bindEngines(loopChosen ? new SelectorLoop[] {selectorLoop} : servingLoops(gumdrop));
    }

    private SelectorLoop[] servingLoops(Gumdrop gumdrop) {
        SelectorLoop[] workers = gumdrop.getWorkerLoops();
        int wanted = loopCount > 0 ? loopCount
                : Math.min(DEFAULT_MAX_LOOPS, Runtime.getRuntime().availableProcessors());
        return Arrays.copyOf(workers, Math.min(wanted, workers.length));
    }

    // for tests
    int engineCount() {
        return engines.size();
    }

    /**
     * Creates and binds the QuicEngines for each configured address.
     */
    private void bindEngines(SelectorLoop[] loops) {
        QuicTransportFactory factory =
                (QuicTransportFactory) getTransportFactory();

        Set<InetAddress> addrs = getAddresses();
        for (Iterator<InetAddress> it = addrs.iterator();
             it.hasNext(); ) {
            InetAddress addr = it.next();
            try {
                engines.addAll(factory.createServerEngines(
                        addr, port, this, loops));
            } catch (IOException e) {
                events().warn("warn.bind_failed")
                        .attr("host_address", addr.getHostAddress())
                        .attr("port", port)
                        .thrown(e).emit();
            }
        }

        if (engines.isEmpty()) {
            events().warn("warn.no_bind_address").emit();
        }
    }

    /**
     * Stops admitting new QUIC connections: each engine is told, on its
     * own loop, to drop Initial packets from new clients. Unlike a TCP
     * listener the UDP socket is not released here, because established
     * connections share it; it is closed with the connections, on the
     * loop that owns it, when the runtime closes its loops or on
     * {@link #stop()}.
     */
    @Override
    public void closeServerChannels() {
        List<QuicEngine> snapshot = new ArrayList<QuicEngine>(engines);
        for (int i = 0; i < snapshot.size(); i++) {
            final QuicEngine engine = snapshot.get(i);
            SelectorLoop loop = engine.getSelectorLoop();
            // a loop that has stopped has closed its engine, and takes no task
            if (loop != null && !engine.isClosing()) {
                loop.invokeLater(new Runnable() {
                    @Override
                    public void run() {
                        engine.stopAdmitting();
                    }
                });
            }
        }
    }

    /**
     * Stops this listener. Engines belong to their selector loop, so the
     * close (with CONNECTION_CLOSE on every connection) is handed to that
     * loop and runs on its thread; this method does not wait for it. An
     * engine whose loop has already closed it is left alone.
     */
    @Override
    public void stop() {
        List<QuicEngine> snapshot = new ArrayList<QuicEngine>(engines);
        engines.clear();
        for (int i = 0; i < snapshot.size(); i++) {
            final QuicEngine engine = snapshot.get(i);
            if (engine.isClosing()) {
                continue;
            }
            SelectorLoop loop = engine.getSelectorLoop();
            if (loop == null) {
                engine.close();
                continue;
            }
            loop.invokeLater(new Runnable() {
                @Override
                public void run() {
                    engine.close();
                }
            });
        }
    }

    // -- ConnectionAcceptedHandler --

    @Override
    public void connectionAccepted(QuicConnection connection) {
        Http3ServerHandler handler = new Http3ServerHandler(connection, streamHandler,
                authenticationProvider, metrics,
                getTelemetryConfig(), addSecurityHeaders, compressResponses,
                getStrictTransportSecurityHeaderValue());
        handler.authLockoutFrom(this);
        handler.setTimeouts(requestHeaderTimeoutMs, responseStallTimeoutMs);
    }

    /**
     * Not used for HTTP/3. QUIC connections are handled at the
     * connection level by {@link Http3ServerHandler}.
     *
     * @return null
     */
    @Override
    protected ProtocolHandler createHandler() {
        return null;
    }

    /**
     * @deprecated use {@code new Http3Listener().port(...)} fluent configuration.
     */
    @Deprecated
    public static Builder builder() {
        return new Builder();
    }

    /**
     * @deprecated use fluent methods on {@link Http3Listener} instead.
     */
    @Deprecated
    public static final class Builder {

        private int port = -1;
        private InetAddress[] addresses;
        private TlsConfig tls;
        private Boolean requireRetry;

        private Builder() {
        }

        public Builder port(int port) {
            this.port = port;
            return this;
        }

        public Builder addresses(InetAddress... addresses) {
            this.addresses = addresses;
            return this;
        }

        /**
         * Sets the server TLS identity (PEM, keystore, or credentials).
         *
         * <p>HTTP/3 requires TLS 1.3 over QUIC; this configuration is
         * mandatory for production listeners.
         */
        public Builder tls(TlsConfig tls) {
            if (tls == null) {
                throw new NullPointerException("tls");
            }
            this.tls = tls;
            return this;
        }

        /**
         * @deprecated use {@link #tls(TlsConfig)}.
         */
        @Deprecated
        public Builder tls(HttpTlsConfig tls) {
            if (tls == null) {
                throw new NullPointerException("tls");
            }
            return tls(tls.unwrap());
        }

        /**
         * Sets whether RFC 9000 Retry-based address validation is required
         * of every new client; see {@link Http3Listener#requireRetry}.
         */
        public Builder requireRetry(boolean requireRetry) {
            this.requireRetry = Boolean.valueOf(requireRetry);
            return this;
        }

        public Http3Listener build() {
            Http3Listener listener = new Http3Listener();
            listener.port(port);
            if (addresses != null) {
                listener.addresses(addresses);
            }
            if (requireRetry != null) {
                listener.requireRetry(requireRetry.booleanValue());
            }
            if (tls != null) {
                TlsConfigSupport.apply(tls, listener);
            }
            return listener;
        }
    }

}
