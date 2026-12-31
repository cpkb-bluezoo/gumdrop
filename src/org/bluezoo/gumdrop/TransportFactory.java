/*
 * TransportFactory.java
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

package org.bluezoo.gumdrop;

import org.bluezoo.gumdrop.crypto.CryptoPolicy;
import org.bluezoo.gumdrop.crypto.CryptoServices;
import org.bluezoo.gumdrop.crypto.NamedGroup;
import org.bluezoo.gumdrop.tls.HandshakeConfig;
import org.bluezoo.gumdrop.tls.HandshakeRole;
import org.bluezoo.gumdrop.tls.KeystoreFormat;
import org.bluezoo.gumdrop.tls.ServerCredentials;
import org.bluezoo.gumdrop.tls.Tls12HandshakeConfig;
import org.bluezoo.gumdrop.telemetry.TelemetryConfig;
import org.bluezoo.gumdrop.telemetry.EventLogger;

import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Abstract base class for transport endpoint factories.
 *
 * <p>TransportFactory provides a shared configuration surface for all
 * transport types (TCP, UDP, QUIC):
 * <ul>
 * <li>Security configuration (keystore, certificates, cipher suites,
 *     named groups)</li>
 * <li>Telemetry configuration</li>
 * <li>Network buffer limits</li>
 * </ul>
 *
 * <p>Subclasses translate the shared configuration into the appropriate
 * backend:
 * <ul>
 * <li>TcpTransportFactory -- the in-tree {@link org.bluezoo.gumdrop.tls}
 *     engine, TLS 1.3 or TLS 1.2 (a deployment-time choice, see
 *     {@code TcpTransportFactory#setTlsVersion})</li>
 * <li>UdpTransportFactory -- in-tree DTLS 1.2 engine (see {@code Dtls12RecordEngine})</li>
 * <li>{@link org.bluezoo.gumdrop.quic.QuicTransportFactory} -- the
 *     pure-Java {@link org.bluezoo.gumdrop.quic} engine (always TLS 1.3)</li>
 * </ul>
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see Endpoint
 * @see ProtocolHandler
 */
public abstract class TransportFactory {


    /** Default maximum network input buffer size: 1 MB */
    public static final int DEFAULT_MAX_NET_IN_SIZE = 1024 * 1024;

    /** Default maximum network output buffer size: 4 MB */
    public static final int DEFAULT_MAX_NET_OUT_SIZE = 4 * 1024 * 1024;

    // -- Security configuration --

    protected boolean secure;
    protected Path keystoreFile;
    protected String keystorePass;
    protected KeystoreFormat keystoreFormat = KeystoreFormat.PKCS12;

    /**
     * PEM certificate chain file path (used by QUIC; also accepted for TCP
     * as an alternative to keystore).
     */
    protected Path certFile;

    /**
     * PEM private key file path (used by QUIC; also accepted for TCP
     * as an alternative to keystore).
     */
    protected Path keyFile;

    /**
     * Truststore file for validating peer certificates (e.g. client certs
     * in mutual TLS). When null, the JVM default truststore is used.
     */
    protected Path truststoreFile;

    /**
     * Truststore password.
     */
    protected String truststorePass;

    /**
     * Truststore format (default PKCS12).
     */
    protected KeystoreFormat truststoreFormat = KeystoreFormat.PKCS12;

    /**
     * TLS 1.3 cipher suites (colon-separated IANA names).
     * Example: "TLS_AES_256_GCM_SHA384:TLS_CHACHA20_POLY1305_SHA256"
     * Consulted by all transports using the in-tree TLS stack. Unrecognised
     * names are logged and skipped; QUIC additionally filters against what
     * its AEAD layer implements (AES-128/256-GCM, ChaCha20-Poly1305).
     */
    protected String cipherSuites;

    /**
     * Allowed key exchange groups / named curves (colon-separated),
     * by IANA TLS Supported Groups registry name, e.g.
     * "X25519MLKEM768:x25519:secp256r1". Hybrid post-quantum groups
     * ({@code X25519MLKEM768}, {@code SecP256r1MLKEM768},
     * {@code SecP384r1MLKEM1024}) are supported by the in-tree
     * {@link org.bluezoo.gumdrop.tls.HandshakeEngine}. A client offers these
     * groups; a server negotiates the first of them that the client
     * also supports.
     */
    protected String namedGroups;

    /**
     * Optional pinned server certificate fingerprint for client-side
     * connections. When set, the client verifies that the server's
     * leaf certificate matches this SHA-256 fingerprint after the
     * normal chain validation. Format: colon-separated lowercase hex
     * (e.g. "ab:cd:ef:01:23:...") with optional "SHA-256:" prefix.
     */
    protected String pinnedCertFingerprint;

    /** Server: binary {@code ECHConfigList} file for TLS 1.3 ECH decryption. */
    protected Path echConfigListFile;
    /** Server: 32-byte X25519 ECH private key file (raw or hex). */
    protected Path echPrivateKeyFile;
    /** Server: require clients to offer outer ECH (RFC 9849 section 7.3). */
    protected boolean echServerRequired;

    // -- Telemetry --

    protected TelemetryConfig telemetryConfig;
    private TelemetryConfig standaloneTelemetry;

    /**
     * Returns the telemetry configuration this factory's events go to:
     * the one it was given, else one of its own, which prints events
     * through {@code java.util.logging}. Never null.
     *
     * @return the configuration
     */
    protected synchronized TelemetryConfig eventTelemetry() {
        if (telemetryConfig != null) {
            return telemetryConfig;
        }
        if (standaloneTelemetry == null) {
            standaloneTelemetry = new TelemetryConfig();
        }
        return standaloneTelemetry;
    }

    private EventLogger events() {
        return eventTelemetry().getLogger(TransportFactory.class, Gumdrop.L10N);
    }

    // -- Disallowed cryptography --

    private static final String WARN_DISALLOWED_CRYPTO_PROPERTY = "gumdrop.warnDisallowedCrypto";

    private boolean warnDisallowedCrypto = true;
    private Clock cryptoPolicyClock = Clock.systemUTC();

    /**
     * Sets whether a server logs a warning when it starts and its
     * configuration still uses cryptography that NIST has disallowed (see
     * {@link CryptoPolicy}). On by default, and off for the whole JVM when
     * the system property {@code gumdrop.warnDisallowedCrypto} is
     * {@code false}; an operator who has chosen to stay on a 256-bit curve
     * turns it off.
     *
     * @param warnDisallowedCrypto false to suppress the warning
     */
    public void setWarnDisallowedCrypto(boolean warnDisallowedCrypto) {
        this.warnDisallowedCrypto = warnDisallowedCrypto;
    }

    /**
     * Returns whether this server warns about disallowed cryptography.
     *
     * @return true if it does
     */
    public boolean isWarnDisallowedCrypto() {
        return warnDisallowedCrypto;
    }

    /**
     * Sets the clock the warning about disallowed cryptography reads the date
     * from, for a test; the system clock by default.
     *
     * @param clock the clock
     */
    protected void setCryptoPolicyClock(Clock clock) {
        this.cryptoPolicyClock = clock;
    }

    /**
     * Logs a warning for each kind of cryptography a server is configured to
     * use that is disallowed on today's date: one for key exchange groups,
     * one for the certificate key. Called once from a server factory's
     * {@code start()}, after it has resolved its settings. A factory with
     * neither credentials nor a resolver is a client and is not asked.
     *
     * @param tls13Groups the resolved TLS 1.3 groups, or null for the
     *        engine's default list
     * @param tls13 whether the server speaks TLS 1.3 (or DTLS 1.3, QUIC)
     * @param tls12Groups the resolved TLS 1.2 groups, or null for the
     *        engine's default list
     * @param tls12 whether the server speaks TLS 1.2 (or DTLS 1.2)
     * @param credentials the server credentials, or null if there are none
     *        or they are chosen per name
     * @param server whether the factory has credentials or a resolver
     */
    protected final void warnOnDisallowedCrypto(List<NamedGroup> tls13Groups, boolean tls13,
            List<NamedGroup> tls12Groups, boolean tls12, ServerCredentials credentials, boolean server) {
        if (!server || !warnDisallowedCrypto
                || "false".equalsIgnoreCase(System.getProperty(WARN_DISALLOWED_CRYPTO_PROPERTY))) {
            return;
        }
        CryptoPolicy policy = new CryptoPolicy(cryptoPolicyClock);
        if (!policy.isInForce()) {
            return;
        }
        Set<NamedGroup> offered = new LinkedHashSet<NamedGroup>();
        if (tls13) {
            offered.addAll(tls13Groups != null ? tls13Groups
                    : new HandshakeConfig(HandshakeRole.SERVER, getCryptoServices()).getNamedGroups());
        }
        if (tls12) {
            offered.addAll(tls12Groups != null ? tls12Groups
                    : new Tls12HandshakeConfig(HandshakeRole.SERVER, getCryptoServices()).getNamedGroups());
        }
        List<NamedGroup> disallowed = policy.disallowedGroups(new ArrayList<NamedGroup>(offered));
        String date = policy.getDisallowedAfter().toString();
        if (!disallowed.isEmpty()) {
            StringBuilder names = new StringBuilder();
            for (int i = 0; i < disallowed.size(); i++) {
                if (i > 0) {
                    names.append(':');
                }
                names.append(disallowed.get(i).getName());
            }
            events().warn("warn.disallowed_crypto_groups").attr("groups", names.toString())
                    .attr("date", date).emit();
        }
        if (credentials != null) {
            String key = policy.describeDisallowedKey(credentials.getPrivateKey());
            if (key != null) {
                events().warn("warn.disallowed_crypto_certificate").attr("key", key)
                        .attr("date", date).emit();
            }
        }
    }

    /**
     * Resolves a {@link #setNamedGroups} value without logging anything
     * about names it does not recognise, for a caller that only needs to
     * know what will be offered.
     *
     * @param raw the configured value, or null
     * @return the groups, or null for the engine's default list
     */
    protected final List<NamedGroup> resolveNamedGroupsQuietly(String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        List<NamedGroup> resolved = new ArrayList<NamedGroup>();
        String[] names = raw.split(":");
        for (int i = 0; i < names.length; i++) {
            NamedGroup group = NamedGroup.fromName(names[i].trim());
            if (group != null) {
                resolved.add(group);
            }
        }
        return resolved.isEmpty() ? null : resolved;
    }

    // -- Cryptography --

    /**
     * The services every TLS, DTLS and QUIC engine this factory creates
     * draws on: the runtime's own once {@link #start(Gumdrop)} has run,
     * otherwise a standalone set that pins no provider.
     */
    private CryptoServices crypto;

    /**
     * Returns the cryptographic services this factory's engines draw on.
     * A factory started under a runtime returns that runtime's; one
     * started, or used, without a runtime returns a standalone set that
     * pins no provider.
     *
     * @return the services, never null
     */
    public synchronized CryptoServices getCryptoServices() {
        if (crypto == null) {
            crypto = new CryptoServices();
        }
        return crypto;
    }

    /**
     * Checks that this factory may create endpoints under a runtime. A
     * runtime in {@link Gumdrop#isFipsMode() FIPS mode} accepts only a
     * factory {@link #start(Gumdrop) started under it}, since a factory
     * started on its own draws on the JVM's provider list rather than the
     * runtime's pinned provider. Outside FIPS mode any factory is
     * accepted.
     *
     * @param gumdrop the runtime an endpoint is being created under
     * @throws IllegalStateException if the runtime is in FIPS mode and
     *         this factory was not started under it
     */
    public void checkRuntime(Gumdrop gumdrop) {
        if (gumdrop.isFipsMode() && getCryptoServices() != gumdrop.getCryptoServices()) {
            throw new IllegalStateException(getDescription()
                    + " was not started under this FIPS runtime: call start(Gumdrop) with it");
        }
    }

    // -- Buffer limits --

    private int maxNetInSize = DEFAULT_MAX_NET_IN_SIZE;
    private int maxNetOutSize = DEFAULT_MAX_NET_OUT_SIZE;

    protected TransportFactory() {
    }

    // -- Security setters --

    /**
     * Sets whether endpoints created by this factory are secured immediately.
     *
     * <p>For TCP, false means plaintext with optional STARTTLS.
     * For QUIC, this is always effectively true (QUIC mandates TLS 1.3).
     *
     * @param secure true for immediate security
     */
    public void setSecure(boolean secure) {
        this.secure = secure;
    }

    /**
     * Returns whether endpoints created by this factory are secured.
     *
     * @return true if secure
     */
    public boolean isSecure() {
        return secure;
    }

    /**
     * Sets the Java keystore file path.
     * Used by all transports (TCP/TLS, DTLS, QUIC) via
     * {@link org.bluezoo.gumdrop.util.TlsUtils}.
     *
     * @param file the keystore file path
     */
    public void setKeystoreFile(Path file) {
        this.keystoreFile = file;
    }

    /**
     * Sets the Java keystore password.
     *
     * @param pass the keystore password
     */
    public void setKeystorePass(String pass) {
        this.keystorePass = pass;
    }

    /**
     * Sets the Java keystore format.
     * Defaults to "PKCS12".
     *
     * @param format the keystore format (e.g., "PKCS12", "JKS")
     */
    public void setKeystoreFormat(KeystoreFormat format) {
        this.keystoreFormat = format;
    }

    /**
     * Sets the truststore file path for validating peer certificates.
     *
     * <p>For server mode this is used to validate client certificates
     * when mutual TLS is enabled ({@code needClientAuth}).
     * When not set, the JVM default truststore is used.
     *
     * @param file the truststore file path
     */
    public void setTruststoreFile(Path file) {
        this.truststoreFile = file;
    }

    /**
     * Sets the truststore password.
     *
     * @param pass the truststore password
     */
    public void setTruststorePass(String pass) {
        this.truststorePass = pass;
    }

    /**
     * Sets the truststore format.
     * Defaults to "PKCS12".
     *
     * @param format the truststore format (e.g., "PKCS12", "JKS")
     */
    public void setTruststoreFormat(KeystoreFormat format) {
        this.truststoreFormat = format;
    }

    /**
     * Sets the PEM certificate chain file path.
     *
     * <p>Alternative to {@link #setKeystoreFile} on any transport. Loaded
     * into {@link org.bluezoo.gumdrop.tls.ServerCredentials} via
     * {@link org.bluezoo.gumdrop.quic.tls.PemCredentials}.
     *
     * @param path the certificate chain PEM file path
     */
    public void setCertFile(Path path) {
        this.certFile = path;
    }

    /**
     * Sets the PEM private key file path.
     *
     * <p>Alternative to {@link #setKeystoreFile} on any transport. Must be
     * unencrypted PEM (PKCS#8 or traditional format).
     *
     * @param path the private key PEM file path
     */
    public void setKeyFile(Path path) {
        this.keyFile = path;
    }

    /**
     * Sets the allowed TLS 1.3 cipher suites.
     *
     * <p>Accepts a colon-separated list of cipher suite names in
     * canonical (IANA) form. Applied by the in-tree handshake engines on
     * TCP, DTLS, and QUIC client connections; QUIC server listeners filter
     * against the QUIC AEAD layer (see {@code QuicTransportFactory}).
     *
     * <p>Example: "TLS_AES_256_GCM_SHA384:TLS_AES_128_GCM_SHA256"
     *
     * @param cipherSuites the cipher suite list
     */
    public void setCipherSuites(String cipherSuites) {
        this.cipherSuites = cipherSuites;
    }

    /**
     * Sets the allowed key exchange groups / named curves.
     *
     * <p>Accepts a colon-separated list of IANA TLS Supported Groups
     * registry names (case-insensitive), in preference order; an
     * unrecognised name is logged and skipped. Honoured by the in-tree
     * {@link org.bluezoo.gumdrop.tls.HandshakeEngine} on TCP, DTLS, and
     * QUIC, client and server.
     *
     * @param namedGroups the named group list
     */
    public void setNamedGroups(String namedGroups) {
        this.namedGroups = namedGroups;
    }

    /**
     * Sets an optional pinned server certificate fingerprint for
     * client-side connections.
     *
     * <p>When set, the client verifies that the server's leaf
     * certificate has this SHA-256 fingerprint after the normal chain
     * validation. If it doesn't match, the handshake fails.
     *
     * @param fingerprint colon-separated hex with optional
     *                    "SHA-256:" prefix
     */
    public void setPinnedCertFingerprint(String fingerprint) {
        if (fingerprint != null && fingerprint.startsWith("SHA-256:")) {
            fingerprint = fingerprint.substring(8);
        }
        this.pinnedCertFingerprint = fingerprint != null
                ? fingerprint.toLowerCase() : null;
    }

    /**
     * Returns the pinned server certificate fingerprint.
     *
     * @return the fingerprint, or null if not configured
     */
    public String getPinnedCertFingerprint() {
        return pinnedCertFingerprint;
    }

    // -- Telemetry --

    /**
     * Returns the telemetry configuration for this factory.
     *
     * @return the telemetry configuration, or null if not configured
     */
    public TelemetryConfig getTelemetryConfig() {
        return telemetryConfig;
    }

    /**
     * Sets the telemetry configuration for this factory.
     *
     * @param telemetryConfig the telemetry configuration
     */
    public void setTelemetryConfig(TelemetryConfig telemetryConfig) {
        this.telemetryConfig = telemetryConfig;
    }

    /**
     * Returns true if metrics collection is enabled.
     *
     * @return true if telemetry is configured with metrics enabled
     */
    protected boolean isMetricsEnabled() {
        return telemetryConfig != null && telemetryConfig.isMetricsEnabled();
    }

    /**
     * Returns the maximum allowed size for the network input buffer.
     *
     * @return the maximum buffer size in bytes
     */
    public int getMaxNetInSize() {
        return maxNetInSize;
    }

    /**
     * Sets the maximum allowed size for the network input buffer.
     *
     * <p>If an endpoint's input buffer exceeds this limit, the endpoint
     * will be closed with an error. Set to 0 to disable the limit
     * (not recommended).
     *
     * @param size the maximum buffer size in bytes
     */
    public void setMaxNetInSize(int size) {
        this.maxNetInSize = size;
    }

    /**
     * Returns the maximum outbound network buffer size in bytes. When a
     * connection's pending write buffer would exceed this size (because the
     * peer is not draining), the connection is closed instead of buffering
     * unbounded data off-heap. 0 disables the limit.
     *
     * @return the maximum outbound buffer size in bytes, or 0 for unlimited
     */
    public int getMaxNetOutSize() {
        return maxNetOutSize;
    }

    /**
     * Sets the maximum outbound network buffer size in bytes.
     *
     * @param size the maximum buffer size in bytes, or 0 for unlimited
     */
    public void setMaxNetOutSize(int size) {
        this.maxNetOutSize = size;
    }

    public void setEchConfigListFile(Path echConfigListFile) {
        this.echConfigListFile = echConfigListFile;
    }

    public void setEchPrivateKeyFile(Path echPrivateKeyFile) {
        this.echPrivateKeyFile = echPrivateKeyFile;
    }

    public void setEchServerRequired(boolean echServerRequired) {
        this.echServerRequired = echServerRequired;
    }

    public Path getEchConfigListFile() {
        return echConfigListFile;
    }

    public Path getEchPrivateKeyFile() {
        return echPrivateKeyFile;
    }

    public boolean isEchServerRequired() {
        return echServerRequired;
    }

    // -- Lifecycle --

    /**
     * Starts this factory under a runtime, whose {@link
     * Gumdrop#getCryptoServices() cryptographic services} every engine the
     * factory creates then draws on. This is how listeners and clients
     * start the factories they manage.
     *
     * @param gumdrop the runtime
     */
    public final void start(Gumdrop gumdrop) {
        if (gumdrop == null) {
            throw new NullPointerException("gumdrop");
        }
        synchronized (this) {
            crypto = gumdrop.getCryptoServices();
        }
        start();
    }

    /**
     * Starts this factory outside any runtime: its engines then draw on
     * a standalone set of cryptographic services that pins no provider.
     * Code with a runtime to hand calls {@link #start(Gumdrop)} instead.
     *
     * <p>Subclasses must call {@code super.start()} and then initialise
     * their transport-specific security context (in-tree TLS engines,
     * QUIC {@code SSL_CTX}, etc.).
     */
    public void start() {
        getCryptoServices();
    }

    /**
     * Stops this factory and releases resources.
     */
    protected void stop() {
    }

    /**
     * Returns a short description of this factory for logging.
     *
     * @return the description
     */
    protected abstract String getDescription();
    /**
     * Resolves a colon-separated {@link #setNamedGroups} value against
     * {@link NamedGroup}, in configured order. Names are those of the
     * IANA TLS Supported Groups registry; an unrecognised name is logged
     * and skipped.
     *
     * @param raw the configured value, or null
     * @return the resolved groups, or null if none were configured or
     *         recognised (the engine's own default order then applies)
     */
    List<NamedGroup> resolveNamedGroups(String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        List<NamedGroup> resolved = new ArrayList<NamedGroup>();
        String[] names = raw.split(":");
        for (int i = 0; i < names.length; i++) {
            String name = names[i].trim();
            if (name.isEmpty()) {
                continue;
            }
            NamedGroup group = NamedGroup.fromName(name);
            if (group != null) {
                resolved.add(group);
            } else {
                events().warn("warn.unrecognized_named_group").attr("group", name).emit();
            }
        }
        return resolved.isEmpty() ? null : resolved;
    }

    /**
     * Narrows a {@link #setNamedGroups} value to the classical groups the
     * TLS 1.2 / DTLS 1.2 engine implements: {@code x25519},
     * {@code secp256r1}, {@code secp384r1} and {@code secp521r1}, in
     * configured order. Hybrid and other groups are
     * TLS 1.3 only.
     *
     * @param raw the configured value, or null
     * @param warn whether to log the entries dropped, and a fallback to
     *        the default; false when the same value also drives a TLS 1.3
     *        engine that does use the dropped entries
     * @return the usable groups, or null for the engine's default
     *         (x25519 then secp256r1)
     */
    List<NamedGroup> resolveTls12NamedGroups(String raw, boolean warn) {
        List<NamedGroup> all = resolveNamedGroups(raw);
        if (all == null) {
            return null;
        }
        List<NamedGroup> usable = new ArrayList<NamedGroup>();
        for (int i = 0; i < all.size(); i++) {
            NamedGroup group = all.get(i);
            if (!group.isHybrid()) {
                if (!usable.contains(group)) {
                    usable.add(group);
                }
            } else if (warn) {
                events().warn("warn.tls12_named_groups_ignored").attr("group", group.getName()).emit();
            }
        }
        if (usable.isEmpty()) {
            if (warn) {
                events().warn("warn.tls12_named_groups_default").attr("named_groups", raw).emit();
            }
            return null;
        }
        return usable;
    }

}
