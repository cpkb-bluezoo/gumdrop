/*
 * Http2Listener.java
 * Copyright (C) 2005, 2013, 2025, 2026 Chris Burdess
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

package org.bluezoo.gumdrop.http.server;


import org.bluezoo.gumdrop.util.CidrNetwork;
import java.util.List;
import org.bluezoo.gumdrop.Listener;
import org.bluezoo.gumdrop.ProtocolHandler;
import org.bluezoo.gumdrop.TcpListener;
import org.bluezoo.gumdrop.TcpTransportFactory;
import org.bluezoo.gumdrop.TransportFactory;
import org.bluezoo.gumdrop.TlsConfigSupport;
import org.bluezoo.gumdrop.http.ContentEncoding;
import org.bluezoo.gumdrop.tls.TlsConfig;

import java.net.InetAddress;

/**
 * TCP transport listener for HTTP/2 over TLS, with HTTP/1.1 fallback.
 *
 * <p>RFC 9113 section 3.2: HTTP/2 over TLS uses ALPN {@code h2}; {@code
 * http/1.1} is negotiated when the client does not offer {@code h2}. Pair
 * with {@link org.bluezoo.gumdrop.http.h3.Http3Listener} for the
 * recommended production stack (HTTPS + HTTP/3).
 *
 * <p>Default ports: 80 (HTTP), 443 (HTTPS) per RFC 9110 section 4.2.
 *
 * <p>This is the transport endpoint; application logic is provided by
 * an {@link org.bluezoo.gumdrop.http.HttpServer} which sets the request
 * router and authentication provider during wiring.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see org.bluezoo.gumdrop.http.h3.Http3Listener
 */
public class Http2Listener extends TcpListener {

    protected static final int HTTP_DEFAULT_PORT = 80;
    protected static final int HTTPS_DEFAULT_PORT = 443;

    protected int port = -1;

    /**
     * HTTP/2 frame padding amount for server-originated frames.
     * Padding can be used to obscure the actual size of DATA, HEADERS,
     * and PUSH_PROMISE frames for security purposes (RFC 9113 section 6.1).
     * Value must be between 0-255 bytes.
     */
    protected int framePadding = 0;

    /**
     * RFC 9113 section 5.1.2: maximum number of concurrent HTTP/2 streams
     * the server will accept per connection.  Advertised to the client via
     * SETTINGS_MAX_CONCURRENT_STREAMS (section 6.5.2).
     */
    private int maxConcurrentStreams = 100;

    public static final int DEFAULT_MAX_HEADER_LIST_SIZE = 8192;

    /**
     * Default maximum request body size: 64 MB. Bounds memory and handler
     * exposure to oversized uploads. Deployments can raise this or set
     * {@code 0} (unlimited) via {@link #maxRequestBodySize(long)}.
     */
    public static final long DEFAULT_MAX_REQUEST_BODY_SIZE = 64L * 1024 * 1024;

    /**
     * RFC 9113 section 6.5.2: maximum header list size advertised to clients.
     */
    private int maxHeaderListSize = DEFAULT_MAX_HEADER_LIST_SIZE;

    /**
     * RFC 9110 section 15.5.14: maximum request body size in bytes.
     * {@code 0} means unlimited.
     */
    private long maxRequestBodySize = DEFAULT_MAX_REQUEST_BODY_SIZE;

    /**
     * Authentication provider for HTTP connections created by this endpoint.
     */
    private HttpAuthenticationProvider authenticationProvider;

    /**
     * Stream handler for binding {@link HttpRequestHandler} instances.
     * If null, the default 404 behaviour is used.
     */
    private HttpStreamHandler streamHandler;

    /**
     * Alt-Svc header value to inject into responses, or null.
     * Set by the owning HttpServer when an HTTP/3 listener is also
     * configured.
     */
    private String altSvc;

    /**
     * RFC 9112 section 9.8: idle connection timeout in milliseconds.
     * Connections that are waiting on the client for this long are closed.
     * 0 means no timeout. Default 60 seconds.
     */
    private long idleTimeoutMs = 60000L;

    private long requestHeaderTimeoutMs = 30000L;

    private long responseStallTimeoutMs = 60000L;

    /**
     * RFC 9112 section 9.6: maximum requests per persistent connection.
     * After this many requests, the server sends Connection: close.
     * 0 means unlimited (default).
     */
    private int maxRequestsPerConnection = 0;

    /**
     * RFC 9110 section 9.3.8: whether TRACE method is enabled.
     * Disabled by default for security reasons.
     */
    private boolean traceMethodEnabled = false;

    /**
     * RFC 9113 section 6.7: PING keep-alive interval in milliseconds.
     * The server sends periodic PING frames on idle HTTP/2 connections
     * to detect dead connections. 0 means disabled (default).
     */
    private long pingIntervalMs = 0;

    /**
     * Metrics for this endpoint (null if telemetry is not enabled).
     */
    private HttpServerMetrics metrics;

    /**
     * Whether to add default security headers to responses. Default: true.
     */
    private boolean addSecurityHeaders = true;

    private boolean hstsEnabled;
    private long hstsMaxAge = HstsPolicy.DEFAULT_MAX_AGE_SECONDS;
    private boolean hstsIncludeSubDomains;
    private boolean hstsPreload;

    /**
     * Whether to compress response bodies when the client advertises
     * {@code Accept-Encoding} (Brotli preferred, then gzip, then deflate).
     * Uses {@code Content-Encoding} on the response. Default: true.
     */
    private boolean compressResponses = ContentEncoding.isContentCodingEnabled();

    private boolean h2cUpgrade;

    public String getDescription() {
        return secure ? "https" : "http";
    }

    public int getPort() {
        return port;
    }

    @Override
    protected void applyBoundTcpPort(int boundPort) {
        if (port == 0) {
            port = boundPort;
        }
    }

    /**
     * Sets the TCP port. Returns {@code this} for fluent configuration.
     *
     * @param port the port number
     * @return this listener
     */
    public Http2Listener port(int port) {
        this.port = port;
        return this;
    }

    @Override
    public Http2Listener bindWildcard() {
        super.bindWildcard();
        return this;
    }

    @Override
    public Http2Listener addresses(InetAddress... addrs) {
        super.addresses(addrs);
        return this;
    }

    @Override
    public Http2Listener secure(boolean flag) {
        super.secure(flag);
        return this;
    }

    @Override
    public Http2Listener tls(TlsConfig tls) {
        super.tls(tls);
        return this;
    }

    @Override
    public Http2Listener maxConnections(int max) {
        super.maxConnections(max);
        return this;
    }

    @Override
    public Http2Listener maxConnectionsPerIP(int max) {
        super.maxConnectionsPerIP(max);
        return this;
    }

    @Override
    public Http2Listener rateLimit(String rateLimit) {
        super.rateLimit(rateLimit);
        return this;
    }

    @Override
    public Http2Listener maxAuthFailures(int max) {
        super.maxAuthFailures(max);
        return this;
    }

    @Override
    public Http2Listener authLockoutTimeMs(long lockoutMs) {
        super.authLockoutTimeMs(lockoutMs);
        return this;
    }

    @Override
    public Http2Listener allowedNetworks(List<CidrNetwork> allowedNetworks) {
        super.allowedNetworks(allowedNetworks);
        return this;
    }

    @Override
    public Http2Listener blockedNetworks(List<CidrNetwork> blockedNetworks) {
        super.blockedNetworks(blockedNetworks);
        return this;
    }

    @Override
    public Http2Listener name(String name) {
        super.name(name);
        return this;
    }

    @Override
    public Http2Listener maxNetInSize(int size) {
        super.maxNetInSize(size);
        return this;
    }

    @Override
    public Http2Listener maxNetOutSize(int size) {
        super.maxNetOutSize(size);
        return this;
    }

    @Override
    public Http2Listener readTimeoutMs(long readTimeoutMs) {
        super.readTimeoutMs(readTimeoutMs);
        return this;
    }

    @Override
    public Http2Listener connectionTimeoutMs(long connectionTimeoutMs) {
        super.connectionTimeoutMs(connectionTimeoutMs);
        return this;
    }

    @Override
    public Http2Listener maxDtlsPeers(int max) {
        super.maxDtlsPeers(max);
        return this;
    }

    public void start() {
        super.start();
        if (authenticationProvider != null) {
            authenticationProvider.attach(getTelemetryConfig());
        }
        if (port < 0) {
            port = secure ? HTTPS_DEFAULT_PORT : HTTP_DEFAULT_PORT;
        }
        if (isMetricsEnabled()) {
            metrics = new HttpServerMetrics(getTelemetryConfig());
        }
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
     * No-op: server channel cleanup is handled centrally by
     * {@link org.bluezoo.gumdrop.TcpListener#closeServerChannels} during
     * unregister/shutdown, so individual listeners do not need to
     * close their own channels.
     */
    public void stop() {
        // Gumdrop.closeServerChannels() handles cleanup centrally
    }

    /**
     * Gets the HTTP/2 frame padding amount for server-originated frames.
     *
     * @return padding amount in bytes (0-255)
     */
    public int getFramePadding() {
        return framePadding;
    }

    /**
     * Sets the HTTP/2 frame padding amount for server-originated frames.
     *
     * @param framePadding padding amount in bytes (0-255)
     * @throws IllegalArgumentException if padding is outside valid range
     */
    /**
     * Returns the maximum number of concurrent HTTP/2 streams per connection.
     *
     * @return the maximum concurrent streams
     */
    public int getMaxConcurrentStreams() {
        return maxConcurrentStreams;
    }

    /**
     * Sets the maximum number of concurrent HTTP/2 streams per connection.
     * Advertised via SETTINGS_MAX_CONCURRENT_STREAMS.
     * XML property name: {@code max-concurrent-streams}
     *
     * @param maxConcurrentStreams the limit (must be positive)
     * @return this
     */
    public Http2Listener maxConcurrentStreams(int maxConcurrentStreams) {
        if (maxConcurrentStreams < 1) {
            throw new IllegalArgumentException(
                    "maxConcurrentStreams must be positive, got: "
                            + maxConcurrentStreams);
        }
        this.maxConcurrentStreams = maxConcurrentStreams;
        return this;
    }

    /**
     * Returns the maximum HTTP/2 header list size per connection.
     */
    public int getMaxHeaderListSize() {
        return maxHeaderListSize;
    }

    /**
     * Sets the maximum HTTP/2 header list size advertised via
     * SETTINGS_MAX_HEADER_LIST_SIZE.
     * XML property name: {@code max-header-list-size}
     * @return this
     */
    public Http2Listener maxHeaderListSize(int maxHeaderListSize) {
        if (maxHeaderListSize < 1) {
            throw new IllegalArgumentException(
                    "maxHeaderListSize must be positive, got: "
                            + maxHeaderListSize);
        }
        this.maxHeaderListSize = maxHeaderListSize;
        return this;
    }

    /**
     * Returns the maximum request body size in bytes ({@code 0} = unlimited).
     */
    public long getMaxRequestBodySize() {
        return maxRequestBodySize;
    }

    /**
     * Sets the maximum request body size enforced for HTTP/1 and HTTP/2
     * requests. Requests exceeding this limit receive status 413.
     * XML property name: {@code max-request-body-size}
     *
     * @param maxRequestBodySize the limit in bytes, or {@code 0} for unlimited
     * @return this
     */
    public Http2Listener maxRequestBodySize(long maxRequestBodySize) {
        if (maxRequestBodySize < 0) {
            throw new IllegalArgumentException(
                    "maxRequestBodySize must not be negative, got: "
                            + maxRequestBodySize);
        }
        this.maxRequestBodySize = maxRequestBodySize;
        return this;
    }

    public Http2Listener framePadding(int framePadding) {
        if (framePadding < 0 || framePadding > 255) {
            throw new IllegalArgumentException(
                    "Frame padding must be between 0-255 bytes, got: "
                            + framePadding);
        }
        this.framePadding = framePadding;
        return this;
    }

    /**
     * Sets the authentication provider for this endpoint.
     *
     * @param provider the authentication provider, or null to disable
     * @return this
     */
    public Http2Listener authenticationProvider(
            HttpAuthenticationProvider provider) {
        this.authenticationProvider = provider;
        if (provider != null) {
            provider.attach(getTelemetryConfig());
        }
        return this;
    }

    /**
     * Returns the authentication provider for this endpoint.
     *
     * @return the authentication provider, or null if not configured
     */
    public HttpAuthenticationProvider getAuthenticationProvider() {
        return authenticationProvider;
    }

    public Http2Listener streamHandler(HttpStreamHandler streamHandler) {
        this.streamHandler = streamHandler;
        return this;
    }

    public HttpStreamHandler getStreamHandler() {
        return streamHandler;
    }

    /**
     * Sets whether to add default security headers to responses.
     * XML property: {@code add-security-headers}
     * @return this
     */
    public Http2Listener addSecurityHeaders(boolean addSecurityHeaders) {
        this.addSecurityHeaders = addSecurityHeaders;
        return this;
    }

    /**
     * Returns whether default security headers are added to responses.
     */
    public boolean getAddSecurityHeaders() {
        return addSecurityHeaders;
    }

    /**
     * Sets the RFC 6797 HSTS policy for this listener. Ignored on
     * plaintext (non-TLS) listeners.
     *
     * @param hstsPolicy the policy, or {@code null} for disabled
     */
    public Http2Listener hstsPolicy(HstsPolicy hstsPolicy) {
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

    /**
     * Returns the configured HSTS policy.
     */
    public HstsPolicy getHstsPolicy() {
        return buildHstsPolicy();
    }

    /**
     * Enables or disables HSTS. XML property: {@code hsts-enabled}
     * @return this
     */
    public Http2Listener hstsEnabled(boolean enabled) {
        hstsEnabled = enabled;
        return this;
    }

    /**
     * @return whether HSTS is enabled on this listener
     */
    public boolean isHstsEnabled() {
        return hstsEnabled;
    }

    /**
     * Sets {@code max-age} for HSTS. XML property: {@code hsts-max-age}
     * @return this
     */
    public Http2Listener hstsMaxAge(long maxAgeSeconds) {
        if (maxAgeSeconds < 0) {
            throw new IllegalArgumentException("max-age must be non-negative");
        }
        hstsMaxAge = maxAgeSeconds;
        return this;
    }

    /**
     * XML property: {@code hsts-include-subdomains}
     * @return this
     */
    public Http2Listener hstsIncludeSubDomains(boolean includeSubDomains) {
        hstsIncludeSubDomains = includeSubDomains;
        return this;
    }

    /**
     * XML property: {@code hsts-preload}
     * @return this
     */
    public Http2Listener hstsPreload(boolean preload) {
        hstsPreload = preload;
        return this;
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
     * Returns the {@code Strict-Transport-Security} header value for
     * responses on this listener, or {@code null} if HSTS must not be sent.
     */
    public String getStrictTransportSecurityHeaderValue() {
        if (!isSecure()) {
            return null;
        }
        return buildHstsPolicy().headerValue();
    }

    /**
     * Sets whether a cleartext HTTP/1.1 request may switch the connection to
     * HTTP/2 with {@code Upgrade: h2c} (RFC 7540 section 3.2). Off by
     * default: RFC 9113 dropped the mechanism, and a proxy in front of the
     * server that passes the upgrade on stops seeing the requests that
     * follow it. Clients that start in HTTP/2 without upgrading are accepted
     * whatever this says, and over TLS HTTP/2 is chosen by ALPN.
     *
     * @return this
     */
    public Http2Listener h2cUpgrade(boolean h2cUpgrade) {
        this.h2cUpgrade = h2cUpgrade;
        return this;
    }

    /**
     * Returns whether the cleartext upgrade to HTTP/2 is accepted.
     */
    public boolean getH2cUpgrade() {
        return h2cUpgrade;
    }

    /**
     * Sets whether response bodies may be compressed via {@code Content-Encoding}.
     * XML property: {@code compress-responses}
     * @return this
     */
    public Http2Listener compressResponses(boolean compressResponses) {
        this.compressResponses = compressResponses;
        return this;
    }

    /**
     * Returns whether response body compression is enabled for this endpoint.
     */
    public boolean getCompressResponses() {
        return compressResponses;
    }

    /**
     * Sets the Alt-Svc header value to inject into HTTP responses.
     * Typically set by the owning service to advertise HTTP/3.
     *
     * @param altSvc the Alt-Svc header value, or null to disable
     * @return this
     */
    public Http2Listener altSvc(String altSvc) {
        this.altSvc = altSvc;
        return this;
    }

    /**
     * Returns the Alt-Svc header value, or null if not set.
     *
     * @return the Alt-Svc header value
     */
    public String getAltSvc() {
        return altSvc;
    }

    /**
     * RFC 9112 section 9.8: idle connection timeout in milliseconds.
     * @return the idle timeout, or 0 for no timeout
     */
    public long getIdleTimeoutMs() {
        return idleTimeoutMs;
    }

    /**
     * Sets the idle connection timeout.
     * XML property name: {@code idle-timeout-ms}
     * @param idleTimeoutMs timeout in milliseconds, 0 to disable
     * @return this
     */
    public Http2Listener idleTimeoutMs(long idleTimeoutMs) {
        this.idleTimeoutMs = idleTimeoutMs;
        return this;
    }

    /**
     * How long a client may take to send the header section of a request.
     * @return the timeout in milliseconds, or 0 for no timeout
     */
    public long getRequestHeaderTimeoutMs() {
        return requestHeaderTimeoutMs;
    }

    /**
     * Sets how long a client may take to send the header section of a
     * request, counted from its first octet. Further octets do not restart
     * it. XML property name: {@code request-header-timeout-ms}
     * @param requestHeaderTimeoutMs timeout in milliseconds, 0 to disable
     * @return this
     */
    public Http2Listener requestHeaderTimeoutMs(long requestHeaderTimeoutMs) {
        this.requestHeaderTimeoutMs = requestHeaderTimeoutMs;
        return this;
    }

    /**
     * How long unsent response data may make no progress.
     * @return the timeout in milliseconds, or 0 for no timeout
     */
    public long getResponseStallTimeoutMs() {
        return responseStallTimeoutMs;
    }

    /**
     * Sets how long unsent response data may make no progress, because the
     * client is not reading it or not opening its flow control window.
     * XML property name: {@code response-stall-timeout-ms}
     * @param responseStallTimeoutMs timeout in milliseconds, 0 to disable
     * @return this
     */
    public Http2Listener responseStallTimeoutMs(long responseStallTimeoutMs) {
        this.responseStallTimeoutMs = responseStallTimeoutMs;
        return this;
    }

    /**
     * RFC 9112 section 9.6: maximum requests per persistent connection.
     * @return the limit, or 0 for unlimited
     */
    public int getMaxRequestsPerConnection() {
        return maxRequestsPerConnection;
    }

    /**
     * Sets the maximum requests per persistent connection.
     * XML property name: {@code max-requests-per-connection}
     * @param maxRequestsPerConnection the limit, 0 for unlimited
     * @return this
     */
    public Http2Listener maxRequestsPerConnection(int maxRequestsPerConnection) {
        this.maxRequestsPerConnection = maxRequestsPerConnection;
        return this;
    }

    /**
     * RFC 9110 section 9.3.8: whether the TRACE method is enabled.
     * @return true if TRACE is enabled
     */
    public boolean isTraceMethodEnabled() {
        return traceMethodEnabled;
    }

    /**
     * Enables or disables the TRACE method.
     * XML property name: {@code trace-method-enabled}
     * @param traceMethodEnabled true to enable
     * @return this
     */
    public Http2Listener traceMethodEnabled(boolean traceMethodEnabled) {
        this.traceMethodEnabled = traceMethodEnabled;
        return this;
    }

    /**
     * RFC 9113 section 6.7: PING keep-alive interval for HTTP/2.
     * @return the interval in milliseconds, or 0 if disabled
     */
    public long getPingIntervalMs() {
        return pingIntervalMs;
    }

    /**
     * Sets the PING keep-alive interval for HTTP/2 connections.
     * XML property name: {@code ping-interval-ms}
     * @param pingIntervalMs interval in milliseconds, 0 to disable
     * @return this
     */
    public Http2Listener pingIntervalMs(long pingIntervalMs) {
        this.pingIntervalMs = pingIntervalMs;
        return this;
    }

    @Override
    protected ProtocolHandler createHandler() {
        return new HttpProtocolHandler(this, framePadding, maxConcurrentStreams,
                maxHeaderListSize);
    }

    // RFC 9113 section 3.2: HTTP/2 over TLS uses ALPN (RFC 7301)
    // with "h2" as the protocol identifier. "http/1.1" is the fallback.
    @Override
    protected void configureTransportFactory(TransportFactory factory) {
        super.configureTransportFactory(factory);
        if (secure && factory instanceof TcpTransportFactory) {
            TcpTransportFactory tcpFactory = (TcpTransportFactory) factory;
            tcpFactory.setApplicationProtocols("h2", "http/1.1");
        }
    }

    /**
     * @deprecated use {@code new Http2Listener().port(...)} fluent configuration.
     */
    @Deprecated
    public static Builder builder() {
        return new Builder();
    }

    /**
     * @deprecated use fluent methods on {@link Http2Listener} instead.
     */
    @Deprecated
    public static final class Builder {

        private int port = -1;
        private InetAddress[] addresses;
        private boolean secure;
        private TlsConfig tls;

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
         * Marks this listener as HTTPS (TLS on TCP). Requires
         * {@link #tls(TlsConfig)} or legacy keystore setters before
         * {@link Listener#start()}.
         */
        public Builder secure(boolean secure) {
            this.secure = secure;
            return this;
        }

        /**
         * Sets the server TLS identity (PEM, keystore, or credentials).
         *
         * <p>When {@link #secure(boolean)} is {@code true}, this supplies
         * the certificate chain and private key for HTTPS (HTTP/2 with
         * HTTP/1.1 fallback over TLS).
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

        public Http2Listener build() {
            Http2Listener listener = new Http2Listener();
            listener.port(port);
            if (addresses != null) {
                listener.addresses(addresses);
            }
            listener.secure(secure);
            if (tls != null) {
                TlsConfigSupport.apply(tls, listener);
            }
            return listener;
        }
    }

}
