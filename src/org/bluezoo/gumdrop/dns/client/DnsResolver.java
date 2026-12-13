/*
 * DnsResolver.java
 * Copyright (C) 2025, 2026 Chris Burdess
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

import java.io.IOException;
import java.net.InetAddress;
import java.net.Inet6Address;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.ResourceBundle;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.bluezoo.gumdrop.Gumdrop;
import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.tls.TlsConfig;
import org.bluezoo.gumdrop.TimerHandle;
import org.bluezoo.gumdrop.dns.DnsCache;
import org.bluezoo.gumdrop.dns.DnsQueryIdGenerator;
import org.bluezoo.gumdrop.dns.DnsClass;
import org.bluezoo.gumdrop.dns.DnsCookie;
import org.bluezoo.gumdrop.dns.DnsFormatException;
import org.bluezoo.gumdrop.dns.DnsMessage;
import org.bluezoo.gumdrop.dns.DnsMultiQType;
import org.bluezoo.gumdrop.dns.DnsQueryCallback;
import org.bluezoo.gumdrop.dns.DnsQuestion;
import org.bluezoo.gumdrop.dns.DnsResourceRecord;
import org.bluezoo.gumdrop.dns.DnssecStatus;
import org.bluezoo.gumdrop.dns.DnsType;
import org.bluezoo.gumdrop.dns.server.DnsQueryHandler;
import org.bluezoo.gumdrop.util.JulWarnings;
import org.bluezoo.gumdrop.telemetry.EventLogger;
import org.bluezoo.gumdrop.telemetry.TelemetryConfig;

/**
 * Asynchronous DNS stub resolver using non-blocking I/O.
 * RFC 1035 section 7: resolver implementation. This is a stub resolver
 * that forwards queries to configured recursive servers with RD (Recursion
 * Desired) set (section 4.1.1).
 *
 * <p>Key RFC 1035 behaviors:
 * <ul>
 * <li>Section 7.2: queries are sent to multiple servers with timeout/retry</li>
 * <li>Section 7.3: responses are matched by Message ID</li>
 * <li>Section 7.4: responses are cached using TTL</li>
 * <li>Section 4.2.1: truncated UDP responses trigger TCP retry</li>
 * </ul>
 *
 * <p>RFC 1034 section 3.6.2: CNAME records are chased up to a
 * configurable depth limit.
 *
 * <p>The transport used for DNS communication is pluggable via {@link
 * DnsClientTransport} and {@link #transport}. Without an explicit
 * override, each configured server gets its own transport chosen by
 * descending preference -- by default RFC 9250 DoQ, then RFC 7858 DoT,
 * then plain UDP ({@link UdpDnsClientTransport}); see {@link #protocols},
 * which also enables RFC 8484 DoH -- based on
 * what {@link DnsServerCapabilityCache} already knows that server
 * supports (seeded for well-known public resolvers; otherwise plain
 * UDP, since most servers support none of the encrypted transports and
 * probing every configured server for them by default would add
 * connection-timeout latency to the common case).
 *
 * <p>SelectorLoop affinity: when used inside a Gumdrop service (e.g. from an
 * HTTP or SMTP handler), call {@link #selectorLoop(SelectorLoop)} with
 * the endpoint's SelectorLoop so that DNS callbacks run on the same thread
 * and avoid cross-thread coordination. Queries may be made from any thread;
 * {@link #open} and {@link #close} are not synchronised with the loop.
 *
 * <p>Example usage:
 * <pre><code>
 * DnsResolver resolver = new DnsResolver()
 *         .server(InetAddress.ofLiteral("8.8.8.8"));
 * resolver.open();
 *
 * resolver.queryTXT("_dmarc.example.com", new DnsQueryCallback() {
 *     &#64;Override
 *     public void onResponse(DnsMessage response) {
 *         for (DnsResourceRecord rr : response.getAnswers()) {
 *             if (rr.getType() == DnsType.TXT) {
 *                 String txt = rr.getTxtData();
 *                 // Process TXT record...
 *             }
 *         }
 *     }
 *
 *     &#64;Override
 *     public void onError(String error) {
 *         // Handle timeout or error
 *     }
 * });
 * </code></pre>
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see DnsQueryCallback
 * @see DnsClientTransport
 */
public class DnsResolver {

    private static final Logger LOGGER = Logger.getLogger(DnsResolver.class.getName());

    private EventLogger events() {
        return getTelemetryConfig().getLogger(DnsResolver.class, L10N);
    }
    static final ResourceBundle L10N =
            ResourceBundle.getBundle("org.bluezoo.gumdrop.dns.L10N");

    private static final int DEFAULT_PORT = 53;
    private static final long DEFAULT_TIMEOUT_MS = 5000;

    /**
     * How long an encrypted transport that has never answered is given
     * before the next one is tried.
     */
    private static final long ENCRYPTED_PROBE_MS = 2000;

    /**
     * How long an unproven encrypted transport has to connect or answer
     * before the next encrypted one is tried alongside it.
     */
    private static final long TRANSPORT_HEAD_START_MS = 250;

    /**
     * The same before plain UDP is tried: longer, so that slowness alone
     * does not put a query on the wire in clear.
     */
    private static final long PLAINTEXT_HEAD_START_MS = 1000;

    /** The default {@link #serverHeadStartMs} for the built-in public servers. */
    private static final long PUBLIC_SERVER_HEAD_START_MS = 750;

    /** How long a server that stayed silent is not started with. */
    private static final long QUIET_SERVER_MS = 30000;

    /**
     * RFC 8305 section 5: how long the IPv6 attempt runs alone before the
     * same query also goes to that provider's IPv4 address.
     */
    static final long IPV6_HEAD_START_MS = 250;

    /** Number of providers in the well-known fallback list (Quad9, AdGuard, Cloudflare, Google). */
    private static final int FALLBACK_PROVIDERS = 4;
    // RFC 1034 section 3.6.2: limit CNAME chain depth to prevent loops
    private static final int MAX_CNAME_DEPTH = 8;

    private static final Map<SelectorLoop, DnsResolver> resolvers =
            new ConcurrentHashMap<>();
    private static volatile DnsCache sharedCache = new DnsCache();
    private static volatile boolean defaultDnssecEnabled;

    /**
     * Sets the default DNSSEC enablement for resolvers created by
     * {@link #forLoop(SelectorLoop)}.
     *
     * @param enabled true to enable DNSSEC by default
     */
    public static void setDefaultDnssecEnabled(boolean enabled) {
        defaultDnssecEnabled = enabled;
    }

    /**
     * Returns a resolver bound to the given SelectorLoop, creating one
     * lazily if needed.
     *
     * <p>The returned resolver uses system nameservers and has its
     * SelectorLoop set so that callbacks run on the loop's thread.
     *
     * @param loop the SelectorLoop
     * @return the resolver for this loop
     */
    public static DnsResolver forLoop(SelectorLoop loop) {
        if (loop == null) {
            throw new IllegalArgumentException("SelectorLoop required");
        }
        DnsResolver existing = resolvers.get(loop);
        if (existing != null) {
            return existing;
        }
        DnsResolver r = new DnsResolver();
        r.selectorLoop(loop);
        r.dnssecEnabled(defaultDnssecEnabled);
        r.useSystemResolvers();
        // Not opened here: connecting to the nameservers waits until a name
        // needs one. Most names a loop resolves may never do so (address
        // literals, the hosts file, localhost), and a connection to each
        // nameserver for every loop, made whether or not it is ever used,
        // is traffic to them that says a process started.
        r.openOnFirstQuery();
        DnsResolver race = resolvers.putIfAbsent(loop, r);
        if (race != null) {
            r.close();
            return race;
        }
        return r;
    }

    /**
     * Removes and closes the resolver associated with the given
     * SelectorLoop.
     *
     * <p>Call this when a SelectorLoop is being shut down to prevent
     * resource leaks.
     *
     * @param loop the SelectorLoop being shut down
     */
    public static void removeForLoop(SelectorLoop loop) {
        DnsResolver r = resolvers.remove(loop);
        if (r != null) {
            r.close();
        }
    }

    /**
     * Sets the shared DNS cache used by all resolver instances.
     *
     * <p>By default a cache with default settings is used. Call this
     * method to provide a custom cache (e.g., with different max entries
     * or negative TTL), or for testing.
     *
     * @param cache the cache to use, or null to disable caching
     */
    public static void setCache(DnsCache cache) {
        sharedCache = cache;
    }

    /**
     * Returns the shared DNS cache.
     *
     * @return the shared cache, or null if caching is disabled
     */
    public static DnsCache getCache() {
        return sharedCache;
    }

    private final List<InetSocketAddress> servers;
    private final Map<Integer, PendingQuery> pendingQueries;
    private final List<DnsClientTransport> transports;

    /**
     * Well-known public fallbacks only: index of each IPv6 server mapped
     * to the index of the same provider's IPv4 server, which follows it.
     * Empty for nameservers taken from resolv.conf or added by hand.
     */
    private final Map<Integer, Integer> ipv6Partner = new HashMap<>();

    /** Provider number (0 Quad9, 1 AdGuard, 2 Cloudflare, 3 Google) of each IPv6 fallback index. */
    private final Map<Integer, Integer> ipv6Provider = new HashMap<>();

    /** The handler of each server's current transport, by server index. */
    private long encryptedProbeMs = ENCRYPTED_PROBE_MS;
    private long transportHeadStartMs = TRANSPORT_HEAD_START_MS;
    private long plaintextHeadStartMs = PLAINTEXT_HEAD_START_MS;
    private long ipv6HeadStartMs = IPV6_HEAD_START_MS;
    // the protocols that may be used, most preferred first
    private DnsTransportType[] preference = {
        DnsTransportType.DOQ, DnsTransportType.DOT, DnsTransportType.PLAIN
    };
    // -1 until set: the default then depends on whose servers these are
    private long serverHeadStartMs = -1;
    // Until when a server that stayed silent is tried after the others
    private final Map<Integer, Long> quietUntil = new HashMap<Integer, Long>();
    // Transports being tried alongside a server's own, and the servers
    // with a head start running. Both used on the loop only.
    private final Map<Integer, List<Contender>> contenders =
            new HashMap<Integer, List<Contender>>();
    private final Set<Integer> racing = new HashSet<Integer>();
    private final Map<Integer, TransportCallback> callbacks =
            new ConcurrentHashMap<Integer, TransportCallback>();

    private DnsClientTransport transportPrototype;
    private long timeoutMs;
    private boolean opened;
    // When set, the first query that needs a nameserver opens the resolver
    // rather than failing because it is not open (see forLoop).
    private boolean openOnFirstQuery;
    private SelectorLoop selectorLoop;
    private TelemetryConfig standaloneTelemetry;

    /**
     * Returns the telemetry configuration this resolver's events go to: its
     * loop's, else one of its own, which prints events through
     * {@code java.util.logging}. Never null.
     */
    synchronized TelemetryConfig getTelemetryConfig() {
        SelectorLoop loop = selectorLoop;
        if (loop != null) {
            return loop.getTelemetryConfig();
        }
        if (standaloneTelemetry == null) {
            standaloneTelemetry = new TelemetryConfig();
        }
        return standaloneTelemetry;
    }

    /** RFC 7873: DNS cookie manager for source address verification. */
    private final DnsCookie dnsCookie = new DnsCookie();

    /** RFC 4035: when true, set the DO bit and validate responses. */
    private boolean dnssecEnabled;
    private TlsConfig tls;
    private DnssecChainValidator chainValidator;
    private DnssecTrustAnchor trustAnchor;

    /** RFC 9462: when true, opportunistically discover encrypted endpoints. */
    private boolean ddrEnabled;

    /**
     * When set, queries are answered by this handler instead of the network.
     * Useful for tests and closed environments with no upstream resolver.
     */
    private DnsQueryHandler localQueryHandler;

    /**
     * Creates a new DNS resolver with no servers configured.
     * Call {@link #addServer(String)} or {@link #addServer(InetAddress, int)}
     * to add DNS servers before opening.
     */
    public DnsResolver() {
        this.servers = new ArrayList<>();
        this.pendingQueries = new ConcurrentHashMap<>();
        this.transports = new ArrayList<>();
        this.timeoutMs = DEFAULT_TIMEOUT_MS;
        this.opened = false;
    }

    // -- Configuration --

    /**
     * Sets the transport implementation to use for DNS communication,
     * overriding automatic per-server transport preference/fallback
     * (see the class Javadoc) with this exact instance for every
     * configured server.
     *
     * <p>Must be called before {@link #open()}. If not called, each
     * server gets its own transport chosen automatically.
     *
     * @param transport the transport prototype to use for each server
     * @return this client
     */
    public DnsResolver transport(DnsClientTransport transport) {
        this.transportPrototype = transport;
        return this;
    }

    /**
     * Installs a local query handler that answers lookups without network I/O.
     * When set, {@link #open()} succeeds with no configured servers.
     * {@link org.bluezoo.gumdrop.dns.server.SyncDnsQueryHandler} and other
     * {@link DnsQueryHandler} implementations can be reused.
     *
     * @param handler the handler, or {@code null} to clear
     * @return this resolver
     */
    public DnsResolver handler(DnsQueryHandler handler) {
        this.localQueryHandler = handler;
        return this;
    }

    /**
     * Adds a DNS server by hostname or IP address.
     * Uses the default DNS port (53).
     *
     * <p>This method should be called during configuration, before
     * {@link #open()}. For IP address strings (e.g., "8.8.8.8"),
     * no network lookup is performed. For hostnames, a blocking DNS
     * lookup occurs.
     *
     * @param server the server hostname or IP address
     * @throws UnknownHostException if the hostname cannot be resolved
     */
    public void addServer(String server) throws UnknownHostException {
        addServer(InetAddress.getByName(server), DEFAULT_PORT);
    }

    /**
     * Adds a DNS server by hostname or IP address with a specific port.
     *
     * <p>This method should be called during configuration, before
     * {@link #open()}. For IP address strings, no network lookup is
     * performed. For hostnames, a blocking DNS lookup occurs.
     *
     * @param server the server hostname or IP address
     * @param port the port number
     * @throws UnknownHostException if the hostname cannot be resolved
     */
    public void addServer(String server, int port) throws UnknownHostException {
        addServer(InetAddress.getByName(server), port);
    }

    /**
     * Adds a DNS server by InetAddress.
     *
     * <p>This is the preferred method when you already have the address,
     * as it avoids any potential blocking DNS lookup.
     *
     * @param address the server address
     * @param port the port number
     */
    public void addServer(InetAddress address, int port) {
        servers.add(new InetSocketAddress(address, port));
    }

    /**
     * Adds a DNS server by address on the default port (53). Returns
     * {@code this} for fluent configuration.
     *
     * @param address the server address
     * @return this resolver
     */
    public DnsResolver server(InetAddress address) {
        addServer(address, DEFAULT_PORT);
        return this;
    }

    /**
     * Adds a DNS server by address and port. Returns {@code this} for
     * fluent configuration.
     *
     * @param address the server address
     * @param port the port number
     * @return this resolver
     */
    public DnsResolver server(InetAddress address, int port) {
        addServer(address, port);
        return this;
    }

    /**
     * Sets how long an encrypted transport that has never answered is given
     * before it is given up on. The default is 2000 ms; it is never longer
     * than {@link #timeoutMs}.
     *
     * @param ms the probe window in milliseconds
     * @return this resolver
     */
    public DnsResolver encryptedProbeMs(long ms) {
        if (ms <= 0) {
            throw new IllegalArgumentException("ms");
        }
        this.encryptedProbeMs = ms;
        return this;
    }

    /**
     * Sets how long an encrypted transport that has neither connected nor
     * answered runs alone before the next encrypted one is tried alongside
     * it. The default is 250 ms. Zero tries the next only once the
     * {@linkplain #encryptedProbeMs probe window} has passed.
     *
     * @param ms the head start in milliseconds, or zero
     * @return this resolver
     */
    public DnsResolver transportHeadStartMs(long ms) {
        if (ms < 0) {
            throw new IllegalArgumentException("ms");
        }
        this.transportHeadStartMs = ms;
        return this;
    }

    /**
     * Sets how long after the last encrypted attempt plain UDP is tried
     * alongside it. The default is 1000 ms. Zero tries it only once the
     * {@linkplain #encryptedProbeMs probe window} has passed. To rule it
     * out altogether leave {@code udp} out of {@link #protocols}.
     *
     * @param ms the head start in milliseconds, or zero
     * @return this resolver
     */
    public DnsResolver plaintextHeadStartMs(long ms) {
        if (ms < 0) {
            throw new IllegalArgumentException("ms");
        }
        this.plaintextHeadStartMs = ms;
        return this;
    }

    /**
     * Sets the protocols this resolver may use, most preferred first, as a
     * comma-separated list of {@code doq}, {@code dot}, {@code doh} and
     * {@code udp} (plain DNS, going to TCP for a truncated answer). The
     * default is {@code "doq,dot,udp"}; DNS over HTTPS is used only when
     * listed.
     *
     * <p>Each server is asked with the listed protocols it is known to offer.
     * If it is known to offer none of them, as may be so when {@code udp} is
     * left out, they are all tried. Without {@code udp} nothing is ever sent
     * in clear: a query no listed protocol can carry fails, or goes to
     * another server. Call before {@link #open}.
     *
     * @param protocols for example {@code "doq,doh"}
     * @return this resolver
     * @throws IllegalArgumentException if the list is empty or names an
     *         unknown protocol
     */
    public DnsResolver protocols(String protocols) {
        List<DnsTransportType> types = new ArrayList<DnsTransportType>();
        int start = 0;
        while (start <= protocols.length()) {
            int comma = protocols.indexOf(',', start);
            int end = comma < 0 ? protocols.length() : comma;
            DnsTransportType type = protocolNamed(protocols.substring(start, end).trim());
            if (!types.contains(type)) {
                types.add(type);
            }
            start = end + 1;
        }
        this.preference = types.toArray(new DnsTransportType[types.size()]);
        return this;
    }

    private static DnsTransportType protocolNamed(String name) {
        if ("doq".equalsIgnoreCase(name)) {
            return DnsTransportType.DOQ;
        }
        if ("dot".equalsIgnoreCase(name)) {
            return DnsTransportType.DOT;
        }
        if ("doh".equalsIgnoreCase(name)) {
            return DnsTransportType.DOH;
        }
        if ("udp".equalsIgnoreCase(name)) {
            return DnsTransportType.PLAIN;
        }
        throw new IllegalArgumentException(name);
    }

    /**
     * Sets how long the IPv6 address of a built-in public server is asked
     * alone before the same provider's IPv4 address is asked too. The default
     * is 250 ms (RFC 8305). Zero moves to IPv4 only on a timeout.
     *
     * @param ms the head start in milliseconds, or zero
     * @return this resolver
     */
    public DnsResolver ipv6HeadStartMs(long ms) {
        if (ms < 0) {
            throw new IllegalArgumentException("ms");
        }
        this.ipv6HeadStartMs = ms;
        return this;
    }

    /**
     * Sets how long a server has to answer before the same query also goes
     * to the next one, the first answer being taken. A server that stayed
     * silent while a later one answered is then tried after the others for
     * a while. Zero tries the servers strictly in order, moving on only when
     * one has timed out.
     *
     * <p>The default is zero for servers you configure, and 750 ms for the
     * built-in public servers. Only give a list a head start if any of its
     * servers may be asked any question: an early query discloses the name
     * to the next server, and whichever answers first is believed, including
     * a "no such name".
     *
     * @param ms the head start in milliseconds, or zero
     * @return this resolver
     */
    public DnsResolver serverHeadStartMs(long ms) {
        if (ms < 0) {
            throw new IllegalArgumentException("ms");
        }
        this.serverHeadStartMs = ms;
        return this;
    }

    private long effectiveServerHeadStartMs() {
        if (serverHeadStartMs >= 0) {
            return serverHeadStartMs;
        }
        return ipv6Provider.isEmpty() ? 0 : PUBLIC_SERVER_HEAD_START_MS;
    }

    /**
     * Replaces the configured server list with the given addresses
     * (default port 53). Returns {@code this} for fluent configuration.
     *
     * @param addresses the server addresses
     * @return this resolver
     */
    public DnsResolver servers(InetAddress... addresses) {
        servers.clear();
        ipv6Partner.clear();
        ipv6Provider.clear();
        quietUntil.clear();
        if (addresses != null) {
            for (int i = 0; i < addresses.length; i++) {
                if (addresses[i] == null) {
                    throw new NullPointerException("address");
                }
                addServer(addresses[i], DEFAULT_PORT);
            }
        }
        return this;
    }

    /**
     * Sets the query timeout. Returns {@code this} for fluent configuration.
     *
     * @param timeoutMs the timeout in milliseconds
     * @return this resolver
     */
    public DnsResolver timeoutMs(long timeoutMs) {
        this.timeoutMs = timeoutMs;
        return this;
    }

    /**
     * Enables or disables DNSSEC validation. Returns {@code this} for
     * fluent configuration.
     *
     * @param enabled true to enable DNSSEC
     * @return this resolver
     */
    public DnsResolver dnssecEnabled(boolean enabled) {
        this.dnssecEnabled = enabled;
        return this;
    }

    /**
     * Sets the TLS settings used for the encrypted transports (DNS over TLS,
     * QUIC and HTTPS): trust material for verifying the upstream, and a client
     * identity if it wants one. The settings are copied. Plain UDP and TCP
     * queries are unaffected.
     *
     * @param source the TLS configuration, or null for the defaults
     * @return this resolver
     */
    public DnsResolver tls(TlsConfig source) {
        this.tls = (source == null) ? null : new TlsConfig().copyFrom(source);
        return this;
    }

    /**
     * Returns the SelectorLoop used for resolver I/O, or null if not set.
     *
     * @return the SelectorLoop, or null
     */
    public SelectorLoop getSelectorLoop() {
        return selectorLoop;
    }

    /**
     * Returns true if DNSSEC validation is enabled.
     *
     * @return true if DNSSEC is enabled
     */
    public boolean isDnssecEnabled() {
        return dnssecEnabled;
    }

    /**
     * Enables or disables RFC 9462 Discovery of Designated Resolvers (DDR).
     *
     * <p>When enabled, {@link #open()} opportunistically asks each
     * configured server whose encrypted transport support isn't already
     * known (i.e. it was opened on plain UDP by default, not because
     * {@link DnsServerCapabilityCache} already knew better) whether it
     * also offers an encrypted equivalent, via a single extra plaintext
     * SVCB query to {@code _dns.resolver.arpa} sent to that same
     * server. On success, the discovered capability is recorded for
     * future opens -- this resolver's and others', since the cache is
     * process-wide -- and this server's active transport is upgraded
     * immediately. A DDR failure, timeout, or malformed response is
     * silently ignored: DDR never blocks or fails ordinary resolution,
     * it just leaves the server on the plaintext transport it already
     * has.
     *
     * <p>Must be called before {@link #open()}. Disabled by default,
     * like {@link #dnssecEnabled}, since it adds an extra query per
     * not-yet-known server; has no effect when a transport was
     * explicitly configured via {@link #transport}.
     *
     * @param enabled true to enable DDR discovery
     * @return this client
     */
    public DnsResolver ddrEnabled(boolean enabled) {
        this.ddrEnabled = enabled;
        return this;
    }

    /**
     * Returns true if RFC 9462 DDR discovery is enabled.
     *
     * @return true if DDR is enabled
     */
    public boolean isDdrEnabled() {
        return ddrEnabled;
    }

    /**
     * Sets a custom trust anchor store. If not set and DNSSEC is
     * enabled, a default store with the IANA root anchors is used.
     *
     * @param trustAnchor the trust anchor store
     * @return this client
     */
    public DnsResolver trustAnchor(DnssecTrustAnchor trustAnchor) {
        this.trustAnchor = trustAnchor;
        return this;
    }

    /**
     * Sets the SelectorLoop for resolver I/O. When set, all DNS client
     * connections and timers use this loop, so callbacks are invoked on
     * the same thread. Use this when the resolver is used from a Gumdrop
     * service (e.g. HTTP or SMTP handler) to avoid cross-thread coordination.
     *
     * <p>Must be called before {@link #open()}.
     *
     * @param loop the SelectorLoop, or null to use a Gumdrop worker loop
     * @return this client
     */
    public DnsResolver selectorLoop(SelectorLoop loop) {
        this.selectorLoop = loop;
        return this;
    }

    /**
     * Adds the system's default DNS resolvers.
     *
     * <p>Discovers the platform's configured nameservers by parsing
     * {@code /etc/resolv.conf} (see {@link ResolvConf}). Falls back to
     * well-known public resolvers (Quad9, AdGuard's unfiltered service,
     * Cloudflare, then Google - see {@link DnsServerCapabilityCache}) if
     * none are found or none are valid. Those offering DoQ come first, as
     * the default preference is DoQ, then DoT, then plain.
     */
    public void useSystemResolvers() {
        for (String ns : ResolvConf.getNameservers()) {
            try {
                addServer(ns);
            } catch (UnknownHostException e) {
                if (LOGGER.isLoggable(Level.FINE)) {
                    LOGGER.fine(MessageFormat.format(
                            L10N.getString("fine.skip_invalid_system_nameserver"), ns));
                }
            }
        }
        if (servers.isEmpty()) {
            addWellKnownPublicFallbacks();
        }
    }

    /**
     * Quad9 -&gt; AdGuard (unfiltered) -&gt; Cloudflare -&gt; Google, each
     * provider's IPv6 address followed
     * by its IPv4 address so one dead address family cannot stack timeouts
     * ahead of the other. The two that offer DoQ come first.
     *
     * <p>See {@link #buildPlan} for how IPv6 is preferred while the host
     * can reach it and skipped while it cannot.
     */
    void addWellKnownPublicFallbacks() {
        // The name each provider's certificate carries. It is asked for in
        // the TLS handshake, which some refuse without it
        String[][] pairs = {
                {"dns.quad9.net", "2620:fe::fe", "9.9.9.9"},
                {"unfiltered.adguard-dns.com", "2a10:50c0::1:ff", "94.140.14.140"},
                {"one.one.one.one", "2606:4700:4700::1111", "1.1.1.1"},
                {"dns.google", "2001:4860:4860::8888", "8.8.8.8"},
                {"dns.quad9.net", "2620:fe::9", "149.112.112.112"},
                {"unfiltered.adguard-dns.com", "2a10:50c0::2:ff", "94.140.14.141"},
                {"one.one.one.one", "2606:4700:4700::1001", "1.0.0.1"},
                {"dns.google", "2001:4860:4860::8844", "8.8.4.4"},
        };
        for (int i = 0; i < pairs.length; i++) {
            try {
                int v6Index = servers.size();
                addServer(named(pairs[i][0], pairs[i][1]), DEFAULT_PORT);
                addServer(named(pairs[i][0], pairs[i][2]), DEFAULT_PORT);
                ipv6Partner.put(Integer.valueOf(v6Index), Integer.valueOf(v6Index + 1));
                ipv6Provider.put(Integer.valueOf(v6Index), Integer.valueOf(i % FALLBACK_PROVIDERS));
            } catch (UnknownHostException e) {
                // IP literals should not fail
            }
        }
    }

    /** An address literal carrying its server's name; nothing is looked up. */
    private static InetAddress named(String name, String literal) throws UnknownHostException {
        return InetAddress.getByAddress(name, InetAddress.getByName(literal).getAddress());
    }

    // -- Well-known IPv6 fallbacks: eligibility and planning --

    /** Returns the current time; a test seam. */
    long currentTimeMillis() {
        return System.currentTimeMillis();
    }

    /**
     * Whether this host has an IPv6 address that could reach the public
     * internet: global unicast, so not loopback, link-local, unique-local
     * or site-local. A test seam.
     */
    boolean hostHasGlobalIpv6() {
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface nic = interfaces.nextElement();
                if (!nic.isUp() || nic.isLoopback()) {
                    continue;
                }
                Enumeration<InetAddress> addresses = nic.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress address = addresses.nextElement();
                    if (address instanceof Inet6Address && isGlobalUnicast((Inet6Address) address)) {
                        return true;
                    }
                }
            }
        } catch (SocketException e) {
            return false;
        }
        return false;
    }

    private static boolean isGlobalUnicast(Inet6Address address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return false;
        }
        // fc00::/7 is unique-local: not routable on the public internet
        return (address.getAddress()[0] & 0xfe) != 0xfc;
    }

    /**
     * Whether the host is believed able to reach public IPv6. Rechecks
     * the interfaces at most once a minute, and only when no recent
     * no-route signal already answers the question.
     */
    private boolean ipv6Reachable(long now) {
        if (DnsFallbackHealth.isNoRoute(now)) {
            return false;
        }
        if (DnsFallbackHealth.globalCheckDue(now) && !hostHasGlobalIpv6()) {
            DnsFallbackHealth.markNoRoute(now);
            return false;
        }
        return true;
    }

    private static boolean isNoRouteFailure(Throwable cause) {
        if (cause instanceof NoRouteToHostException) {
            return true;
        }
        String message = cause == null ? null : cause.getMessage();
        if (message == null) {
            return false;
        }
        String lower = message.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("unreachable") || lower.contains("no route to host");
    }

    private boolean isIpv6Fallback(int index) {
        return ipv6Partner.containsKey(Integer.valueOf(index));
    }

    /**
     * Whether IPv6 fallback {@code index} may be tried now: the host is
     * believed to reach IPv6, this address has not recently timed out,
     * and its transport is (or can now be) open. A transport skipped at
     * {@link #open()} because IPv6 was unreachable is opened here once
     * that has been re-established.
     */
    private boolean ipv6Usable(int index, long now) {
        if (!ipv6Reachable(now)) {
            return false;
        }
        if (DnsFallbackHealth.isBad(servers.get(index).getAddress().getHostAddress(), now)) {
            return false;
        }
        if (transports.get(index) != null) {
            return true;
        }
        return openIpv6Fallback(index, now);
    }

    private boolean openIpv6Fallback(int index, long now) {
        InetSocketAddress server = servers.get(index);
        TransportCallback callback = new TransportCallback(index);
        try {
            transports.set(index, openBestTransport(server, callback));
            return true;
        } catch (IOException e) {
            // an IPv6 fallback that cannot even be opened means no path
            DnsFallbackHealth.markNoRoute(now);
            return false;
        }
    }

    /**
     * Returns the order in which servers are tried for a query, as
     * indexes into {@link #servers}.
     *
     * <p>For configured nameservers this is simply their order. For the
     * well-known fallbacks IPv6 addresses are dropped while the host has
     * no IPv6 route or that address recently timed out. While IPv4 has
     * not recently beaten IPv6, each provider's IPv6 address is followed
     * by its IPv4 address (the pair is raced, see {@link #sendToServer});
     * otherwise every IPv4 address comes first and the usable IPv6 ones
     * follow. After IPv4 has won, the pairs start one provider later so
     * the next probe of IPv6 tries a different provider.
     */
    private int[] buildPlan(long now) {
        int[] plan = preferredOrder(now);
        if (quietUntil.isEmpty()) {
            return plan;
        }
        // servers that stayed silent go last, otherwise in the same order
        int[] out = new int[plan.length];
        int n = 0;
        for (int pass = 0; pass < 2; pass++) {
            for (int index : plan) {
                Long until = quietUntil.get(Integer.valueOf(index));
                boolean quiet = until != null && until.longValue() > now;
                if (quiet == (pass == 1)) {
                    out[n++] = index;
                }
            }
        }
        return out;
    }

    private int[] preferredOrder(long now) {
        int count = servers.size();
        List<Integer> order = new ArrayList<>();
        if (ipv6Partner.isEmpty()) {
            int[] plan = new int[count];
            for (int i = 0; i < count; i++) {
                plan[i] = i;
            }
            return plan;
        }
        List<Integer> pairStarts = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            if (isIpv6Fallback(i)) {
                pairStarts.add(Integer.valueOf(i));
            } else if (!ipv6Partner.containsValue(Integer.valueOf(i))) {
                order.add(Integer.valueOf(i));
            }
        }
        boolean headStart = !DnsFallbackHealth.isIpv4Preferred(now);
        // Only the IPv6 probe rotates providers; while IPv4 is preferred
        // the provider order is the configured one.
        int rotation = headStart ? DnsFallbackHealth.rotation() : 0;
        List<Integer> rotated = new ArrayList<>();
        for (int group = 0; group < pairStarts.size(); group += FALLBACK_PROVIDERS) {
            int end = Math.min(group + FALLBACK_PROVIDERS, pairStarts.size());
            int size = end - group;
            for (int k = 0; k < size; k++) {
                rotated.add(pairStarts.get(group + (k + rotation) % size));
            }
        }
        List<Integer> late = new ArrayList<>();
        List<Integer> ipv4Only = new ArrayList<>();
        for (Integer v6 : rotated) {
            boolean usable = ipv6Usable(v6.intValue(), now);
            if (usable && headStart) {
                order.add(v6);
                order.add(ipv6Partner.get(v6));
            } else if (usable) {
                order.add(ipv6Partner.get(v6));
                late.add(v6);
            } else {
                ipv4Only.add(ipv6Partner.get(v6));
            }
        }
        order.addAll(ipv4Only);
        order.addAll(late);
        int[] plan = new int[order.size()];
        for (int i = 0; i < plan.length; i++) {
            plan[i] = order.get(i).intValue();
        }
        return plan;
    }

    /**
     * Records which server answered a query planned by {@link #buildPlan}.
     */
    private void recordFallbackOutcome(PendingQuery pending, int answeredBy, long now) {
        if (ipv6Partner.isEmpty() || answeredBy < 0 || answeredBy >= servers.size()) {
            return;
        }
        if (isIpv6Fallback(answeredBy)) {
            DnsFallbackHealth.ipv6Answered(servers.get(answeredBy).getAddress().getHostAddress());
            return;
        }
        // An IPv4 fallback answered. It only counts against IPv6 if that
        // provider's IPv6 address was tried first.
        for (Map.Entry<Integer, Integer> entry : ipv6Partner.entrySet()) {
            if (entry.getValue().intValue() != answeredBy) {
                continue;
            }
            int v6 = entry.getKey().intValue();
            boolean tried = pending.raced || pending.serverIndex == v6 || pending.triedIpv6(v6);
            if (tried) {
                DnsFallbackHealth.preferIpv4(now, DnsFallbackHealth.IPV4_WIN_MS);
                DnsFallbackHealth.advanceRotation();
                if (DnsFallbackHealth.badProviderCount(now) >= 2) {
                    DnsFallbackHealth.preferIpv4(now, DnsFallbackHealth.BLACKHOLE_MS);
                }
            }
            return;
        }
    }

    // -- Lifecycle --

    /**
     * Has the first query that needs a nameserver open this resolver, so
     * that nothing is connected until then. For the resolvers
     * {@link #forLoop} hands out.
     */
    void openOnFirstQuery() {
        this.openOnFirstQuery = true;
    }

    /**
     * Opens the resolver by creating transport connections to all
     * configured servers.
     *
     * @throws IOException if a connection cannot be opened
     */
    public void open() throws IOException {
        if (opened) {
            return;
        }
        if (servers.isEmpty()) {
            if (localQueryHandler != null) {
                opened = true;
                return;
            }
            throw new IOException(L10N.getString("err.no_dns_servers"));
        }
        if (dnssecEnabled) {
            if (trustAnchor == null) {
                trustAnchor = new DnssecTrustAnchor();
            }
            chainValidator = new DnssecChainValidator(this, trustAnchor);
        }
        for (int i = 0; i < servers.size(); i++) {
            InetSocketAddress server = servers.get(i);
            TransportCallback callback = new TransportCallback(i);
            if (isIpv6Fallback(i)) {
                // A well-known IPv6 fallback never fails the resolver: its
                // IPv4 partner covers it. Skipped here when the host cannot
                // reach IPv6; opened lazily once that changes.
                long now = currentTimeMillis();
                DnsClientTransport transport = null;
                if (ipv6Reachable(now)) {
                    try {
                        transport = openBestTransport(server, callback);
                    } catch (IOException e) {
                        DnsFallbackHealth.markNoRoute(now);
                    }
                }
                transports.add(transport);
                if (transport != null && ddrEnabled && callback.transportType == DnsTransportType.PLAIN) {
                    startDdrDiscovery(i, server);
                }
                continue;
            }
            transports.add(openBestTransport(server, callback));
            // callback.transportType is only ever PLAIN here when nothing
            // better was already known (an explicit setTransport override
            // never sets it at all, so this also naturally excludes that
            // case) -- exactly the condition worth spending one DDR query on.
            if (ddrEnabled && callback.transportType == DnsTransportType.PLAIN) {
                startDdrDiscovery(i, server);
            }
        }
        opened = true;
    }

    /**
     * Closes the resolver and all transport connections.
     */
    public void close() {
        if (!opened) {
            return;
        }
        for (PendingQuery pending : pendingQueries.values()) {
            if (pending.timeoutHandle != null) {
                pending.timeoutHandle.cancel();
            }
            cancelServerHeadStart(pending);
            pending.callback.onError(L10N.getString("err.resolver.closed"));
        }
        pendingQueries.clear();
        for (List<Contender> others : contenders.values()) {
            for (Contender other : others) {
                other.transport.close();
            }
        }
        contenders.clear();
        racing.clear();
        for (DnsClientTransport transport : transports) {
            if (transport != null) {
                transport.close();
            }
        }
        transports.clear();
        opened = false;
    }

    // -- Query Methods --

    /**
     * Queries for TXT records.
     *
     * @param name the domain name to query
     * @param callback the callback to receive results
     */
    public void queryTXT(String name, DnsQueryCallback callback) {
        query(name, DnsType.TXT, callback);
    }

    /**
     * Queries for A records (IPv4 addresses).
     *
     * @param name the domain name to query
     * @param callback the callback to receive results
     */
    public void queryA(String name, DnsQueryCallback callback) {
        query(name, DnsType.A, callback);
    }

    /**
     * Queries for AAAA records (IPv6 addresses).
     *
     * @param name the domain name to query
     * @param callback the callback to receive results
     */
    public void queryAAAA(String name, DnsQueryCallback callback) {
        query(name, DnsType.AAAA, callback);
    }

    /**
     * Queries for MX records (mail exchangers).
     *
     * @param name the domain name to query
     * @param callback the callback to receive results
     */
    public void queryMX(String name, DnsQueryCallback callback) {
        query(name, DnsType.MX, callback);
    }

    /**
     * Queries for PTR records (reverse DNS).
     *
     * @param name the domain name to query (e.g., "1.0.0.127.in-addr.arpa")
     * @param callback the callback to receive results
     */
    public void queryPTR(String name, DnsQueryCallback callback) {
        query(name, DnsType.PTR, callback);
    }

    /**
     * Performs a DNS query with the specified type.
     * RFC 1035 section 7.2: if the first server times out, the query is
     * automatically retried on the next configured server, up to one
     * attempt per server.
     *
     * @param name the domain name to query
     * @param type the record type to query
     * @param callback the callback to receive results
     */
    public void query(String name, DnsType type, DnsQueryCallback callback) {
        query(name, type, callback, 0);
    }

    /**
     * Performs an SRV record query.
     * RFC 2782: SRV records provide service location (host + port)
     * with priority and weight for load balancing.
     *
     * @param name the service name (e.g. _sip._tcp.example.com)
     * @param callback the callback to receive results
     */
    public void querySRV(String name, DnsQueryCallback callback) {
        query(name, DnsType.SRV, callback);
    }

    /**
     * Queries for HTTPS records.
     * RFC 9460: HTTPS records advertise, among other things, which ALPN
     * protocols (e.g. "h3", "h2") a host supports, allowing a client to
     * pick a transport before ever opening a connection.
     *
     * @param name the domain name to query
     * @param callback the callback to receive results
     */
    public void queryHTTPS(String name, DnsQueryCallback callback) {
        query(name, DnsType.HTTPS, callback);
    }

    /**
     * Queries for TLSA records (DANE).
     * RFC 6698: TLSA records bind a certificate or public key to a
     * domain name for a specific port and protocol, e.g.
     * {@code _25._tcp.mail.example.com}.
     *
     * <p>Use a {@link DnssecAwareQueryCallback} rather than a plain
     * {@link DnsQueryCallback} to find out whether the answer was
     * DNSSEC-validated -- RFC 7672 section 3.1.3 requires a TLSA
     * lookup to be ignored unless it came back
     * {@link org.bluezoo.gumdrop.dns.DnssecStatus#SECURE}.
     *
     * @param name the TLSA owner name (e.g. "_25._tcp.mail.example.com")
     * @param callback the callback to receive results
     */
    public void queryTLSA(String name, DnsQueryCallback callback) {
        query(name, DnsType.TLSA, callback);
    }

    // -- High-Level Resolution --

    /**
     * Resolves a hostname to IP addresses by issuing parallel A and AAAA
     * queries.
     * RFC 1035 section 7.1: transform user request into queries.
     * RFC 8305 (Happy Eyeballs v2): IPv6 addresses are returned before
     * IPv4 for dual-stack readiness.
     *
     * <p>Resolution order:
     * <ol>
     * <li>Check the local hosts file ({@link HostsFile})</li>
     * <li>Check the shared {@link DnsCache} (RFC 1035 section 7.4)</li>
     * <li>Issue A and AAAA queries in parallel</li>
     * </ol>
     *
     * <p>If one query type fails but the other succeeds, the successful
     * results are delivered. The error callback is invoked only if both
     * queries fail.
     *
     * @param hostname the hostname to resolve
     * @param callback the callback to receive results
     */
    public void resolve(String hostname, final ResolveCallback callback) {
        if (Boolean.getBoolean("gumdrop.dns.debug")) {
            events().info("info.dns_resolve").attr("hostname", hostname).emit();
        }
        if (hostname == null || hostname.isEmpty()) {
            callback.onError("Empty hostname");
            return;
        }
        hostname = hostname.trim();

        // 1. Literal IP addresses: parse without any network or file I/O (non-blocking)
        InetAddress literalV4 = HostsFile.parseLiteralIPv4(hostname);
        if (literalV4 != null) {
            if (Boolean.getBoolean("gumdrop.dns.debug")) {
                events().info("info.dns_literal_v4").attr("literal_v4", String.valueOf(literalV4)).emit();
            }
            deliverResolved(Collections.singletonList(literalV4), callback);
            return;
        }
        InetAddress literalV6 = HostsFile.parseLiteralIPv6(hostname);
        if (literalV6 != null) {
            if (Boolean.getBoolean("gumdrop.dns.debug")) {
                events().info("info.dns_literal_v6").attr("literal_v6", String.valueOf(literalV6)).emit();
            }
            deliverResolved(Collections.singletonList(literalV6), callback);
            return;
        }

        // 2. Hosts file lookup (local file read, typically cached)
        List<InetAddress> hostsResult = HostsFile.lookup(hostname);
        if (hostsResult != null && !hostsResult.isEmpty()) {
            if (Boolean.getBoolean("gumdrop.dns.debug")) {
                events().info("info.dns_hosts_file").attr("hosts_result", String.valueOf(hostsResult)).emit();
            }
            deliverResolved(hostsResult, callback);
            return;
        }

        // 3. Built-in fallback for "localhost" when hosts file has no entry
        if ("localhost".equalsIgnoreCase(hostname) || "localhost.".equalsIgnoreCase(hostname)) {
            List<InetAddress> localhost = new ArrayList<>(2);
            try {
                localhost.add(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}));
                byte[] v6loopback = new byte[16];
                v6loopback[15] = 1;
                localhost.add(InetAddress.getByAddress(v6loopback));
            } catch (UnknownHostException e) {
                try {
                    localhost.add(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}));
                } catch (UnknownHostException e2) {
                    // Fall through to DNS query
                }
            }
            if (!localhost.isEmpty()) {
                if (Boolean.getBoolean("gumdrop.dns.debug")) {
                    events().info("info.dns_builtin_localhost").attr("localhost", String.valueOf(localhost)).emit();
                }
                deliverResolved(localhost, callback);
                return;
            }
        }

        // 4. DNS query (async): a single batched AAAA+A request (RFC
        // 10029 where the server supports it; two round trips joined
        // client-side otherwise -- queryBatch hides the difference).
        if (Boolean.getBoolean("gumdrop.dns.debug")) {
            events().info("info.dns_query_fallthrough").attr("hostname", hostname).emit();
        }
        final String finalHostname = hostname;
        final List<InetAddress> v6Addresses = Collections.synchronizedList(new ArrayList<InetAddress>());
        final List<InetAddress> v4Addresses = Collections.synchronizedList(new ArrayList<InetAddress>());
        final String[] lastError = new String[1];
        queryBatch(hostname, Arrays.asList(DnsType.AAAA, DnsType.A),
                new BatchQueryCallback() {
                    @Override
                    public void onResult(DnsType type, List<DnsResourceRecord> records) {
                        List<InetAddress> target = (type == DnsType.AAAA) ? v6Addresses : v4Addresses;
                        for (DnsResourceRecord rr : records) {
                            try {
                                target.add(rr.getAddress());
                            } catch (IllegalStateException e) {
                                // an A/AAAA record whose RDATA is not an
                                // address (a malformed or hostile answer)
                                // contributes nothing
                                continue;
                            }
                        }
                    }

                    @Override
                    public void onTypeError(DnsType type, String error) {
                        lastError[0] = error;
                    }

                    @Override
                    public void onComplete() {
                        List<InetAddress> combined = new ArrayList<>();
                        combined.addAll(v6Addresses);
                        combined.addAll(v4Addresses);
                        if (combined.isEmpty()) {
                            callback.onError(lastError[0] != null ? lastError[0]
                                    : "No A or AAAA records found for " + finalHostname);
                        } else {
                            callback.onResolved(combined);
                        }
                    }
                });
    }

    private void deliverResolved(final List<InetAddress> result,
                                 final ResolveCallback callback) {
        if (Boolean.getBoolean("gumdrop.dns.debug")) {
            events().info("info.dns_deliver_resolved")
                    .attr("result", String.valueOf(result))
                    .attr("has_loop", selectorLoop != null).emit();
        }
        if (selectorLoop != null) {
            selectorLoop.invokeLater(new Runnable() {
                @Override
                public void run() {
                    if (Boolean.getBoolean("gumdrop.dns.debug")) {
                        events().info("info.dns_invoking_callback").emit();
                    }
                    callback.onResolved(result);
                }
            });
        } else {
            callback.onResolved(result);
        }
    }

    /**
     * A query made while validating: it asks for the DNSSEC records, and the
     * reply is handed back as it came, neither validated nor followed.
     */
    void fetch(String name, DnsType type, DnsQueryCallback callback) {
        query(name, type, Collections.<DnsType>emptyList(), callback, 0, true);
    }

    private void query(String name, DnsType type,
                       final DnsQueryCallback callback, int cnameDepth) {
        query(name, type, Collections.<DnsType>emptyList(), callback, cnameDepth);
    }

    // additionalTypes: RFC 10029 extra RRTYPEs to request via MQTYPE-Query
    // alongside the primary (name, type) question, when non-empty and the
    // target server isn't known not to support it. Used by queryBatch and
    // (to keep the option attached across a client-side CNAME chase) by
    // deliverResponse's CNAME re-query.
    private void query(String name, DnsType type, List<DnsType> additionalTypes,
                       final DnsQueryCallback callback, int cnameDepth) {
        query(name, type, additionalTypes, callback, cnameDepth, false);
    }

    private void query(final String name, final DnsType type, final List<DnsType> additionalTypes,
                       final DnsQueryCallback callback, final int cnameDepth, final boolean internal) {
        // The transports and their connections belong to the loop: a query
        // made on any other thread is handed to it
        final SelectorLoop loop = selectorLoop;
        Thread owner = loop == null ? null : loop.getThread();
        if (owner != null && owner != Thread.currentThread()) {
            // held from here, so that the runtime cannot stop in between
            final DnsQueryCallback held = holdRuntime(callback);
            Runnable task = new Runnable() {
                @Override
                public void run() {
                    query(name, type, additionalTypes, held, cnameDepth, internal);
                }
            };
            if (!loop.tryInvokeLater(task)) {
                held.onError(L10N.getString("err.resolver.closed"));
            }
            return;
        }
        if (!opened) {
            if (!openOnFirstQuery) {
                callback.onError(L10N.getString("err.resolver_not_opened"));
                return;
            }
            try {
                open();
            } catch (IOException e) {
                events().warn("warn.resolver_open_failed").thrown(e).emit();
                callback.onError(String.valueOf(e.getMessage()));
                return;
            }
        }
        if (transports.isEmpty() && localQueryHandler == null) {
            callback.onError(L10N.getString("err.no_dns_servers"));
            return;
        }
        final DnsQuestion question = new DnsQuestion(name, type, DnsClass.IN);
        DnsCache cache = sharedCache;
        if (cache != null) {
            if (!internal && cache.isNegativelyCached(name)) {
                deliverCachedNxdomain(name, type, callback);
                return;
            }
            List<DnsResourceRecord> cached = cache.lookup(question);
            if (cached != null) {
                deliverCachedResponse(name, type, cached, callback);
                return;
            }
        }
        if (localQueryHandler != null) {
            int localId = DnsQueryIdGenerator.allocate(pendingQueries.keySet());
            DnsMessage localQuery = DnsMessage.createQuery(localId, name, type);
            localQueryHandler.handleQuery(localQuery, selectorLoop, callback);
            return;
        }
        int queryId = DnsQueryIdGenerator.allocate(pendingQueries.keySet());
        List<DnsQuestion> questions = new ArrayList<>();
        questions.add(question);
        // RFC 6891 section 6.1.1: include OPT pseudo-record to signal
        // EDNS0 support and advertise UDP payload size.
        // RFC 7873: include DNS cookie in the OPT record.
        // RFC 4035 section 3.2.1: set DO bit when DNSSEC is enabled.
        List<DnsResourceRecord> additionals = new ArrayList<>();
        int[] plan = buildPlan(currentTimeMillis());
        InetSocketAddress targetServer = plan.length == 0 ? null : servers.get(plan[0]);
        String serverAddr = targetServer == null ? "" :
                targetServer.getAddress().getHostAddress();
        byte[] cookieOption = dnsCookie.buildCookieOption(serverAddr);
        // RFC 10029: attach MQTYPE-Query alongside the cookie option in
        // the same OPT record's RDATA (RFC 6891 section 6.1.2: multiple
        // EDNS0 options are simply concatenated), unless this server was
        // already observed not to honor it.
        boolean attachMQType = !additionalTypes.isEmpty() && targetServer != null
                && !DnsMultiQTypeCache.isKnownUnsupported(targetServer);
        byte[] optionData;
        if (attachMQType) {
            byte[] mqtypeOption = DnsMultiQType.buildMQTypeQueryOption(additionalTypes);
            optionData = new byte[cookieOption.length + mqtypeOption.length];
            System.arraycopy(cookieOption, 0, optionData, 0, cookieOption.length);
            System.arraycopy(mqtypeOption, 0, optionData, cookieOption.length, mqtypeOption.length);
        } else {
            optionData = cookieOption;
        }
        int ednsFlags = dnssecEnabled || internal
                ? DnsResourceRecord.EDNS_FLAG_DO : 0;
        additionals.add(DnsResourceRecord.opt(
                DnsMessage.DEFAULT_EDNS_UDP_SIZE, ednsFlags,
                optionData));
        // RFC 1035 section 4.1.1: set RD to request recursive resolution
        int flags = DnsMessage.FLAG_RD;
        DnsMessage queryMsg = new DnsMessage(
                queryId,
                flags,
                questions,
                Collections.<DnsResourceRecord>emptyList(),
                Collections.<DnsResourceRecord>emptyList(),
                additionals
        );
        ByteBuffer serialized = queryMsg.serialize();
        long expiry = System.currentTimeMillis() + timeoutMs;
        final PendingQuery pending =
                new PendingQuery(queryId, name, type, additionalTypes, holdRuntime(callback), expiry,
                        plan.length == 0 ? 0 : plan[0], serialized, cnameDepth);
        pending.internal = internal;
        pending.plan = plan;
        pendingQueries.put(queryId, pending);
        sendToServer(pending);
    }

    // -- Internal Methods --

    /**
     * Keeps the runtime from shutting itself down until the query is answered
     * or times out: until {@code callback} has been called, with either, and
     * has returned, by which time anything it started has registered itself.
     * If the runtime is shut down first, the callback gets an error instead.
     */
    private DnsQueryCallback holdRuntime(final DnsQueryCallback callback) {
        final SelectorLoop loop = selectorLoop;
        Gumdrop gumdrop = loop == null ? null : loop.getGumdrop();
        if (gumdrop == null) {
            return callback;
        }
        final HeldCallback held = new HeldCallback(callback);
        final Runnable fail = new Runnable() {
            @Override
            public void run() {
                held.onError(L10N.getString("err.resolver.closed"));
            }
        };
        held.hold = gumdrop.hold(new Runnable() {
            @Override
            public void run() {
                if (!loop.tryInvokeLater(fail)) {
                    fail.run();
                }
            }
        });
        return held;
    }

    /**
     * Passes on the first outcome of a query and no other: a query failed at
     * shutdown may still be answered, or be failed again by {@link #close}.
     */
    private static final class HeldCallback implements DnsQueryCallback {

        private final DnsQueryCallback callback;
        private Gumdrop.Hold hold;
        private boolean done;

        HeldCallback(DnsQueryCallback callback) {
            this.callback = callback;
        }

        @Override
        public void onResponse(DnsMessage response) {
            if (done) {
                return;
            }
            done = true;
            try {
                callback.onResponse(response);
            } finally {
                release();
            }
        }

        @Override
        public void onError(String error) {
            if (done) {
                return;
            }
            done = true;
            try {
                callback.onError(error);
            } finally {
                release();
            }
        }

        private void release() {
            if (hold != null) {
                hold.release();
            }
        }

    }

    private void deliverCachedResponse(final String name, final DnsType type,
                                       final List<DnsResourceRecord> records,
                                       final DnsQueryCallback callback) {
        int syntheticId = DnsQueryIdGenerator.allocateSynthetic();
        List<DnsQuestion> questions = new ArrayList<>();
        questions.add(new DnsQuestion(name, type, DnsClass.IN));
        int flags = DnsMessage.FLAG_QR | DnsMessage.FLAG_RD | DnsMessage.FLAG_RA;
        final DnsMessage response = new DnsMessage(
                syntheticId, flags, questions, records,
                Collections.<DnsResourceRecord>emptyList(),
                Collections.<DnsResourceRecord>emptyList()
        );
        if (selectorLoop != null) {
            selectorLoop.invokeLater(new Runnable() {
                @Override
                public void run() {
                    callback.onResponse(response);
                }
            });
        } else {
            callback.onResponse(response);
        }
    }

    private void deliverCachedNxdomain(final String name, final DnsType type,
                                       final DnsQueryCallback callback) {
        int syntheticId = DnsQueryIdGenerator.allocateSynthetic();
        List<DnsQuestion> questions = new ArrayList<>();
        questions.add(new DnsQuestion(name, type, DnsClass.IN));
        int flags = DnsMessage.FLAG_QR | DnsMessage.FLAG_RD | DnsMessage.FLAG_RA
                | DnsMessage.RCODE_NXDOMAIN;
        final DnsMessage response = new DnsMessage(
                syntheticId, flags, questions,
                Collections.<DnsResourceRecord>emptyList(),
                Collections.<DnsResourceRecord>emptyList(),
                Collections.<DnsResourceRecord>emptyList()
        );
        if (selectorLoop != null) {
            selectorLoop.invokeLater(new Runnable() {
                @Override
                public void run() {
                    callback.onResponse(response);
                }
            });
        } else {
            callback.onResponse(response);
        }
    }

    private void cacheResponse(DnsMessage response) {
        DnsCache cache = sharedCache;
        if (cache == null) {
            return;
        }
        List<DnsQuestion> questions = response.getQuestions();
        if (questions.isEmpty()) {
            return;
        }
        DnsQuestion question = questions.get(0);
        if (response.getRcode() == DnsMessage.RCODE_NXDOMAIN) {
            List<DnsResourceRecord> authorities = DnsBailiwick.filterAuthoritiesInBailiwick(
                    question.getName(), response.getAuthorities());
            cache.cacheNegative(question.getName(), authorities);
        } else if (response.getRcode() == DnsMessage.RCODE_NOERROR) {
            List<DnsResourceRecord> answers = DnsBailiwick.filterAnswerChain(
                    question.getName(), response.getAnswers());
            if (!answers.isEmpty()) {
                cache.cache(question, answers);
            }
        }
    }

    private boolean shouldChaseCname(PendingQuery pending, DnsMessage response) {
        if (pending.type == DnsType.CNAME) {
            return false;
        }
        List<DnsResourceRecord> answers = response.getAnswers();
        if (answers.isEmpty()) {
            return false;
        }
        boolean hasCname = false;
        boolean hasRequestedType = false;
        for (DnsResourceRecord rr : answers) {
            if (rr.getType() == DnsType.CNAME) {
                hasCname = true;
            } else if (rr.getType() == pending.type) {
                hasRequestedType = true;
            }
        }
        return hasCname && !hasRequestedType;
    }

    private String extractCname(PendingQuery pending, DnsMessage response) {
        for (DnsResourceRecord rr : response.getAnswers()) {
            if (rr.getType() == DnsType.CNAME
                    && DnsBailiwick.namesEqual(rr.getName(), pending.name)) {
                return rr.getTargetName();
            }
        }
        return null;
    }

    /**
     * Replaces a transport that answered and has since closed, typically an
     * idle connection. One that never answered is left to
     * {@link #fallBackToNextTransport}.
     */
    private void reopenIfClosed(int index) {
        DnsClientTransport old = transports.get(index);
        if (transportPrototype != null || !old.isClosed() || isUnproven(index)) {
            return;
        }
        InetSocketAddress server = servers.get(index);
        try {
            transports.set(index, openBestTransport(server, new TransportCallback(index)));
            old.close();
        } catch (IOException e) {
            // the query times out and goes to the next server
            if (LOGGER.isLoggable(Level.FINE)) {
                LOGGER.log(Level.FINE, MessageFormat.format(
                        L10N.getString("debug.transport_open_failed"),
                        callbacks.get(Integer.valueOf(index)).transportType, server), e);
            }
        }
    }

    private void sendToServer(final PendingQuery pending) {
        reopenIfClosed(pending.serverIndex);
        DnsClientTransport transport = transports.get(pending.serverIndex);
        long wait = isUnproven(pending.serverIndex)
                ? Math.min(timeoutMs, encryptedProbeMs) : timeoutMs;
        pending.timeoutHandle = transport.scheduleTimer(wait,
                new Runnable() {
                    @Override
                    public void run() {
                        handleTimeout(pending.queryId);
                    }
                });
        sendOn(pending.serverIndex, pending.queryData);
        awaitTransport(pending.serverIndex);
        if (LOGGER.isLoggable(Level.FINE)) {
            String msg = MessageFormat.format(
                    L10N.getString("debug.sent_query"),
                    pending.name, pending.type, pending.queryId);
            LOGGER.fine(msg);
        }
        Integer partner = ipv6Partner.get(Integer.valueOf(pending.serverIndex));
        boolean pair = partner != null && pending.cursor + 1 < pending.plan.length
                && pending.plan[pending.cursor + 1] == partner.intValue();
        awaitServer(pending, pending.cursor + (pair ? 2 : 1));
        if (pair && ipv6HeadStartMs > 0) {
            final int queryId = pending.queryId;
            pending.headStartHandle = transport.scheduleTimer(ipv6HeadStartMs, new Runnable() {
                @Override
                public void run() {
                    raceIpv4Partner(queryId);
                }
            });
        }
    }

    /** Gives the servers asked so far their head start over the next. */
    private void awaitServer(final PendingQuery pending, final int position) {
        cancelServerHeadStart(pending);
        long wait = effectiveServerHeadStartMs();
        if (wait <= 0 || position >= pending.plan.length) {
            return;
        }
        pending.serverHeadStart = transports.get(pending.serverIndex).scheduleTimer(wait, new Runnable() {
            @Override
            public void run() {
                askNextServer(pending.queryId, position);
            }
        });
    }

    private void askNextServer(int queryId, int position) {
        PendingQuery pending = pendingQueries.get(queryId);
        if (pending == null) {
            return;
        }
        int index = pending.plan[position];
        if (transports.get(index) != null) {
            reopenIfClosed(index);
            pending.askedEarly.add(Integer.valueOf(index));
            sendOn(index, pending.queryData);
            awaitTransport(index);
        }
        awaitServer(pending, position + 1);
    }

    private static void cancelServerHeadStart(PendingQuery pending) {
        if (pending.serverHeadStart != null) {
            pending.serverHeadStart.cancel();
            pending.serverHeadStart = null;
        }
    }

    /** Whether a query is waiting on an answer from that server. */
    private static boolean isAsking(PendingQuery pending, int index) {
        return pending.serverIndex == index
                || pending.askedEarly.contains(Integer.valueOf(index))
                || (pending.raced && pending.cursor + 1 < pending.plan.length
                        && pending.plan[pending.cursor + 1] == index);
    }

    /** A later server answered: those asked before it stayed silent. */
    private void noteSilentServers(PendingQuery pending, int answeredBy) {
        quietUntil.remove(Integer.valueOf(answeredBy));
        if (!pending.askedEarly.contains(Integer.valueOf(answeredBy))) {
            return;
        }
        Long until = Long.valueOf(currentTimeMillis() + QUIET_SERVER_MS);
        quietUntil.put(Integer.valueOf(pending.serverIndex), until);
        if (pending.raced && pending.cursor + 1 < pending.plan.length) {
            quietUntil.put(Integer.valueOf(pending.plan[pending.cursor + 1]), until);
        }
    }

    /**
     * RFC 8305 section 5: the IPv6 attempt has had its head start without
     * an answer, so the same query also goes to the provider's IPv4
     * address. Whichever answers first wins.
     */
    private void raceIpv4Partner(int queryId) {
        PendingQuery pending = pendingQueries.get(queryId);
        if (pending == null || pending.raced || pending.cursor + 1 >= pending.plan.length) {
            return;
        }
        int partnerIndex = pending.plan[pending.cursor + 1];
        DnsClientTransport transport = transports.get(partnerIndex);
        if (transport == null) {
            return;
        }
        pending.raced = true;
        sendOn(partnerIndex, pending.queryData);
        awaitTransport(partnerIndex);
    }

    /**
     * Opens a transport to {@code server}. If an explicit transport was
     * configured via {@link #transport}, that override is used as
     * before, with no capability-based selection. Otherwise, transports
     * are tried in the order {@link #protocols} gives, skipping any
     * {@link DnsServerCapabilityCache} already knows this server doesn't
     * support, and falling through to the next preference if one fails
     * to open synchronously. Plain UDP is always the last preference and
     * essentially never fails synchronously, so this always returns a
     * transport or propagates its open() failure.
     *
     * <p>A transport that opens successfully here but later fails
     * asynchronously (e.g. a QUIC/TLS handshake failure reported after
     * this method returns) is handled reactively by {@link
     * TransportCallback#onError}, which records the failure in the
     * capability cache for future opens rather than replacing the
     * transport mid-session -- see that method's comment for why.
     */
    private DnsClientTransport openBestTransport(InetSocketAddress server,
                                                  TransportCallback callback) throws IOException {
        if (transportPrototype != null) {
            transportPrototype.open(server.getAddress(), server.getPort(),
                    selectorLoop, callback);
            return transportPrototype;
        }
        DnsClientTransport transport;
        try {
            transport = openTransport(server, callback, 0, true);
        } catch (IOException e) {
            if (usesPlaintext()) {
                throw e;
            }
            // nothing else may be used, so what failed before is tried again
            transport = openTransport(server, callback, 0, false);
        }
        callbacks.put(Integer.valueOf(callback.serverIndex), callback);
        return transport;
    }

    /** Opens the first usable transport from preference {@code from} on. */
    private DnsClientTransport openTransport(InetSocketAddress server, TransportCallback callback,
                                             int from, boolean remembered) throws IOException {
        DnsServerCapabilities caps = DnsServerCapabilityCache.get(server);
        IOException lastFailure = null;
        for (int rank = from; rank < preference.length; rank++) {
            DnsTransportType type = preference[rank];
            if (!offers(caps, type)
                    || (remembered && DnsServerCapabilityCache.isKnownUnsupported(server, type))) {
                continue;
            }
            DnsClientTransport transport = newTransportInstance(type, caps);
            if (transport == null) {
                continue; // e.g. DoH with no provider on the classpath
            }
            try {
                transport.open(server.getAddress(), portFor(type, caps, server), selectorLoop, callback);
                callback.transportType = type;
                if (LOGGER.isLoggable(Level.FINE)) {
                    LOGGER.fine(MessageFormat.format(
                            L10N.getString("debug.transport_selected"), type, server));
                }
                return transport;
            } catch (IOException e) {
                lastFailure = e;
                if (LOGGER.isLoggable(Level.FINE)) {
                    LOGGER.log(Level.FINE, MessageFormat.format(
                            L10N.getString("debug.transport_open_failed"), type, server), e);
                }
                if (type != DnsTransportType.PLAIN) {
                    DnsServerCapabilityCache.markUnsupported(server, type);
                }
            }
        }
        // nothing listed could be opened
        throw lastFailure != null ? lastFailure
                : new IOException(L10N.getString("err.no_dns_servers"));
    }

    private boolean usesPlaintext() {
        return rankOf(DnsTransportType.PLAIN) < preference.length;
    }

    /**
     * Whether to ask a server with that protocol: one it is known to offer,
     * or any if it is known to offer nothing that is listed.
     */
    private boolean offers(DnsServerCapabilities caps, DnsTransportType type) {
        if (supports(caps, type)) {
            return true;
        }
        for (DnsTransportType listed : preference) {
            if (supports(caps, listed)) {
                return false;
            }
        }
        return true;
    }

    private static boolean supports(DnsServerCapabilities caps, DnsTransportType type) {
        switch (type) {
            case DOQ: return caps.isDoqSupported();
            case DOT: return caps.isDotSupported();
            case DOH: return caps.isDohSupported();
            case PLAIN: default: return true;
        }
    }

    /**
     * Returns the port to connect on for {@code type}: the server's own
     * configured port for PLAIN, or the capability's known port for an
     * encrypted transport -- which is usually 0 (meaning "let the
     * transport use its own well-known default", e.g. 853 for DoT/DoQ,
     * 443 for DoH), since encrypted DNS almost never runs on the same
     * port as plaintext DNS. Forwarding {@code server.getPort()}
     * (typically 53) to an encrypted transport here would be wrong.
     */
    private static int portFor(DnsTransportType type, DnsServerCapabilities caps, InetSocketAddress server) {
        switch (type) {
            case DOQ: return caps.getDoqPort();
            case DOT: return caps.getDotPort();
            case DOH: return caps.getDohPort();
            case PLAIN: default: return server.getPort();
        }
    }

    // Package-private (not private) and non-final so tests can override
    // it to inject mock transports per type, the same way
    // createTcpRetryTransport() below is overridable for the TC-retry path.
    DnsClientTransport newTransportInstance(DnsTransportType type, DnsServerCapabilities caps) {
        switch (type) {
            case DOQ: {
                DoQClientTransport doq = new DoQClientTransport();
                doq.tls(tls);
                return doq;
            }
            case DOT: {
                TcpDnsClientTransport dot = TcpDnsClientTransport.createDoT();
                dot.tls(tls);
                return dot;
            }
            case DOH:
                return createDohTransport(caps.getDohPath(), tls);
            case PLAIN:
            default:
                return new UdpDnsClientTransport();
        }
    }

    private static volatile DoHTransportFactory dohTransportFactory;
    private static volatile boolean dohTransportFactoryLoaded;

    /**
     * Creates a DoH transport via the {@link DoHTransportFactory} SPI
     * (implemented by the HTTP module, which core cannot depend on
     * directly -- see that interface's Javadoc), or null if no provider
     * is on the classpath.
     */
    private static DnsClientTransport createDohTransport(String path, TlsConfig tls) {
        if (!dohTransportFactoryLoaded) {
            synchronized (DnsResolver.class) {
                if (!dohTransportFactoryLoaded) {
                    for (DoHTransportFactory factory : ServiceLoader.load(DoHTransportFactory.class)) {
                        dohTransportFactory = factory;
                        break;
                    }
                    dohTransportFactoryLoaded = true;
                }
            }
        }
        DoHTransportFactory factory = dohTransportFactory;
        return factory != null ? factory.createTransport(path, tls) : null;
    }

    // RFC 1035 section 7.3: match response to query by Message ID
    private void handleResponse(DnsMessage response, int answeredBy) {
        int queryId = response.getId();
        PendingQuery pending = pendingQueries.get(queryId);
        // RFC 5452 section 9.1: the ID alone does not make it our answer
        if (pending == null || !answers(response, pending)) {
            if (LOGGER.isLoggable(Level.FINE)) {
                String msg = MessageFormat.format(
                        L10N.getString("debug.received_response_unknown"),
                        queryId);
                LOGGER.fine(msg);
            }
            return;
        }
        pendingQueries.remove(queryId);
        if (pending.headStartHandle != null) {
            pending.headStartHandle.cancel();
        }
        cancelServerHeadStart(pending);
        recordFallbackOutcome(pending, answeredBy, currentTimeMillis());
        if (answeredBy >= 0 && answeredBy < servers.size()) {
            noteSilentServers(pending, answeredBy);
            if (pending.askedEarly.contains(Integer.valueOf(answeredBy))) {
                pending.serverIndex = answeredBy;
            }
        }
        if (answeredBy >= 0 && answeredBy < servers.size() && !ipv6Partner.isEmpty()) {
            pending.serverIndex = answeredBy;
        }
        // RFC 7873: extract and cache server cookie from the response
        processResponseCookies(response, pending);
        if (pending.timeoutHandle != null) {
            pending.timeoutHandle.cancel();
        }
        // RFC 1035 section 4.2.1: if TC bit set, retry query over TCP
        if (response.isTruncated()) {
            InetSocketAddress server = servers.get(pending.serverIndex);
            retryOverTcpAsync(pending, server, response);
            return;
        }
        deliverResponse(pending, response);
    }

    /** Whether a message is a reply to the question that was asked. */
    private static boolean answers(DnsMessage response, PendingQuery pending) {
        if (!response.isResponse()) {
            return false;
        }
        List<DnsQuestion> questions = response.getQuestions();
        if (questions.isEmpty()) {
            // a server that could not read the query cannot repeat it
            return response.getRcode() == DnsMessage.RCODE_FORMERR;
        }
        DnsQuestion question = questions.get(0);
        return question.getType() == pending.type
                && question.getDNSClass() == DnsClass.IN
                && DnsBailiwick.namesEqual(question.getName(), pending.name);
    }

    /**
     * RFC 7873: extracts the server cookie from a response's OPT record
     * and caches it for use in subsequent queries.
     */
    private void processResponseCookies(DnsMessage response,
                                         PendingQuery pending) {
        for (Object obj : response.getAdditionals()) {
            DnsResourceRecord rr = (DnsResourceRecord) obj;
            if (rr.getType() == DnsType.OPT) {
                byte[] cookieData = DnsCookie.findEdnsOption(
                        rr.getRData(), DnsCookie.EDNS_OPTION_COOKIE);
                if (cookieData != null) {
                    String serverAddr = servers.get(
                            pending.serverIndex).getAddress()
                            .getHostAddress();
                    dnsCookie.processResponseCookie(
                            serverAddr, cookieData);
                }
                break;
            }
        }
    }

    private void deliverResponse(PendingQuery pending, DnsMessage response) {
        cacheResponse(response);
        if (pending.internal) {
            pending.callback.onResponse(response);
            return;
        }
        if (shouldChaseCname(pending, response)) {
            String cname = extractCname(pending, response);
            if (cname != null && pending.cnameDepth < MAX_CNAME_DEPTH) {
                if (LOGGER.isLoggable(Level.FINE)) {
                    LOGGER.fine(MessageFormat.format(
                            L10N.getString("fine.cname_follow"),
                            pending.name, cname, pending.cnameDepth + 1));
                }
                query(cname, pending.type, pending.additionalTypes, pending.callback,
                        pending.cnameDepth + 1);
                return;
            }
        }
        if (LOGGER.isLoggable(Level.FINE)) {
            String msg = MessageFormat.format(
                    L10N.getString("debug.received_response"),
                    pending.name, response.getAnswers().size());
            LOGGER.fine(msg);
        }
        if (dnssecEnabled && chainValidator != null) {
            final DnsQueryCallback cb = pending.callback;
            final DnsMessage resp = response;
            chainValidator.validate(response,
                    new DnssecValidationCallback() {
                        @Override
                        public void onValidated(DnssecStatus status,
                                                DnsMessage validated) {
                            if (LOGGER.isLoggable(Level.FINE)) {
                                LOGGER.fine(MessageFormat.format(
                                        L10N.getString("fine.dnssec_status"), status));
                            }
                            deliverToCallback(cb, validated, status);
                        }
                    });
        } else {
            deliverToCallback(pending.callback, response,
                    DnssecStatus.INDETERMINATE);
        }
    }

    /**
     * Delivers a response to a query callback, passing the DNSSEC
     * validation status through to callbacks that asked for it
     * (RFC 7672 section 3.1.3 needs this to reject an insecure DANE
     * lookup) without changing behavior for plain callbacks.
     */
    private static void deliverToCallback(DnsQueryCallback callback,
                                          DnsMessage response,
                                          DnssecStatus status) {
        if (callback instanceof DnssecAwareQueryCallback) {
            ((DnssecAwareQueryCallback) callback)
                    .onResponse(response, status);
        } else {
            callback.onResponse(response);
        }
    }

    /** Whether a server's transport is encrypted and has never answered. */
    private boolean isUnproven(int index) {
        TransportCallback callback = callbacks.get(Integer.valueOf(index));
        return callback != null && !callback.answered && callback.transportType != null
                && callback.transportType != DnsTransportType.PLAIN;
    }

    /**
     * Gives up on a silent encrypted transport: opens the next preference for
     * its server and sends what was waiting there again. A blocked port or a
     * server that does not offer what we believed it did looks like this.
     *
     * @return whether the query was sent again
     */
    private boolean fallBackToNextTransport(PendingQuery pending) {
        int index = pending.serverIndex;
        if (pending.raced && pending.cursor + 1 < pending.plan.length) {
            // the IPv4 partner: a dead IPv6 path says nothing about transports
            index = pending.plan[pending.cursor + 1];
        }
        if (isIpv6Fallback(index) || !isUnproven(index)) {
            return false;
        }
        DnsServerCapabilityCache.markUnsupported(servers.get(index),
                callbacks.get(Integer.valueOf(index)).transportType);
        if (!openNextTransport(index)) {
            return false;
        }
        if (index != pending.serverIndex) {
            pending.cursor++;
            pending.serverIndex = index;
            pending.raced = false;
        }
        resendTo(index);
        return true;
    }

    /** Replaces a server's transport with the next preference for it. */
    private boolean openNextTransport(int index) {
        DnsClientTransport old = transports.get(index);
        List<Contender> others = contenders.get(Integer.valueOf(index));
        if (others != null && !others.isEmpty()) {
            Contender next = others.remove(0);
            transports.set(index, next.transport);
            callbacks.put(Integer.valueOf(index), next.callback);
        } else {
            TransportCallback callback = new TransportCallback(index);
            try {
                transports.set(index, openTransport(servers.get(index), callback, 0, true));
            } catch (IOException e) {
                return false;
            }
            callbacks.put(Integer.valueOf(index), callback);
        }
        old.close();
        return true;
    }

    // -- Transports tried alongside one another --

    private void sendOn(int index, ByteBuffer query) {
        query.rewind();
        transports.get(index).send(query);
        List<Contender> others = contenders.get(Integer.valueOf(index));
        if (others != null) {
            for (Contender other : new ArrayList<Contender>(others)) {
                query.rewind();
                other.transport.send(query);
            }
        }
    }

    private int rankOf(DnsTransportType type) {
        for (int i = 0; i < preference.length; i++) {
            if (preference[i] == type) {
                return i;
            }
        }
        return preference.length;
    }

    /** The rank of the next transport that could join the server's, or -1. */
    private int nextRank(int index) {
        TransportCallback primary = callbacks.get(Integer.valueOf(index));
        if (primary == null || primary.transportType == null) {
            return -1;
        }
        int last = rankOf(primary.transportType);
        List<Contender> others = contenders.get(Integer.valueOf(index));
        if (others != null) {
            for (Contender other : others) {
                last = Math.max(last, rankOf(other.callback.transportType));
            }
        }
        InetSocketAddress server = servers.get(index);
        DnsServerCapabilities caps = DnsServerCapabilityCache.get(server);
        for (int rank = last + 1; rank < preference.length; rank++) {
            DnsTransportType type = preference[rank];
            if (offers(caps, type)
                    && !DnsServerCapabilityCache.isKnownUnsupported(server, type)) {
                return rank;
            }
        }
        return -1;
    }

    /** Whether anything on this server has connected or answered. */
    private boolean isHeardFrom(int index) {
        TransportCallback primary = callbacks.get(Integer.valueOf(index));
        if (primary != null && (primary.answered || primary.connected)) {
            return true;
        }
        List<Contender> others = contenders.get(Integer.valueOf(index));
        if (others != null) {
            for (Contender other : others) {
                if (other.callback.answered || other.callback.connected) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Gives what has been tried its head start before trying the next. */
    private void awaitTransport(final int index) {
        final Integer key = Integer.valueOf(index);
        int rank = nextRank(index);
        if (rank < 0 || racing.contains(key) || isHeardFrom(index)) {
            return;
        }
        long wait = preference[rank] == DnsTransportType.PLAIN
                ? plaintextHeadStartMs : transportHeadStartMs;
        if (wait <= 0) {
            return;
        }
        racing.add(key);
        transports.get(index).scheduleTimer(wait, new Runnable() {
            @Override
            public void run() {
                racing.remove(key);
                tryNextTransport(index);
            }
        });
    }

    private void tryNextTransport(int index) {
        int rank = nextRank(index);
        if (!opened || rank < 0 || isHeardFrom(index)) {
            return;
        }
        List<PendingQuery> waiting = new ArrayList<PendingQuery>();
        for (PendingQuery pending : pendingQueries.values()) {
            if (isAsking(pending, index)) {
                waiting.add(pending);
            }
        }
        if (waiting.isEmpty()) {
            return;
        }
        TransportCallback callback = new TransportCallback(index);
        DnsClientTransport transport;
        try {
            transport = openTransport(servers.get(index), callback, rank, true);
        } catch (IOException e) {
            return; // the query's own timeout still applies
        }
        Integer key = Integer.valueOf(index);
        List<Contender> others = contenders.get(key);
        if (others == null) {
            others = new ArrayList<Contender>();
            contenders.put(key, others);
        }
        others.add(new Contender(transport, callback));
        for (PendingQuery pending : waiting) {
            pending.queryData.rewind();
            transport.send(pending.queryData);
        }
        awaitTransport(index);
    }

    /**
     * A transport has connected or answered. If it is preferred to the one in
     * use, or the one in use has said nothing, it takes over. Those preferred
     * less are dropped; those preferred more are left the rest of their probe
     * window, in case they are merely slower.
     */
    private void heardFrom(final TransportCallback callback) {
        final int index = callback.serverIndex;
        Integer key = Integer.valueOf(index);
        List<Contender> others = contenders.get(key);
        if (others == null || index >= transports.size()) {
            return;
        }
        TransportCallback primary = callbacks.get(key);
        if (callback != primary) {
            Contender winner = null;
            for (Contender other : others) {
                if (other.callback == callback) {
                    winner = other;
                }
            }
            if (winner == null || ((primary.answered || primary.connected)
                    && rankOf(primary.transportType) < rankOf(callback.transportType))) {
                return;
            }
            others.remove(winner);
            others.add(new Contender(transports.get(index), primary));
            transports.set(index, winner.transport);
            callbacks.put(key, callback);
        }
        for (Contender other : new ArrayList<Contender>(others)) {
            if (rankOf(other.callback.transportType) > rankOf(callback.transportType)) {
                others.remove(other);
                other.transport.close();
            }
        }
        if (!others.isEmpty()) {
            transports.get(index).scheduleTimer(encryptedProbeMs, new Runnable() {
                @Override
                public void run() {
                    dropSilentContenders(index);
                }
            });
        }
    }

    private void dropSilentContenders(int index) {
        List<Contender> others = contenders.get(Integer.valueOf(index));
        if (others == null) {
            return;
        }
        for (Contender other : new ArrayList<Contender>(others)) {
            if (!other.callback.answered && !other.callback.connected) {
                others.remove(other);
                DnsServerCapabilityCache.markUnsupported(servers.get(index),
                        other.callback.transportType);
                other.transport.close();
            }
        }
    }

    /** A contender failed: drop it. */
    private boolean dropContender(TransportCallback callback) {
        List<Contender> others = contenders.get(Integer.valueOf(callback.serverIndex));
        if (others != null) {
            for (Contender other : new ArrayList<Contender>(others)) {
                if (other.callback == callback) {
                    others.remove(other);
                    other.transport.close();
                    return true;
                }
            }
        }
        return false;
    }

    /** A transport opened alongside the one in use for a server. */
    private static final class Contender {

        private final DnsClientTransport transport;
        private final TransportCallback callback;

        Contender(DnsClientTransport transport, TransportCallback callback) {
            this.transport = transport;
            this.callback = callback;
        }

    }

    /** Sends again, over a new transport, everything waiting on that server. */
    private void resendTo(int index) {
        List<PendingQuery> waiting = new ArrayList<PendingQuery>(pendingQueries.values());
        for (PendingQuery pending : waiting) {
            if (pending.serverIndex == index) {
                if (pending.timeoutHandle != null) {
                    pending.timeoutHandle.cancel();
                }
                if (pending.headStartHandle != null) {
                    pending.headStartHandle.cancel();
                    pending.headStartHandle = null;
                }
                sendToServer(pending);
            } else if (isAsking(pending, index)) {
                // asked alongside: the IPv4 partner, or an early next server
                sendOn(index, pending.queryData);
            }
        }
    }

    private void handleTimeout(int queryId) {
        PendingQuery pending = pendingQueries.get(queryId);
        if (pending == null) {
            return;
        }
        if (pending.headStartHandle != null) {
            pending.headStartHandle.cancel();
            pending.headStartHandle = null;
        }
        cancelServerHeadStart(pending);
        if (fallBackToNextTransport(pending)) {
            return;
        }
        if (isIpv6Fallback(pending.serverIndex)) {
            // this address, not the family, failed: others stay eligible
            pending.noteIpv6Attempt(pending.serverIndex);
            DnsFallbackHealth.markBad(servers.get(pending.serverIndex).getAddress().getHostAddress(),
                    ipv6Provider.get(Integer.valueOf(pending.serverIndex)).intValue(),
                    currentTimeMillis());
        }
        int step = pending.raced ? 2 : 1;
        pending.raced = false;
        int nextCursor = pending.cursor + step;
        if (nextCursor < pending.plan.length) {
            int nextIndex = pending.plan[nextCursor];
            pending.cursor = nextCursor;
            pending.serverIndex = nextIndex;
            if (LOGGER.isLoggable(Level.FINE)) {
                LOGGER.fine(MessageFormat.format(
                        L10N.getString("fine.query_retry_server"),
                        pending.name, nextIndex));
            }
            sendToServer(pending);
        } else {
            pendingQueries.remove(queryId);
            String msg = MessageFormat.format(
                    L10N.getString("err.query_timeout"), pending.name);
            if (LOGGER.isLoggable(Level.FINE)) {
                LOGGER.fine(msg);
            }
            pending.callback.onError(msg);
        }
    }

    private static final int TCP_TIMEOUT_MS = 5000;

    DnsClientTransport createTcpRetryTransport() {
        return new TcpDnsClientTransport();
    }

    private void retryOverTcpAsync(final PendingQuery pending,
                                   InetSocketAddress server,
                                   final DnsMessage truncatedResponse) {
        try {
            final DnsClientTransport tcpTransport =
                    createTcpRetryTransport();
            TcpRetryHandler handler = new TcpRetryHandler(
                    pending, truncatedResponse, tcpTransport);
            tcpTransport.open(server.getAddress(), server.getPort(),
                    selectorLoop, handler);
            handler.timeoutHandle = tcpTransport.scheduleTimer(
                    TCP_TIMEOUT_MS, new Runnable() {
                @Override
                public void run() {
                    handler.onTimeout();
                }
            });
            pending.queryData.rewind();
            tcpTransport.send(pending.queryData);
        } catch (IOException e) {
            LOGGER.log(Level.FINE, MessageFormat.format(
                    L10N.getString("fine.tcp_retry_failed"), pending.name), e);
            deliverResponse(pending, truncatedResponse);
        }
    }

    private class TcpRetryHandler implements DnsClientTransportHandler {

        private final PendingQuery pending;
        private final DnsMessage truncatedResponse;
        private final DnsClientTransport transport;
        TimerHandle timeoutHandle;
        private boolean completed;

        TcpRetryHandler(PendingQuery pending,
                        DnsMessage truncatedResponse,
                        DnsClientTransport transport) {
            this.pending = pending;
            this.truncatedResponse = truncatedResponse;
            this.transport = transport;
        }

        @Override
        public void onReceive(ByteBuffer data) {
            if (completed) {
                return;
            }
            completed = true;
            if (timeoutHandle != null) {
                timeoutHandle.cancel();
            }
            try {
                DnsMessage tcpResponse = DnsMessage.parse(data);
                if (tcpResponse.getId() != pending.queryId || !answers(tcpResponse, pending)) {
                    deliverResponse(pending, truncatedResponse);
                    return;
                }
                if (LOGGER.isLoggable(Level.FINE)) {
                    LOGGER.fine(MessageFormat.format(
                            L10N.getString("fine.tcp_retry_succeeded"),
                            pending.name,
                            tcpResponse.getAnswers().size()));
                }
                deliverResponse(pending, tcpResponse);
            } catch (DnsFormatException e) {
                events().warn("warn.tcp_retry_parse_error")
                        .attr("name", pending.name)
                        .thrown(e).emit();
                deliverResponse(pending, truncatedResponse);
            }
            transport.close();
        }

        @Override
        public void onError(Exception cause) {
            if (completed) {
                return;
            }
            completed = true;
            if (timeoutHandle != null) {
                timeoutHandle.cancel();
            }
            LOGGER.log(Level.FINE, MessageFormat.format(
                    L10N.getString("fine.tcp_retry_failed"), pending.name), cause);
            deliverResponse(pending, truncatedResponse);
            transport.close();
        }

        @Override
        public void onClosed() {
            if (completed) {
                return;
            }
            onError(new IOException("Connection closed before TCP retry response"));
        }

        void onTimeout() {
            if (completed) {
                return;
            }
            completed = true;
            if (LOGGER.isLoggable(Level.FINE)) {
                LOGGER.fine(MessageFormat.format(
                        L10N.getString("fine.tcp_retry_timed_out"), pending.name));
            }
            deliverResponse(pending, truncatedResponse);
            transport.close();
        }
    }

    // -- RFC 9462: Discovery of Designated Resolvers (DDR) --

    // RFC 9462 section 5.1: the special-use name a client queries on the
    // plaintext resolver itself to learn its encrypted equivalents.
    private static final String DDR_QUERY_NAME = "_dns.resolver.arpa";
    // Bounded and independent of the ordinary query timeout: DDR is
    // best-effort and must never make resolution wait longer than
    // necessary on a resolver that doesn't answer this query at all.
    private static final long DDR_TIMEOUT_MS = 3000;

    /**
     * Test-only seam: overridable to inject a mock transport for DDR's
     * one-off discovery query, the same way {@link
     * #createTcpRetryTransport} is overridable for the truncation-retry
     * path.
     */
    DnsClientTransport createDdrTransport() {
        return new UdpDnsClientTransport();
    }

    /**
     * RFC 9462 section 5.1: sends a SVCB query for {@link #DDR_QUERY_NAME} to
     * {@code server}, over a fresh plaintext connection to that same
     * server, and on a usable response records what was discovered and
     * upgrades that server's active transport. See {@link
     * #ddrEnabled} for the full behavior and failure handling.
     */
    private void startDdrDiscovery(final int serverIndex, final InetSocketAddress server) {
        try {
            final DnsClientTransport transport = createDdrTransport();
            final DDRHandler handler = new DDRHandler(serverIndex, server, transport);
            transport.open(server.getAddress(), server.getPort(), selectorLoop, handler);
            handler.timeoutHandle = transport.scheduleTimer(DDR_TIMEOUT_MS, new Runnable() {
                @Override
                public void run() {
                    handler.onTimeout();
                }
            });
            List<DnsQuestion> questions = Collections.singletonList(
                    new DnsQuestion(DDR_QUERY_NAME, DnsType.SVCB, DnsClass.IN));
            DnsMessage queryMsg = new DnsMessage(
                    DnsQueryIdGenerator.allocateSynthetic(), DnsMessage.FLAG_RD, questions,
                    Collections.<DnsResourceRecord>emptyList(),
                    Collections.<DnsResourceRecord>emptyList(),
                    Collections.<DnsResourceRecord>emptyList());
            transport.send(queryMsg.serialize());
        } catch (IOException e) {
            if (LOGGER.isLoggable(Level.FINE)) {
                LOGGER.log(Level.FINE, MessageFormat.format(
                        L10N.getString("fine.ddr_discovery_failed"), server), e);
            }
        }
    }

    /**
     * Parses a DDR SVCB response into discovered capabilities, or
     * returns null if nothing usable was found (a NODATA/NXDOMAIN
     * response, or SVCB records advertising none of the ALPN IDs below).
     *
     * <p>RFC 9461 section 4: the ALPN identifiers "dot" and "doq" indicate
     * DoT/DoQ support; "h2"/"h3" (RFC 9113/9114) alongside a "dohpath"
     * SvcParam (RFC 9461 section 5, defaulting to {@link
     * DnsServerCapabilityCache#DOH_PATH} if absent per that section)
     * indicate DoH support. AliasForm records (SvcPriority 0) carry no
     * SvcParams and are skipped.
     */
    private DnsServerCapabilities parseDdrResponse(DnsMessage response) {
        if (response.getRcode() != DnsMessage.RCODE_NOERROR) {
            return null;
        }
        boolean doq = false;
        int doqPort = 0;
        boolean dot = false;
        int dotPort = 0;
        String dohPath = null;
        int dohPort = 0;
        for (DnsResourceRecord rr : response.getAnswers()) {
            if (rr.getType() != DnsType.SVCB || rr.isSVCBAliasForm()) {
                continue;
            }
            List<String> alpns = rr.getSVCBAlpnProtocols();
            int recordPort = rr.getSVCBPort(); // -1 if absent
            if (!doq && alpns.contains("doq")) {
                doq = true;
                doqPort = recordPort > 0 ? recordPort : 0;
            }
            if (!dot && alpns.contains("dot")) {
                dot = true;
                dotPort = recordPort > 0 ? recordPort : 0;
            }
            if (dohPath == null && (alpns.contains("h2") || alpns.contains("h3"))) {
                String path = rr.getSVCBDohPath();
                dohPath = stripUriTemplateSuffix(path != null ? path : DnsServerCapabilityCache.DOH_PATH);
                dohPort = recordPort > 0 ? recordPort : 0;
            }
        }
        if (!doq && !dot && dohPath == null) {
            return null;
        }
        return DnsServerCapabilities.of(doq, doqPort, dot, dotPort, dohPath, dohPort);
    }

    // RFC 9461 section 5: "dohpath" is a URI Template that must contain
    // "{?dns}" for GET-style expansion; gumdrop's DoH client always
    // POSTs (RFC 8484 section 4.1) and has no use for the template, so only
    // the literal path prefix before it is kept.
    private static String stripUriTemplateSuffix(String uriTemplate) {
        int braceIndex = uriTemplate.indexOf('{');
        return braceIndex >= 0 ? uriTemplate.substring(0, braceIndex) : uriTemplate;
    }

    /**
     * Re-selects and opens the best transport for {@code
     * servers.get(serverIndex)} using freshly-discovered capability
     * data, replacing its entry in {@link #transports} and closing the
     * old one. A no-op if the resolver has since closed, or the index
     * is otherwise stale.
     *
     * <p>A query already in flight on the old transport at the moment
     * of the swap simply recovers via the existing per-server
     * retry-on-timeout in {@link #handleTimeout} -- the same accepted
     * trade-off as {@link TransportCallback#onError}'s reactive
     * negative-caching, for the same reason: DDR discovery is a rare,
     * early, one-time event, not a live mid-query renegotiation.
     */
    private void upgradeServerTransport(int serverIndex) {
        if (serverIndex < 0 || serverIndex >= servers.size() || serverIndex >= transports.size()) {
            return;
        }
        InetSocketAddress server = servers.get(serverIndex);
        DnsClientTransport oldTransport = transports.get(serverIndex);
        if (oldTransport == null) {
            return;
        }
        TransportCallback callback = new TransportCallback(serverIndex);
        try {
            DnsClientTransport newTransport = openBestTransport(server, callback);
            transports.set(serverIndex, newTransport);
            oldTransport.close();
            if (LOGGER.isLoggable(Level.FINE)) {
                LOGGER.fine(MessageFormat.format(
                        L10N.getString("debug.ddr_upgraded"), server, callback.transportType));
            }
        } catch (IOException e) {
            if (LOGGER.isLoggable(Level.FINE)) {
                LOGGER.log(Level.FINE, MessageFormat.format(
                        L10N.getString("fine.ddr_transport_upgrade_failed"), server), e);
            }
        }
    }

    /**
     * Handles the one-off DDR discovery exchange for a single server,
     * independent of the ordinary {@link #pendingQueries}/{@link
     * #handleTimeout} machinery (which is designed to fail over
     * between servers, not to bound a single side query like this
     * one) -- the same reasoning behind {@link TcpRetryHandler}'s
     * separate, dedicated transport and handler for the truncation-retry
     * path.
     */
    private class DDRHandler implements DnsClientTransportHandler {

        private final int serverIndex;
        private final InetSocketAddress server;
        private final DnsClientTransport transport;
        TimerHandle timeoutHandle;
        private boolean completed;

        DDRHandler(int serverIndex, InetSocketAddress server, DnsClientTransport transport) {
            this.serverIndex = serverIndex;
            this.server = server;
            this.transport = transport;
        }

        @Override
        public void onReceive(ByteBuffer data) {
            if (completed) {
                return;
            }
            completed = true;
            if (timeoutHandle != null) {
                timeoutHandle.cancel();
            }
            try {
                DnsMessage response = DnsMessage.parse(data);
                DnsServerCapabilities discovered = parseDdrResponse(response);
                if (discovered != null) {
                    DnsServerCapabilityCache.learn(server, discovered);
                    if (LOGGER.isLoggable(Level.FINE)) {
                        LOGGER.fine(MessageFormat.format(
                                L10N.getString("debug.ddr_discovered"), server));
                    }
                    upgradeServerTransport(serverIndex);
                }
            } catch (DnsFormatException e) {
                if (LOGGER.isLoggable(Level.FINE)) {
                    LOGGER.log(Level.FINE, MessageFormat.format(
                            L10N.getString("fine.ddr_malformed_response"), server), e);
                }
            }
            transport.close();
        }

        @Override
        public void onError(Exception cause) {
            finish();
        }

        void onTimeout() {
            finish();
        }

        private void finish() {
            if (completed) {
                return;
            }
            completed = true;
            if (timeoutHandle != null) {
                timeoutHandle.cancel();
            }
            transport.close();
        }
    }

    // -- Inner Classes --

    private static class PendingQuery {
        final int queryId;
        final String name;
        final DnsType type;
        final List<DnsType> additionalTypes;
        final DnsQueryCallback callback;
        final long expiry;
        final ByteBuffer queryData;
        final int cnameDepth;
        int serverIndex;
        TimerHandle timeoutHandle;

        /** Server indexes in the order to try them, and the position of the current one. */
        int[] plan;
        int cursor;

        /** Whether the current IPv6 attempt's IPv4 partner has also been sent the query. */
        boolean raced;
        TimerHandle headStartHandle;

        /** Servers asked before the current one had timed out. */
        final Set<Integer> askedEarly = new HashSet<Integer>();
        TimerHandle serverHeadStart;

        private Set<Integer> ipv6Attempts;

        void noteIpv6Attempt(int index) {
            if (ipv6Attempts == null) {
                ipv6Attempts = new HashSet<>();
            }
            ipv6Attempts.add(Integer.valueOf(index));
        }

        boolean triedIpv6(int index) {
            return ipv6Attempts != null && ipv6Attempts.contains(Integer.valueOf(index));
        }

        /** Made by the validator: see {@link #fetch}. */
        boolean internal;

        PendingQuery(int queryId, String name, DnsType type,
                     List<DnsType> additionalTypes,
                     DnsQueryCallback callback, long expiry,
                     int serverIndex, ByteBuffer queryData,
                     int cnameDepth) {
            this.queryId = queryId;
            this.name = name;
            this.type = type;
            this.additionalTypes = additionalTypes;
            this.callback = callback;
            this.expiry = expiry;
            this.serverIndex = serverIndex;
            this.queryData = queryData;
            this.cnameDepth = cnameDepth;
        }
    }

    // -- Batch queries (RFC 10029) --

    /**
     * Resolves several RRTYPEs for one name, in as few wire exchanges as
     * possible.
     *
     * <p>RFC 10029 (DNS Multiple QTYPEs): the first type in {@code types}
     * is sent as the primary QTYPE; the rest are requested via an
     * {@code MQTYPE-Query} EDNS0 option on the same message. A
     * supporting server merges answers for whichever of those it can
     * into the single response; anything it doesn't cover -- including
     * everything, if the server doesn't support the mechanism at all --
     * is transparently resolved with additional standalone queries. This
     * is purely a transport-level optimization: every type in {@code
     * types} is guaranteed a call to {@link BatchQueryCallback#onResult}
     * or {@link BatchQueryCallback#onTypeError}, followed by exactly one
     * {@link BatchQueryCallback#onComplete()}, regardless of how many
     * packets it actually took.
     *
     * @param name the domain name to query
     * @param types the record types to resolve; the first is the
     *              primary QTYPE
     * @param callback the callback to receive results
     */
    public void queryBatch(String name, List<DnsType> types, BatchQueryCallback callback) {
        final Set<DnsType> requested = new LinkedHashSet<>(types);
        if (requested.isEmpty()) {
            throw new IllegalArgumentException("types must not be empty");
        }
        final BatchCollector collector = new BatchCollector(requested, callback);
        Iterator<DnsType> it = requested.iterator();
        final DnsType primaryType = it.next();
        final List<DnsType> additionalTypes = new ArrayList<>();
        while (it.hasNext()) {
            additionalTypes.add(it.next());
        }

        final InetSocketAddress targetServer = servers.isEmpty() ? null : servers.get(0);
        final List<DnsType> optionTypes = (!additionalTypes.isEmpty() && targetServer != null
                && !DnsMultiQTypeCache.isKnownUnsupported(targetServer))
                ? additionalTypes : Collections.<DnsType>emptyList();

        query(name, primaryType, optionTypes, new DnsQueryCallback() {
            @Override
            public void onResponse(DnsMessage response) {
                collector.deliver(primaryType, recordsOfType(response, primaryType));
                if (additionalTypes.isEmpty()) {
                    return;
                }
                if (optionTypes.isEmpty()) {
                    // Didn't attempt the option this round (known
                    // unsupported, or nothing to attach it to) --
                    // resolve every additional type independently.
                    for (DnsType t : additionalTypes) {
                        queryStandaloneForBatch(name, t, collector);
                    }
                    return;
                }
                List<DnsType> covered = mqTypeResponseCoverage(response, targetServer);
                for (DnsType t : additionalTypes) {
                    if (covered.contains(t)) {
                        collector.deliver(t, recordsOfType(response, t));
                    } else {
                        queryStandaloneForBatch(name, t, collector);
                    }
                }
            }

            @Override
            public void onError(String error) {
                collector.fail(primaryType, error);
                if (optionTypes.isEmpty()) {
                    // The additional types were never part of this exchange
                    // (no MQTYPE option was sent), so the primary failing
                    // says nothing about them: resolve each independently.
                    for (DnsType t : additionalTypes) {
                        queryStandaloneForBatch(name, t, collector);
                    }
                    return;
                }
                // The whole exchange failed (timeout/network error, not
                // a per-type DNS-level outcome) -- every type that rode
                // along on it fails together.
                for (DnsType t : additionalTypes) {
                    collector.fail(t, error);
                }
            }
        }, 0);
    }

    private void queryStandaloneForBatch(String name, final DnsType type,
                                         final BatchCollector collector) {
        query(name, type, new DnsQueryCallback() {
            @Override
            public void onResponse(DnsMessage response) {
                collector.deliver(type, recordsOfType(response, type));
            }

            @Override
            public void onError(String error) {
                collector.fail(type, error);
            }
        });
    }

    private static List<DnsResourceRecord> recordsOfType(DnsMessage response, DnsType type) {
        List<DnsResourceRecord> result = new ArrayList<>();
        for (DnsResourceRecord rr : response.getAnswers()) {
            if (rr.getType() == type) {
                result.add(rr);
            }
        }
        return result;
    }

    // RFC 10029: returns the additional types the server reported having
    // merged into `response` via MQTYPE-Response, marking `server` as
    // not supporting the mechanism (so future queries skip attaching the
    // option, per DnsMultiQTypeCache) when that option is absent or the
    // server erroneously echoed MQTYPE-Query back instead.
    private List<DnsType> mqTypeResponseCoverage(DnsMessage response, InetSocketAddress server) {
        for (Object obj : response.getAdditionals()) {
            DnsResourceRecord rr = (DnsResourceRecord) obj;
            if (rr.getType() != DnsType.OPT) {
                continue;
            }
            byte[] rdata = rr.getRData();
            byte[] responseData = DnsCookie.findEdnsOption(
                    rdata, DnsMultiQType.EDNS_OPTION_MQTYPE_RESPONSE);
            if (responseData == null) {
                if (server != null) {
                    DnsMultiQTypeCache.markUnsupported(server);
                }
                return Collections.emptyList();
            }
            try {
                return DnsMultiQType.parseMQTypeResponseOption(responseData);
            } catch (DnsFormatException e) {
                if (LOGGER.isLoggable(Level.FINE)) {
                    LOGGER.log(Level.FINE,
                            L10N.getString("fine.mqtype_response_malformed"), e);
                }
                return Collections.emptyList();
            }
        }
        // No OPT record at all in the response: server doesn't even echo
        // EDNS0, so it certainly doesn't support RFC 10029.
        if (server != null) {
            DnsMultiQTypeCache.markUnsupported(server);
        }
        return Collections.emptyList();
    }

    /**
     * Joins per-type results from {@link #queryBatch} into the batch's
     * {@link BatchQueryCallback#onComplete()} signal, once every
     * requested type has reported a result or an error.
     */
    private static final class BatchCollector {
        private final BatchQueryCallback callback;
        private final Set<DnsType> outstanding;

        BatchCollector(Set<DnsType> requested, BatchQueryCallback callback) {
            this.callback = callback;
            this.outstanding = Collections.synchronizedSet(new HashSet<>(requested));
        }

        void deliver(DnsType type, List<DnsResourceRecord> records) {
            callback.onResult(type, records);
            settle(type);
        }

        void fail(DnsType type, String error) {
            callback.onTypeError(type, error);
            settle(type);
        }

        private void settle(DnsType type) {
            boolean done;
            synchronized (outstanding) {
                // A type can settle twice if it's both the primary type
                // and (defensively) requested again as an "additional"
                // type -- queryBatch already dedupes via LinkedHashSet,
                // but remove() is idempotent either way.
                outstanding.remove(type);
                done = outstanding.isEmpty();
            }
            if (done) {
                callback.onComplete();
            }
        }
    }

    private class TransportCallback implements DnsClientTransportHandler {

        private final int serverIndex;

        /**
         * Set by {@link #openBestTransport} once its transport.open()
         * call succeeds; null while an explicit {@link #transport}
         * override is in effect, since there's nothing to fall back
         * from in that case.
         */
        volatile DnsTransportType transportType;

        /** Whether anything has come back on this transport. */
        volatile boolean answered;

        /** Whether the transport has reported itself ready. */
        volatile boolean connected;

        TransportCallback(int serverIndex) {
            this.serverIndex = serverIndex;
        }

        @Override
        public void onReceive(ByteBuffer data) {
            answered = true;
            heardFrom(this);
            try {
                DnsMessage response = DnsMessage.parse(data);
                handleResponse(response, serverIndex);
            } catch (DnsFormatException e) {
                events().warn("err.malformed_response").thrown(e).emit();
            }
        }

        @Override
        public void onConnected() {
            connected = true;
            heardFrom(this);
        }

        @Override
        public void onError(Exception cause) {
            if (isIpv6Fallback(serverIndex) && isNoRouteFailure(cause)) {
                // a well-known IPv6 fallback with no route says nothing
                // about the nameserver: quiet, and skip IPv6 for a while
                DnsFallbackHealth.markNoRoute(currentTimeMillis());
                return;
            }
            JulWarnings.warn(LOGGER, "DNS resolver transport error", cause);
            // An asynchronous failure (e.g. a QUIC/TLS handshake that
            // fails after open() already returned successfully) means
            // this transport doesn't actually work for this server.
            // Record that in the process-wide capability cache so future
            // opens prefer a transport more likely to succeed, and move to
            // that one now: nothing more will come from this one.
            DnsTransportType type = transportType;
            if (!answered && type != null && type != DnsTransportType.PLAIN
                    && serverIndex >= 0 && serverIndex < servers.size()) {
                DnsServerCapabilityCache.markUnsupported(servers.get(serverIndex), type);
                // unless it has been replaced already
                if (callbacks.get(Integer.valueOf(serverIndex)) == this) {
                    if (openNextTransport(serverIndex)) {
                        resendTo(serverIndex);
                    }
                } else if (dropContender(this)) {
                    tryNextTransport(serverIndex); // no need to wait now
                }
            }
        }

        @Override
        public void onClosed() {
            // servers close idle connections; only a connection that closes
            // before answering anything is a failure
            if (!answered) {
                onError(new IOException("Connection closed by server"));
            }
        }
    }

}
