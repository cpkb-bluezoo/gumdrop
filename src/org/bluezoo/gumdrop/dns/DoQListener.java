/*
 * DoQListener.java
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
import java.io.IOException;
import java.net.InetAddress;
import java.util.ResourceBundle;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.Gumdrop;
import org.bluezoo.gumdrop.ProtocolHandler;
import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.StreamAcceptHandler;
import org.bluezoo.gumdrop.TcpListener;
import org.bluezoo.gumdrop.TransportFactory;
import org.bluezoo.gumdrop.quic.QuicEngine;
import org.bluezoo.gumdrop.quic.QuicTransportFactory;
import org.bluezoo.gumdrop.tls.TlsConfig;
import org.bluezoo.gumdrop.telemetry.EventLogger;

/**
 * QUIC transport listener for DNS-over-QUIC (DoQ) queries.
 * RFC 9250 section 4.1.1: a DoQ server MUST listen on dedicated UDP port 853.
 * Port 53 MUST NOT be used for DoQ.
 * RFC 9250 section 4.1: ALPN token is "doq".
 * RFC 9250 section 4.2: each query-response pair uses its own bidirectional
 * QUIC stream. All messages MUST be encoded with a 2-octet length prefix
 * (same as DNS-over-TCP, RFC 1035 section 4.2.2). The client MUST indicate
 * STREAM FIN after the query; the server MUST indicate STREAM FIN after
 * the response.
 *
 * <p>This listener follows the same architectural pattern as the
 * HTTP/3 listener: it extends {@link TcpListener} but overrides
 * {@link #requiresTcpAccept()} to return {@code false}, creates a
 * {@link QuicTransportFactory}, and manages {@link QuicEngine}
 * instances directly.
 *
 * <p>Retry-based address validation (RFC 9000 section 8.1.2) is asked for
 * when connections that never prove their address pile up, as forged
 * Initial packets leave them (see {@link #retryStaleLimit}); set
 * {@code require-retry} to {@code true} to ask for it of every new client,
 * which costs a first connection a round trip.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see DoQStreamHandler
 * @see org.bluezoo.gumdrop.dns.server.DnsServer
 * @see <a href="https://www.rfc-editor.org/rfc/rfc9250">RFC 9250 - DNS over QUIC</a>
 */
public class DoQListener extends TcpListener
        implements StreamAcceptHandler {

    private static final ResourceBundle L10N =
            ResourceBundle.getBundle("org.bluezoo.gumdrop.dns.L10N");

    private EventLogger events() {
        return eventTelemetry().getLogger(DoQListener.class, L10N);
    }

    private static final int DEFAULT_PORT = 853;

    private int port = DEFAULT_PORT;
    private org.bluezoo.gumdrop.dns.server.DnsServer server;

    private Path certFile;
    private Path keyFile;

    // RFC 9000 section 8.1.2: Retry-based address validation of every new
    // client. Off by default, when the engine asks for it only while
    // connections that never prove their address pile up (see the
    // retry-stale settings).
    private boolean requireRetry;
    private boolean disableActiveMigration;
    private boolean pathMtuDiscovery = true;
    private boolean ecn = true;
    private String congestionControl = "cubic";
    private Path addressTokenKeyFile;
    private long newTokenLifetimeMs = -1;
    private int retryStaleLimit = -1;
    private long retryStaleAfterMs = -1;
    private long retryHoldMs = -1;

    private SelectorLoop selectorLoop;
    private final List<QuicEngine> engines = new ArrayList<>();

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
    public DoQListener port(int port) {
        this.port = port;
        return this;
    }

    @Override
    public DoQListener bindWildcard() {
        super.bindWildcard();
        return this;
    }

    @Override
    public DoQListener addresses(InetAddress... addrs) {
        super.addresses(addrs);
        return this;
    }

    @Override
    public DoQListener secure(boolean flag) {
        super.secure(flag);
        return this;
    }

    @Override
    public DoQListener tls(TlsConfig tls) {
        super.tls(tls);
        return this;
    }

    @Override
    public DoQListener maxConnections(int max) {
        super.maxConnections(max);
        return this;
    }

    @Override
    public DoQListener maxConnectionsPerIP(int max) {
        super.maxConnectionsPerIP(max);
        return this;
    }

    @Override
    public DoQListener rateLimit(String rateLimit) {
        super.rateLimit(rateLimit);
        return this;
    }

    @Override
    public DoQListener maxAuthFailures(int max) {
        super.maxAuthFailures(max);
        return this;
    }

    @Override
    public DoQListener authLockoutTimeMs(long lockoutMs) {
        super.authLockoutTimeMs(lockoutMs);
        return this;
    }

    @Override
    public DoQListener allowedNetworks(List<CidrNetwork> allowedNetworks) {
        super.allowedNetworks(allowedNetworks);
        return this;
    }

    @Override
    public DoQListener blockedNetworks(List<CidrNetwork> blockedNetworks) {
        super.blockedNetworks(blockedNetworks);
        return this;
    }

    @Override
    public DoQListener name(String name) {
        super.name(name);
        return this;
    }

    @Override
    public DoQListener maxNetInSize(int size) {
        super.maxNetInSize(size);
        return this;
    }

    @Override
    public DoQListener maxNetOutSize(int size) {
        super.maxNetOutSize(size);
        return this;
    }

    @Override
    public DoQListener idleTimeoutMs(long idleTimeoutMs) {
        super.idleTimeoutMs(idleTimeoutMs);
        return this;
    }

    @Override
    public DoQListener readTimeoutMs(long readTimeoutMs) {
        super.readTimeoutMs(readTimeoutMs);
        return this;
    }

    @Override
    public DoQListener connectionTimeoutMs(long connectionTimeoutMs) {
        super.connectionTimeoutMs(connectionTimeoutMs);
        return this;
    }

    @Override
    public DoQListener maxDtlsPeers(int max) {
        super.maxDtlsPeers(max);
        return this;
    }

    @Override
    public String getDescription() {
        return "dns-quic";
    }

    /**
     * Sets the owning DNS server.
     *
     * @param server the owning server
     * @return this
     */
    public DoQListener server(org.bluezoo.gumdrop.dns.server.DnsServer server) {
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
     * Sets the file holding the key that Retry and NEW_TOKEN address
     * validation tokens are sealed with (32 bytes, or 64 hexadecimal
     * digits). Servers sharing a key accept each other's tokens, and keep
     * accepting them after a restart. Without one a random key is made.
     * XML: {@code address-token-key-file}
     *
     * @param file the key file
     * @return this
     */
    public DoQListener addressTokenKeyFile(Path file) {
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
    public DoQListener newTokenLifetimeMs(long millis) {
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
    public DoQListener congestionControl(String algorithm) {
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
    public DoQListener ecn(boolean ecn) {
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
    public DoQListener pathMtuDiscovery(boolean enabled) {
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
    public DoQListener disableActiveMigration(boolean disable) {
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
     * Sets whether this listener requires RFC 9000 section 8.1.2 Retry of
     * every new client before accepting a connection, which costs a first
     * connection a round trip. Default {@code false}: a Retry is asked for
     * only while connections that never prove their address pile up (see
     * {@link #retryStaleLimit}).
     * XML: {@code require-retry}
     *
     * @param requireRetry whether to send Retry to unvalidated Initials
     * @return this
     */
    public DoQListener requireRetry(boolean requireRetry) {
        this.requireRetry = requireRetry;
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
    public DoQListener retryStaleLimit(int limit) {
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
    public DoQListener retryStaleAfterMs(long millis) {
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
    public DoQListener retryHoldMs(long millis) {
        this.retryHoldMs = millis;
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
        return requireRetry;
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
     * Sets the SelectorLoop used for QUIC datagram I/O.
     *
     * @param loop the selector loop
     * @return this
     */
    public DoQListener selectorLoop(SelectorLoop loop) {
        this.selectorLoop = loop;
        return this;
    }

    // -- Lifecycle --

    @Override
    public boolean requiresTcpAccept() {
        return false;
    }

    @Override
    protected TransportFactory createTransportFactory() {
        QuicTransportFactory factory = new QuicTransportFactory();
        // RFC 9250 section 4.1: ALPN token "doq"
        factory.setApplicationProtocols("doq");
        if (certFile != null) {
            factory.setCertFile(certFile);
        }
        if (keyFile != null) {
            factory.setKeyFile(keyFile);
        }
        factory.setRequireRetry(requireRetry);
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
        return factory;
    }

    @Override
    public void start(Gumdrop gumdrop) {
        super.start(gumdrop);
        if (selectorLoop == null && gumdrop != null) {
            selectorLoop = gumdrop.nextWorkerLoop();
        }
        if (selectorLoop == null) {
            throw new IllegalStateException(
                    "SelectorLoop must be set before starting "
                            + "DoQListener");
        }
        bindEngines();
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
            if (loop != null) {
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

    /**
     * Creates and binds a QuicEngine for each configured address.
     */
    private void bindEngines() {
        QuicTransportFactory factory =
                (QuicTransportFactory) getTransportFactory();

        Set<InetAddress> addresses = getAddresses();
        for (Iterator<InetAddress> it = addresses.iterator();
             it.hasNext(); ) {
            InetAddress addr = it.next();
            try {
                QuicEngine engine = factory.createServerEngine(
                        addr, port, this, selectorLoop);
                engines.add(engine);
            } catch (IOException e) {
                events().warn("log.doq_bind_failed")
                        .attr("host_address", addr.getHostAddress())
                        .attr("port", port)
                        .thrown(e).emit();
            }
        }

        if (engines.isEmpty()) {
            events().warn("warn.doq_no_bind_address").emit();
        }
    }

    // -- StreamAcceptHandler --

    @Override
    public ProtocolHandler acceptStream(Endpoint stream) {
        DoQStreamHandler handler = new DoQStreamHandler(server);
        handler.allowListed(hasAllowedNetworks());
        return handler;
    }

    /**
     * Not used for DoQ. QUIC streams are handled individually by
     * {@link DoQStreamHandler} via the {@link StreamAcceptHandler}.
     *
     * @return null
     */
    @Override
    protected ProtocolHandler createHandler() {
        return null;
    }

}
