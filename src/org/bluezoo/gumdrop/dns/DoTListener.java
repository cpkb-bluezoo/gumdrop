/*
 * DoTListener.java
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

package org.bluezoo.gumdrop.dns;

import org.bluezoo.gumdrop.util.CidrNetwork;
import java.util.List;
import org.bluezoo.gumdrop.ProtocolHandler;
import org.bluezoo.gumdrop.TcpListener;
import java.net.InetAddress;
import org.bluezoo.gumdrop.tls.TlsConfig;

/**
 * TCP/TLS transport listener for DNS-over-TLS (DoT) queries.
 * RFC 7858 section 3.1: a DoT server MUST listen on port 853. Port 853
 * MUST NOT carry cleartext DNS. The first data exchange MUST be a TLS
 * handshake.
 * RFC 1035 section 4.2.2: DNS-over-TCP uses 2-byte length-prefixed framing.
 *
 * <p>A single TCP connection may carry multiple sequential
 * query-response pairs (RFC 7858 section 3.3). Each accepted connection
 * gets its own {@link DoTProtocolHandler} that accumulates, parses, and
 * responds to DNS messages.
 *
 * <p>The listener is always secure (TLS is mandatory per RFC 7858 section 3.1).
 * Configure a keystore or certificate chain via the standard
 * {@link org.bluezoo.gumdrop.Listener} TLS properties.
 *
 * <h2>Limits</h2>
 * <p>A client can hold a connection, and the server's work for it, only
 * within bounds that are set on the listener:
 * <ul>
 * <li>{@link #maxConnections(int)}: the most connections open at once;
 * further ones are refused.</li>
 * <li>{@link #maxConnectionsPerIP(int)}: the most from one client address.</li>
 * <li>{@link #idleTimeoutMs(long)}, {@link #readTimeoutMs(long)} and
 * {@link #connectionTimeoutMs(long)}: how long a connection may sit idle, a
 * read may stall, and a connection may take to be established, before it is
 * closed.</li>
 * <li>{@link #maxInFlightQueries(int)}: the most queries in flight on one
 * connection; a client that pipelines more waits, unread, until a
 * response has been sent.</li>
 * </ul>
 * Each connection also holds at least 68 KiB of buffers, so the connection
 * limits matter as much as the others.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see DoTProtocolHandler
 * @see org.bluezoo.gumdrop.dns.server.DnsServer
 * @see <a href="https://www.rfc-editor.org/rfc/rfc7858">RFC 7858 - DNS over TLS</a>
 */
public class DoTListener extends TcpListener {

    private static final int DEFAULT_PORT = 853;

    private int port = DEFAULT_PORT;
    private org.bluezoo.gumdrop.dns.server.DnsServer server;
    private int maxInFlightQueries = DoTProtocolHandler.DEFAULT_MAX_IN_FLIGHT;

    /**
     * Creates a new DoT listener. TLS is enabled by default.
     */
    public DoTListener() {
        secure = true;
    }

    @Override
    public int getPort() {
        return port;
    }

    /**
     * Sets the port. Returns {@code this} for fluent configuration.
     *
     * @param port the port number
     * @return this listener
     */
    public DoTListener port(int port) {
        this.port = port;
        return this;
    }

    @Override
    public DoTListener bindWildcard() {
        super.bindWildcard();
        return this;
    }

    @Override
    public DoTListener addresses(InetAddress... addrs) {
        super.addresses(addrs);
        return this;
    }

    @Override
    public DoTListener secure(boolean flag) {
        super.secure(flag);
        return this;
    }

    @Override
    public DoTListener tls(TlsConfig tls) {
        super.tls(tls);
        return this;
    }

    @Override
    public DoTListener maxConnections(int max) {
        super.maxConnections(max);
        return this;
    }

    @Override
    public DoTListener maxConnectionsPerIP(int max) {
        super.maxConnectionsPerIP(max);
        return this;
    }

    @Override
    public DoTListener rateLimit(String rateLimit) {
        super.rateLimit(rateLimit);
        return this;
    }

    @Override
    public DoTListener maxAuthFailures(int max) {
        super.maxAuthFailures(max);
        return this;
    }

    @Override
    public DoTListener authLockoutTimeMs(long lockoutMs) {
        super.authLockoutTimeMs(lockoutMs);
        return this;
    }

    @Override
    public DoTListener allowedNetworks(List<CidrNetwork> allowedNetworks) {
        super.allowedNetworks(allowedNetworks);
        return this;
    }

    @Override
    public DoTListener blockedNetworks(List<CidrNetwork> blockedNetworks) {
        super.blockedNetworks(blockedNetworks);
        return this;
    }

    @Override
    public DoTListener name(String name) {
        super.name(name);
        return this;
    }

    @Override
    public DoTListener maxNetInSize(int size) {
        super.maxNetInSize(size);
        return this;
    }

    @Override
    public DoTListener maxNetOutSize(int size) {
        super.maxNetOutSize(size);
        return this;
    }

    @Override
    public DoTListener idleTimeoutMs(long idleTimeoutMs) {
        super.idleTimeoutMs(idleTimeoutMs);
        return this;
    }

    @Override
    public DoTListener readTimeoutMs(long readTimeoutMs) {
        super.readTimeoutMs(readTimeoutMs);
        return this;
    }

    @Override
    public DoTListener connectionTimeoutMs(long connectionTimeoutMs) {
        super.connectionTimeoutMs(connectionTimeoutMs);
        return this;
    }

    @Override
    public DoTListener maxDtlsPeers(int max) {
        super.maxDtlsPeers(max);
        return this;
    }


    /**
     * Sets the most queries that may be in flight on one connection. A
     * client may pipeline any number of queries; once this many are being
     * handled, the connection is not read until a response has been sent
     * (backpressure), so no query is refused or dropped and the work a
     * client can make the server hold is bounded. The default is
     * 128; 0 for no limit.
     *
     * @param max the limit
     * @return this listener
     * @throws IllegalArgumentException if negative
     */
    public DoTListener maxInFlightQueries(int max) {
        if (max < 0) {
            throw new IllegalArgumentException("negative limit: " + max);
        }
        this.maxInFlightQueries = max;
        return this;
    }

    /**
     * Returns the most queries that may be in flight on one connection.
     *
     * @return the limit; 0 for none
     */
    int getMaxInFlightQueries() {
        return maxInFlightQueries;
    }

    @Override
    public String getDescription() {
        return "dns-tls";
    }

    /**
     * Sets the owning DNS server.
     *
     * @param server the owning server
     * @return this
     */
    public DoTListener server(org.bluezoo.gumdrop.dns.server.DnsServer server) {
        this.server = server;
        return this;
    }

    /**
     * Returns the owning server, or null if used standalone.
     *
     * @return the owning server
     */
    public org.bluezoo.gumdrop.dns.server.DnsServer getServer() {
        return server;
    }

    @Override
    protected ProtocolHandler createHandler() {
        DoTProtocolHandler handler = new DoTProtocolHandler(server, "dot", maxInFlightQueries);
        handler.allowListed(hasAllowedNetworks());
        return handler;
    }

}
