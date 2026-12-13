/*
 * UpstreamRelayHandler.java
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

package org.bluezoo.gumdrop.dns.server;

import org.bluezoo.gumdrop.dns.DnsQueryContext;
import java.net.SocketAddress;
import java.net.Inet6Address;
import org.bluezoo.gumdrop.dns.DnsCache;
import org.bluezoo.gumdrop.dns.DnsFormatException;
import org.bluezoo.gumdrop.dns.DnsMessage;
import org.bluezoo.gumdrop.dns.DnsNsecProofCache;
import org.bluezoo.gumdrop.dns.DnsNsecProofIngester;
import org.bluezoo.gumdrop.dns.DnsNsecSynthesisCollector;
import org.bluezoo.gumdrop.dns.DnsQueryCallback;
import org.bluezoo.gumdrop.dns.DnsQueryIdGenerator;
import org.bluezoo.gumdrop.dns.DnsQuestion;
import org.bluezoo.gumdrop.dns.DnsResourceRecord;
import org.bluezoo.gumdrop.dns.DnsServerMetrics;
import org.bluezoo.gumdrop.dns.DnsType;
import org.bluezoo.gumdrop.dns.DnssecStatus;
import org.bluezoo.gumdrop.dns.client.DnsBailiwick;
import org.bluezoo.gumdrop.dns.client.DnsClientTransport;
import org.bluezoo.gumdrop.dns.client.DnsResolver;
import org.bluezoo.gumdrop.dns.client.DoQClientTransport;
import org.bluezoo.gumdrop.dns.client.TcpDnsClientTransport;
import org.bluezoo.gumdrop.dns.client.DnssecChainValidator;
import org.bluezoo.gumdrop.dns.client.DnssecTrustAnchor;
import org.bluezoo.gumdrop.dns.client.DnssecValidationCallback;
import org.bluezoo.gumdrop.dns.client.DnssecValidator;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.ResourceBundle;
import java.util.StringTokenizer;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.Gumdrop;
import org.bluezoo.gumdrop.ProtocolHandler;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.TcpTransportFactory;
import org.bluezoo.gumdrop.TimerHandle;
import org.bluezoo.gumdrop.UdpTransportFactory;
import org.bluezoo.gumdrop.telemetry.EventLogger;
import org.bluezoo.gumdrop.telemetry.TelemetryConfig;
import org.bluezoo.gumdrop.tls.TlsConfig;

/**
 * Caching DNS forwarder - proxies queries to configured upstream resolvers.
 *
 * <p>Compose explicitly on {@link DnsServer}; not the default behaviour.
 *
 * <p><strong>Who may use it: set {@code allowedNetworks}.</strong> A relay
 * that answers anyone can be used to amplify attacks on others, so by default
 * only clients on loopback, link-local and private addresses are served and
 * all others receive REFUSED. To serve anyone else, list them with
 * {@link org.bluezoo.gumdrop.Listener#allowedNetworks} on every listener of
 * the server; the listener then admits exactly those networks, private ones
 * included only if listed. Set it even for local use, to name the networks
 * you mean rather than every private address.
 *
 * @see DnsQueryHandlers
 * @see EmptyDnsQueryHandler
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public final class UpstreamRelayHandler implements DnsQueryHandler {

    private static final Logger LOGGER =
            Logger.getLogger(UpstreamRelayHandler.class.getName());

    private EventLogger events() {
        return (gumdrop != null ? gumdrop.getTelemetryConfig() : new TelemetryConfig()).getLogger(UpstreamRelayHandler.class, L10N);
    }
    private static final ResourceBundle L10N =
            ResourceBundle.getBundle("org.bluezoo.gumdrop.dns.L10N");

    private static final int DEFAULT_PORT = 53;
    // RFC 7858 section 3.1, RFC 9250 section 4.1.1
    private static final int DEFAULT_ENCRYPTED_PORT = 853;
    private static final long UPSTREAM_TIMEOUT_MS = 5000;
    private static final int MAX_DNS_MESSAGE_SIZE =
            DnsMessage.DEFAULT_EDNS_UDP_SIZE;
    private static final int TCP_LENGTH_PREFIX_SIZE = 2;
    private static final int MAX_TCP_MESSAGE_SIZE = 65535;

    private final List<InetSocketAddress> upstreamServers = new ArrayList<InetSocketAddress>();
    private boolean useSystemResolvers;
    private boolean cacheEnabled = true;
    private int cacheMaxEntries = DnsCache.DEFAULT_MAX_ENTRIES;
    private boolean dnssecEnabled;
    private boolean serveStaleEnabled = true;
    private int staleRetentionSeconds = DnsCache.DEFAULT_STALE_RETENTION_SECONDS;
    private int staleAnswerTtl = DnsCache.DEFAULT_STALE_ANSWER_TTL;
    private ServeStalePolicy serveStalePolicy = ServeStalePolicy.ENABLED;
    private NxDomainCutPolicy nxDomainCutPolicy = NxDomainCutPolicy.ENABLED;
    private MinimalAnyPolicy minimalAnyPolicy = MinimalAnyPolicy.ENABLED;
    private boolean aggressiveNsecEnabled = true;
    private AggressiveNsecPolicy aggressiveNsecPolicy =
            AggressiveNsecPolicy.ENABLED;
    private DnsCache cache;
    private DnsNsecProofCache nsecProofCache;
    private DnsServerMetrics metrics;

    private DnsResolver validationResolver;
    private DnssecChainValidator chainValidator;
    private DnssecTrustAnchor trustAnchor;

    /** How the relay talks to its upstream servers. */
    public enum Transport {
        /** RFC 1035 plain UDP with TCP retry on truncation (the default). */
        UDP,
        /** RFC 7858 DNS over TLS, one persistent connection per upstream. */
        DOT,
        /** RFC 9250 DNS over QUIC, one persistent connection per upstream. */
        DOQ
    }

    private Transport transport = Transport.UDP;
    private TlsConfig tls;
    private EncryptedUpstream.TransportSource encryptedTransportSource;
    private EncryptedUpstream.Clock clock;
    // One connection to each upstream per loop, so that a query is sent on the
    // loop it arrived on, with no hand-off to another thread. Read without a
    // lock; written under creationLock.
    private final java.util.concurrent.ConcurrentHashMap<UpstreamKey, EncryptedUpstream>
            encryptedUpstreams = new java.util.concurrent.ConcurrentHashMap<UpstreamKey, EncryptedUpstream>();
    private final Object creationLock = new Object();

    /** An upstream server, as served from one loop. */
    private static final class UpstreamKey {
        final int index;
        final SelectorLoop loop;

        UpstreamKey(int index, SelectorLoop loop) {
            this.index = index;
            this.loop = loop;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof UpstreamKey)) {
                return false;
            }
            UpstreamKey other = (UpstreamKey) o;
            return index == other.index && loop == other.loop;
        }

        @Override
        public int hashCode() {
            return 31 * index + System.identityHashCode(loop);
        }
    }
    private final java.util.Set<InetSocketAddress> implicitPorts =
            new java.util.HashSet<InetSocketAddress>();

    private UdpTransportFactory upstreamUdpFactory;
    private TcpTransportFactory upstreamTcpFactory;
    private Gumdrop gumdrop;

    public UpstreamRelayHandler() {
    }

    public static Builder builder() {
        return new Builder();
    }

    void setUpstreamServers(String servers) {
        upstreamServers.clear();
        if (servers == null || servers.trim().isEmpty()) {
            return;
        }
        StringTokenizer st = new StringTokenizer(servers);
        while (st.hasMoreTokens()) {
            String server = st.nextToken();
            try {
                InetSocketAddress addr = parseAddress(server, DEFAULT_PORT);
                upstreamServers.add(addr);
                if (!hasExplicitPort(server)) {
                    implicitPorts.add(addr);
                }
            } catch (Exception e) {
                events().warn("err.invalid_upstream_server")
                        .attr("server", server)
                        .thrown(e).emit();
            }
        }
    }

    void setTransport(Transport transport) {
        this.transport = transport != null ? transport : Transport.UDP;
    }

    void setTls(TlsConfig tls) {
        this.tls = tls;
    }

    void setUseSystemResolvers(boolean useSystemResolvers) {
        this.useSystemResolvers = useSystemResolvers;
    }

    void setCacheEnabled(boolean cacheEnabled) {
        this.cacheEnabled = cacheEnabled;
    }

    void setCacheMaxEntries(int cacheMaxEntries) {
        this.cacheMaxEntries = cacheMaxEntries;
    }

    void setServeStaleEnabled(boolean serveStaleEnabled) {
        this.serveStaleEnabled = serveStaleEnabled;
    }

    void setStaleRetentionSeconds(int staleRetentionSeconds) {
        this.staleRetentionSeconds = staleRetentionSeconds;
    }

    void setStaleAnswerTtl(int staleAnswerTtl) {
        this.staleAnswerTtl = staleAnswerTtl;
    }

    void setServeStalePolicy(ServeStalePolicy serveStalePolicy) {
        this.serveStalePolicy = serveStalePolicy != null
                ? serveStalePolicy : ServeStalePolicy.DISABLED;
    }

    void setNxDomainCutPolicy(NxDomainCutPolicy nxDomainCutPolicy) {
        this.nxDomainCutPolicy = nxDomainCutPolicy != null
                ? nxDomainCutPolicy : NxDomainCutPolicy.DISABLED;
    }

    void setMinimalAnyPolicy(MinimalAnyPolicy minimalAnyPolicy) {
        this.minimalAnyPolicy = minimalAnyPolicy != null
                ? minimalAnyPolicy : MinimalAnyPolicy.DISABLED;
    }

    void setAggressiveNsecEnabled(boolean aggressiveNsecEnabled) {
        this.aggressiveNsecEnabled = aggressiveNsecEnabled;
    }

    void setAggressiveNsecPolicy(AggressiveNsecPolicy aggressiveNsecPolicy) {
        this.aggressiveNsecPolicy = aggressiveNsecPolicy != null
                ? aggressiveNsecPolicy : AggressiveNsecPolicy.DISABLED;
    }

    public UpstreamRelayHandler dnssecEnabled(boolean dnssecEnabled) {
        this.dnssecEnabled = dnssecEnabled;
        return this;
    }

    /**
     * Trust anchor for validating upstream DNSSEC responses when
     * {@link #setDnssecEnabled(boolean)} is true.
     *
     * @param trustAnchor anchor store, or null to use a default empty store
     */
    void setTrustAnchor(DnssecTrustAnchor trustAnchor) {
        this.trustAnchor = trustAnchor;
    }

    /**
     * Records this relay's upstream metrics (queries, duration and failures,
     * labelled by upstream address and transport) to {@code metrics}. The
     * server calls this when metrics are enabled, whether the relay is the
     * top-level handler or sits inside a chain or another handler that
     * forwards {@link DnsQueryHandler#attachMetrics}.
     */
    @Override
    public void attachMetrics(DnsServerMetrics metrics) {
        this.metrics = metrics;
        for (EncryptedUpstream upstream : encryptedUpstreams.values()) {
            upstream.setMetrics(metrics);
        }
    }

    public boolean isDnssecEnabled() {
        return dnssecEnabled;
    }

    public DnsCache getCache() {
        return cache;
    }

    /**
     * RFC 8198 validated NSEC/NSEC3 proof cache (non-null when DNSSEC
     * validation is active).
     *
     * @return the proof cache, or null if DNSSEC is disabled or failed to start
     */
    public DnsNsecProofCache getNsecProofCache() {
        return nsecProofCache;
    }

    @Override
    public void start(Gumdrop gumdrop) {
        this.gumdrop = gumdrop;
        start();
    }

    @Override
    public void start() {
        if (cacheEnabled && cacheMaxEntries > 0) {
            cache = new DnsCache(cacheMaxEntries,
                    DnsCache.DEFAULT_NEGATIVE_TTL,
                    serveStaleEnabled ? staleRetentionSeconds : 0);
        }
        upstreamUdpFactory = new UdpTransportFactory();
        upstreamUdpFactory.start();
        upstreamTcpFactory = new TcpTransportFactory();
        upstreamTcpFactory.start();
        if (useSystemResolvers && upstreamServers.isEmpty()) {
            loadSystemResolvers();
        }
        if (upstreamServers.isEmpty()) {
            events().warn("warn.no_upstream_servers").emit();
        }
        if (dnssecEnabled) {
            startDnssecValidation();
        }
    }

    @Override
    public void stop() {
        if (cache != null) {
            cache.clear();
            cache = null;
        }
        if (nsecProofCache != null) {
            nsecProofCache.clear();
            nsecProofCache = null;
        }
        if (validationResolver != null) {
            validationResolver.close();
            validationResolver = null;
        }
        chainValidator = null;
        synchronized (creationLock) {
            for (EncryptedUpstream upstream : encryptedUpstreams.values()) {
                upstream.close();
            }
            encryptedUpstreams.clear();
        }
        upstreamUdpFactory = null;
        upstreamTcpFactory = null;
    }

    /**
     * {@inheritDoc}
     *
     * <p>Refuses clients that are neither local nor admitted by the
     * listener's {@code allowedNetworks}.
     */
    @Override
    public void handleQuery(DnsMessage query, SelectorLoop loop,
                            DnsQueryContext context, DnsQueryCallback callback) {
        if (!context.isClientAllowListed() && !isLocal(context.getRemoteAddress())) {
            callback.onResponse(query.createErrorResponse(DnsMessage.RCODE_REFUSED));
            return;
        }
        handleQuery(query, loop, context.getTransport(), callback);
    }

    /**
     * Loopback, link-local and private addresses (RFC 1918, RFC 4193). A query
     * with no client address was not received from the network.
     */
    private static boolean isLocal(SocketAddress client) {
        if (!(client instanceof InetSocketAddress)) {
            return true;
        }
        InetAddress address = ((InetSocketAddress) client).getAddress();
        return address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress()
                // unique local IPv6, fc00::/7
                || address instanceof Inet6Address && (address.getAddress()[0] & 0xfe) == 0xfc;
    }

    @Override
    public void handleQuery(final DnsMessage query, final SelectorLoop loop,
                            final DnsQueryCallback callback) {
        final DnsQuestion question = query.getQuestions().get(0);

        if (question.getType() == DnsType.ANY
                && minimalAnyPolicy.shouldReturnMinimalAny(question)) {
            callback.onResponse(MinimalAnyResponse.createResponse(query));
            return;
        }

        final boolean nxDomainCut =
                nxDomainCutPolicy.shouldApplyNxDomainCut(question);

        if (cacheEnabled && cache != null) {
            if (cache.isNegativelyCached(question.getName(), nxDomainCut)) {
                if (metrics != null) { metrics.cacheHit(); }
                DnsMessage denial = withAuthorities(
                        query.createErrorResponse(DnsMessage.RCODE_NXDOMAIN),
                        cache.lookupNegativeAuthorities(question.getName(), nxDomainCut));
                if (cache.lookupNegativeStatus(question.getName(), nxDomainCut)
                        == DnssecStatus.SECURE) {
                    denial = withAuthenticatedData(denial);
                }
                callback.onResponse(denial);
                return;
            }
            // read on both sides of the records, in case they are replaced
            DnssecStatus before = cache.lookupStatus(question);
            List<DnsResourceRecord> cached = cache.lookup(question);
            if (cached != null) {
                if (metrics != null) { metrics.cacheHit(); }
                DnsMessage answer = withAuthorities(query.createResponse(cached),
                        cache.lookupAuthorities(question));
                if (before == DnssecStatus.SECURE
                        && cache.lookupStatus(question) == DnssecStatus.SECURE) {
                    answer = withAuthenticatedData(answer);
                }
                callback.onResponse(answer);
                return;
            }
            if (metrics != null) { metrics.cacheMiss(); }
        }

        if (tryAggressiveNsec(query, question, callback)) {
            return;
        }

        proxyToUpstream(query, loop, new DnsQueryCallback() {
            @Override
            public void onResponse(DnsMessage upstreamResponse) {
                if (upstreamResponse == null) {
                    if (tryServeStale(query, question, loop, callback)) {
                        return;
                    }
                    callback.onResponse(query.createErrorResponse(
                            DnsMessage.RCODE_SERVFAIL));
                    return;
                }
                deliverUpstreamResponse(query, question, loop,
                        upstreamResponse, callback);
            }

            @Override
            public void onError(String error) {
                if (tryServeStale(query, question, loop, callback)) {
                    return;
                }
                callback.onResponse(query.createErrorResponse(
                        DnsMessage.RCODE_SERVFAIL));
            }
        });
    }

    /**
     * RFC 8198: answer from validated NSEC/NSEC3 proofs before upstream.
     *
     * @return {@code true} if {@code callback} was invoked with a synthesis
     */
    private boolean tryAggressiveNsec(final DnsMessage query,
                                      final DnsQuestion question,
                                      final DnsQueryCallback callback) {
        if (!dnssecEnabled || !aggressiveNsecEnabled
                || nsecProofCache == null
                || aggressiveNsecPolicy == AggressiveNsecPolicy.DISABLED) {
            return false;
        }
        if (!aggressiveNsecPolicy.shouldSynthesizeFromNsecCache(question)) {
            return false;
        }
        DnsNsecSynthesisCollector synthesis = new DnsNsecSynthesisCollector();
        nsecProofCache.lookup(question, synthesis);
        if (synthesis.isMiss()) {
            return false;
        }
        if (metrics != null) {
            metrics.cacheHit();
            metrics.cacheAggressiveNsecServed();
        }
        callback.onResponse(synthesis.toResponse(query));
        return true;
    }

    private void startDnssecValidation() {
        nsecProofCache = new DnsNsecProofCache();
        if (trustAnchor == null) {
            trustAnchor = new DnssecTrustAnchor();
        }
        validationResolver = new DnsResolver();
        validationResolver.dnssecEnabled(false);
        validationResolver.trustAnchor(trustAnchor);
        if (gumdrop != null) {
            validationResolver.selectorLoop(gumdrop.nextWorkerLoop());
        }
        for (int i = 0; i < upstreamServers.size(); i++) {
            InetSocketAddress addr = upstreamServers.get(i);
            try {
                validationResolver.addServer(
                        addr.getAddress().getHostAddress());
            } catch (Exception e) {
                LOGGER.log(Level.FINE, MessageFormat.format(
                        L10N.getString("err.invalid_upstream_server"),
                        addr.getAddress().getHostAddress()), e);
            }
        }
        try {
            validationResolver.open();
            chainValidator = new DnssecChainValidator(
                    validationResolver, trustAnchor);
        } catch (IOException e) {
            events().warn("warn.dnssec_validation_unavailable").thrown(e).emit();
            validationResolver = null;
            chainValidator = null;
        }
    }

    /** Drops what an upstream adds about other names: not passed on, not cached. */
    private static DnsMessage relevant(DnsQuestion question, DnsMessage received) {
        List<DnsResourceRecord> answers =
                DnsBailiwick.filterAnswerChain(question.getName(), received.getAnswers());
        if (answers.size() == received.getAnswers().size()) {
            return received;
        }
        return new DnsMessage(received.getId(), received.getFlags(), received.getQuestions(),
                answers, received.getAuthorities(), received.getAdditionals());
    }

    private void deliverUpstreamResponse(final DnsMessage query,
                                         final DnsQuestion question,
                                         final SelectorLoop loop,
                                         final DnsMessage received,
                                         final DnsQueryCallback callback) {
        // AD says who verified the answer: only our own validation may set it
        final DnsMessage upstreamResponse = withoutAuthenticatedData(relevant(question, received));
        if (!dnssecEnabled || chainValidator == null) {
            cacheFromUpstream(question, upstreamResponse, null);
            callback.onResponse(upstreamResponse);
            return;
        }
        if (validationResolver != null && loop != null) {
            validationResolver.selectorLoop(loop);
        }
        chainValidator.validate(upstreamResponse,
                new DnssecValidationCallback() {
                    @Override
                    public void onValidated(DnssecStatus status,
                                            DnsMessage response) {
                        if (status == DnssecStatus.BOGUS) {
                            callback.onResponse(query.createErrorResponse(
                                    DnsMessage.RCODE_SERVFAIL));
                            return;
                        }
                        if (status == DnssecStatus.SECURE
                                && isDenialResponse(response)
                                && nsecProofCache != null) {
                            DnsNsecProofIngester.ingestSecureNegative(
                                    question.getName(), response,
                                    nsecProofCache);
                        }
                        cacheFromUpstream(question, response, status);
                        DnsMessage clientResponse = response;
                        if (status == DnssecStatus.SECURE) {
                            clientResponse = withAuthenticatedData(response);
                        }
                        callback.onResponse(clientResponse);
                    }
                });
    }

    private void cacheFromUpstream(DnsQuestion question,
                                   DnsMessage response,
                                   DnssecStatus status) {
        if (!cacheEnabled || cache == null) {
            return;
        }
        if (response.getRcode() == DnsMessage.RCODE_NXDOMAIN) {
            cache.cacheNegative(question.getName(),
                    response.getAuthorities(), status);
        } else if (!response.getAnswers().isEmpty()) {
            cache.cache(question, response.getAnswers(), response.getAuthorities(), status);
        }
    }

    private static DnsMessage withAuthorities(DnsMessage response,
                                              List<DnsResourceRecord> authorities) {
        if (authorities.isEmpty()) {
            return response;
        }
        return new DnsMessage(response.getId(), response.getFlags(), response.getQuestions(),
                response.getAnswers(), authorities, response.getAdditionals());
    }

    private static boolean isDenialResponse(DnsMessage response) {
        if (response.getRcode() == DnsMessage.RCODE_NXDOMAIN) {
            return true;
        }
        if (response.getRcode() != DnsMessage.RCODE_NOERROR) {
            return false;
        }
        if (!response.getAnswers().isEmpty()) {
            return false;
        }
        List<DnsResourceRecord> authorities = response.getAuthorities();
        if (authorities.isEmpty()) {
            return false;
        }
        List<DnsResourceRecord> nsec =
                DnssecValidator.filterByType(authorities, DnsType.NSEC);
        List<DnsResourceRecord> nsec3 =
                DnssecValidator.filterByType(authorities, DnsType.NSEC3);
        return !nsec.isEmpty() || !nsec3.isEmpty();
    }

    private static DnsMessage withoutAuthenticatedData(DnsMessage response) {
        if (!response.isAuthenticatedData()) {
            return response;
        }
        return new DnsMessage(response.getId(), response.getFlags() & ~DnsMessage.FLAG_AD,
                response.getQuestions(), response.getAnswers(), response.getAuthorities(),
                response.getAdditionals());
    }

    private static DnsMessage withAuthenticatedData(DnsMessage response) {
        int flags = response.getFlags() | DnsMessage.FLAG_AD;
        return new DnsMessage(
                response.getId(),
                flags,
                response.getQuestions(),
                response.getAnswers(),
                response.getAuthorities(),
                response.getAdditionals());
    }

    /**
     * RFC 8767: on upstream failure, return a stale cache entry when policy
     * allows and schedule a background refresh.
     *
     * @return {@code true} if {@code callback} was invoked with a stale answer
     */
    private boolean tryServeStale(final DnsMessage query,
                                  final DnsQuestion question,
                                  final SelectorLoop loop,
                                  final DnsQueryCallback callback) {
        if (!serveStaleEnabled || !cacheEnabled || cache == null
                || serveStalePolicy == ServeStalePolicy.DISABLED) {
            return false;
        }
        DnsCache.StaleHit staleHit =
                cache.lookupStale(question, staleAnswerTtl);
        boolean nxDomainCut =
                nxDomainCutPolicy.shouldApplyNxDomainCut(question);
        if (staleHit == null
                && cache.lookupStaleNegative(question.getName(), nxDomainCut)) {
            staleHit = DnsCache.StaleHit.negativeHit();
        }
        if (staleHit == null
                || !serveStalePolicy.shouldServeStale(question, staleHit)) {
            return false;
        }
        if (metrics != null) {
            metrics.cacheStaleServed();
        }
        if (staleHit.negative) {
            callback.onResponse(withAuthorities(
                    query.createErrorResponse(DnsMessage.RCODE_NXDOMAIN),
                    cache.lookupNegativeAuthorities(question.getName(), nxDomainCut)));
        } else {
            callback.onResponse(withAuthorities(query.createResponse(staleHit.records),
                    cache.lookupAuthorities(question)));
        }
        scheduleBackgroundRefresh(query, loop);
        return true;
    }

    private void scheduleBackgroundRefresh(final DnsMessage query,
                                           final SelectorLoop loop) {
        proxyToUpstream(query, loop, new DnsQueryCallback() {
            @Override
            public void onResponse(DnsMessage upstreamResponse) {
                if (upstreamResponse == null) {
                    return;
                }
                DnsQuestion question = query.getQuestions().get(0);
                deliverUpstreamResponse(query, question, loop,
                        upstreamResponse, new DnsQueryCallback() {
                            @Override
                            public void onResponse(DnsMessage response) {
                                // Background refresh: cache updated in deliver.
                            }

                            @Override
                            public void onError(String error) {
                            }
                        });
            }

            @Override
            public void onError(String error) {
                // Best-effort refresh; ignore.
            }
        });
    }

    /** The query sent upstream on a client's behalf. */
    DnsMessage upstreamQuery(DnsMessage query, int upstreamId) {
        // RFC 6891 section 6.1.1: add OPT record to advertise EDNS0
        // support and signal our UDP payload size to the upstream.
        List<DnsResourceRecord> additionals =
                new ArrayList<>(query.getAdditionals());
        boolean hasOpt = false;
        for (DnsResourceRecord rr : additionals) {
            if (rr.getType() == DnsType.OPT) {
                hasOpt = true;
                break;
            }
        }
        // Signatures and proofs are needed to validate, and to answer a later
        // client from the cache, whether or not this one asked for them
        boolean wantDnssec = dnssecEnabled || cacheEnabled;
        if (hasOpt && wantDnssec) {
            for (int i = 0; i < additionals.size(); i++) {
                DnsResourceRecord opt = additionals.get(i);
                if (opt.getType() == DnsType.OPT) {
                    additionals.set(i, DnsResourceRecord.opt(opt.getRawClass(),
                            opt.getTTL() | DnsResourceRecord.EDNS_FLAG_DO, opt.getRData()));
                }
            }
        }
        if (!hasOpt) {
            // RFC 4035 section 3.2.1: set DO bit to request DNSSEC records
            int ednsFlags = wantDnssec
                    ? DnsResourceRecord.EDNS_FLAG_DO : 0;
            additionals.add(DnsResourceRecord.opt(
                    MAX_DNS_MESSAGE_SIZE, ednsFlags, new byte[0]));
        }
        return new DnsMessage(
                upstreamId,
                query.getFlags(),
                query.getQuestions(),
                query.getAnswers(),
                query.getAuthorities(),
                additionals
        );
    }

    private void proxyToUpstream(DnsMessage query, SelectorLoop loop,
                                 DnsQueryCallback callback) {
        if (upstreamServers.isEmpty()) {
            callback.onResponse(null);
            return;
        }

        int upstreamId = DnsQueryIdGenerator.allocateSynthetic();
        DnsMessage upstreamQuery = upstreamQuery(query, upstreamId);

        ByteBuffer queryBytes = upstreamQuery.serialize();
        byte[] queryData = new byte[queryBytes.remaining()];
        queryBytes.get(queryData);

        SelectorLoop effectiveLoop = loop;
        if (effectiveLoop == null) {
            // No natural loop available (e.g. a query submitted
            // directly rather than via a bound listener) -- fall back
            // to a worker loop, the same way SmtpClient/HttpClient do
            // for outbound connections with no inherited loop.
            if (gumdrop == null) {
                throw new IllegalStateException(
                        "UpstreamRelayHandler.start(Gumdrop) was never called");
            }
            effectiveLoop = gumdrop.nextWorkerLoop();
        }

        tryUpstreamServer(0, query, upstreamQuery, queryData, upstreamId,
                effectiveLoop, callback);
    }

    EncryptedUpstream encryptedUpstreamFor(int index, SelectorLoop loop) {
        UpstreamKey key = new UpstreamKey(index, loop);
        EncryptedUpstream existing = encryptedUpstreams.get(key);
        if (existing != null) {
            return existing;
        }
        synchronized (creationLock) {
            EncryptedUpstream upstream = encryptedUpstreams.get(key);
            if (upstream == null) {
                InetSocketAddress addr = upstreamServers.get(index);
                final TlsConfig config = tls;
                EncryptedUpstream.TransportSource source =
                        encryptedTransportSource != null
                        ? encryptedTransportSource
                        : new EncryptedUpstream.TransportSource() {
                            @Override
                            public DnsClientTransport create(Transport kind) {
                                if (kind == Transport.DOQ) {
                                    return new DoQClientTransport().tls(config);
                                }
                                return TcpDnsClientTransport.createDoT().tls(config);
                            }
                        };
                EncryptedUpstream.Clock time = clock != null ? clock
                        : new EncryptedUpstream.Clock() {
                            @Override
                            public long millis() {
                                return System.currentTimeMillis();
                            }
                        };
                upstream = new EncryptedUpstream(transport, addr,
                        upstreamPort(addr), loop, source, time,
                        UPSTREAM_TIMEOUT_MS);
                upstream.setMetrics(metrics);
                encryptedUpstreams.put(key, upstream);
            }
            return upstream;
        }
    }

    private void tryUpstreamServer(int index, DnsMessage originalQuery,
                                   DnsMessage upstreamQuery, byte[] queryData,
                                   int upstreamId, SelectorLoop loop,
                                   DnsQueryCallback callback) {
        if (index >= upstreamServers.size()) {
            LOGGER.fine(L10N.getString("err.upstream_failed"));
            callback.onResponse(null);
            return;
        }
        new UpstreamAttempt(index, originalQuery, upstreamQuery, queryData,
                upstreamId, loop, callback).start();
    }

    /**
     * One asynchronous attempt to resolve a query against a single
     * upstream server over UDP (RFC 1035 section 4.2.1), with a
     * timeout and automatic fallback to the next configured server.
     * A truncated response (TC bit) triggers a {@link TcpRetry} to the
     * same server before this attempt is considered complete.
     */
    private final class UpstreamAttempt implements ProtocolHandler {

        private final int index;
        private final InetSocketAddress upstream;
        private final DnsMessage originalQuery;
        private final DnsMessage upstreamQuery;
        private final byte[] queryData;
        private final int upstreamId;
        private final SelectorLoop loop;
        private final DnsQueryCallback callback;
        private final long startNanos;

        private Endpoint endpoint;
        private TimerHandle timeoutTimer;
        private boolean done;

        UpstreamAttempt(int index, DnsMessage originalQuery, DnsMessage upstreamQuery,
                        byte[] queryData, int upstreamId, SelectorLoop loop,
                        DnsQueryCallback callback) {
            this.index = index;
            this.upstream = upstreamServers.get(index);
            this.originalQuery = originalQuery;
            this.upstreamQuery = upstreamQuery;
            this.queryData = queryData;
            this.upstreamId = upstreamId;
            this.loop = loop;
            this.callback = callback;
            this.startNanos = System.nanoTime();
        }

        void start() {
            if (transport != Transport.UDP) {
                encryptedUpstreamFor(index, loop).query(queryData,
                        upstreamQuery.getQuestions(),
                        new EncryptedUpstream.Result() {
                            @Override
                            public void onResult(DnsMessage response) {
                                if (done) {
                                    return;
                                }
                                if (response == null) {
                                    fail("err.upstream", null);
                                    return;
                                }
                                done = true;
                                succeed(response);
                            }
                        });
                return;
            }
            try {
                upstreamUdpFactory.connect(
                        gumdrop, upstream.getAddress(), upstream.getPort(), this, loop);
            } catch (IOException e) {
                fail("err.upstream", e);
            }
        }

        @Override
        public void connected(Endpoint ep) {
            this.endpoint = ep;
            ep.send(ByteBuffer.wrap(queryData));
            timeoutTimer = ep.scheduleTimer(UPSTREAM_TIMEOUT_MS, new Runnable() {
                @Override
                public void run() {
                    fail("err.timeout_upstream", null);
                }
            });
        }

        // RFC 5452 section 9.1's source-address check is enforced by
        // the OS here rather than in application code: this endpoint's
        // channel is connect()-ed to exactly one peer (see
        // UdpTransportFactory.connect), so the kernel already discards
        // any datagram not from that address:port before it ever
        // reaches receive().
        @Override
        public void receive(ByteBuffer data) {
            if (done) {
                return;
            }
            DnsMessage response;
            try {
                response = DnsMessage.parse(data);
            } catch (DnsFormatException e) {
                fail("err.upstream_malformed", e);
                return;
            }

            // RFC 5452: verify response ID matches the query to
            // prevent blind spoofing attacks.
            if (response.getId() != upstreamId) {
                failWarn("warn.upstream_id_mismatch",
                        upstream, upstreamId, response.getId());
                return;
            }
            // RFC 1035 section 4.1.1: QR bit must be set in a response.
            if (!response.isResponse()) {
                failWarn("warn.upstream_not_response", upstream);
                return;
            }
            // RFC 5452 section 9.1: question section must echo the query.
            if (!response.getQuestions().equals(upstreamQuery.getQuestions())) {
                failWarn("warn.upstream_question_mismatch", upstream);
                return;
            }

            done = true;
            cancelTimer();
            endpoint.close();

            // RFC 1035 section 4.2.1: if response is truncated, retry
            // the same query over TCP to get the full answer.
            if (response.isTruncated()) {
                if (LOGGER.isLoggable(Level.FINE)) {
                    LOGGER.fine(MessageFormat.format(
                            L10N.getString("fine.upstream_truncated_retry_tcp"), upstream));
                }
                final DnsMessage udpResponse = response;
                new TcpRetry(upstream, queryData, upstreamId, loop,
                        new TcpRetryCallback() {
                            @Override
                            public void onResult(DnsMessage tcpResponse) {
                                succeed(tcpResponse != null ? tcpResponse : udpResponse);
                            }
                        }).start();
                return;
            }
            succeed(response);
        }

        @Override
        public void disconnected() {
            fail("err.upstream", null);
        }

        @Override
        public void securityEstablished(SecurityInfo info) {
        }

        @Override
        public void error(Exception cause) {
            fail("err.upstream", cause);
        }

        private String upstreamLabel() {
            return upstream.getHostString() + ":" + upstream.getPort();
        }

        private String transportLabel() {
            return transport.name().toLowerCase(java.util.Locale.ROOT);
        }

        private void succeed(DnsMessage response) {
            if (metrics != null) {
                double durationMs = (System.nanoTime() - startNanos) / 1_000_000.0;
                metrics.upstreamQuery(upstreamLabel(), transportLabel(), durationMs);
            }
            DnsMessage finalResponse = new DnsMessage(
                    originalQuery.getId(),
                    response.getFlags(),
                    response.getQuestions(),
                    response.getAnswers(),
                    response.getAuthorities(),
                    response.getAdditionals()
            );
            if (LOGGER.isLoggable(Level.FINE)) {
                String message = MessageFormat.format(
                        L10N.getString("debug.upstream_response"),
                        upstream, finalResponse);
                LOGGER.fine(message);
            }
            callback.onResponse(finalResponse);
        }

        private void failWarn(String key, Object... args) {
            if (done) {
                return;
            }
            done = true;
            cancelTimer();
            if (endpoint != null) {
                endpoint.close();
            }
            if (metrics != null) {
                metrics.upstreamFailure(upstreamLabel(), transportLabel());
            }
            LOGGER.warning(MessageFormat.format(L10N.getString(key), args));
            next();
        }

        private void fail(String key, Exception cause) {
            if (done) {
                return;
            }
            done = true;
            cancelTimer();
            if (endpoint != null) {
                endpoint.close();
            }
            if (metrics != null) {
                metrics.upstreamFailure(upstreamLabel(), transportLabel());
            }
            String msg = MessageFormat.format(L10N.getString(key), upstream);
            if (cause != null) {
                LOGGER.log(Level.FINE, msg, cause);
            } else {
                LOGGER.log(Level.FINE, msg);
            }
            next();
        }

        private void cancelTimer() {
            if (timeoutTimer != null) {
                timeoutTimer.cancel();
            }
        }

        private void next() {
            tryUpstreamServer(index + 1, originalQuery, upstreamQuery,
                    queryData, upstreamId, loop, callback);
        }
    }

    private interface TcpRetryCallback {
        /**
         * @param response the TCP response, or null if the fallback
         *                 failed for any reason (the caller falls back
         *                 to the truncated UDP response it already has)
         */
        void onResult(DnsMessage response);
    }

    /**
     * RFC 1035 section 4.2.1/4.2.2: retries a query over TCP when the
     * UDP response was truncated (TC bit set), using the same 2-byte
     * length-prefixed framing as DNS-over-TCP.
     */
    private final class TcpRetry implements ProtocolHandler {

        private final InetSocketAddress upstream;
        private final byte[] queryData;
        private final int expectedId;
        private final SelectorLoop loop;
        private final TcpRetryCallback resultCallback;

        private Endpoint endpoint;
        private TimerHandle timeoutTimer;
        private boolean done;
        private ByteBuffer accumulator = ByteBuffer.allocate(512);

        TcpRetry(InetSocketAddress upstream, byte[] queryData, int expectedId,
                SelectorLoop loop, TcpRetryCallback resultCallback) {
            this.upstream = upstream;
            this.queryData = queryData;
            this.expectedId = expectedId;
            this.loop = loop;
            this.resultCallback = resultCallback;
            this.accumulator.flip();
        }

        void start() {
            try {
                upstreamTcpFactory.connect(
                        gumdrop, upstream.getAddress(), upstream.getPort(), this, loop);
            } catch (IOException e) {
                finish(null, "TCP fallback to " + upstream + " failed", e);
            }
        }

        @Override
        public void connected(Endpoint ep) {
            this.endpoint = ep;
            int length = queryData.length;
            ByteBuffer frame = ByteBuffer.allocate(TCP_LENGTH_PREFIX_SIZE + length);
            frame.put((byte) ((length >> 8) & 0xFF));
            frame.put((byte) (length & 0xFF));
            frame.put(queryData);
            frame.flip();
            ep.send(frame);
            timeoutTimer = ep.scheduleTimer(UPSTREAM_TIMEOUT_MS, new Runnable() {
                @Override
                public void run() {
                    finish(null, "TCP fallback to " + upstream + " timed out", null);
                }
            });
        }

        @Override
        public void receive(ByteBuffer data) {
            if (done) {
                return;
            }
            appendToAccumulator(data);
            if (accumulator.remaining() < TCP_LENGTH_PREFIX_SIZE) {
                return;
            }
            accumulator.mark();
            int messageLength = ((accumulator.get() & 0xFF) << 8)
                    | (accumulator.get() & 0xFF);
            if (messageLength <= 0 || messageLength > MAX_TCP_MESSAGE_SIZE) {
                finish(null, "TCP fallback to " + upstream
                        + " sent an invalid message length: " + messageLength, null);
                return;
            }
            if (accumulator.remaining() < messageLength) {
                accumulator.reset();
                return;
            }
            byte[] respData = new byte[messageLength];
            accumulator.get(respData);
            try {
                DnsMessage response = DnsMessage.parse(ByteBuffer.wrap(respData));
                if (response.getId() != expectedId) {
                    finish(null, "TCP fallback to " + upstream
                            + " returned a mismatched response ID", null);
                    return;
                }
                finish(response, null, null);
            } catch (DnsFormatException e) {
                finish(null, "TCP fallback to " + upstream
                        + " returned a malformed response", e);
            }
        }

        @Override
        public void disconnected() {
            finish(null, "TCP fallback to " + upstream + " closed unexpectedly", null);
        }

        @Override
        public void securityEstablished(SecurityInfo info) {
        }

        @Override
        public void error(Exception cause) {
            finish(null, "TCP fallback to " + upstream + " failed", cause);
        }

        private void appendToAccumulator(ByteBuffer data) {
            int needed = accumulator.remaining() + data.remaining();
            if (needed > accumulator.capacity()) {
                ByteBuffer bigger = ByteBuffer.allocate(
                        Math.max(needed, accumulator.capacity() * 2));
                bigger.put(accumulator);
                bigger.put(data);
                bigger.flip();
                accumulator = bigger;
            } else {
                accumulator.compact();
                accumulator.put(data);
                accumulator.flip();
            }
        }

        private void finish(DnsMessage response, String logMessage, Exception cause) {
            if (done) {
                return;
            }
            done = true;
            if (timeoutTimer != null) {
                timeoutTimer.cancel();
            }
            if (endpoint != null) {
                endpoint.close();
            }
            if (logMessage != null) {
                if (cause != null) {
                    LOGGER.log(Level.FINE, logMessage, cause);
                } else {
                    LOGGER.fine(logMessage);
                }
            }
            resultCallback.onResult(response);
        }
    }

    private static boolean hasExplicitPort(String address) {
        if (address.startsWith("[")) {
            int bracketEnd = address.indexOf(']');
            return bracketEnd > 0 && address.length() > bracketEnd + 2
                    && address.charAt(bracketEnd + 1) == ':';
        }
        return address.indexOf(':') >= 0 && address.indexOf("::") < 0;
    }

    /**
     * The port to use for an upstream: as configured, or for an upstream
     * given without one, 53 for plain DNS and 853 for DoT and DoQ.
     */
    private int upstreamPort(InetSocketAddress addr) {
        if (transport != Transport.UDP && implicitPorts.contains(addr)) {
            return DEFAULT_ENCRYPTED_PORT;
        }
        return addr.getPort();
    }

    private static InetSocketAddress parseAddress(String address,
                                                  int defaultPort)
            throws Exception {
        int port = defaultPort;
        String host = address;

        if (address.startsWith("[")) {
            int bracketEnd = address.indexOf(']');
            if (bracketEnd > 0) {
                host = address.substring(1, bracketEnd);
                if (address.length() > bracketEnd + 2
                        && address.charAt(bracketEnd + 1) == ':') {
                    port = Integer.parseInt(
                            address.substring(bracketEnd + 2));
                }
            }
        } else if (address.indexOf(':') >= 0
                && address.indexOf("::") < 0) {
            int colonIdx = address.lastIndexOf(':');
            host = address.substring(0, colonIdx);
            port = Integer.parseInt(
                    address.substring(colonIdx + 1));
        }

        InetAddress inetAddr = InetAddress.getByName(host);
        return new InetSocketAddress(inetAddr, port);
    }

    private void loadSystemResolvers() {
        Path resolvConf = Paths.get("/etc/resolv.conf");
        if (Files.exists(resolvConf)) {
            try {
                BufferedReader reader = new BufferedReader(
                        new FileReader(resolvConf.toFile()));
                try {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        line = line.trim();
                        if (line.startsWith("nameserver ")) {
                            String server = line.substring(11).trim();
                            try {
                                InetSocketAddress addr =
                                        parseAddress(server,
                                                DEFAULT_PORT);
                                upstreamServers.add(addr);
                                if (LOGGER.isLoggable(Level.FINE)) {
                                    String msg = MessageFormat.format(
                                            L10N.getString(
                                                    "debug.added_system_resolver"),
                                            addr);
                                    LOGGER.fine(msg);
                                }
                            } catch (Exception e) {
                                LOGGER.log(Level.FINE, MessageFormat.format(
                                        L10N.getString(
                                                "debug.skip_invalid_resolver"),
                                        server), e);
                            }
                        }
                    }
                } finally {
                    reader.close();
                }
            } catch (IOException e) {
                LOGGER.log(Level.FINE,
                        L10N.getString("err.read_resolv_conf"), e);
            }
        }

    }

    public static final class Builder {
        private final UpstreamRelayHandler handler = new UpstreamRelayHandler();

        public Builder upstreamServers(String servers) {
            handler.setUpstreamServers(servers);
            return this;
        }

        public Builder useSystemResolvers(boolean use) {
            handler.setUseSystemResolvers(use);
            return this;
        }

        public Builder cacheEnabled(boolean enabled) {
            handler.setCacheEnabled(enabled);
            return this;
        }

        /**
         * Sets the most answers the relay's cache holds. When it is full,
         * each new answer displaces the cached one nearest its expiry. The
         * default is {@value DnsCache#DEFAULT_MAX_ENTRIES}; 0 disables the
         * cache, as {@link #cacheEnabled cacheEnabled(false)} does.
         *
         * @param maxEntries the bound; 0 for no cache
         * @return this builder
         * @throws IllegalArgumentException if negative
         */
        public Builder cacheMaxEntries(int maxEntries) {
            if (maxEntries < 0) {
                throw new IllegalArgumentException("negative cache size: " + maxEntries);
            }
            handler.setCacheMaxEntries(maxEntries);
            return this;
        }

        public Builder serveStaleEnabled(boolean enabled) {
            handler.setServeStaleEnabled(enabled);
            return this;
        }

        public Builder staleRetentionSeconds(int seconds) {
            handler.setStaleRetentionSeconds(seconds);
            return this;
        }

        public Builder staleAnswerTtl(int seconds) {
            handler.setStaleAnswerTtl(seconds);
            return this;
        }

        public Builder serveStalePolicy(ServeStalePolicy policy) {
            handler.setServeStalePolicy(policy);
            return this;
        }

        public Builder nxDomainCutPolicy(NxDomainCutPolicy policy) {
            handler.setNxDomainCutPolicy(policy);
            return this;
        }

        public Builder minimalAnyPolicy(MinimalAnyPolicy policy) {
            handler.setMinimalAnyPolicy(policy);
            return this;
        }

        public Builder aggressiveNsecEnabled(boolean enabled) {
            handler.setAggressiveNsecEnabled(enabled);
            return this;
        }

        public Builder aggressiveNsecPolicy(AggressiveNsecPolicy policy) {
            handler.setAggressiveNsecPolicy(policy);
            return this;
        }

        public Builder dnssecEnabled(boolean enabled) {
            handler.dnssecEnabled(enabled);
            return this;
        }

        public Builder trustAnchor(DnssecTrustAnchor trustAnchor) {
            handler.setTrustAnchor(trustAnchor);
            return this;
        }

        /**
         * Selects the transport used to reach the upstream servers. The
         * default is {@link Transport#UDP}. With {@link Transport#DOT} or
         * {@link Transport#DOQ} an upstream configured without a port is
         * reached on port 853.
         */
        public Builder transport(Transport transport) {
            handler.setTransport(transport);
            return this;
        }

        /**
         * Sets the TLS settings (trust material, client identity) for
         * {@link Transport#DOT} and {@link Transport#DOQ} upstreams, or
         * {@code null} for the JVM defaults.
         */
        public Builder tls(TlsConfig tls) {
            handler.setTls(tls);
            return this;
        }

        public UpstreamRelayHandler build() {
            return handler;
        }
    }
}
