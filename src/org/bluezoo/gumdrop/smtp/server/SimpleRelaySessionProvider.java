/*
 * SimpleRelaySessionProvider.java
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

package org.bluezoo.gumdrop.smtp.server;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.ResourceBundle;

import org.bluezoo.gumdrop.TcpListener;
import org.bluezoo.gumdrop.dns.client.DnsResolver;
import org.bluezoo.gumdrop.telemetry.EventLogger;
import org.bluezoo.gumdrop.telemetry.TelemetryConfig;

/**
 * Stock {@link SmtpServerSessionProvider} for MX-based open relay.
 *
 * <p>Accepts mail for any domain and forwards via MX lookups using a shared
 * {@link DnsResolver}. Compose explicitly — this is an open relay and must not
 * be the default for an unconfigured {@link SmtpServer}.
 *
 * <p>There is no spool or queue and nothing is retried; see
 * {@link SimpleRelayHandler}.
 *
 * <pre>{@code
 * SmtpServer server = SmtpServer.compose()
 *         .listener(new SmtpListener().port(25).bindWildcard())
 *         .sessionProvider(new SimpleRelaySessionProvider()
 *                 .hostname("relay.example.com")
 *                 .server(InetAddress.ofLiteral("8.8.8.8")))
 *         .server();
 * }</pre>
 *
 * @see SimpleRelayHandler
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public final class SimpleRelaySessionProvider implements SmtpServerSessionProvider {

    private EventLogger events() {
        return (gumdrop != null ? gumdrop.getTelemetryConfig() : new TelemetryConfig()).getLogger(SimpleRelaySessionProvider.class, L10N);
    }
    private static final ResourceBundle L10N =
            ResourceBundle.getBundle("org.bluezoo.gumdrop.smtp.L10N");

    private String hostname;
    private String legacyDnsServer;
    private final List<InetSocketAddress> dnsServers = new ArrayList<InetSocketAddress>();
    private long timeoutMs = 5000;
    private int deliveryPort = SimpleRelayHandler.DEFAULT_DELIVERY_PORT;
    private DnsResolver configuredResolver;
    private boolean allowPrivateAddresses;
    private DnsResolver dnsResolver;
    private org.bluezoo.gumdrop.Gumdrop gumdrop;

    /**
     * Sets the local hostname advertised in EHLO.
     *
     * @param hostname the hostname
     * @return this provider
     */
    public SimpleRelaySessionProvider hostname(String hostname) {
        this.hostname = hostname;
        return this;
    }

    /**
     * Adds a DNS server for MX lookups (literal address, no hostname lookup).
     *
     * @param address the resolver address
     * @return this provider
     */
    public SimpleRelaySessionProvider server(InetAddress address) {
        return server(address, 53);
    }

    /**
     * Adds a DNS server for MX lookups at a specific port.
     *
     * @param address the resolver address
     * @param port the resolver UDP/TCP port
     * @return this provider
     */
    public SimpleRelaySessionProvider server(InetAddress address, int port) {
        if (address == null) {
            throw new NullPointerException("address");
        }
        dnsServers.add(new InetSocketAddress(address, port));
        return this;
    }

    /**
     * Replaces the DNS server list used for MX lookups.
     *
     * @param addresses the resolver addresses
     * @return this provider
     */
    public SimpleRelaySessionProvider servers(InetAddress... addresses) {
        dnsServers.clear();
        if (addresses != null) {
            for (int i = 0; i < addresses.length; i++) {
                server(addresses[i]);
            }
        }
        return this;
    }

    /**
     * Sets the TCP port used for outbound SMTP delivery to MX hosts.
     * Defaults to {@link SimpleRelayHandler#DEFAULT_DELIVERY_PORT} (25).
     *
     * @param deliveryPort the delivery port
     * @return this provider
     */
    public SimpleRelaySessionProvider deliveryPort(int deliveryPort) {
        this.deliveryPort = deliveryPort;
        return this;
    }

    /**
     * Allows delivery to mail exchangers at loopback, link-local and private
     * addresses, which a relay within a closed network needs. Off by default,
     * since the sender of a message chooses where it goes.
     *
     * @param allow whether to connect to such addresses
     * @return this provider
     */
    public SimpleRelaySessionProvider allowPrivateAddresses(boolean allow) {
        this.allowPrivateAddresses = allow;
        return this;
    }

    /**
     * Uses a pre-configured resolver (for example one with {@link
     * DnsResolver#handler(org.bluezoo.gumdrop.dns.server.DnsQueryHandler)}).
     * When set, {@link #server(InetAddress)} / {@link #servers(InetAddress...)}
     * are not applied.
     *
     * @param resolver the resolver to use
     * @return this provider
     */
    public SimpleRelaySessionProvider dnsResolver(DnsResolver resolver) {
        this.configuredResolver = resolver;
        return this;
    }

    /**
     * Sets the DNS query timeout in milliseconds.
     *
     * @param timeoutMs the timeout
     * @return this provider
     */
    public SimpleRelaySessionProvider timeoutMs(long timeoutMs) {
        this.timeoutMs = timeoutMs;
        return this;
    }

    /**
     * Legacy XML configuration: DNS server by hostname or IP string.
     *
     * @param dnsServer the DNS server address
     * @deprecated use {@link #server(InetAddress)} or {@link #servers(InetAddress...)}
     */
    @Deprecated
    public SimpleRelaySessionProvider dnsServer(String dnsServer) {
        this.legacyDnsServer = dnsServer;
        return this;
    }

    /**
     * Returns the configured EHLO hostname, or {@code null} if unset.
     */
    public String getHostname() {
        return hostname;
    }

    /**
     * Returns the legacy DNS server string, or {@code null}.
     */
    public String getDnsServer() {
        return legacyDnsServer;
    }

    /**
     * Returns the configured query timeout in milliseconds.
     */
    public long getTimeoutMs() {
        return timeoutMs;
    }

    /**
     * Sets the runtime whose worker loop the resolver's UDP transport
     * binds to. Called by {@code SmtpServer.start(Gumdrop)} before {@link
     * #start()} runs (this provider is shared across the listeners a
     * single server configuration serves, so it has no owning connection
     * of its own to read this from).
     *
     * @param gumdrop the owning runtime, or null if none is running
     */
    public void setGumdrop(org.bluezoo.gumdrop.Gumdrop gumdrop) {
        this.gumdrop = gumdrop;
    }

    @Override
    public void start() {
        if (dnsResolver != null) {
            return;
        }
        if (hostname == null) {
            try {
                hostname = InetAddress.getLocalHost().getHostName();
            } catch (UnknownHostException e) {
                hostname = "localhost";
            }
        }

        if (configuredResolver != null) {
            dnsResolver = configuredResolver;
        } else {
            dnsResolver = new DnsResolver().timeoutMs(timeoutMs);
            if (!dnsServers.isEmpty()) {
                for (int i = 0; i < dnsServers.size(); i++) {
                    InetSocketAddress target = dnsServers.get(i);
                    dnsResolver.addServer(target.getAddress(), target.getPort());
                }
            } else if (legacyDnsServer != null) {
                try {
                    dnsResolver.addServer(legacyDnsServer);
                } catch (UnknownHostException e) {
                    events().warn("warn.invalid_dns_server")
                            .attr("dns_server", legacyDnsServer)
                            .thrown(e).emit();
                }
            } else {
                dnsResolver.useSystemResolvers();
            }
        }

        // No live Gumdrop (e.g. a unit test exercising this provider's
        // wiring directly, via start()/openSession() with no server
        // actually running): leave the resolver unopened rather than
        // failing start() outright -- openSession() below still returns a
        // working handler, it just cannot resolve until a real Gumdrop is
        // set. UdpDnsClientTransport.open() requires a SelectorLoop owned
        // by a running Gumdrop, which is exactly what setGumdrop() above
        // supplies in the real composed-server path.
        if (gumdrop != null) {
            try {
                dnsResolver.selectorLoop(gumdrop.nextWorkerLoop());
                dnsResolver.open();
            } catch (IOException e) {
                events().error("err.dns_resolver_init_failed").thrown(e).emit();
                throw new RuntimeException(
                        L10N.getString("err.dns_resolver_init_failed"), e);
            }
        }

        events().info("info.simple_relay_service_initialized").attr("hostname", hostname).emit();
    }

    @Override
    public void stop() {
        if (dnsResolver != null) {
            dnsResolver.close();
            dnsResolver = null;
        }
    }

    @Override
    public ClientConnected openSession(TcpListener listener) {
        if (dnsResolver == null) {
            throw new IllegalStateException(
                    "SimpleRelaySessionProvider not started; add to SmtpServer.compose()"
                            + " or call start()");
        }
        SimpleRelayHandler handler =
                new SimpleRelayHandler(dnsResolver, hostname, deliveryPort);
        handler.allowPrivateAddresses(allowPrivateAddresses);
        return handler;
    }

}
