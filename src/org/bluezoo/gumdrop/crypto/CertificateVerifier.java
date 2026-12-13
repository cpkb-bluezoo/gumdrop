/*
 * CertificateVerifier.java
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

package org.bluezoo.gumdrop.crypto;

import java.io.ByteArrayInputStream;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;

import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * Certificate chain parsing and verification for the TLS 1.3 handshake
 * engine, over JCA's built-in X.509 stack ({@link CertificateFactory},
 * {@link X509TrustManager}) rather than a hand-rolled ASN.1 parser --
 * gumdrop's whole premise is JCA, and unlike some other language
 * ecosystems, JCA's X.509/PKIX support is mature and complete, so there
 * is nothing here worth reimplementing.
 *
 * <p>Trust is expressed as an {@link X509TrustManager}, not a bare
 * {@code Set<TrustAnchor>}: this is the same type gumdrop's own PEM/CA
 * loading ({@code PemCredentials#loadTrustManager}) and every other trust
 * configuration in the codebase already speaks (including an explicitly
 * permissive "accept anything" manager for insecure/test configurations,
 * which has no non-empty anchor set to hand a
 * {@code PKIXParameters}-based validator at all). Delegating the actual
 * path validation to the supplied {@link X509TrustManager} means a
 * caller can plug in the platform default trust store
 * ({@link TrustManagerFactory#getDefaultAlgorithm}), a private CA, or a
 * deliberately permissive manager, uniformly.
 *
 * <p>Revocation checking (OCSP/CRL) is deliberately not performed here --
 * out of scope for the handshake engine itself, matching hopf's own
 * explicit non-goal: the engine's job is validating that the presented
 * chain is a trusted, correctly-signed path for the presented name, not
 * real-world responder availability and network reachability policy. A
 * caller wanting revocation checking configures it into the supplied
 * {@link X509TrustManager} (e.g. via {@code PKIXRevocationChecker})
 * itself.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public final class CertificateVerifier {

    // GeneralName forms of a subject alternative name (RFC 5280 section 4.2.1.6)
    private static final int SAN_DNS_NAME = 2;
    private static final int SAN_IP_ADDRESS = 7;

    private CertificateVerifier() {
    }

    /**
     * Parses a DER certificate chain as presented on the wire (leaf
     * first) into {@link X509Certificate} objects.
     *
     * @param derChain the DER-encoded certificates, leaf first
     * @param crypto the services the certificate factory comes from
     * @return the parsed certificates, in the same order
     * @throws CertificateException if any certificate is malformed, or no
     *         X.509 certificate factory is available
     */
    public static List<X509Certificate> parseChain(List<byte[]> derChain, CryptoServices crypto)
            throws CertificateException {
        CertificateFactory factory;
        try {
            factory = crypto.certificateFactory("X.509");
        } catch (CertificateException e) {
            throw e;
        } catch (GeneralSecurityException e) {
            throw new CertificateException("No X.509 certificate factory available", e);
        }
        List<X509Certificate> result = new ArrayList<X509Certificate>(derChain.size());
        for (int i = 0; i < derChain.size(); i++) {
            byte[] der = derChain.get(i);
            X509Certificate cert = (X509Certificate) factory.generateCertificate(new ByteArrayInputStream(der));
            result.add(cert);
        }
        return result;
    }

    /**
     * Builds an {@link X509TrustManager} trusting exactly the given CA
     * certificates -- a convenience for tests and simple configurations
     * that have a certificate list rather than a {@link KeyStore} already
     * (mirrors {@code PemCredentials#loadTrustManager}'s own
     * key-store-from-certificates construction).
     *
     * @param certificates the trusted CA certificates
     * @param crypto the services the key store and trust manager factory come from
     * @return a trust manager trusting exactly these certificates
     * @throws GeneralSecurityException if the trust manager cannot be built
     */
    public static X509TrustManager trustManagerFromCertificates(List<X509Certificate> certificates,
            CryptoServices crypto) throws GeneralSecurityException {
        KeyStore trustStore = crypto.keyStore("PKCS12");
        try {
            trustStore.load(null, null);
        } catch (java.io.IOException e) {
            // Never thrown for an empty in-memory key store.
            throw new IllegalStateException(e);
        }
        for (int i = 0; i < certificates.size(); i++) {
            trustStore.setCertificateEntry("ca" + i, certificates.get(i));
        }
        TrustManagerFactory factory = crypto.trustManagerFactory();
        factory.init(trustStore);
        for (TrustManager manager : factory.getTrustManagers()) {
            if (manager instanceof X509TrustManager) {
                return (X509TrustManager) manager;
            }
        }
        throw new GeneralSecurityException("No X509TrustManager available");
    }

    /**
     * Verifies the certificate chain presented by a peer <em>server</em>:
     * delegates chain trust to {@code trustManager.checkServerTrusted}, then
     * (if a hostname is given) checks the leaf certificate's subject
     * alternative names against it.
     *
     * @param chain the server's certificate chain, leaf first
     * @param trustManager the configured trust manager
     * @param expectedHostname the hostname the server should be identified
     *                         as, or null to skip hostname checking
     * @return the verification result
     * @see #verifyClientChain
     */
    public static Result verifyChain(List<X509Certificate> chain, X509TrustManager trustManager,
            String expectedHostname) {
        if (chain.isEmpty()) {
            return Result.error("Empty certificate chain");
        }
        try {
            // JSSE trust managers accept only a fixed set of key-exchange
            // names here (ECDHE_RSA and the like), and "UNKNOWN" is the one
            // for a caller that does not know the key exchange
            trustManager.checkServerTrusted(chain.toArray(new X509Certificate[0]), "UNKNOWN");
        } catch (CertificateException e) {
            return Result.error("Certificate chain not trusted: " + e.getMessage());
        }

        if (expectedHostname != null && !matchesHostname(chain.get(0), expectedHostname)) {
            return Result.error("Certificate does not match hostname " + expectedHostname);
        }
        return Result.ok();
    }

    /**
     * Verifies the certificate chain presented by a peer <em>client</em>
     * (mutual TLS): delegates chain trust to
     * {@code trustManager.checkClientTrusted}, so that the certificate's
     * extended key usage is checked for client authentication, not server
     * authentication. There is no hostname to check a client against.
     *
     * @param chain the client's certificate chain, leaf first
     * @param trustManager the configured client trust manager
     * @return the verification result
     */
    public static Result verifyClientChain(List<X509Certificate> chain, X509TrustManager trustManager) {
        if (chain.isEmpty()) {
            return Result.error("Empty certificate chain");
        }
        try {
            trustManager.checkClientTrusted(chain.toArray(new X509Certificate[0]),
                    authType(chain.get(0)));
        } catch (CertificateException e) {
            return Result.error("Certificate chain not trusted: " + e.getMessage());
        }
        return Result.ok();
    }

    // The authentication type handed to a trust manager for a client
    // certificate: the algorithm of the leaf's public key (RSA, EC,
    // Ed25519, ...), which is what JSSE's key types name. Trust managers
    // require it to be non-empty.
    private static String authType(X509Certificate leaf) {
        String algorithm = leaf.getPublicKey().getAlgorithm();
        return (algorithm != null && !algorithm.isEmpty()) ? algorithm : "UNKNOWN";
    }

    /**
     * Checks a certificate's identity against the name the peer was reached
     * by, which is either a host name or an IP address literal. Chain trust
     * validation alone does not perform this check -- it establishes trust in
     * the chain, not identity of the presented name, so it is done here as a
     * distinct step.
     *
     * <p>An address literal is matched against the {@code iPAddress} subject
     * alternative names only, compared as addresses; neither a
     * {@code dNSName} nor the Common Name identifies an address
     * (RFC 9525 section 6).
     *
     * <p>A host name is matched case-insensitively, with a single
     * leftmost-label wildcard permitted (e.g. {@code *.example.com}), against
     * the {@code dNSName} subject alternative names, falling back to the
     * Subject Common Name only when the certificate has <em>no</em>
     * {@code dNSName} entry at all -- a real, common case (certificates
     * generated by keytool are typically {@code CN=...} only). If
     * {@code dNSName} entries are present but none match, that is a mismatch.
     *
     * @param cert the certificate to check
     * @param hostname the expected host name or address literal; an IPv6
     *                 address may be written in square brackets
     * @return true if the certificate identifies {@code hostname}
     */
    public static boolean matchesHostname(X509Certificate cert, String hostname) {
        Collection<List<?>> sans;
        try {
            sans = cert.getSubjectAlternativeNames();
        } catch (CertificateException e) {
            sans = null;
        }
        byte[] address = parseAddressLiteral(hostname);
        if (address != null) {
            return matchesAddress(sans, address);
        }
        String normalizedHost = hostname.toLowerCase(Locale.ROOT);
        if (sans != null) {
            boolean hasDnsNameSan = false;
            for (List<?> san : sans) {
                Integer type = (Integer) san.get(0);
                if (type.intValue() != SAN_DNS_NAME) {
                    continue;
                }
                hasDnsNameSan = true;
                if (matchesDnsPattern((String) san.get(1), normalizedHost)) {
                    return true;
                }
            }
            if (hasDnsNameSan) {
                return false;
            }
        }
        String commonName = subjectCommonName(cert);
        return commonName != null && matchesDnsPattern(commonName, normalizedHost);
    }

    /**
     * Returns whether a peer name is an IP address literal rather than a host
     * name: a dotted-quad IPv4 address, or an IPv6 address with or without
     * square brackets. Nothing is looked up.
     *
     * @param name the host name or address literal
     * @return true if {@code name} is an address
     */
    public static boolean isAddressLiteral(String name) {
        return parseAddressLiteral(name) != null;
    }

    private static boolean matchesAddress(Collection<List<?>> sans, byte[] address) {
        if (sans == null) {
            return false;
        }
        for (List<?> san : sans) {
            Integer type = (Integer) san.get(0);
            if (type.intValue() != SAN_IP_ADDRESS) {
                continue;
            }
            byte[] candidate = parseAddressLiteral((String) san.get(1));
            if (candidate != null && Arrays.equals(candidate, address)) {
                return true;
            }
        }
        return false;
    }

    // The bytes of an address literal, or null if the text is a name
    private static byte[] parseAddressLiteral(String text) {
        String literal = text;
        if (literal.startsWith("[") && literal.endsWith("]")) {
            literal = literal.substring(1, literal.length() - 1);
        }
        if (literal.indexOf(':') < 0) {
            return parseIpv4(literal);
        }
        // A host name cannot contain a colon, and InetAddress only parses
        // (never looks up) text that does
        try {
            return InetAddress.getByName(literal).getAddress();
        } catch (UnknownHostException e) {
            return null;
        }
    }

    private static byte[] parseIpv4(String text) {
        byte[] address = new byte[4];
        int octet = 0;
        int value = 0;
        int digits = 0;
        int length = text.length();
        for (int i = 0; i <= length; i++) {
            char c = (i < length) ? text.charAt(i) : '.';
            if (c >= '0' && c <= '9' && digits < 3) {
                value = value * 10 + (c - '0');
                digits++;
            } else if (c == '.' && digits > 0 && value <= 255 && octet < 4) {
                address[octet++] = (byte) value;
                value = 0;
                digits = 0;
            } else {
                return null;
            }
        }
        return (octet == 4) ? address : null;
    }

    private static boolean matchesDnsPattern(String pattern, String normalizedHost) {
        String normalizedPattern = pattern.toLowerCase(Locale.ROOT);
        if (normalizedPattern.startsWith("*.")) {
            String suffix = normalizedPattern.substring(1);
            int firstDot = normalizedHost.indexOf('.');
            return firstDot >= 0 && normalizedHost.substring(firstDot).equals(suffix);
        }
        return normalizedPattern.equals(normalizedHost);
    }

    private static String subjectCommonName(X509Certificate cert) {
        try {
            javax.naming.ldap.LdapName subject =
                    new javax.naming.ldap.LdapName(cert.getSubjectX500Principal().getName());
            for (int i = subject.size() - 1; i >= 0; i--) {
                javax.naming.ldap.Rdn rdn = subject.getRdn(i);
                if (rdn.getType().equalsIgnoreCase("CN")) {
                    return String.valueOf(rdn.getValue());
                }
            }
        } catch (javax.naming.InvalidNameException e) {
            return null;
        }
        return null;
    }

    /**
     * The outcome of a {@link #verifyChain} call: either ok, or a
     * human-readable reason it failed. A distinct result type rather than
     * a thrown exception, matching this engine's convention that
     * verification outcomes are ordinary values, not exceptions-as-control-flow
     * at the engine boundary.
     */
    public static final class Result {

        private final boolean ok;
        private final String error;

        private Result(boolean ok, String error) {
            this.ok = ok;
            this.error = error;
        }

        private static Result ok() {
            return new Result(true, null);
        }

        private static Result error(String message) {
            return new Result(false, message);
        }

        /**
         * Returns whether the chain verified successfully.
         *
         * @return true if the chain is trusted (and, if a hostname was
         *         given, matches it)
         */
        public boolean isOk() {
            return ok;
        }

        /**
         * Returns the reason verification failed.
         *
         * @return a human-readable error message, or null if {@link #isOk}
         *         is true
         */
        public String getError() {
            return error;
        }

    }

}
