/*
 * HandshakeConfig.java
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

package org.bluezoo.gumdrop.tls;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import javax.net.ssl.X509TrustManager;

import org.bluezoo.gumdrop.crypto.CryptoServices;
import org.bluezoo.gumdrop.crypto.NamedGroup;

/**
 * Configuration for one {@link HandshakeEngine} instance: role, identity,
 * trust, and negotiation preferences. Mutable, plain getters/setters --
 * built once per connection and handed to the engine's constructor, not
 * shared or reused across handshakes.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public final class HandshakeConfig {

    private final HandshakeRole role;
    private final CryptoServices crypto;
    // Under a FIPS runtime every list is filtered to FipsProfile, ECH is
    // refused and key logging is off
    private final boolean fips;

    private HandshakeMode mode = HandshakeMode.QUIC;
    private ServerCredentials serverCredentials;
    private ServerCredentialsResolver serverCredentialsResolver;
    private X509TrustManager trustManager;
    private String serverName;
    private boolean verifyHostname = true;
    private List<String> applicationProtocols = new ArrayList<String>();
    private byte[] localTransportParameters;
    private List<NamedGroup> namedGroups = defaultNamedGroups();
    /**
     * Client-only: named groups for which the initial ClientHello omits a
     * {@code key_share} entry (RFC 8446 section 4.2.8); shares are still
     * generated so HelloRetryRequest can supply them later.
     */
    private List<NamedGroup> clientOmitInitialKeyShareGroups = Collections.emptyList();
    private List<CipherSuite> cipherSuites = defaultCipherSuites();

    // Client-certificate authentication (mTLS).
    private ClientAuthPolicy clientAuthPolicy = ClientAuthPolicy.NONE;
    private X509TrustManager clientTrustManager;
    private ServerCredentials clientCredentials;

    // Session resumption / PSK / 0-RTT.
    private TicketKeys ticketKeys;
    private SessionTicket sessionTicket;
    private boolean enableEarlyData;
    private int maxEarlyDataSize = 16384;
    private boolean acceptOfferedKeyShare = true;

    // RFC 8449 record_size_limit.
    private boolean recordSizeLimitEnabled = true;
    private int recordSizeLimit = RecordSizeLimit.DEFAULT;

    // RFC 9849 Encrypted Client Hello (client: preconfigured ECHConfig).
    private boolean echEnabled;
    private EchConfig echConfig;
    /** When true, the client aborts if the server rejects ECH (RFC 9849 section 6.1.7). */
    private boolean echRequired;
    /** When true and no real ECH config is offered, send GREASE ECH (RFC 9849 section 6.2). */
    private boolean echGreaseEnabled;
    /** Client role: told the authenticated {@code retry_configs} of a rejected ECH offer. */
    private EchRetryConfigsListener echRetryConfigsListener;
    /** Server role: ECH configs and private keys for decrypting ClientHelloOuter. */
    private final List<EchServerKey> echServerKeys = new ArrayList<EchServerKey>();
    /** Server role: require clients to offer ECH (RFC 9849 section 7.3). */
    private boolean echServerRequired;
    /**
     * Server role: {@code ECHConfigList} bytes for {@code retry_configs} on
     * rejection; when null, the configs of {@link #echServerKeys} are encoded.
     */
    private byte[] echRetryConfigList;

    // RFC 8879 certificate compression.
    private boolean certificateCompressionEnabled = true;
    private List<CertificateCompressionAlgorithm> certificateCompressionAlgorithms =
            CertificateCompressor.defaultEnabledAlgorithms();
    private int maxDecompressedCertificateSize = CertificateCompressor.DEFAULT_MAX_DECOMPRESSED_SIZE;

    /**
     * TCP TLS client: offer TLS 1.2 in {@code supported_versions} alongside 1.3
     * when version {@link TlsVersion#NEGOTIATE} is in use.
     */
    private boolean offerTls12Fallback;

    private AntiReplay antiReplay;
    private TransportParameterConsistencyChecker transportParameterConsistencyChecker = PERMISSIVE_CHECKER;
    private int earlyDataFreshnessMs = 10000;

    /** DTLS 1.3 server-only HelloRetryRequest cookie hook (RFC 9147 section 5.2). */
    private CookieValidator cookieValidator;

    // NSS key log of this connection's secrets (null: the process default, if any).
    private KeyLog keyLog;

    private static final TransportParameterConsistencyChecker PERMISSIVE_CHECKER =
            new TransportParameterConsistencyChecker() {
                @Override
                public boolean isConsistent(byte[] remembered, byte[] current) {
                    return true;
                }
            };

    /**
     * Creates a configuration for one side of a handshake.
     *
     * @param role client or server
     * @param crypto the services every cipher, digest, signature, key
     *        exchange and random value of handshakes under this
     *        configuration comes from: the runtime's own
     */
    public HandshakeConfig(HandshakeRole role, CryptoServices crypto) {
        if (crypto == null) {
            throw new NullPointerException("crypto");
        }
        this.role = role;
        this.crypto = crypto;
        this.fips = crypto.getProvider() != null;
        if (fips) {
            cipherSuites = FipsProfile.filterSuites(cipherSuites);
            namedGroups = FipsProfile.filterGroups(namedGroups, crypto.isFipsHybridKeyExchangeAllowed());
        }
    }

    /**
     * Returns the services handshakes under this configuration draw
     * their cryptography from.
     *
     * @return the services
     */
    public CryptoServices getCrypto() {
        return crypto;
    }

    /**
     * Whether this configuration belongs to a runtime in FIPS mode, and so
     * is held to the approved profile: AES-GCM suites, NIST curves, no
     * Ed25519 or ML-DSA, no Encrypted Client Hello and no key logging.
     *
     * @return true under a FIPS runtime
     */
    boolean isFipsMode() {
        return fips;
    }

    /**
     * Returns this configuration's role.
     *
     * @return client or server
     */
    public HandshakeRole getRole() {
        return role;
    }

    /**
     * Returns the transport this handshake's bytes are bound to. Defaults
     * to {@link HandshakeMode#QUIC}.
     *
     * @return the handshake mode
     */
    public HandshakeMode getMode() {
        return mode;
    }

    /**
     * Sets the transport this handshake's bytes are bound to.
     *
     * @param mode the handshake mode
     */
    public void setMode(HandshakeMode mode) {
        this.mode = mode;
    }

    /**
     * Returns the server's identity (certificate chain and private key).
     * Server role only. Ignored in favor of
     * {@link #getServerCredentialsResolver} when that is set.
     *
     * @return the server credentials, or null if not yet set
     */
    public ServerCredentials getServerCredentials() {
        return serverCredentials;
    }

    /**
     * Sets the server's identity. Server role only.
     *
     * @param serverCredentials the server credentials
     */
    public void setServerCredentials(ServerCredentials serverCredentials) {
        this.serverCredentials = serverCredentials;
    }

    /**
     * Returns the SNI-based server credential resolver. Server role only.
     * When set, takes priority over {@link #getServerCredentials}'s fixed
     * value with no fallback to it.
     *
     * @return the resolver, or null to always use {@link #getServerCredentials}
     */
    public ServerCredentialsResolver getServerCredentialsResolver() {
        return serverCredentialsResolver;
    }

    /**
     * Sets the SNI-based server credential resolver. Server role only.
     *
     * @param serverCredentialsResolver the resolver, or null to always
     *        use {@link #getServerCredentials}
     */
    public void setServerCredentialsResolver(ServerCredentialsResolver serverCredentialsResolver) {
        this.serverCredentialsResolver = serverCredentialsResolver;
    }

    /**
     * Returns the client-certificate authentication policy. Server role
     * only. Defaults to {@link ClientAuthPolicy#NONE}.
     *
     * @return the client authentication policy
     */
    public ClientAuthPolicy getClientAuthPolicy() {
        return clientAuthPolicy;
    }

    /**
     * Sets the client-certificate authentication policy. Server role only.
     *
     * @param clientAuthPolicy the client authentication policy
     */
    public void setClientAuthPolicy(ClientAuthPolicy clientAuthPolicy) {
        this.clientAuthPolicy = (clientAuthPolicy != null) ? clientAuthPolicy : ClientAuthPolicy.NONE;
    }

    /**
     * Returns the trust manager used to verify the client's certificate
     * chain. Server role only, consulted only when
     * {@link #getClientAuthPolicy} isn't {@link ClientAuthPolicy#NONE}.
     *
     * @return the client trust manager, or null if not set
     */
    public X509TrustManager getClientTrustManager() {
        return clientTrustManager;
    }

    /**
     * Sets the trust manager used to verify the client's certificate
     * chain. Server role only.
     *
     * @param clientTrustManager the client trust manager
     */
    public void setClientTrustManager(X509TrustManager clientTrustManager) {
        this.clientTrustManager = clientTrustManager;
    }

    /**
     * Returns the certificate chain and private key to present when the
     * server requests client authentication. Client role only. Null
     * responds with an empty certificate list (RFC 8446 section 4.4.2
     * permits this) -- the handshake still proceeds unless the server
     * enforces {@link ClientAuthPolicy#REQUIRE}.
     *
     * @return the client's own credentials, or null to present none
     */
    public ServerCredentials getClientCredentials() {
        return clientCredentials;
    }

    /**
     * Sets the certificate chain and private key to present when the
     * server requests client authentication. Client role only.
     *
     * @param clientCredentials the client's own credentials, or null to present none
     */
    public void setClientCredentials(ServerCredentials clientCredentials) {
        this.clientCredentials = clientCredentials;
    }

    /**
     * Returns the trust manager used to verify the peer's certificate
     * chain. Client role only, for verifying the server's certificate.
     *
     * @return the trust manager, or null if not yet set
     */
    public X509TrustManager getTrustManager() {
        return trustManager;
    }

    /**
     * Sets the trust manager used to verify the peer's certificate
     * chain. Client role only.
     *
     * @param trustManager the trust manager
     */
    public void setTrustManager(X509TrustManager trustManager) {
        this.trustManager = trustManager;
    }

    /**
     * Returns the expected server hostname, sent as SNI and checked
     * against the server's certificate. Client role only.
     *
     * @return the server name, or null if not yet set
     */
    public String getServerName() {
        return serverName;
    }

    /**
     * Sets the expected server hostname. Client role only.
     *
     * @param serverName the server name
     */
    public void setServerName(String serverName) {
        this.serverName = serverName;
    }

    /**
     * Returns whether the server certificate's subject alternative names
     * are checked against {@link #getServerName}. Defaults to true.
     * Independent of whether a server name is sent as SNI at all --
     * disabling this skips only the identity check, not trust chain
     * verification, and not the SNI extension itself.
     *
     * @return true if hostname verification is enabled
     */
    public boolean isVerifyHostname() {
        return verifyHostname;
    }

    /**
     * Sets whether the server certificate's subject alternative names are
     * checked against {@link #getServerName}. Client role only.
     *
     * @param verifyHostname false to accept any hostname/certificate pairing
     */
    public void setVerifyHostname(boolean verifyHostname) {
        this.verifyHostname = verifyHostname;
    }

    /**
     * Returns the ALPN protocol names to offer (client) or accept
     * (server), in preference order.
     *
     * @return the application protocol names
     */
    public List<String> getApplicationProtocols() {
        return applicationProtocols;
    }

    /**
     * Sets the ALPN protocol names to offer or accept, in preference
     * order.
     *
     * @param applicationProtocols the application protocol names
     */
    public void setApplicationProtocols(List<String> applicationProtocols) {
        this.applicationProtocols = applicationProtocols;
    }

    /**
     * Returns this side's QUIC {@code transport_parameters} extension
     * payload (RFC 9000 section 18), to be sent to the peer. Opaque to
     * this engine -- it only carries these bytes on the wire and reports
     * the peer's own bytes back via
     * {@link TlsEventSink#peerTransportParameters}.
     *
     * @return the local transport parameters bytes
     */
    public byte[] getLocalTransportParameters() {
        return localTransportParameters;
    }

    /**
     * Sets this side's QUIC transport parameters bytes.
     *
     * @param localTransportParameters the local transport parameters bytes
     */
    public void setLocalTransportParameters(byte[] localTransportParameters) {
        this.localTransportParameters = localTransportParameters;
    }

    /**
     * Returns the key-exchange groups to offer/accept, in preference
     * order. Defaults to every group {@link NamedGroup} defines, hybrid
     * PQC group first.
     *
     * @return the named groups
     */
    public List<NamedGroup> getNamedGroups() {
        return namedGroups;
    }

    /**
     * Whether a server answers with a group the client sent a key share
     * for, in its own order of preference among those, before it asks for a
     * share of its most preferred group with a HelloRetryRequest. On by
     * default: a retry costs a round trip and ends 0-RTT, and a preference
     * for a group the client sent no share for (the 384-bit hybrid, which
     * browsers do not send) would otherwise cost every such client one. Off,
     * the retry is what that preference costs, the usual TLS 1.3 behaviour.
     *
     * @return true to use an offered share when one is acceptable
     */
    public boolean isAcceptOfferedKeyShare() {
        return acceptOfferedKeyShare;
    }

    /**
     * Sets whether a server accepts a group the client offered a key share
     * for, rather than sending a HelloRetryRequest for a more preferred one.
     *
     * @param acceptOfferedKeyShare true to accept an offered share
     */
    public void setAcceptOfferedKeyShare(boolean acceptOfferedKeyShare) {
        this.acceptOfferedKeyShare = acceptOfferedKeyShare;
    }

    /**
     * Sets the key-exchange groups to offer/accept, in preference order.
     * Under a FIPS runtime, groups outside the approved profile are
     * dropped from the list.
     *
     * @param namedGroups the named groups
     * @throws IllegalArgumentException under a FIPS runtime, if no group in
     *         the list is in the approved profile
     */
    public void setNamedGroups(List<NamedGroup> namedGroups) {
        if (fips) {
            List<NamedGroup> permitted = FipsProfile.filterGroups(namedGroups,
                    crypto.isFipsHybridKeyExchangeAllowed());
            if (permitted.isEmpty()) {
                throw new IllegalArgumentException("No named group in " + namedGroups
                        + " is permitted in FIPS mode");
            }
            namedGroups = permitted;
        }
        this.namedGroups = namedGroups;
    }

    /**
     * Returns the groups a client sends a key share for in its first
     * ClientHello, in preference order. Every configured group is still
     * advertised in {@code supported_groups}; a share is the expensive part,
     * and ML-KEM shares make the message large, so a client sends one for
     * the hybrid every browser sends ({@code X25519MLKEM768}) and for
     * {@code secp384r1}, which nearly every server accepts (or, if it has no
     * {@code X25519MLKEM768}, for the first other hybrid it lists), and generates
     * another only if the server asks for it with a HelloRetryRequest. A
     * client configured with neither of those sends a share for every
     * configured group, and the groups from
     * {@link #getClientOmitInitialKeyShareGroups()} are left out.
     *
     * @return the groups to send a key share for first
     */
    public List<NamedGroup> getClientInitialKeyShareGroups() {
        List<NamedGroup> shares = new ArrayList<NamedGroup>();
        boolean browserHybrid = namedGroups.contains(NamedGroup.X25519_MLKEM768);
        boolean otherHybrid = false;
        for (int i = 0; i < namedGroups.size(); i++) {
            NamedGroup group = namedGroups.get(i);
            if (group == NamedGroup.X25519_MLKEM768 || group == NamedGroup.SECP384R1) {
                shares.add(group);
            } else if (!browserHybrid && !otherHybrid && group.isHybrid()) {
                // Without the browsers' hybrid (a FIPS runtime has none),
                // the first hybrid it does have is the one to start with.
                shares.add(group);
                otherHybrid = true;
            }
        }
        if (shares.isEmpty()) {
            shares.addAll(namedGroups);
        }
        shares.removeAll(clientOmitInitialKeyShareGroups);
        return shares;
    }

    /**
     * Returns groups omitted from the initial ClientHello {@code key_share}
     * extension (client role only).
     */
    public List<NamedGroup> getClientOmitInitialKeyShareGroups() {
        return clientOmitInitialKeyShareGroups;
    }

    /**
     * Omits {@code key_share} entries for the given groups on the first
     * ClientHello only; HelloRetryRequest follow-ups still send the share.
     *
     * @param groups groups to omit initially, or null/empty for none
     */
    public void setClientOmitInitialKeyShareGroups(List<NamedGroup> groups) {
        if (groups == null || groups.isEmpty()) {
            this.clientOmitInitialKeyShareGroups = Collections.emptyList();
        } else {
            this.clientOmitInitialKeyShareGroups = new ArrayList<NamedGroup>(groups);
        }
    }

    /**
     * Returns the cipher suites to offer/accept, in preference order.
     *
     * @return the cipher suites
     */
    public List<CipherSuite> getCipherSuites() {
        return cipherSuites;
    }

    /**
     * Sets the cipher suites to offer/accept, in preference order. Under a
     * FIPS runtime, suites outside the approved profile are dropped from
     * the list.
     *
     * @param cipherSuites the cipher suites
     * @throws IllegalArgumentException under a FIPS runtime, if no suite in
     *         the list is in the approved profile
     */
    public void setCipherSuites(List<CipherSuite> cipherSuites) {
        if (fips) {
            List<CipherSuite> permitted = FipsProfile.filterSuites(cipherSuites);
            if (permitted.isEmpty()) {
                throw new IllegalArgumentException("No cipher suite in " + cipherSuites
                        + " is permitted in FIPS mode");
            }
            cipherSuites = permitted;
        }
        this.cipherSuites = cipherSuites;
    }

    /**
     * Returns the server's session-ticket encryption keyring. Server
     * role only. Ticket issuance is automatic -- once this is non-null,
     * every completed handshake sends a {@code NewSessionTicket}
     * immediately after the server's own {@code Finished}.
     *
     * @return the ticket keyring, or null to never issue tickets
     */
    public TicketKeys getTicketKeys() {
        return ticketKeys;
    }

    /**
     * Sets the server's session-ticket encryption keyring. Server role
     * only.
     *
     * @param ticketKeys the ticket keyring, or null to never issue tickets
     */
    public void setTicketKeys(TicketKeys ticketKeys) {
        this.ticketKeys = ticketKeys;
    }

    /**
     * Returns the session ticket to present for resumption. Client role
     * only.
     *
     * @return the session ticket, or null for a full (non-resumed) handshake
     */
    public SessionTicket getSessionTicket() {
        return sessionTicket;
    }

    /**
     * Sets the session ticket to present for resumption. Client role only.
     *
     * @param sessionTicket the session ticket, or null for a full handshake
     */
    public void setSessionTicket(SessionTicket sessionTicket) {
        this.sessionTicket = sessionTicket;
    }

    /**
     * Returns whether 0-RTT early data is offered (client, when a
     * session ticket with early-data support is presented) or accepted
     * (server). Defaults to false. Independent of ticket issuance itself --
     * a server can issue resumption tickets with
     * {@link #getMaxEarlyDataSize} of 0 while still leaving this false.
     *
     * @return true if early data is enabled
     */
    public boolean isEnableEarlyData() {
        return enableEarlyData;
    }

    /**
     * Sets whether 0-RTT early data is offered or accepted.
     *
     * @param enableEarlyData true to enable early data
     */
    public void setEnableEarlyData(boolean enableEarlyData) {
        this.enableEarlyData = enableEarlyData;
    }

    /**
     * Returns the maximum 0-RTT data size minted into new tickets, when
     * {@link #isEnableEarlyData} is true. Server role only. Defaults to
     * 16384.
     *
     * @return the maximum early data size in bytes
     */
    public int getMaxEarlyDataSize() {
        return maxEarlyDataSize;
    }

    /**
     * Sets the maximum 0-RTT data size minted into new tickets.
     *
     * @param maxEarlyDataSize the maximum early data size in bytes
     */
    public void setMaxEarlyDataSize(int maxEarlyDataSize) {
        this.maxEarlyDataSize = maxEarlyDataSize;
    }

    /**
     * Returns whether this endpoint sends the RFC 8449
     * {@code record_size_limit} extension. Defaults to true. When false,
     * the default 2^14-byte limit applies and no extension is sent.
     *
     * @return true to advertise a limit in the handshake
     */
    public boolean isRecordSizeLimitEnabled() {
        return recordSizeLimitEnabled;
    }

    /**
     * Sets whether to send {@code record_size_limit}.
     *
     * @param recordSizeLimitEnabled true to advertise a limit
     */
    public void setRecordSizeLimitEnabled(boolean recordSizeLimitEnabled) {
        this.recordSizeLimitEnabled = recordSizeLimitEnabled;
    }

    /**
     * Returns the maximum TLS plaintext record size this endpoint is willing
     * to receive, sent in {@code record_size_limit} when
     * {@link #isRecordSizeLimitEnabled()} is true. Defaults to 16384.
     *
     * @return the local record size limit in bytes
     */
    public int getRecordSizeLimit() {
        return recordSizeLimit;
    }

    /**
     * Sets the local record size limit advertised to the peer.
     *
     * @param recordSizeLimit limit in bytes (clamped to RFC 8449 bounds)
     */
    public void setRecordSizeLimit(int recordSizeLimit) {
        this.recordSizeLimit = recordSizeLimit;
    }

    /**
     * Returns whether RFC 8879 certificate compression is enabled.
     * Defaults to true.
     *
     * @return true to advertise and use certificate compression when negotiated
     */
    public boolean isCertificateCompressionEnabled() {
        if (Boolean.getBoolean("gumdrop.tls.disableCertificateCompression")) {
            return false;
        }
        return certificateCompressionEnabled;
    }

    public void setCertificateCompressionEnabled(boolean certificateCompressionEnabled) {
        this.certificateCompressionEnabled = certificateCompressionEnabled;
    }

    /**
     * Returns the certificate compression algorithms this endpoint supports,
     * in preference order (Brotli before zlib by default).
     *
     * @return enabled algorithms
     */
    public List<CertificateCompressionAlgorithm> getCertificateCompressionAlgorithms() {
        return certificateCompressionAlgorithms;
    }

    public void setCertificateCompressionAlgorithms(
            List<CertificateCompressionAlgorithm> certificateCompressionAlgorithms) {
        if (certificateCompressionAlgorithms == null) {
            throw new NullPointerException("certificateCompressionAlgorithms");
        }
        this.certificateCompressionAlgorithms = certificateCompressionAlgorithms;
    }

    /**
     * Returns the maximum decompressed Certificate message size accepted
     * from a peer. Defaults to 262144.
     *
     * @return limit in bytes
     */
    public int getMaxDecompressedCertificateSize() {
        return maxDecompressedCertificateSize;
    }

    public void setMaxDecompressedCertificateSize(int maxDecompressedCertificateSize) {
        this.maxDecompressedCertificateSize = maxDecompressedCertificateSize;
    }

    /**
     * Returns whether the TCP client offers TLS 1.2 in {@code supported_versions}
     * for version negotiation.
     *
     * @return true when TLS 1.2 is advertised alongside 1.3
     */
    public boolean isOfferTls12Fallback() {
        return offerTls12Fallback;
    }

    /**
     * Sets whether the TCP client offers TLS 1.2 in {@code supported_versions}.
     *
     * @param offerTls12Fallback true to advertise TLS 1.2 for negotiate mode
     */
    public void setOfferTls12Fallback(boolean offerTls12Fallback) {
        this.offerTls12Fallback = offerTls12Fallback;
    }

    /**
     * Returns whether the client offers Encrypted Client Hello when
     * {@link #getEchConfig()} is set. Defaults to false.
     *
     * @return true to offer ECH on the initial ClientHello
     */
    public boolean isEchEnabled() {
        return echEnabled;
    }

    /**
     * Enables or disables ECH on the client initial ClientHello.
     *
     * @param echEnabled true to offer ECH when a config is configured
     */
    public void setEchEnabled(boolean echEnabled) {
        if (echEnabled) {
            refuseEchInFipsMode();
        }
        this.echEnabled = echEnabled;
    }

    /**
     * Encrypted Client Hello encapsulates to an X25519 key (RFC 9849 with
     * the HPKE suite every published configuration uses), which is outside
     * the approved profile.
     *
     * @throws IllegalStateException under a FIPS runtime
     */
    private void refuseEchInFipsMode() {
        if (fips) {
            throw new IllegalStateException("Encrypted Client Hello is not available in FIPS mode");
        }
    }

    /**
     * Returns the preconfigured ECH configuration for client offers,
     * or null if ECH is not configured.
     *
     * @return the ECH config, or null
     */
    public EchConfig getEchConfig() {
        return echConfig;
    }

    /**
     * Sets the ECH configuration the client uses to build
     * {@code ClientHelloOuter} / {@code ClientHelloInner}.
     *
     * @param echConfig the config, or null to disable
     */
    public void setEchConfig(EchConfig echConfig) {
        if (echConfig != null) {
            refuseEchInFipsMode();
        }
        this.echConfig = echConfig;
    }

    /**
     * Returns whether the client requires ECH acceptance (RFC 9849 section 6.1.7).
     *
     * @return true to abort when the server rejects ECH
     */
    public boolean isEchRequired() {
        return echRequired;
    }

    /**
     * Sets whether the client aborts when the server rejects ECH.
     *
     * @param echRequired true to require acceptance
     */
    public void setEchRequired(boolean echRequired) {
        this.echRequired = echRequired;
    }

    /**
     * Returns whether the client sends GREASE ECH when not offering real ECH.
     *
     * @return true to grease (RFC 9849 section 6.2)
     */
    public boolean isEchGreaseEnabled() {
        return echGreaseEnabled;
    }

    /**
     * Enables GREASE {@code encrypted_client_hello} when {@link #isEchEnabled()}
     * is false or no {@link #getEchConfig()} is set.
     *
     * @param echGreaseEnabled true to send GREASE ECH
     */
    public void setEchGreaseEnabled(boolean echGreaseEnabled) {
        if (echGreaseEnabled) {
            refuseEchInFipsMode();
        }
        this.echGreaseEnabled = echGreaseEnabled;
    }

    /**
     * Returns the listener told about authenticated {@code retry_configs}.
     *
     * @return the listener, or null
     */
    public EchRetryConfigsListener getEchRetryConfigsListener() {
        return echRetryConfigsListener;
    }

    /**
     * Sets a listener for the {@code retry_configs} a server sends when it
     * rejects an ECH offer, reported once the server has authenticated for
     * the offered config's {@code public_name}.
     *
     * @param echRetryConfigsListener the listener, or null
     */
    public void setEchRetryConfigsListener(EchRetryConfigsListener echRetryConfigsListener) {
        this.echRetryConfigsListener = echRetryConfigsListener;
    }

    /**
     * Returns the server's ECH decryption keys, one per config it can open.
     *
     * @return an unmodifiable view, empty if ECH decryption is not configured
     */
    public List<EchServerKey> getEchServerKeys() {
        return Collections.unmodifiableList(echServerKeys);
    }

    /**
     * Configures server-side ECH decryption for incoming ClientHelloOuter
     * messages with exactly one config, replacing any already set.
     *
     * @param echServerConfig published config (includes {@code config_id})
     * @param echServerPrivateKey 32-byte X25519 private key matching the config
     */
    public void setEchServerKeys(EchConfig echServerConfig, byte[] echServerPrivateKey) {
        echServerKeys.clear();
        addEchServerKey(echServerConfig, echServerPrivateKey);
    }

    /**
     * Adds a config the server can decrypt for, alongside any already set.
     * A ClientHelloOuter is opened with the key of the config whose
     * {@code config_id} it names.
     *
     * @param echServerConfig published config (includes {@code config_id})
     * @param echServerPrivateKey 32-byte X25519 private key matching the config
     */
    public void addEchServerKey(EchConfig echServerConfig, byte[] echServerPrivateKey) {
        refuseEchInFipsMode();
        echServerKeys.add(new EchServerKey(echServerConfig, echServerPrivateKey));
    }

    /**
     * Returns whether the server requires clients to offer ECH (RFC 9849 section 7.3).
     *
     * @return true when a ClientHello without outer ECH is rejected
     */
    public boolean isEchServerRequired() {
        return echServerRequired;
    }

    /**
     * Sets whether the server requires ECH on every ClientHello.
     *
     * @param echServerRequired true to send {@link AlertDescription#ECH_REQUIRED}
     *        when outer ECH is absent
     */
    public void setEchServerRequired(boolean echServerRequired) {
        this.echServerRequired = echServerRequired;
    }

    /**
     * Returns the {@code ECHConfigList} sent in {@code retry_configs} when
     * the server rejects ECH, or null to derive from {@link #getEchServerKeys()}.
     *
     * @return encoded list bytes, or null
     */
    public byte[] getEchRetryConfigList() {
        return echRetryConfigList;
    }

    /**
     * Sets the {@code retry_configs} payload for ECH rejection.
     *
     * @param echRetryConfigList encoded {@code ECHConfigList}, or null for default
     */
    public void setEchRetryConfigList(byte[] echRetryConfigList) {
        this.echRetryConfigList = echRetryConfigList;
    }

    /**
     * Returns the server's 0-RTT anti-replay cache. Server role only.
     *
     * @return the anti-replay cache, or null to accept every 0-RTT attempt
     */
    public AntiReplay getAntiReplay() {
        return antiReplay;
    }

    /**
     * Sets the server's 0-RTT anti-replay cache.
     *
     * @param antiReplay the anti-replay cache, or null to accept every 0-RTT attempt
     */
    public void setAntiReplay(AntiReplay antiReplay) {
        this.antiReplay = antiReplay;
    }

    /**
     * Returns the checker enforcing RFC 9000 section 7.4.1's rule that a
     * server must not accept 0-RTT data unless its current transport
     * parameters are at least as permissive as the ones a ticket
     * remembers. Server role only. Defaults to a permissive checker that
     * always returns true.
     *
     * @return the consistency checker
     */
    public TransportParameterConsistencyChecker getTransportParameterConsistencyChecker() {
        return transportParameterConsistencyChecker;
    }

    /**
     * Sets the transport parameter consistency checker.
     *
     * @param transportParameterConsistencyChecker the checker, or null
     *        to restore the default permissive behavior
     */
    public void setTransportParameterConsistencyChecker(
            TransportParameterConsistencyChecker transportParameterConsistencyChecker) {
        this.transportParameterConsistencyChecker =
                (transportParameterConsistencyChecker != null) ? transportParameterConsistencyChecker : PERMISSIVE_CHECKER;
    }

    /**
     * Returns how fresh a resumed ticket's age must be to accept 0-RTT
     * (RFC 8446 section 8.3's small-tolerance window check) -- distinct
     * from a ticket's own multi-hour/day {@code lifetimeSeconds}, which
     * governs whether resumption is accepted at all, not just 0-RTT.
     * Server role only. Defaults to 10000 (10 seconds).
     *
     * @return the early-data freshness window, milliseconds
     */
    public int getEarlyDataFreshnessMs() {
        return earlyDataFreshnessMs;
    }

    /**
     * Sets the early-data freshness window.
     *
     * @param earlyDataFreshnessMs the freshness window, milliseconds
     */
    public void setEarlyDataFreshnessMs(int earlyDataFreshnessMs) {
        this.earlyDataFreshnessMs = earlyDataFreshnessMs;
    }

    /**
     * Returns the DTLS 1.3 cookie validator, or null if disabled.
     *
     * @return the cookie validator, or null
     */
    public CookieValidator getCookieValidator() {
        return cookieValidator;
    }

    /**
     * Sets the DTLS 1.3 cookie validator. Server role only.
     *
     * @param cookieValidator the validator, or null to disable
     */
    public void setCookieValidator(CookieValidator cookieValidator) {
        this.cookieValidator = cookieValidator;
    }

    private static List<NamedGroup> defaultNamedGroups() {
        List<NamedGroup> groups = new ArrayList<NamedGroup>();
        // 384-bit hybrid first, then the hybrid every browser offers, then
        // 384-bit curves ahead of the 256-bit ones that NIST disallows
        // for new protection after 2027. A server uses its own order among
        // the groups a client sent a share for, so listing the 384-bit
        // hybrid first costs a client that sends no share for it nothing.
        groups.add(NamedGroup.SECP384R1_MLKEM1024);
        groups.add(NamedGroup.X25519_MLKEM768);
        groups.add(NamedGroup.SECP384R1);
        groups.add(NamedGroup.X25519);
        groups.add(NamedGroup.SECP256R1);
        return groups;
    }

    private static List<CipherSuite> defaultCipherSuites() {
        List<CipherSuite> suites = new ArrayList<CipherSuite>();
        // AES-GCM first: hardware-accelerated and constant-time on the
        // processors servers run on, and cheaper for both ends than
        // ChaCha20-Poly1305, which stays available for a peer that prefers
        // or only offers it. The same order as the JDK.
        suites.add(CipherSuite.TLS_AES_256_GCM_SHA384);
        suites.add(CipherSuite.TLS_AES_128_GCM_SHA256);
        suites.add(CipherSuite.TLS_CHACHA20_POLY1305_SHA256);
        return suites;
    }


    /**
     * Returns the key log this connection's secrets are reported to, or
     * null to use {@link KeyLog#getDefault} (which may itself be null).
     */
    public KeyLog getKeyLog() {
        return keyLog;
    }

    /**
     * Sets the key log this connection's secrets are reported to; null
     * falls back to {@link KeyLog#getDefault}. Under a FIPS runtime
     * nothing is ever logged, whatever is set here or as the default.
     *
     * @param keyLog the key log
     */
    public void setKeyLog(KeyLog keyLog) {
        this.keyLog = keyLog;
    }

    /**
     * The key log actually in effect: this configuration's, else the
     * process default, else null for no logging.
     */
    KeyLog resolvedKeyLog() {
        if (fips) {
            return null;
        }
        KeyLog log = keyLog;
        return log != null ? log : KeyLog.getDefault();
    }

}
