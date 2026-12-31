/*
 * QuicTransportFactory.java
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

package org.bluezoo.gumdrop.quic;

import org.bluezoo.util.ByteArrays;
import java.util.Set;
import java.util.LinkedHashSet;
import java.util.Collections;
import java.util.ArrayList;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.io.UncheckedIOException;
import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.StandardProtocolFamily;
import java.net.SocketOption;
import java.net.StandardSocketOptions;
import java.nio.channels.DatagramChannel;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.text.MessageFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.ResourceBundle;
import java.util.logging.Level;
import java.util.logging.Logger;

import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

import org.bluezoo.gumdrop.Listener;
import org.bluezoo.gumdrop.ProtocolHandler;
import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.StreamAcceptHandler;
import org.bluezoo.gumdrop.TransportFactory;
import org.bluezoo.gumdrop.crypto.CryptoServices;
import org.bluezoo.gumdrop.quic.recovery.CongestionAlgorithm;
import org.bluezoo.gumdrop.quic.cid.QuicLbConfig;
import org.bluezoo.gumdrop.quic.cid.StatelessResetToken;
import org.bluezoo.gumdrop.quic.packet.AckFrequencyDraft;
import org.bluezoo.gumdrop.quic.packet.QuicVersion;
import org.bluezoo.gumdrop.quic.packet.TransportParameters;
import org.bluezoo.gumdrop.quic.tls.PemCredentials;
import org.bluezoo.gumdrop.tls.ClientAuthPolicy;
import org.bluezoo.gumdrop.tls.EchConfig;
import org.bluezoo.gumdrop.tls.EchDeployment;
import org.bluezoo.gumdrop.tls.HandshakeConfig;
import org.bluezoo.gumdrop.tls.ServerCredentials;
import org.bluezoo.gumdrop.tls.ServerCredentialsResolver;
import org.bluezoo.gumdrop.tls.TicketKeys;
import org.bluezoo.gumdrop.util.PinnedCertTrustManager;
import org.bluezoo.gumdrop.util.SniCredentialsResolver;
import org.bluezoo.gumdrop.util.TlsUtils;
import org.bluezoo.gumdrop.util.Tokens;

/**
 * Configuration and bootstrap for QUIC transports.
 *
 * <p>Translates listener credential configuration (Java keystore or PEM
 * cert/key files, plus optional CA/trust material) into
 * {@link ServerCredentials} and an {@link X509TrustManager}, and
 * flow-control/idle-timeout limits into a
 * {@link TransportParameters} instance shared by every connection this
 * factory's engines create.
 *
 * <p>{@link #setCipherSuites} and {@link #setNamedGroups} (both
 * inherited from {@link TransportFactory}) are both consulted, filtered
 * through what gumdrop's own TLS engine and AEAD layer actually support
 * (see {@code org.bluezoo.gumdrop.quic.tls.QuicCipherSuites}) rather than
 * failing outright on an unsupported request: an unrecognised or
 * unimplemented cipher suite or named group is dropped from the
 * configured list (falling back to gumdrop's full default list, with a
 * logged warning, only if nothing configured survives filtering).
 * The named-group list is what a client offers and what a server
 * accepts, each in its own preference order: a server negotiates the
 * first group in its list that the client also supports.
 * {@link #setCongestionControl} chooses CUBIC (the default), NewReno or
 * BBR for every connection the factory creates.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class QuicTransportFactory extends TransportFactory {

    private static final Logger LOGGER = Logger.getLogger(QuicTransportFactory.class.getName());
    private static final ResourceBundle L10N =
            ResourceBundle.getBundle("org.bluezoo.gumdrop.quic.L10N");

    private static final long DEFAULT_MAX_IDLE_TIMEOUT = 30000;
    private static final long DEFAULT_MAX_DATA = 10_000_000;
    private static final long DEFAULT_MAX_STREAM_DATA = 1_000_000;
    private static final long DEFAULT_STREAM_RECEIVE_WINDOW_CEILING = 16_000_000;
    private static final int DEFAULT_SOCKET_BUFFER_SIZE = 4_000_000;
    private static final long DEFAULT_CONNECTION_RECEIVE_WINDOW_CEILING = 24_000_000;
    private static final long DEFAULT_MAX_STREAMS_BIDI = 100;
    private static final long DEFAULT_MAX_STREAMS_UNI = 100;
    private static final long DEFAULT_MAX_DATAGRAM_FRAME_SIZE =
            TransportParameters.DEFAULT_MAX_UDP_PAYLOAD_SIZE;

    /** NewReno congestion control (RFC 9002 section 7). */
    public static final int CC_RENO = 0;
    /** CUBIC congestion control (RFC 9438), the default. */
    public static final int CC_CUBIC = 1;
    /** BBRv3 congestion control (draft-ietf-ccwg-bbr-07). */
    public static final int CC_BBR = 2;

    private String applicationProtocols;
    private Path caFile;
    private boolean verifyPeer = true;
    private boolean verifyHostname = true;
    private boolean earlyDataEnabled;
    private boolean ackFrequencyEnabled = true;
    private long maxIdleTimeout = DEFAULT_MAX_IDLE_TIMEOUT;
    private long maxData = DEFAULT_MAX_DATA;
    private long maxStreamDataBidiLocal = DEFAULT_MAX_STREAM_DATA;
    private long maxStreamDataBidiRemote = DEFAULT_MAX_STREAM_DATA;
    private long maxStreamDataUni = DEFAULT_MAX_STREAM_DATA;
    private long maxStreamsBidi = DEFAULT_MAX_STREAMS_BIDI;
    private long maxStreamsUni = DEFAULT_MAX_STREAMS_UNI;
    private long maxDatagramFrameSize = DEFAULT_MAX_DATAGRAM_FRAME_SIZE;
    private int congestionControl = CC_CUBIC;
    private int socketBufferSize = DEFAULT_SOCKET_BUFFER_SIZE;
    private long streamReceiveWindowCeiling = DEFAULT_STREAM_RECEIVE_WINDOW_CEILING;
    private long connectionReceiveWindowCeiling = DEFAULT_CONNECTION_RECEIVE_WINDOW_CEILING;

    private ServerCredentials serverCredentials;
    private ServerCredentialsResolver serverCredentialsResolver;
    private Map<String, String> sniHostnameToAlias;
    private String sniDefaultAlias;
    private boolean needClientAuth;
    private X509TrustManager explicitTrustManager;
    private X509TrustManager trustManager;
    private static final int ADDRESS_TOKEN_KEY_LENGTH = 32;

    // shared, since a client makes a factory for each connection
    private static final QuicTokenStore SHARED_TOKENS = new InMemoryQuicTokenStore(256);

    /** How many unvalidated connections turn Retry on; see {@link #setRetryStaleLimit}. */
    public static final int DEFAULT_RETRY_STALE_LIMIT = 32;
    /** How old an unvalidated connection must be to count; see {@link #setRetryStaleAfterMs}. */
    public static final long DEFAULT_RETRY_STALE_AFTER_MS = 3000L;
    /** How long Retry stays on once it was; see {@link #setRetryHoldMs}. */
    public static final long DEFAULT_RETRY_HOLD_MS = 60000L;

    private volatile QuicTokenStore tokenStore = SHARED_TOKENS;
    // Random per factory, generated from the runtime's services on first use
    private byte[] connectionIdStaticKey;
    private byte[] addressTokenKey;
    private long newTokenLifetimeMs = 24L * 60L * 60L * 1000L;
    private TicketKeys ticketKeys;
    private boolean requireRetry;
    private int retryStaleLimit = DEFAULT_RETRY_STALE_LIMIT;
    private long retryStaleAfterMs = DEFAULT_RETRY_STALE_AFTER_MS;
    private long retryHoldMs = DEFAULT_RETRY_HOLD_MS;
    private Listener listener;
    private volatile QuicLbConfig quicLbConfig;
    private final List<QuicLbConfig> retiredQuicLbConfigs = new CopyOnWriteArrayList<QuicLbConfig>();

    private EchConfig clientEchConfig;
    private boolean clientEchGreaseEnabled;
    private boolean clientEchRequired;
    private QuicVersion[] versions = { QuicVersion.V1, QuicVersion.V2 };

    // RFC 9000 section 9.6: the server's preferred_address (either family
    // may be null), and whether a client follows a server's.
    private InetSocketAddress preferredAddressIpv4;
    private InetSocketAddress preferredAddressIpv6;
    private boolean migrateToPreferredAddress = true;
    private boolean disableActiveMigration;
    private boolean pathMtuDiscoveryEnabled = true;
    private boolean ecnEnabled = true;

    public QuicTransportFactory() {
        this.secure = true;
    }

    /**
     * Generates this factory's per-instance secrets (the connection ID
     * static key, the address token key and the session ticket key) from the
     * runtime's random source, once. Called from {@link #start()} and from
     * the accessors, so an engine created without a start still has them.
     */
    private synchronized void ensureSecrets() {
        if (connectionIdStaticKey != null) {
            return;
        }
        CryptoServices crypto = getCryptoServices();
        byte[] cidKey = new byte[32];
        crypto.nextBytes(cidKey);
        if (addressTokenKey == null) {
            byte[] tokenKey = new byte[ADDRESS_TOKEN_KEY_LENGTH];
            crypto.nextBytes(tokenKey);
            addressTokenKey = tokenKey;
        }
        byte[] ticketKey = new byte[16];
        crypto.nextBytes(ticketKey);
        ticketKeys = new TicketKeys(ticketKey);
        connectionIdStaticKey = cidKey;
    }

    // -- QUIC-specific configuration --

    /**
     * Sets the ALPN application protocol(s), comma-separated (e.g. {@code "h3"}, {@code "doq"}).
     *
     * @param protocols the protocol list
     */
    public void setApplicationProtocols(String protocols) {
        this.applicationProtocols = protocols;
    }

    /**
     * Returns the configured ALPN application protocol(s), comma-separated,
     * or null if none were configured.
     */
    String getApplicationProtocols() {
        return applicationProtocols;
    }

    /**
     * Sets the QUIC versions to speak, as a comma- or space-separated list
     * of {@code 1} (RFC 9000) and {@code 2} (RFC 9369), in order of
     * preference. A server accepts every listed version, advertises them
     * in Version Negotiation packets and in its {@code version_information}
     * transport parameter (RFC 9368), and in compatible version negotiation
     * switches a client onto the first listed version the client also
     * offers. A client
     * opens its connection in the oldest listed version, which servers most
     * often parse, and offers the others as compatible versions the server
     * may switch to; if the server cannot parse the first flight the client
     * follows its Version Negotiation packet to the most preferred version
     * both support. The default is {@code "1,2"}.
     *
     * @param list the versions, e.g. {@code "2,1"}
     * @throws IllegalArgumentException if the list is empty or names an
     *         unknown version
     */
    public void setVersions(String list) {
        // Commas and whitespace both separate versions
        String[] tokens = Tokens.split(list.replace(',', ' '));
        if (tokens.length == 0) {
            throw new IllegalArgumentException("Empty QUIC version list");
        }
        java.util.List<QuicVersion> parsed = new java.util.ArrayList<QuicVersion>();
        for (int i = 0; i < tokens.length; i++) {
            QuicVersion v;
            if (tokens[i].equals("1")) {
                v = QuicVersion.V1;
            } else if (tokens[i].equals("2")) {
                v = QuicVersion.V2;
            } else {
                throw new IllegalArgumentException("Unknown QUIC version: " + tokens[i]);
            }
            if (!parsed.contains(v)) {
                parsed.add(v);
            }
        }
        this.versions = parsed.toArray(new QuicVersion[parsed.size()]);
    }

    /**
     * Returns the QUIC versions to speak, most preferred first.
     */
    QuicVersion[] getVersions() {
        return versions.clone();
    }

    /**
     * Sets the server's {@code preferred_address} (RFC 9000 section 9.6):
     * an address, per family, that clients are asked to migrate to once
     * the handshake is confirmed. A server engine bound by
     * {@link #createServerEngine(InetAddress, int, StreamAcceptHandler, SelectorLoop)}
     * also listens on each distinct preferred port, on the same bind
     * address, so the preferred addresses must be ones that reach this
     * host. Either argument may be null; both null disables the parameter.
     *
     * @param ipv4 the preferred IPv4 address and port, or null
     * @param ipv6 the preferred IPv6 address and port, or null
     */
    public void setPreferredAddress(InetSocketAddress ipv4, InetSocketAddress ipv6) {
        if (ipv4 != null && !(ipv4.getAddress() instanceof java.net.Inet4Address)) {
            throw new IllegalArgumentException("not an IPv4 address: " + ipv4);
        }
        if (ipv6 != null && !(ipv6.getAddress() instanceof Inet6Address)) {
            throw new IllegalArgumentException("not an IPv6 address: " + ipv6);
        }
        this.preferredAddressIpv4 = ipv4;
        this.preferredAddressIpv6 = ipv6;
    }

    /** Whether a {@code preferred_address} is configured. */
    public boolean hasPreferredAddress() {
        return preferredAddressIpv4 != null || preferredAddressIpv6 != null;
    }

    public InetSocketAddress getPreferredAddressIpv4() {
        return preferredAddressIpv4;
    }

    public InetSocketAddress getPreferredAddressIpv6() {
        return preferredAddressIpv6;
    }

    /**
     * Sets whether this endpoint sends {@code disable_active_migration},
     * asking peers not to move to a new address of their own (RFC 9000
     * section 9). A change of address the peer did not choose, such as a
     * NAT rebinding, is still followed. Off by default.
     *
     * @param disable the new state
     */
    public void setDisableActiveMigration(boolean disable) {
        this.disableActiveMigration = disable;
    }

    /**
     * Returns whether this endpoint sends {@code disable_active_migration}.
     *
     * @return the current state
     */
    public boolean isDisableActiveMigration() {
        return disableActiveMigration;
    }

    /**
     * Sets the key that Retry and NEW_TOKEN address validation tokens are
     * sealed with (RFC 9000 section 8.1). Without one, a random key is made
     * for this factory, and its tokens are not accepted after a restart or
     * by another server.
     *
     * @param key 32 bytes
     * @throws IllegalArgumentException if it is not 32 bytes
     */
    public synchronized void setAddressTokenKey(byte[] key) {
        if (key.length != ADDRESS_TOKEN_KEY_LENGTH) {
            throw new IllegalArgumentException("The address token key must be " + ADDRESS_TOKEN_KEY_LENGTH
                    + " bytes, not " + key.length);
        }
        this.addressTokenKey = key.clone();
    }

    /**
     * Reads the address token key from a file holding either its 32 bytes or
     * 64 hexadecimal digits.
     *
     * @param file the key file
     * @see #setAddressTokenKey
     */
    public void setAddressTokenKeyFile(Path file) {
        byte[] content;
        try {
            content = Files.readAllBytes(file);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read the address token key file", e);
        }
        if (content.length != ADDRESS_TOKEN_KEY_LENGTH) {
            content = ByteArrays.toByteArray(new String(content, StandardCharsets.US_ASCII).trim());
        }
        setAddressTokenKey(content);
    }

    byte[] getAddressTokenKey() {
        ensureSecrets();
        return addressTokenKey;
    }

    /**
     * Sets how long a token sent to a client in a NEW_TOKEN frame is
     * accepted for. Zero sends none and accepts none. The default is one
     * day.
     *
     * @param millis the lifetime in milliseconds
     */
    public void setNewTokenLifetimeMs(long millis) {
        if (millis < 0) {
            throw new IllegalArgumentException("Negative token lifetime: " + millis);
        }
        this.newTokenLifetimeMs = millis;
    }

    /**
     * Returns how long a NEW_TOKEN token is accepted for.
     *
     * @return the lifetime in milliseconds, zero if none are sent
     */
    public long getNewTokenLifetimeMs() {
        return newTokenLifetimeMs;
    }

    /**
     * Sets where a client keeps the tokens servers send it for its next
     * connection to them. The default is one in-memory store shared by
     * every factory in the process.
     *
     * @param store the store, or null to keep and present no tokens
     */
    public void setTokenStore(QuicTokenStore store) {
        this.tokenStore = store;
    }

    QuicTokenStore getTokenStore() {
        return tokenStore;
    }

    /**
     * Sets whether datagrams are marked for explicit congestion
     * notification (RFC 9000 section 13.4), so that a congested router can
     * say so without dropping them. Marking stops by itself on a path whose
     * peer does not report the marks. On by default.
     *
     * <p>Also covers reporting the marks of datagrams received, which needs
     * 64-bit Linux and {@code --enable-native-access}.
     *
     * @param enabled true to mark
     */
    public void setEcnEnabled(boolean enabled) {
        this.ecnEnabled = enabled;
    }

    /** @return whether datagrams are marked for ECN */
    public boolean isEcnEnabled() {
        return ecnEnabled;
    }

    /**
     * Sets whether connections probe their path for a datagram size above
     * 1200 bytes (RFC 9000 section 14.3). On by default.
     *
     * @param enabled the new state
     */
    public void setPathMtuDiscoveryEnabled(boolean enabled) {
        this.pathMtuDiscoveryEnabled = enabled;
    }

    /**
     * Returns whether connections probe the path MTU.
     *
     * @return the current state
     */
    public boolean isPathMtuDiscoveryEnabled() {
        return pathMtuDiscoveryEnabled;
    }

    /**
     * Sets whether a client migrates to a server's {@code preferred_address}
     * once the handshake is confirmed, as RFC 9000 section 9.6 recommends.
     * Default true.
     */
    public void setMigrateToPreferredAddress(boolean migrate) {
        this.migrateToPreferredAddress = migrate;
    }

    public boolean isMigrateToPreferredAddress() {
        return migrateToPreferredAddress;
    }

    /**
     * Sets whether 0-RTT early data (RFC 9001 section 4.6.1) is enabled.
     * Client-side, presents a cached {@link SessionTicketCache} entry (if
     * any) and fires {@link QuicEngine.EarlyDataHandler#earlyDataReady}
     * once send keys are available; server-side, gates whether {@link
     * org.bluezoo.gumdrop.quic.tls.QuicTlsServerEngine#wasEarlyDataAccepted}
     * ever accepts it.
     *
     * @param enabled the new state
     */
    public void setEarlyDataEnabled(boolean enabled) {
        this.earlyDataEnabled = enabled;
    }

    /**
     * Sets whether this endpoint asks peers to acknowledge less often by
     * sending ACK_FREQUENCY and IMMEDIATE_ACK frames
     * (draft-ietf-quic-ack-frequency-14). On by default; it only ever
     * applies to a peer that advertised {@code min_ack_delay}. Turning it
     * off does not stop this endpoint accepting the frames from its peer.
     *
     * @param enabled the new state
     */
    public void setAckFrequencyEnabled(boolean enabled) {
        this.ackFrequencyEnabled = enabled;
    }

    /**
     * Returns whether this endpoint sends ACK_FREQUENCY and IMMEDIATE_ACK frames.
     *
     * @return the current state
     */
    public boolean isAckFrequencyEnabled() {
        return ackFrequencyEnabled;
    }

    /**
     * Returns whether 0-RTT early data is enabled.
     *
     * @return the current state
     */
    public boolean isEarlyDataEnabled() {
        return earlyDataEnabled;
    }

    /**
     * Sets the PEM CA certificate file used to verify peer certificates,
     * instead of the platform default trust store.
     *
     * @param path the PEM CA certificate file
     */
    public void setCaFile(Path path) {
        this.caFile = path;
    }

    /**
     * Sets a custom trust manager for peer certificate verification.
     *
     * <p>When set, this trust manager is used in preference to a
     * configured truststore, {@link #setCaFile}, or the JVM default
     * trust store.
     *
     * @param trustManager the trust manager, or null to use defaults
     */
    public void setTrustManager(X509TrustManager trustManager) {
        this.explicitTrustManager = trustManager;
    }

    /**
     * Sets whether client certificate authentication is required on
     * server listeners.
     *
     * @param needClientAuth true to require client certificates
     */
    public void setNeedClientAuth(boolean needClientAuth) {
        this.needClientAuth = needClientAuth;
    }

    /**
     * Sets this server's identity directly, bypassing keystore loading.
     *
     * @param serverCredentials the server credentials
     */
    public void setServerCredentials(ServerCredentials serverCredentials) {
        this.serverCredentials = serverCredentials;
    }

    /**
     * Sets an SNI-based server credential resolver directly, bypassing
     * {@link #setSniHostnames}'s keystore-alias-based dispatch.
     *
     * @param serverCredentialsResolver the resolver
     */
    public void setServerCredentialsResolver(ServerCredentialsResolver serverCredentialsResolver) {
        this.serverCredentialsResolver = serverCredentialsResolver;
    }

    /**
     * Sets the SNI hostname to certificate alias mapping.
     *
     * @param hostnames map of hostnames to certificate aliases
     */
    public void setSniHostnames(Map<String, String> hostnames) {
        this.sniHostnameToAlias = hostnames != null
                ? new LinkedHashMap<String, String>(hostnames) : null;
    }

    /**
     * Sets the default certificate alias when SNI does not match.
     *
     * @param alias the default certificate alias
     */
    public void setSniDefaultAlias(String alias) {
        this.sniDefaultAlias = alias;
    }

    /**
     * Returns whether SNI hostname mappings have been configured.
     *
     * @return true if SNI is configured
     */
    public boolean isSNIEnabled() {
        return sniHostnameToAlias != null && !sniHostnameToAlias.isEmpty();
    }

    /**
     * Returns whether client certificate authentication is required.
     *
     * @return true if client certificates are required
     */
    public boolean isNeedClientAuth() {
        return needClientAuth;
    }

    /**
     * Sets whether the peer certificate is verified.
     *
     * @param verify the new state
     */
    public void setVerifyPeer(boolean verify) {
        this.verifyPeer = verify;
    }

    /**
     * Sets whether the client verifies the peer certificate's hostname
     * against the server name offered in the handshake.
     *
     * <p>Enabled by default. A client with no real hostname to offer
     * (e.g. a DNS-over-QUIC client connecting directly to a resolved IP,
     * RFC 9250) has nothing meaningful for this check to match against --
     * see {@link org.bluezoo.gumdrop.quic.tls.QuicTlsClientEngine#setVerifyHostname}
     * for the full rationale. Such a caller should disable this and
     * establish trust another way instead ({@link #setCaFile} or a
     * pinned certificate fingerprint).
     *
     * @param verify false to accept any hostname/certificate pairing
     */
    public void setVerifyHostname(boolean verify) {
        this.verifyHostname = verify;
    }

    /**
     * Sets {@code max_idle_timeout} (RFC 9000 section 18.2), in milliseconds.
     *
     * @param ms the idle timeout
     */
    public void setMaxIdleTimeout(long ms) {
        this.maxIdleTimeout = ms;
    }

    /**
     * Sets {@code initial_max_data} (RFC 9000 section 18.2), in bytes.
     *
     * @param bytes the connection-level flow-control limit
     */
    public void setMaxData(long bytes) {
        this.maxData = bytes;
    }

    /**
     * Sets {@code initial_max_stream_data_bidi_local} (RFC 9000 section 18.2), in bytes.
     *
     * @param bytes the flow-control limit
     */
    public void setMaxStreamDataBidiLocal(long bytes) {
        this.maxStreamDataBidiLocal = bytes;
    }

    /**
     * Sets {@code initial_max_stream_data_bidi_remote} (RFC 9000 section 18.2), in bytes.
     *
     * @param bytes the flow-control limit
     */
    public void setMaxStreamDataBidiRemote(long bytes) {
        this.maxStreamDataBidiRemote = bytes;
    }

    /**
     * Sets {@code initial_max_stream_data_uni} (RFC 9000 section 18.2), in bytes.
     *
     * @param bytes the flow-control limit
     */
    public void setMaxStreamDataUni(long bytes) {
        this.maxStreamDataUni = bytes;
    }

    /**
     * Sets the most a stream's receive window may grow to, in bytes. A
     * window starts at the {@code initial_max_stream_data_*} value and
     * doubles each time the peer fills half of it within two round
     * trips, up to this ceiling (RFC 9000 section 4.2).
     *
     * @param bytes the per-stream receive window ceiling
     */
    public void setStreamReceiveWindowCeiling(long bytes) {
        this.streamReceiveWindowCeiling = bytes;
    }

    /**
     * Sets the most the connection's receive window may grow to, in
     * bytes; see {@link #setStreamReceiveWindowCeiling}.
     *
     * @param bytes the connection-level receive window ceiling
     */
    public void setConnectionReceiveWindowCeiling(long bytes) {
        this.connectionReceiveWindowCeiling = bytes;
    }

    long getStreamReceiveWindowCeiling() {
        return streamReceiveWindowCeiling;
    }

    long getConnectionReceiveWindowCeiling() {
        return connectionReceiveWindowCeiling;
    }

    /**
     * Sets {@code initial_max_streams_bidi} (RFC 9000 section 18.2).
     *
     * @param count the concurrent stream limit
     */
    public void setMaxStreamsBidi(long count) {
        this.maxStreamsBidi = count;
    }

    /**
     * Sets {@code initial_max_streams_uni} (RFC 9000 section 18.2).
     *
     * @param count the concurrent stream limit
     */
    public void setMaxStreamsUni(long count) {
        this.maxStreamsUni = count;
    }

    /**
     * Sets {@code max_datagram_frame_size} (RFC 9221 section 3), the
     * maximum size of a DATAGRAM frame this endpoint is willing to
     * receive, including type and Length fields. The default is
     * {@link TransportParameters#DEFAULT_MAX_UDP_PAYLOAD_SIZE}, so
     * DATAGRAM support is advertised. Pass 0 to omit the parameter
     * and refuse incoming DATAGRAM frames.
     *
     * @param bytes the limit in bytes, or 0 to disable DATAGRAM
     */
    public void setMaxDatagramFrameSize(long bytes) {
        this.maxDatagramFrameSize = bytes;
    }

    /**
     * Returns the configured {@code max_datagram_frame_size} this
     * factory will advertise.
     *
     * @return the limit in bytes, or 0 if DATAGRAM is disabled
     */
    public long getMaxDatagramFrameSize() {
        return maxDatagramFrameSize;
    }

    /**
     * Sets the congestion control algorithm for connections this factory
     * creates. CUBIC is the default: it is what the QUIC stacks this one
     * interoperates with run, and with pacing and HyStart++ its faster
     * growth is kept in check.
     *
     * @param algorithm {@link #CC_RENO}, {@link #CC_CUBIC} or {@link #CC_BBR}
     * @throws IllegalArgumentException for any other value
     */
    public void setCongestionControl(int algorithm) {
        if (algorithm != CC_RENO && algorithm != CC_CUBIC && algorithm != CC_BBR) {
            throw new IllegalArgumentException(String.valueOf(algorithm));
        }
        this.congestionControl = algorithm;
    }

    /**
     * Sets the congestion control algorithm by name.
     *
     * @param name {@code reno}, {@code cubic} or {@code bbr}
     * @throws IllegalArgumentException for any other name
     */
    public void setCongestionControlName(String name) {
        if ("reno".equals(name)) {
            congestionControl = CC_RENO;
        } else if ("cubic".equals(name)) {
            congestionControl = CC_CUBIC;
        } else if ("bbr".equals(name)) {
            congestionControl = CC_BBR;
        } else {
            throw new IllegalArgumentException(
                    MessageFormat.format(L10N.getString("err.congestion_control"), name));
        }
    }

    /**
     * Returns the congestion control algorithm.
     *
     * @return {@link #CC_RENO}, {@link #CC_CUBIC} or {@link #CC_BBR}
     */
    public int getCongestionControl() {
        return congestionControl;
    }

    /**
     * Sets the size requested for the send and receive buffers of every
     * UDP socket this factory opens, in bytes. The operating system caps
     * the value, and its default is often under a megabyte, which bounds
     * the burst a receiver can absorb between two reads of the socket.
     *
     * @param bytes the requested buffer size
     */
    public void setSocketBufferSize(int bytes) {
        this.socketBufferSize = bytes;
    }

    /**
     * Returns the requested socket buffer size.
     *
     * @return the requested size, in bytes
     */
    public int getSocketBufferSize() {
        return socketBufferSize;
    }

    /**
     * Applies this factory's socket settings to a freshly opened channel:
     * non-blocking, and the requested send and receive buffer sizes. What
     * the OS actually granted is logged at fine level.
     */
    /**
     * Returns the don't-fragment socket option, which a runtime without the
     * {@code jdk.net} module does not have.
     *
     * @return the option, or null
     */
    @SuppressWarnings("unchecked") // the JDK documents it as SocketOption<Boolean>
    static SocketOption<Boolean> dontFragmentOption() {
        try {
            return (SocketOption<Boolean>) Class.forName("jdk.net.ExtendedSocketOptions")
                    .getField("IP_DONTFRAGMENT").get(null);
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    void configureSocket(DatagramChannel dc) throws IOException {
        dc.configureBlocking(false);
        dc.setOption(StandardSocketOptions.SO_RCVBUF, Integer.valueOf(socketBufferSize));
        dc.setOption(StandardSocketOptions.SO_SNDBUF, Integer.valueOf(socketBufferSize));
        // RFC 9000 section 14: QUIC datagrams are not to be fragmented
        SocketOption<Boolean> dontFragment = dontFragmentOption();
        if (dontFragment != null && dc.supportedOptions().contains(dontFragment)) {
            dc.setOption(dontFragment, Boolean.TRUE);
        }
        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(MessageFormat.format(L10N.getString("fine.socket_buffers"),
                    Integer.valueOf(socketBufferSize), dc.getOption(StandardSocketOptions.SO_RCVBUF),
                    dc.getOption(StandardSocketOptions.SO_SNDBUF)));
        }
    }

    CongestionAlgorithm getCongestionAlgorithm() {
        if (congestionControl == CC_BBR) {
            return CongestionAlgorithm.BBR;
        }
        return congestionControl == CC_CUBIC ? CongestionAlgorithm.CUBIC : CongestionAlgorithm.NEW_RENO;
    }

    /**
     * Sets the listener whose admission rules apply to connections accepted
     * by server engines from this factory: its connection limits, rate limit
     * and allowed and blocked networks. The engines also keep its count of
     * open connections.
     *
     * @param listener the listener, or null to admit every client
     */
    public void setListener(Listener listener) {
        this.listener = listener;
    }

    Listener getListener() {
        return listener;
    }

    /**
     * Sets whether this server requires address validation via a Retry
     * packet (RFC 9000 section 8.1.2) before accepting a new connection.
     * Default {@code false} on the factory itself so programmatic and
     * test engines stay opt-in; {@code Http3Listener} and
     * {@code DoQListener} turn Retry <em>on</em> by default and expose
     * {@code require-retry} to opt into a more permissive (no-Retry)
     * mode for trusted networks. Has no effect on client-mode engines.
     *
     * @param require the new state
     */
    public void setRequireRetry(boolean require) {
        this.requireRetry = require;
    }

    /**
     * Returns whether this server requires address validation via Retry.
     *
     * @return the current state
     */
    public boolean isRequireRetry() {
        return requireRetry;
    }

    /**
     * Sets how many connections that have not proved their address make a
     * server ask for a Retry even though {@link #setRequireRetry} is off. A
     * real client proves its address a round trip after its first Initial
     * (it answers with a Handshake packet, or shows a token); a client at a
     * forged address never receives the server's reply. A server engine
     * therefore counts the connections it serves that are still unvalidated
     * {@link #setRetryStaleAfterMs} after they began, and once there are
     * this many it answers every new Initial that carries no valid token
     * with a Retry, until there have been fewer for
     * {@link #setRetryHoldMs}. Each engine counts its own connections.
     * Zero turns this off. The default is {@value #DEFAULT_RETRY_STALE_LIMIT}.
     *
     * @param limit the number of stale connections, or zero for never
     * @throws IllegalArgumentException if the limit is negative
     */
    public void setRetryStaleLimit(int limit) {
        if (limit < 0) {
            throw new IllegalArgumentException("Negative stale connection limit: " + limit);
        }
        this.retryStaleLimit = limit;
    }

    /**
     * Returns how many stale connections turn Retry on.
     *
     * @return the limit, zero if Retry is never turned on this way
     */
    public int getRetryStaleLimit() {
        return retryStaleLimit;
    }

    /**
     * Sets how long after it began a connection must still be unvalidated
     * to count towards {@link #setRetryStaleLimit}. The default is three
     * seconds, which a real client's round trip fits in.
     *
     * @param millis the age in milliseconds
     * @throws IllegalArgumentException if it is negative
     */
    public void setRetryStaleAfterMs(long millis) {
        if (millis < 0) {
            throw new IllegalArgumentException("Negative stale age: " + millis);
        }
        this.retryStaleAfterMs = millis;
    }

    /**
     * Returns how old an unvalidated connection must be to count.
     *
     * @return the age in milliseconds
     */
    public long getRetryStaleAfterMs() {
        return retryStaleAfterMs;
    }

    /**
     * Sets how long a server keeps asking for Retry after the count of
     * stale connections last reached {@link #setRetryStaleLimit}, so that it
     * does not switch on and off as an attack ebbs. The default is one
     * minute.
     *
     * @param millis the time in milliseconds
     * @throws IllegalArgumentException if it is negative
     */
    public void setRetryHoldMs(long millis) {
        if (millis < 0) {
            throw new IllegalArgumentException("Negative Retry hold: " + millis);
        }
        this.retryHoldMs = millis;
    }

    /**
     * Returns how long Retry stays on once the count last reached the limit.
     *
     * @return the time in milliseconds
     */
    public long getRetryHoldMs() {
        return retryHoldMs;
    }

    /**
     * Sets the QUIC-LB configuration (draft-ietf-quic-load-balancers-21)
     * used to encode a routable server ID into every connection ID a
     * server engine issues. {@code null} keeps opaque random IDs. When
     * this replaces an earlier configuration with a different config id,
     * connections replace the retired configuration's IDs with
     * {@code NEW_CONNECTION_ID} frames, and IDs of the retired
     * configuration keep decoding as this server's own until it is
     * discarded. Requires {@link #setRequireRetry Retry} for the first
     * flight to be routable; see {@link #getQuicLbConfig}.
     *
     * @param config the configuration, or {@code null}
     */
    public void setQuicLbConfig(QuicLbConfig config) {
        QuicLbConfig previous = this.quicLbConfig;
        if (previous != null && (config == null || previous.getConfigId() != config.getConfigId())) {
            retiredQuicLbConfigs.add(previous);
        }
        if (config != null) {
            for (QuicLbConfig retired : retiredQuicLbConfigs) {
                if (retired.getConfigId() == config.getConfigId()) {
                    retiredQuicLbConfigs.remove(retired);
                }
            }
        }
        this.quicLbConfig = config;
    }

    /**
     * Returns the active QUIC-LB configuration.
     *
     * @return the configuration, or {@code null} if IDs are opaque random
     */
    public QuicLbConfig getQuicLbConfig() {
        return quicLbConfig;
    }

    /**
     * Returns the configuration whose config id a connection ID carries,
     * among the active and retired configurations.
     */
    QuicLbConfig quicLbConfigFor(byte firstOctet) {
        QuicLbConfig active = quicLbConfig;
        if (active == null) {
            return null;
        }
        int id = QuicLbConfig.configIdOf(firstOctet);
        if (active.getConfigId() == id) {
            return active;
        }
        for (QuicLbConfig retired : retiredQuicLbConfigs) {
            if (retired.getConfigId() == id) {
                return retired;
            }
        }
        return null;
    }

    // -- Package-private accessors used by QuicEngine/QuicConnection --

    ServerCredentials getServerCredentials() {
        return serverCredentials;
    }

    ServerCredentialsResolver getServerCredentialsResolver() {
        return serverCredentialsResolver;
    }

    X509TrustManager getTrustManager() {
        return trustManager;
    }

    boolean isVerifyHostnameEnabled() {
        return verifyHostname;
    }

    /**
     * Returns the raw, unparsed {@link #setNamedGroups} value (colon-
     * separated group names, or null) -- resolving these against
     * {@link org.bluezoo.gumdrop.crypto.NamedGroup} is the TLS
     * engines' job (client and server alike).
     */
    String getNamedGroups() {
        return namedGroups;
    }

    /**
     * Returns the raw, unparsed {@link #setCipherSuites} value (colon-
     * separated cipher suite names, or null) -- resolving these against
     * what gumdrop's own QUIC AEAD layer implements is {@code
     * org.bluezoo.gumdrop.quic.tls.QuicCipherSuites}'s job.
     */
    String getCipherSuites() {
        return cipherSuites;
    }

    byte[] getConnectionIdStaticKey() {
        ensureSecrets();
        return connectionIdStaticKey;
    }

    /**
     * Returns the session-ticket keyring shared by every server
     * connection of this factory, so a ticket issued on one connection
     * (and its 0-RTT early data, RFC 9001 section 4.6) can be resumed
     * on another. Random per factory instance, like the address token key.
     */
    TicketKeys getTicketKeys() {
        ensureSecrets();
        return ticketKeys;
    }

    long getMaxIdleTimeout() {
        return maxIdleTimeout;
    }

    /**
     * Builds a fresh {@link TransportParameters} from this factory's
     * configured limits, for a new connection with the given
     * {@code initial_source_connection_id}.
     *
     * @param initialSourceConnectionId the new connection's own connection ID
     * @return the transport parameters
     */
    TransportParameters buildTransportParameters(byte[] initialSourceConnectionId) {
        return buildTransportParameters(initialSourceConnectionId, false);
    }

    /**
     * Builds transport parameters for a new connection.
     *
     * @param initialSourceConnectionId the new connection's own connection ID
     * @param server {@code true} to include a server-only
     *               {@code stateless_reset_token} for the handshake
     *               connection ID
     * @return the transport parameters
     */
    TransportParameters buildTransportParameters(byte[] initialSourceConnectionId, boolean server) {
        TransportParameters params = new TransportParameters();
        params.setInitialSourceConnectionId(initialSourceConnectionId);
        params.setMaxIdleTimeout(maxIdleTimeout);
        params.setInitialMaxData(maxData);
        params.setInitialMaxStreamDataBidiLocal(maxStreamDataBidiLocal);
        params.setInitialMaxStreamDataBidiRemote(maxStreamDataBidiRemote);
        params.setInitialMaxStreamDataUni(maxStreamDataUni);
        params.setInitialMaxStreamsBidi(maxStreamsBidi);
        params.setInitialMaxStreamsUni(maxStreamsUni);
        params.setMaxDatagramFrameSize(maxDatagramFrameSize);
        params.setDisableActiveMigration(disableActiveMigration);
        // draft-ietf-quic-ack-frequency section 3: accept ACK_FREQUENCY
        params.setMinAckDelay(AckFrequencyDraft.LOCAL_MIN_ACK_DELAY_MICROS);
        if (server) {
            params.setStatelessResetToken(
                    StatelessResetToken.generate(getConnectionIdStaticKey(), initialSourceConnectionId,
                            getCryptoServices()));
        }
        return params;
    }

    // -- Lifecycle --

    @Override
    public void start() {
        super.start();
        ensureSecrets();
        try {
            if (serverCredentials == null && serverCredentialsResolver == null) {
                if (certFile != null && keyFile != null) {
                    serverCredentials = PemCredentials.loadServerCredentials(certFile, keyFile, getCryptoServices());
                } else if (keystoreFile != null && keystorePass != null) {
                    if (isSNIEnabled()) {
                        KeyStore keyStore = TlsUtils.loadKeyStore(
                                keystoreFile, keystorePass, keystoreFormat, getCryptoServices());
                        serverCredentialsResolver = new SniCredentialsResolver(
                                keyStore, keystorePass, sniHostnameToAlias, sniDefaultAlias);
                        if (LOGGER.isLoggable(Level.INFO)) {
                            eventTelemetry().getLogger(QuicTransportFactory.class, ResourceBundle.getBundle("org.bluezoo.gumdrop.L10N"))
                    .info("info.sni_enabled").attr("hostnames", sniHostnameToAlias.size()).emit();
                        }
                    } else {
                        serverCredentials = TlsUtils.loadServerCredentials(
                                keystoreFile, keystorePass, keystoreFormat, getCryptoServices());
                    }
                }
            }
            trustManager = resolveTrustManager();
        } catch (Exception e) {
            throw new IllegalStateException("Failed to load QUIC TLS configuration", e);
        }
        warnOnDisallowedCrypto(resolveNamedGroupsQuietly(getNamedGroups()), true, null, false,
                serverCredentials, serverCredentials != null || serverCredentialsResolver != null);
        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(getDescription());
        }
    }

    /**
     * Resolves the effective trust manager, in priority order: an
     * explicitly set trust manager; a configured truststore file;
     * {@link #caFile}; otherwise the JVM default trust store when
     * {@link #verifyPeer} is true, or a permissive manager when it is
     * false. A configured {@link #pinnedCertFingerprint} wraps whichever
     * of those was chosen.
     */
    private X509TrustManager resolveTrustManager() throws Exception {
        X509TrustManager base;
        if (explicitTrustManager != null) {
            base = explicitTrustManager;
        } else if (truststoreFile != null && truststorePass != null) {
            base = firstX509TrustManager(TlsUtils.loadTrustManagers(
                    truststoreFile, truststorePass, truststoreFormat, getCryptoServices()));
        } else if (caFile != null) {
            base = PemCredentials.loadTrustManager(caFile, getCryptoServices());
        } else if (!verifyPeer) {
            return PermissiveTrustManager.INSTANCE;
        } else {
            TrustManagerFactory tmf = getCryptoServices().trustManagerFactory();
            tmf.init((KeyStore) null);
            base = firstX509TrustManager(tmf.getTrustManagers());
        }
        if (pinnedCertFingerprint != null) {
            return new PinnedCertTrustManager(base, getCryptoServices(), new String[] { pinnedCertFingerprint });
        }
        return base;
    }

    private static X509TrustManager firstX509TrustManager(TrustManager[] managers)
            throws GeneralSecurityException {
        for (int i = 0; i < managers.length; i++) {
            if (managers[i] instanceof X509TrustManager) {
                return (X509TrustManager) managers[i];
            }
        }
        throw new GeneralSecurityException("No X509TrustManager available");
    }

    @Override
    protected void stop() {
        serverCredentials = null;
        serverCredentialsResolver = null;
        trustManager = null;
        explicitTrustManager = null;
        super.stop();
    }

    @Override
    protected String getDescription() {
        StringBuilder description = new StringBuilder("QUIC");
        if (applicationProtocols != null) {
            description.append(" (ALPN: ").append(applicationProtocols).append(')');
        }
        return description.toString();
    }

    /**
     * Sets the ECH configuration discovered for an outbound connection (e.g. DNS HTTPS).
     */
    public void setClientEchConfig(EchConfig clientEchConfig) {
        this.clientEchConfig = clientEchConfig;
    }

    public void setClientEchGreaseEnabled(boolean clientEchGreaseEnabled) {
        this.clientEchGreaseEnabled = clientEchGreaseEnabled;
    }

    /**
     * Requires ECH on outbound QUIC client connections: a server that rejects
     * it ends the handshake with {@code ech_required}.
     */
    public void setClientEchRequired(boolean clientEchRequired) {
        this.clientEchRequired = clientEchRequired;
    }

    /**
     * Returns the ECH configuration set for outbound QUIC client connections.
     *
     * @return the config, or null if none
     */
    public EchConfig getClientEchConfig() {
        return clientEchConfig;
    }

    /**
     * Applies configured ECH server keys to a {@link org.bluezoo.gumdrop.quic.tls.QuicTlsServerEngine}.
     */
    public void applyEchServerSettings(org.bluezoo.gumdrop.quic.tls.QuicTlsServerEngine tlsEngine) {
        HandshakeConfig cfg = tlsEngine.getHandshakeConfig();
        EchDeployment.applyServer(cfg, echConfigListFile, echPrivateKeyFile, echServerRequired);
    }

    /**
     * Applies client ECH settings to a {@link org.bluezoo.gumdrop.quic.tls.QuicTlsClientEngine}.
     */
    public void applyEchClientSettings(org.bluezoo.gumdrop.quic.tls.QuicTlsClientEngine tlsEngine) {
        if (clientEchConfig != null) {
            tlsEngine.setEchEnabled(true);
            tlsEngine.setEchConfig(clientEchConfig);
        }
        if (clientEchGreaseEnabled) {
            tlsEngine.setEchGreaseEnabled(true);
        }
        if (clientEchRequired) {
            tlsEngine.setEchRequired(true);
        }
        tlsEngine.setEchRetryConfigsListener(new org.bluezoo.gumdrop.tls.EchRetryConfigsListener() {
            @Override
            public void retryConfigsReceived(EchConfig[] authenticatedConfigs) {
                EchConfig usable = org.bluezoo.gumdrop.tls.EchHttpsDiscovery.firstSelectable(
                        authenticatedConfigs);
                if (usable != null) {
                    clientEchConfig = usable;
                }
            }
        });
    }

    /**
     * {@link #checkRuntime(org.bluezoo.gumdrop.Gumdrop)} against the
     * runtime that owns a loop, when it has one; a standalone loop belongs
     * to no runtime and so to no FIPS mode.
     */
    private void checkRuntime(SelectorLoop loop) {
        org.bluezoo.gumdrop.Gumdrop runtime = loop.getGumdrop();
        if (runtime != null) {
            checkRuntime(runtime);
        }
    }

    // -- Server engine creation --

    /**
     * Binds a server-mode {@link QuicEngine} accepting new peer-initiated
     * streams via {@code acceptHandler}.
     *
     * @param bindAddress the local address to bind to
     * @param port the local port to bind to
     * @param acceptHandler the handler for new peer-initiated streams
     * @param loop the selector loop to register the engine with
     * @return the new engine
     * @throws IOException if the socket cannot be bound
     */
    public QuicEngine createServerEngine(InetAddress bindAddress, int port, StreamAcceptHandler acceptHandler,
            SelectorLoop loop) throws IOException {
        QuicEngine engine = newBoundServerEngine(bindAddress, port, loop);
        engine.setStreamAcceptHandler(acceptHandler);
        return engine;
    }

    /**
     * Binds a server-mode {@link QuicEngine} notified of each new
     * connection via {@code handler}, for connection-level protocols
     * (HTTP/3) that manage their own stream acceptance per connection.
     *
     * @param bindAddress the local address to bind to
     * @param port the local port to bind to
     * @param handler the handler notified of each new connection
     * @param loop the selector loop to register the engine with
     * @return the new engine
     * @throws IOException if the socket cannot be bound
     */
    @SuppressWarnings("overloads")
    public QuicEngine createServerEngine(InetAddress bindAddress, int port, QuicEngine.ConnectionAcceptedHandler handler,
            SelectorLoop loop) throws IOException {
        QuicEngine engine = newBoundServerEngine(bindAddress, port, loop);
        engine.setConnectionAcceptedHandler(handler);
        return engine;
    }

    /**
     * Binds server engines for one address, one for each selector loop
     * where the system can share a port between sockets, so that
     * connections are spread over the loops.
     *
     * @param bindAddress the local address to bind to
     * @param port the local port to bind to
     * @param handler the handler notified of each new connection, on the
     *        connection's own loop
     * @param loops the selector loops to spread connections over
     * @return the engines: one for each loop, or a single engine on the
     *         first loop where a port cannot be shared
     * @throws IOException if the address cannot be bound
     */
    public List<QuicEngine> createServerEngines(InetAddress bindAddress, int port,
            QuicEngine.ConnectionAcceptedHandler handler, SelectorLoop[] loops) throws IOException {
        if (loops.length == 1 || !canSharePorts()) {
            return Collections.singletonList(createServerEngine(bindAddress, port, handler, loops[0]));
        }
        for (int i = 0; i < loops.length; i++) {
            checkRuntime(loops[i]);
        }
        // Sockets that share a port must all say so before binding, which
        // would also let a second server take a share of it. Binding one
        // that does not first finds a port already in use.
        int shared = freePort(bindAddress, port);
        Set<Integer> preferred = preferredPorts(shared);
        for (Integer other : preferred) {
            freePort(bindAddress, other.intValue());
        }
        QuicEngineGroup group = new QuicEngineGroup();
        List<QuicEngine> engines = new ArrayList<QuicEngine>(loops.length);
        List<List<DatagramChannel>> sockets = new ArrayList<List<DatagramChannel>>(loops.length);
        boolean bound = false;
        try {
            for (int i = 0; i < loops.length; i++) {
                List<DatagramChannel> own = new ArrayList<DatagramChannel>();
                sockets.add(own);
                own.add(bindSocket(bindAddress, shared, true));
                QuicEngine engine = new QuicEngine(this, true);
                engine.init(own.get(0));
                engine.setGroup(group);
                engine.setConnectionAcceptedHandler(handler);
                for (Integer other : preferred) {
                    DatagramChannel dc = bindSocket(bindAddress, other.intValue(), true);
                    own.add(dc);
                    engine.addListeningChannel(dc);
                }
                engines.add(engine);
            }
            bound = true;
        } finally {
            if (!bound) {
                closeAll(sockets);
            }
        }
        for (int i = 0; i < loops.length; i++) {
            for (DatagramChannel dc : sockets.get(i)) {
                loops[i].registerDatagram(dc, engines.get(i));
            }
        }
        LOGGER.fine(MessageFormat.format(L10N.getString("fine.bound_server_engine"), bindAddress,
                Integer.valueOf(shared)));
        return engines;
    }

    // Linux shares a port's datagrams out among its sockets by their
    // addresses; other systems that allow sharing need not.
    private static boolean canSharePorts() throws IOException {
        if (!System.getProperty("os.name", "").startsWith("Linux")) {
            return false;
        }
        DatagramChannel probe = DatagramChannel.open();
        try {
            return probe.supportedOptions().contains(StandardSocketOptions.SO_REUSEPORT);
        } finally {
            probe.close();
        }
    }

    // The port asked for, or one the system chooses if that is zero, once
    // found to be unused
    private int freePort(InetAddress bindAddress, int port) throws IOException {
        DatagramChannel probe = bindSocket(bindAddress, port, false);
        try {
            return ((InetSocketAddress) probe.getLocalAddress()).getPort();
        } finally {
            probe.close();
        }
    }

    private DatagramChannel bindSocket(InetAddress bindAddress, int port, boolean shared) throws IOException {
        DatagramChannel dc = DatagramChannel.open(bindAddress instanceof Inet6Address
                ? StandardProtocolFamily.INET6 : StandardProtocolFamily.INET);
        boolean bound = false;
        try {
            configureSocket(dc);
            if (shared) {
                dc.setOption(StandardSocketOptions.SO_REUSEPORT, Boolean.TRUE);
            }
            dc.bind(new InetSocketAddress(bindAddress, port));
            bound = true;
            return dc;
        } finally {
            if (!bound) {
                dc.close();
            }
        }
    }

    private static void closeAll(List<List<DatagramChannel>> sockets) throws IOException {
        for (List<DatagramChannel> own : sockets) {
            for (DatagramChannel dc : own) {
                dc.close();
            }
        }
    }

    private QuicEngine newBoundServerEngine(InetAddress bindAddress, int port, SelectorLoop loop) throws IOException {
        checkRuntime(loop);
        DatagramChannel dc = bindSocket(bindAddress, port, false);
        QuicEngine engine = new QuicEngine(this, true);
        engine.init(dc);
        loop.registerDatagram(dc, engine);
        String message = MessageFormat.format(
                L10N.getString("fine.bound_server_engine"), bindAddress, Integer.valueOf(port));
        LOGGER.fine(message);
        bindPreferredAddressChannels(engine, bindAddress, port, loop);
        return engine;
    }

    // RFC 9000 section 9.6: the server must be reachable at its preferred
    // address, so each distinct preferred port gets a socket of its own on
    // the same bind address, feeding the same engine.
    private Set<Integer> preferredPorts(int primaryPort) {
        Set<Integer> ports = new LinkedHashSet<Integer>();
        if (preferredAddressIpv4 != null) {
            ports.add(Integer.valueOf(preferredAddressIpv4.getPort()));
        }
        if (preferredAddressIpv6 != null) {
            ports.add(Integer.valueOf(preferredAddressIpv6.getPort()));
        }
        ports.remove(Integer.valueOf(primaryPort));
        return ports;
    }

    private void bindPreferredAddressChannels(QuicEngine engine, InetAddress bindAddress, int primaryPort,
            SelectorLoop loop) throws IOException {
        for (Integer port : preferredPorts(primaryPort)) {
            DatagramChannel dc = bindSocket(bindAddress, port.intValue(), false);
            engine.addListeningChannel(dc);
            loop.registerDatagram(dc, engine);
        }
    }

    /**
     * Creates a server-mode {@link QuicEngine} sending and receiving over
     * {@code path} instead of a bound {@code DatagramChannel} (issue
     * #392), accepting new peer-initiated streams via {@code acceptHandler}.
     *
     * @param path the datagram path
     * @param acceptHandler the handler for new peer-initiated streams
     * @param loop the selector loop this engine's callbacks must run on
     * @return the new engine
     */
    public QuicEngine createServerEngine(QuicDatagramPath path, StreamAcceptHandler acceptHandler, SelectorLoop loop) {
        QuicEngine engine = newPathServerEngine(path, loop);
        engine.setStreamAcceptHandler(acceptHandler);
        return engine;
    }

    /**
     * Creates a server-mode {@link QuicEngine} sending and receiving over
     * {@code path} instead of a bound {@code DatagramChannel} (issue
     * #392), notified of each new connection via {@code handler}, for
     * connection-level protocols that manage their own stream acceptance
     * per connection.
     *
     * @param path the datagram path
     * @param handler the handler notified of each new connection
     * @param loop the selector loop this engine's callbacks must run on
     * @return the new engine
     */
    @SuppressWarnings("overloads")
    public QuicEngine createServerEngine(QuicDatagramPath path, QuicEngine.ConnectionAcceptedHandler handler,
            SelectorLoop loop) {
        QuicEngine engine = newPathServerEngine(path, loop);
        engine.setConnectionAcceptedHandler(handler);
        return engine;
    }

    private QuicEngine newPathServerEngine(QuicDatagramPath path, SelectorLoop loop) {
        checkRuntime(loop);
        QuicEngine engine = new QuicEngine(this, true);
        engine.init(path);
        engine.setSelectorLoop(loop);
        return engine;
    }

    // -- Client connection --

    /**
     * Opens a client-mode {@link QuicEngine} connected to a remote host,
     * auto-opening a first stream for {@code handler} once the
     * handshake completes.
     *
     * @param host the server host
     * @param port the server port
     * @param handler the handler for the auto-opened first stream
     * @param loop the selector loop to register the engine with
     * @param serverName the SNI server name
     * @return the new engine
     * @throws IOException if the socket cannot be opened
     */
    public QuicEngine connect(InetAddress host, int port, ProtocolHandler handler, SelectorLoop loop, String serverName)
            throws IOException {
        QuicEngine engine = newClientEngine(host, loop);
        engine.connectTo(new InetSocketAddress(host, port), handler, serverName);
        return engine;
    }

    /**
     * Opens a client-mode {@link QuicEngine} connected to a remote host,
     * notified via {@code connHandler} once the handshake completes,
     * for connection-level protocols (HTTP/3) that manage their own
     * streams.
     *
     * @param host the server host
     * @param port the server port
     * @param connHandler notified once the handshake completes
     * @param loop the selector loop to register the engine with
     * @param serverName the SNI server name
     * @return the new engine
     * @throws IOException if the socket cannot be opened
     */
    public QuicEngine connect(InetAddress host, int port, QuicEngine.ConnectionAcceptedHandler connHandler,
            SelectorLoop loop, String serverName) throws IOException {
        QuicEngine engine = newClientEngine(host, loop);
        engine.connectTo(new InetSocketAddress(host, port), null, connHandler, serverName);
        return engine;
    }

    /**
     * Opens a client-mode {@link QuicEngine} connected to a remote host,
     * notified via {@code connHandler} once the handshake completes and
     * {@code earlyDataHandler} if 0-RTT (RFC 9001 section 4.6.1) becomes
     * available first -- see {@link QuicEngine#connectTo(InetSocketAddress,
     * ProtocolHandler, QuicEngine.ConnectionAcceptedHandler,
     * QuicEngine.EarlyDataHandler, String)} for how a cached session
     * ticket is consulted.
     *
     * @param host the server host
     * @param port the server port
     * @param connHandler notified once the handshake completes
     * @param earlyDataHandler notified once 0-RTT send keys are ready, may be null
     * @param loop the selector loop to register the engine with
     * @param serverName the SNI server name, or null (e.g. DoQ)
     * @return the new engine
     * @throws IOException if the socket cannot be opened
     */
    public QuicEngine connect(InetAddress host, int port, QuicEngine.ConnectionAcceptedHandler connHandler,
            final QuicEngine.EarlyDataHandler earlyDataHandler, SelectorLoop loop, String serverName) throws IOException {
        final QuicEngine engine = newClientEngine(host, loop);
        final InetSocketAddress remote = new InetSocketAddress(host, port);
        // Unlike the other connect() overloads, earlyDataHandler (if
        // present) fires synchronously from inside connectTo() -- well
        // before the handshake otherwise completes (RFC 9001 section
        // 4.6.1) -- rather than later, asynchronously, from this
        // engine's own SelectorLoop thread the way ConnectionAcceptedHandler
        // always does. Calling connect() from any other thread (the
        // normal case -- e.g. HttpClient.connect() is typically called
        // by application code, not from a SelectorLoop thread) would
        // otherwise let earlyDataHandler's own QuicConnection-touching
        // work run concurrently with this engine's own packet processing
        // on the loop thread. Routing the whole call through the loop
        // keeps it consistent with every other QuicConnection entry
        // point: always on the connection's own thread.
        loop.invokeLater(new Runnable() {
            @Override
            public void run() {
                engine.connectTo(remote, null, connHandler, earlyDataHandler, serverName);
            }
        });
        return engine;
    }

    private QuicEngine newClientEngine(InetAddress host, SelectorLoop loop) throws IOException {
        checkRuntime(loop);
        DatagramChannel dc = DatagramChannel.open(host instanceof Inet6Address
                ? StandardProtocolFamily.INET6 : StandardProtocolFamily.INET);
        configureSocket(dc);
        dc.bind(null);
        QuicEngine engine = new QuicEngine(this, false);
        engine.init(dc);
        loop.registerDatagram(dc, engine);
        return engine;
    }

    /**
     * Opens a client-mode {@link QuicEngine} sending and receiving over
     * {@code path} instead of a {@code DatagramChannel} (issue #392),
     * auto-opening a first stream for {@code handler} once the handshake
     * completes -- e.g. an RFC 9298 CONNECT-UDP client's inner QUIC
     * connection, tunnelled as HTTP Datagrams rather than a bound UDP
     * socket.
     *
     * @param path the datagram path
     * @param remote the address this connection's peer is considered to
     *        be at -- for QUIC connection state and diagnostics only;
     *        {@code path} is what the packets actually travel over
     * @param handler the handler for the auto-opened first stream
     * @param loop the selector loop this engine's callbacks must run on
     * @param serverName the SNI server name
     * @return the new engine
     */
    public QuicEngine connect(QuicDatagramPath path, InetSocketAddress remote, ProtocolHandler handler,
            SelectorLoop loop, String serverName) {
        QuicEngine engine = newPathClientEngine(path, loop);
        engine.connectTo(remote, handler, serverName);
        return engine;
    }

    /**
     * Opens a client-mode {@link QuicEngine} sending and receiving over
     * {@code path} instead of a {@code DatagramChannel} (issue #392),
     * notified via {@code connHandler} once the handshake completes, for
     * connection-level protocols (HTTP/3) that manage their own streams.
     *
     * @param path the datagram path
     * @param remote the address this connection's peer is considered to
     *        be at -- for QUIC connection state and diagnostics only;
     *        {@code path} is what the packets actually travel over
     * @param connHandler notified once the handshake completes
     * @param loop the selector loop this engine's callbacks must run on
     * @param serverName the SNI server name
     * @return the new engine
     */
    public QuicEngine connect(QuicDatagramPath path, InetSocketAddress remote,
            QuicEngine.ConnectionAcceptedHandler connHandler, SelectorLoop loop, String serverName) {
        QuicEngine engine = newPathClientEngine(path, loop);
        engine.connectTo(remote, null, connHandler, serverName);
        return engine;
    }

    /**
     * Opens a client-mode {@link QuicEngine} sending and receiving over
     * {@code path} instead of a {@code DatagramChannel} (issue #392),
     * notified via {@code connHandler} once the handshake completes and
     * {@code earlyDataHandler} if 0-RTT (RFC 9001 section 4.6.1) becomes
     * available first -- see the {@code DatagramChannel}-backed overload
     * of this method for why the call is routed through {@code loop}
     * rather than run synchronously.
     *
     * @param path the datagram path
     * @param remote the address this connection's peer is considered to
     *        be at -- for QUIC connection state and diagnostics only;
     *        {@code path} is what the packets actually travel over
     * @param connHandler notified once the handshake completes
     * @param earlyDataHandler notified once 0-RTT send keys are ready, may be null
     * @param loop the selector loop this engine's callbacks must run on
     * @param serverName the SNI server name, or null (e.g. DoQ)
     * @return the new engine
     */
    public QuicEngine connect(QuicDatagramPath path, final InetSocketAddress remote,
            QuicEngine.ConnectionAcceptedHandler connHandler, final QuicEngine.EarlyDataHandler earlyDataHandler,
            SelectorLoop loop, String serverName) {
        final QuicEngine engine = newPathClientEngine(path, loop);
        loop.invokeLater(new Runnable() {
            @Override
            public void run() {
                engine.connectTo(remote, null, connHandler, earlyDataHandler, serverName);
            }
        });
        return engine;
    }

    private QuicEngine newPathClientEngine(QuicDatagramPath path, SelectorLoop loop) {
        checkRuntime(loop);
        QuicEngine engine = new QuicEngine(this, false);
        engine.init(path);
        engine.setSelectorLoop(loop);
        return engine;
    }

    /** Accepts any peer certificate -- used only when {@code verifyPeer} is explicitly disabled. */
    private static final class PermissiveTrustManager implements X509TrustManager {

        static final PermissiveTrustManager INSTANCE = new PermissiveTrustManager();

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
