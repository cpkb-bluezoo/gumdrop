/*
 * HandshakeEngine.java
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

import org.bluezoo.gumdrop.crypto.Hpke;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.bluezoo.gumdrop.crypto.CertificateVerifier;
import org.bluezoo.gumdrop.crypto.CryptoServices;
import org.bluezoo.gumdrop.crypto.KeyExchange;
import org.bluezoo.gumdrop.crypto.NamedGroup;
import org.bluezoo.gumdrop.crypto.SignatureScheme;

/**
 * A TLS 1.3 handshake state machine (RFC 8446 section 4), driven
 * reactively: {@link #start} and {@link #processMessage} take complete
 * handshake messages and push every outcome -- bytes to send, secrets
 * becoming available, failures -- to a {@link TlsEventSink}, with no
 * meaningful return value of their own. There is no
 * "call a method and block until the handshake finishes" entry point.
 *
 * <p>Scope (see the class's own package documentation for the fuller
 * picture): a full handshake, HelloRetryRequest, session resumption/PSK/
 * 0-RTT, post-handshake NewSessionTicket, and client certificate
 * authentication (mTLS, {@link HandshakeConfig#getClientAuthPolicy}),
 * over either QUIC's CRYPTO stream framing or ({@link HandshakeMode#TCP_RECORD_LAYER})
 * a TLS record layer. {@code KeyUpdate} is real only in
 * {@link HandshakeMode#TCP_RECORD_LAYER} mode -- see
 * {@link #requestKeyUpdate} -- since RFC 9001 section 4.6 forbids it over
 * QUIC entirely. No TLS 1.2, no DTLS.
 *
 * <p>A client sends key shares for the groups of
 * {@link HandshakeConfig#getClientInitialKeyShareGroups()} and advertises
 * every configured group, so a server that accepts an offered share (as this
 * engine's servers do over TCP, DTLS and QUIC) never needs
 * {@code HelloRetryRequest} for another gumdrop peer. The retry exists for a
 * server that insists on a group the client sent no share for, and the
 * client generates that share only then.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see <a href="https://www.rfc-editor.org/rfc/rfc8446#section-4">RFC 8446 section 4</a>
 */
public final class HandshakeEngine {

    private String peerServerName;
    private static final List<SignatureScheme> ALL_SIGNATURE_SCHEMES;
    static {
        SignatureScheme[] values = SignatureScheme.values();
        List<SignatureScheme> schemes = new ArrayList<SignatureScheme>(values.length);
        for (int i = 0; i < values.length; i++) {
            schemes.add(values[i]);
        }
        ALL_SIGNATURE_SCHEMES = Collections.unmodifiableList(schemes);
    }

    /** Every scheme the engine offers in {@code signature_algorithms}, except those outside the FIPS profile under a FIPS runtime. */
    private static final List<SignatureScheme> FIPS_SIGNATURE_SCHEMES =
            Collections.unmodifiableList(FipsProfile.filterSchemes(ALL_SIGNATURE_SCHEMES));

    /**
     * The signature schemes this engine offers, accepts in a peer's
     * {@code CertificateVerify} and lists in a {@code CertificateRequest}:
     * all of them, or under a FIPS runtime those in the approved profile.
     */
    private List<SignatureScheme> supportedSignatureSchemes() {
        return config.isFipsMode() ? FIPS_SIGNATURE_SCHEMES : ALL_SIGNATURE_SCHEMES;
    }

    private enum State {
        INITIAL,
        WAIT_SERVER_HELLO,
        WAIT_ENCRYPTED_EXTENSIONS,
        WAIT_CERTIFICATE,
        WAIT_CERTIFICATE_VERIFY,
        WAIT_SERVER_FINISHED,
        WAIT_CLIENT_CERTIFICATE,
        WAIT_CLIENT_CERTIFICATE_VERIFY,
        WAIT_CLIENT_FINISHED,
        COMPLETE,
        FAILED
    }

    private final HandshakeConfig config;
    private final CryptoServices crypto;

    private State state = State.INITIAL;
    private Transcript transcript;
    private CipherSuite negotiatedSuite;
    private NamedGroup negotiatedGroup;
    private KeySchedule keySchedule;
    private String negotiatedAlpn;
    private byte[] hashThroughServerFinished;
    private List<X509Certificate> peerCertificateChain;
    private boolean resumed;
    // Server role: this connection's QUIC transport parameters as sent, after
    // TransportParameterConsistencyChecker.localParametersFor has seen the
    // client's.
    private byte[] serverLocalTransportParameters;
    private byte[] resumptionMasterSecret;

    // Client-only state.
    private byte[] savedClientHelloBytes;
    private CompressedCertificateReceiver compressedCertificateReceiver;
    private Map<NamedGroup, KeyExchange> clientKeyExchanges;
    private byte[] clientHelloRandom;
    // Key log generations of the application traffic secrets: 0 after the
    // handshake, then one more per key update of that side's secret.
    private int clientTrafficSecretGeneration;
    private int serverTrafficSecretGeneration;
    private boolean clientRetried;
    private byte[] clientRetryCookie;
    private byte[] clientCertRequestContext;
    private List<SignatureScheme> clientCertRequestSchemes;
    /** Framed ClientHelloInner when ECH was offered; used after server acceptance. */
    private byte[] echClientHelloInnerFramed;
    private Hpke.SenderContext echHpkeSender;
    private boolean echOffered;
    private boolean echAccepted;
    private boolean echRejected;
    private EchConfig[] echRetryConfigs;
    /** GREASE ECH only (RFC 9849 section 6.2); not a real ECH offer. */
    private boolean echGreaseOffered;
    private byte[] echGreaseFirstClientHelloFramed;

    // Server-only state.
    private Hpke.RecipientContext echHpkeRecipient;
    private EchServerKey echServerKeyInUse;
    private NamedGroup serverRetryRequestedGroup;
    private boolean earlyDataAccepted;

    private final int localRecordSizeLimit;
    private int peerRecordSizeLimit = RecordSizeLimit.DEFAULT;
    // server: the client's QUIC transport parameters were reported with a HelloRetryRequest
    private boolean peerTransportParametersReported;

    private CertificateCompressionAlgorithm negotiatedCertCompression;

    // Set by whichever side sends/receives a HelloRetryRequest, to check
    // the eventual real ServerHello (client) or followup ClientHello
    // (server) did not change cipher suite across the retry -- an engine
    // instance only ever runs one role, so one field safely serves both.
    private CipherSuite retryCipherSuite;

    /**
     * Creates a handshake engine.
     *
     * @param config this side's configuration
     */
    public HandshakeEngine(HandshakeConfig config) {
        this.config = config;
        this.crypto = config.getCrypto();
        this.localRecordSizeLimit = RecordSizeLimit.localInboundLimit(
                config.getRecordSizeLimit(), config.isRecordSizeLimitEnabled());
    }

    /**
     * Starts the handshake. Only meaningful for the client role, which
     * builds and sends ClientHello (offering a PSK and, if configured, requesting
     * 0-RTT, when {@link HandshakeConfig#getSessionTicket} is set); a
     * no-op for the server role, which simply waits for
     * {@link #processMessage} to be called with one.
     *
     * @param sink where to push resulting events
     */
    public void start(TlsEventSink sink) {
        if (config.getRole() != HandshakeRole.CLIENT || state != State.INITIAL) {
            return;
        }
        sendClientHello(null, sink);
    }

    /**
     * Client role: a {@code ClientHello} was already placed on the wire by a
     * version-negotiating connector; continue from {@code WAIT_SERVER_HELLO}.
     */
    void clientNoteClientHelloSent(byte[] wire) {
        if (config.getRole() != HandshakeRole.CLIENT || state != State.INITIAL) {
            return;
        }
        savedClientHelloBytes = wire;
        state = State.WAIT_SERVER_HELLO;
    }

    /**
     * Outbound {@code ClientHello} handshake bytes after {@link #start} on a client.
     *
     * @return framed ClientHello, or null if not in the expected state
     */
    byte[] getClientHelloOutboundWire() {
        if (config.getRole() != HandshakeRole.CLIENT || state != State.WAIT_SERVER_HELLO) {
            return null;
        }
        return savedClientHelloBytes;
    }

    /**
     * Builds and sends a ClientHello -- the initial one ({@code retryGroup}
     * null) or a followup after a HelloRetryRequest ({@code retryGroup}
     * the group it requested). The initial case generates fresh key
     * shares for the groups of {@link HandshakeConfig#getClientInitialKeyShareGroups()}
     * and a fresh random; the followup case reuses the random (RFC 8446
     * section 4.1.4: the same {@code client_hello_random}) and sends only
     * the retry-requested group's share, generated now if the initial offer
     * carried none for it, never offers early data (forbidden after a retry, RFC 8446
     * section 4.1.2), and echoes back any cookie the retry carried.
     *
     * @param retryGroup the HelloRetryRequest-requested group, or null
     *                   for the initial ClientHello
     * @param sink where to push resulting events
     */
    private void sendClientHello(NamedGroup retryGroup, TlsEventSink sink) {
        boolean isRetry = (retryGroup != null);
        Map<NamedGroup, byte[]> shares = new LinkedHashMap<NamedGroup, byte[]>();
        if (isRetry) {
            KeyExchange retryExchange = clientKeyExchanges.get(retryGroup);
            if (retryExchange == null) {
                try {
                    retryExchange = KeyExchange.generate(retryGroup, crypto);
                } catch (GeneralSecurityException e) {
                    fail(sink, AlertDescription.INTERNAL_ERROR, "Could not generate key share: " + e.getMessage());
                    return;
                }
                clientKeyExchanges.put(retryGroup, retryExchange);
            }
            shares.put(retryGroup, retryExchange.getShareBytes());
        } else {
            clientKeyExchanges = new LinkedHashMap<NamedGroup, KeyExchange>();
            try {
                List<NamedGroup> shareGroups = config.getClientInitialKeyShareGroups();
                for (int i = 0; i < shareGroups.size(); i++) {
                    NamedGroup group = shareGroups.get(i);
                    KeyExchange kx = KeyExchange.generate(group, crypto);
                    clientKeyExchanges.put(group, kx);
                    shares.put(group, kx.getShareBytes());
                }
            } catch (GeneralSecurityException e) {
                fail(sink, AlertDescription.INTERNAL_ERROR, "Could not generate key shares: " + e.getMessage());
                return;
            }
            byte[] random = new byte[32];
            crypto.nextBytes(random);
            clientHelloRandom = random;
        }

        HandshakeMessages.ClientHelloParams params = new HandshakeMessages.ClientHelloParams();
        params.random = clientHelloRandom;
        params.cipherSuites = config.getCipherSuites();
        params.groups = config.getNamedGroups();
        params.keyShares = shares;
        params.signatureAlgorithms = supportedSignatureSchemes();
        params.applicationProtocols = config.getApplicationProtocols();
        params.serverName = config.getServerName();
        params.quicTransportParameters = config.getLocalTransportParameters();
        params.cookie = isRetry ? clientRetryCookie : null;
        params.advertiseRecordSizeLimit = config.isRecordSizeLimitEnabled();
        params.recordSizeLimit = localRecordSizeLimit;
        params.certificateCompressionAlgorithms = certificateCompressionOffer();
        params.offerTls12Fallback = config.isOfferTls12Fallback()
                && (config.getMode() == HandshakeMode.TCP_RECORD_LAYER
                || config.getMode() == HandshakeMode.DTLS);
        params.dtlsTransport = config.getMode() == HandshakeMode.DTLS;
        if (params.offerTls12Fallback) {
            params.tls12CipherSuites = new Tls12HandshakeConfig(HandshakeRole.CLIENT, crypto).getCipherSuites();
        }

        SessionTicket ticket = config.getSessionTicket();
        byte[] clientHello;
        boolean wantEarly = false;
        if (!isRetry) {
            echClientHelloInnerFramed = null;
            echHpkeSender = null;
            echOffered = false;
            echAccepted = false;
            echRejected = false;
            echGreaseOffered = false;
            echGreaseFirstClientHelloFramed = null;
        }
        byte[] realPskBinder = null;
        try {
            if (ticket != null) {
                params.pskIdentity = ticket.getIdentity();
                params.obfuscatedTicketAge = ticket.obfuscatedTicketAge();
                wantEarly = !isRetry && config.isEnableEarlyData() && ticket.getMaxEarlyDataSize() > 0;
                params.earlyDataRequested = wantEarly;

                KeySchedule pskSchedule = new KeySchedule(ticket.getCipherSuite(), crypto);
                byte[] truncated = HandshakeMessages.buildClientHelloTruncatedForBinder(params,
                        ticket.getCipherSuite().getHashLength());
                byte[] truncatedHash = truncatedClientHelloHash(ticket.getCipherSuite(), truncated);
                realPskBinder = pskSchedule.computePskBinder(ticket.getPsk(), truncatedHash);
            }

            if (!isRetry && config.isEchEnabled() && config.getEchConfig() != null) {
                EchClientHelloBuilder.Offer echOffer = EchClientHelloBuilder.build(
                        params, config.getEchConfig(), realPskBinder, crypto);
                clientHello = echOffer.getClientHelloOuterFramed();
                echClientHelloInnerFramed = echOffer.getClientHelloInnerFramed();
                echHpkeSender = echOffer.getHpkeSender();
                clientHelloRandom = echOffer.getClientHelloOuterRandom();
                echOffered = true;
            } else if (isRetry && echAccepted && echHpkeSender != null && config.getEchConfig() != null) {
                EchClientHelloBuilder.Offer echOffer = EchClientHelloBuilder.buildHelloRetryRequest(
                        echHpkeSender, config.getEchConfig(), params, echClientHelloInnerFramed, realPskBinder);
                clientHello = echOffer.getClientHelloOuterFramed();
                echClientHelloInnerFramed = echOffer.getClientHelloInnerFramed();
                clientHelloRandom = echOffer.getClientHelloOuterRandom();
            } else if (isRetry && echGreaseOffered && echGreaseFirstClientHelloFramed != null) {
                HandshakeMessages.ClientHello greaseFirst = HandshakeMessages.parseClientHello(
                        echGreaseFirstClientHelloFramed, params.dtlsTransport);
                params.encryptedClientHelloOuter = greaseFirst.encryptedClientHelloOuter;
                clientHello = HandshakeMessages.buildClientHelloWithBinder(params, realPskBinder);
            } else if (!isRetry && config.isEchGreaseEnabled()
                    && !(config.isEchEnabled() && config.getEchConfig() != null)) {
                params.encryptedClientHelloOuter = EchClientHelloBuilder.buildGreaseOuter(params, crypto);
                clientHello = HandshakeMessages.buildClientHelloWithBinder(params, realPskBinder);
                echGreaseOffered = true;
                echGreaseFirstClientHelloFramed = clientHello;
            } else if (ticket != null) {
                clientHello = HandshakeMessages.buildClientHelloWithBinder(params, realPskBinder);
            } else {
                clientHello = HandshakeMessages.buildClientHelloWithBinder(params, null);
            }
        } catch (GeneralSecurityException e) {
            fail(sink, AlertDescription.INTERNAL_ERROR, "Could not build ClientHello: " + e.getMessage());
            return;
        } catch (HandshakeFormatException e) {
            fail(sink, AlertDescription.INTERNAL_ERROR, "Could not build ClientHello: " + e.getMessage());
            return;
        }

        if (ticket != null && wantEarly) {
            KeySchedule pskSchedule = new KeySchedule(ticket.getCipherSuite(), crypto);
            byte[] clientHelloHash = truncatedClientHelloHash(ticket.getCipherSuite(), clientHello);
            byte[] earlyTrafficSecret = pskSchedule.deriveEarlyTrafficSecret(ticket.getPsk(), clientHelloHash);
            keyLog(KeyLog.CLIENT_EARLY_TRAFFIC_SECRET, earlyTrafficSecret);
            sink.quicEarlyKeysReady(ticket.getCipherSuite(), earlyTrafficSecret);
        }

        if (isRetry && echAccepted && echClientHelloInnerFramed != null) {
            savedClientHelloBytes = echClientHelloInnerFramed;
        } else {
            savedClientHelloBytes = clientHello;
        }
        state = State.WAIT_SERVER_HELLO;
        sink.handshakeDataReady(clientHello);
    }

    /**
     * The transcript hash of {@code bytes} as if appended next -- either
     * fresh (the initial ClientHello, before any transcript exists) or
     * continuing a running transcript already holding a
     * HelloRetryRequest (see {@link Transcript#hashWith}).
     */
    private byte[] truncatedClientHelloHash(CipherSuite suite, byte[] bytes) {
        if (transcript != null) {
            return transcript.hashWith(bytes);
        }
        Transcript t = Transcript.create(suite, crypto);
        t.update(bytes);
        return t.hash();
    }

    /**
     * Feeds one complete handshake message to the state machine.
     *
     * @param message the complete framed message (RFC 8446 section 4
     *                header included), as produced by e.g.
     *                {@code CryptoStreamBuffer.receive}
     * @param sink where to push resulting events
     */
    public void processMessage(byte[] message, TlsEventSink sink) {
        if (state == State.FAILED) {
            fail(sink, AlertDescription.UNEXPECTED_MESSAGE, "Handshake message received after failure");
            return;
        }
        if (message.length < 4) {
            fail(sink, AlertDescription.DECODE_ERROR, "Truncated handshake message");
            return;
        }
        try {
            if (config.getRole() == HandshakeRole.CLIENT) {
                processAsClient(message, sink);
            } else {
                processAsServer(message, sink);
            }
        } catch (HandshakeFormatException e) {
            fail(sink, AlertDescription.DECODE_ERROR, "Malformed handshake message: " + e.getMessage());
        } catch (GeneralSecurityException e) {
            fail(sink, AlertDescription.INTERNAL_ERROR, "Cryptographic failure: " + e.getMessage());
        }
    }

    // ---- client role ----

    private void processAsClient(byte[] message, TlsEventSink sink)
            throws HandshakeFormatException, GeneralSecurityException {
        int type = message[0] & 0xff;
        switch (state) {
            case WAIT_SERVER_HELLO:
                if (type != HandshakeMessages.HANDSHAKE_TYPE_SERVER_HELLO) {
                    fail(sink, AlertDescription.UNEXPECTED_MESSAGE, "Expected ServerHello");
                    return;
                }
                onServerHello(message, sink);
                break;
            case WAIT_ENCRYPTED_EXTENSIONS:
                if (type != HandshakeMessages.HANDSHAKE_TYPE_ENCRYPTED_EXTENSIONS) {
                    fail(sink, AlertDescription.UNEXPECTED_MESSAGE, "Expected EncryptedExtensions");
                    return;
                }
                onEncryptedExtensions(message, sink);
                break;
            case WAIT_CERTIFICATE:
                // RFC 8446 section 4.3.2: an optional CertificateRequest
                // may precede the server's own Certificate -- a one
                // -message lookahead in this same state, not a separate one.
                if (type == HandshakeMessages.HANDSHAKE_TYPE_CERTIFICATE_REQUEST) {
                    onCertificateRequest(message, sink);
                } else if (type == HandshakeMessages.HANDSHAKE_TYPE_CERTIFICATE) {
                    onCertificate(message, sink);
                } else if (type == HandshakeMessages.HANDSHAKE_TYPE_COMPRESSED_CERTIFICATE) {
                    onCompressedCertificate(message, sink);
                } else {
                    fail(sink, AlertDescription.UNEXPECTED_MESSAGE,
                            "Expected CertificateRequest, Certificate, or CompressedCertificate");
                }
                break;
            case WAIT_CERTIFICATE_VERIFY:
                if (type != HandshakeMessages.HANDSHAKE_TYPE_CERTIFICATE_VERIFY) {
                    fail(sink, AlertDescription.UNEXPECTED_MESSAGE, "Expected CertificateVerify");
                    return;
                }
                onCertificateVerify(message, sink, true);
                break;
            case WAIT_SERVER_FINISHED:
                if (type != HandshakeMessages.HANDSHAKE_TYPE_FINISHED) {
                    fail(sink, AlertDescription.UNEXPECTED_MESSAGE, "Expected Finished");
                    return;
                }
                onServerFinishedAsClient(message, sink);
                break;
            case COMPLETE:
                onPostHandshakeMessageAsClient(type, message, sink);
                break;
            default:
                fail(sink, AlertDescription.UNEXPECTED_MESSAGE, "Unexpected message in state " + state);
        }
    }

    private void onServerHello(byte[] message, TlsEventSink sink)
            throws HandshakeFormatException, GeneralSecurityException {
        if (HandshakeMessages.isHelloRetryRequest(message)) {
            onHelloRetryRequest(message, sink);
            return;
        }
        HandshakeMessages.ServerHello sh = HandshakeMessages.parseServerHello(message);
        if (echOffered && echClientHelloInnerFramed != null) {
            if (sh.cipherSuite != null
                    && EchAcceptConfirmation.verifyServerHello(sh.cipherSuite, echClientHelloInnerFramed, message,
                            crypto)) {
                echAccepted = true;
                savedClientHelloBytes = echClientHelloInnerFramed;
            } else {
                echRejected = true;
            }
        }
        if (!sh.selectedTls13 || sh.cipherSuite == null || !config.getCipherSuites().contains(sh.cipherSuite)) {
            fail(sink, AlertDescription.HANDSHAKE_FAILURE, "Server selected an unacceptable protocol version or cipher suite");
            return;
        }
        if (clientRetried && !sh.cipherSuite.equals(retryCipherSuite)) {
            fail(sink, AlertDescription.ILLEGAL_PARAMETER, "Cipher suite changed across HelloRetryRequest");
            return;
        }
        KeyExchange kx = clientKeyExchanges.get(sh.keyShareGroup);
        if (kx == null) {
            fail(sink, AlertDescription.HANDSHAKE_FAILURE, "Server selected a group we did not offer a key share for");
            return;
        }
        if (sh.pskSelected && config.getSessionTicket() == null) {
            fail(sink, AlertDescription.ILLEGAL_PARAMETER, "Server selected a PSK we did not offer");
            return;
        }
        resumed = sh.pskSelected;

        negotiatedSuite = sh.cipherSuite;
        negotiatedGroup = sh.keyShareGroup;
        if (transcript == null) {
            transcript = Transcript.create(negotiatedSuite, crypto);
            transcript.update(savedClientHelloBytes);
        } else if (clientRetried) {
            transcript.update(savedClientHelloBytes);
        }
        transcript.update(message);

        byte[] sharedSecret = kx.agree(sh.keyShareData);
        keySchedule = new KeySchedule(negotiatedSuite, crypto);
        byte[] psk = resumed ? config.getSessionTicket().getPsk() : null;
        keySchedule.deriveEarlySecret(psk);
        keySchedule.deriveHandshakeSecret(sharedSecret, transcript.hash());
        logHandshakeSecrets();
        state = State.WAIT_ENCRYPTED_EXTENSIONS;
        sink.handshakeSecretsReady();
    }

    private void onHelloRetryRequest(byte[] message, TlsEventSink sink)
            throws HandshakeFormatException, GeneralSecurityException {
        if (clientRetried) {
            fail(sink, AlertDescription.UNEXPECTED_MESSAGE, "Server sent a second HelloRetryRequest");
            return;
        }
        HandshakeMessages.HelloRetryRequest hrr = HandshakeMessages.parseHelloRetryRequest(message);
        if (echOffered && echClientHelloInnerFramed != null) {
            if (hrr.echHrrConfirmation == null || hrr.echHrrConfirmation.length != 8) {
                echRejected = true;
            } else if (hrr.cipherSuite != null && EchAcceptConfirmation.verifyHelloRetryRequest(
                    hrr.cipherSuite, echClientHelloInnerFramed, message, hrr.echHrrConfirmation, crypto)) {
                echAccepted = true;
                savedClientHelloBytes = echClientHelloInnerFramed;
            } else {
                echRejected = true;
            }
        }
        if (echOffered && echRejected && config.isEchRequired()) {
            fail(sink, AlertDescription.ECH_REQUIRED, "Server rejected Encrypted Client Hello");
            return;
        }
        if (hrr.cipherSuite == null || !config.getCipherSuites().contains(hrr.cipherSuite)) {
            fail(sink, AlertDescription.HANDSHAKE_FAILURE, "HelloRetryRequest selected an unacceptable cipher suite");
            return;
        }
        if (hrr.selectedGroup == null || !config.getNamedGroups().contains(hrr.selectedGroup)) {
            fail(sink, AlertDescription.ILLEGAL_PARAMETER, "HelloRetryRequest requested a group we don't offer");
            return;
        }

        Transcript t = Transcript.create(hrr.cipherSuite, crypto);
        t.update(savedClientHelloBytes);
        byte[] ch1Hash = t.hash();
        transcript = t;
        transcript.retry(ch1Hash);
        transcript.update(message);

        clientRetried = true;
        retryCipherSuite = hrr.cipherSuite;
        clientRetryCookie = hrr.cookie;

        sendClientHello(hrr.selectedGroup, sink);
    }

    private void onEncryptedExtensions(byte[] message, TlsEventSink sink) throws HandshakeFormatException {
        HandshakeMessages.EncryptedExtensions ee = HandshakeMessages.parseEncryptedExtensions(message);
        transcript.update(message);
        if (ee.recordSizeLimitPresent) {
            peerRecordSizeLimit = ee.recordSizeLimit;
        }
        negotiatedAlpn = ee.selectedAlpn;
        if (ee.quicTransportParameters != null) {
            sink.peerTransportParameters(ee.quicTransportParameters);
        }
        sink.earlyDataAccepted(ee.earlyDataAccepted);
        if (echOffered && echRejected) {
            // RFC 9849 section 6.1.6: nothing the server says can be trusted
            // until it has authenticated for the offered config's public_name,
            // and a resumed handshake has no certificate to authenticate with.
            if (resumed && config.isEchRequired()) {
                fail(sink, AlertDescription.ECH_REQUIRED, "Server rejected Encrypted Client Hello");
                return;
            }
            echRetryConfigs = ee.echRetryConfigs;
        }
        state = resumed ? State.WAIT_SERVER_FINISHED : State.WAIT_CERTIFICATE;
    }

    /**
     * Client role: the server requested client certificate authentication
     * (RFC 8446 section 4.3.2). Captures the context to echo back in the
     * client's own {@code Certificate} response, sent later, right before
     * the client's {@code Finished} -- see {@link #onServerFinishedAsClient}.
     * Stays in {@code WAIT_CERTIFICATE}: the server's own {@code Certificate}
     * is still to come.
     */
    private void onCertificateRequest(byte[] message, TlsEventSink sink) throws HandshakeFormatException {
        HandshakeMessages.CertificateRequest request = HandshakeMessages.parseCertificateRequest(message);
        clientCertRequestContext = request.context;
        clientCertRequestSchemes = request.signatureAlgorithms;
        transcript.update(message);
    }

    private void onCertificate(byte[] message, TlsEventSink sink) throws HandshakeFormatException {
        transcript.update(message);
        verifyServerCertificate(message, sink);
    }

    private void onCompressedCertificate(byte[] message, TlsEventSink sink) {
        processWholeCompressedCertificate(message, sink);
    }

    private void processWholeCompressedCertificate(byte[] message, TlsEventSink sink) {
        beginStreamedMessage(Arrays.copyOfRange(message, 0, 4), sink);
        if (compressedCertificateReceiver == null) {
            return;
        }
        streamedMessageData(Arrays.copyOfRange(message, 4, message.length), sink);
        endStreamedMessage(sink);
    }

    /**
     * Whether a handshake message of this type is fed incrementally through
     * {@link #beginStreamedMessage}, {@link #streamedMessageData} and
     * {@link #endStreamedMessage} rather than {@link #processMessage}.
     *
     * @param type the handshake message type
     * @return true for {@code CompressedCertificate}
     */
    public static boolean isStreamedMessageType(int type) {
        return type == HandshakeMessages.HANDSHAKE_TYPE_COMPRESSED_CERTIFICATE;
    }

    /**
     * Starts an incrementally delivered {@code CompressedCertificate}
     * (RFC 8879): the message is decompressed and its certificates parsed
     * as the body arrives, so neither the compressed nor the decompressed
     * message is ever held whole.
     *
     * @param header the 4-byte handshake header (type and body length)
     * @param sink where to push resulting events
     */
    public void beginStreamedMessage(byte[] header, TlsEventSink sink) {
        compressedCertificateReceiver = null;
        if (state == State.FAILED) {
            fail(sink, AlertDescription.UNEXPECTED_MESSAGE, "Handshake message received after failure");
            return;
        }
        boolean client = config.getRole() == HandshakeRole.CLIENT;
        State expected = client ? State.WAIT_CERTIFICATE : State.WAIT_CLIENT_CERTIFICATE;
        // RFC 8879 section 4: only an endpoint that offered compress_certificate
        // may be sent a CompressedCertificate, in an algorithm it offered
        if (header.length != 4 || !isStreamedMessageType(header[0] & 0xff) || state != expected
                || !config.isCertificateCompressionEnabled()) {
            fail(sink, AlertDescription.UNEXPECTED_MESSAGE, "Unexpected CompressedCertificate");
            return;
        }
        transcript.update(header);
        int bodyLength = ((header[1] & 0xff) << 16) | ((header[2] & 0xff) << 8) | (header[3] & 0xff);
        compressedCertificateReceiver = new CompressedCertificateReceiver(
                config.getCertificateCompressionAlgorithms(),
                config.getMaxDecompressedCertificateSize(), bodyLength, crypto);
    }

    /**
     * Feeds the next chunk of the message begun by {@link #beginStreamedMessage}.
     *
     * @param chunk the next body bytes
     * @param sink where to push resulting events
     */
    public void streamedMessageData(byte[] chunk, TlsEventSink sink) {
        CompressedCertificateReceiver receiver = compressedCertificateReceiver;
        if (receiver == null || state == State.FAILED) {
            return;
        }
        transcript.update(chunk);
        try {
            receiver.write(chunk);
        } catch (HandshakeFormatException e) {
            failStreamed(receiver, e, sink);
        }
    }

    /**
     * Completes the message begun by {@link #beginStreamedMessage}, then
     * verifies the certificate chain it carried.
     *
     * @param sink where to push resulting events
     */
    public void endStreamedMessage(TlsEventSink sink) {
        CompressedCertificateReceiver receiver = compressedCertificateReceiver;
        if (receiver == null || state == State.FAILED) {
            return;
        }
        try {
            receiver.finish();
        } catch (HandshakeFormatException e) {
            failStreamed(receiver, e, sink);
            return;
        }
        compressedCertificateReceiver = null;
        if (config.getRole() == HandshakeRole.CLIENT) {
            verifyServerChain(receiver.getChain(), sink);
        } else {
            processClientChain(receiver.getContext(), receiver.getChain(), sink);
        }
    }

    private void failStreamed(CompressedCertificateReceiver receiver, HandshakeFormatException e,
            TlsEventSink sink) {
        compressedCertificateReceiver = null;
        if (receiver.isAlgorithmMismatch()) {
            fail(sink, AlertDescription.ILLEGAL_PARAMETER, "certificate compression algorithm mismatch");
        } else if (e.isBadCertificate()) {
            String who = config.getRole() == HandshakeRole.CLIENT ? "server" : "client";
            fail(sink, AlertDescription.BAD_CERTIFICATE, "Malformed " + who + " certificate: " + e.getMessage());
        } else {
            fail(sink, AlertDescription.DECODE_ERROR, "Malformed handshake message: " + e.getMessage());
        }
    }

    private void verifyServerCertificate(byte[] message, TlsEventSink sink) throws HandshakeFormatException {
        List<byte[]> der = HandshakeMessages.parseCertificate(message);
        if (der.isEmpty()) {
            fail(sink, AlertDescription.BAD_CERTIFICATE, "Server presented an empty certificate chain");
            return;
        }
        List<X509Certificate> chain;
        try {
            chain = CertificateVerifier.parseChain(der, crypto);
        } catch (CertificateException e) {
            fail(sink, AlertDescription.BAD_CERTIFICATE, "Malformed server certificate: " + e.getMessage());
            return;
        }
        verifyServerChain(chain, sink);
    }

    private void verifyServerChain(List<X509Certificate> chain, TlsEventSink sink) {
        if (chain.isEmpty()) {
            fail(sink, AlertDescription.BAD_CERTIFICATE, "Server presented an empty certificate chain");
            return;
        }
        peerCertificateChain = chain;
        String expectedHostname = null;
        if (config.isVerifyHostname()) {
            if (echRejected && config.getEchConfig() != null) {
                expectedHostname = config.getEchConfig().getPublicName();
            } else {
                expectedHostname = config.getServerName();
            }
        }
        CertificateVerifier.Result result = CertificateVerifier.verifyChain(peerCertificateChain,
                config.getTrustManager(), expectedHostname);
        if (!result.isOk()) {
            fail(sink, AlertDescription.BAD_CERTIFICATE, result.getError());
            return;
        }
        state = State.WAIT_CERTIFICATE_VERIFY;
    }

    private void onServerFinishedAsClient(byte[] message, TlsEventSink sink)
            throws HandshakeFormatException, GeneralSecurityException {
        byte[] hashBeforeFinished = transcript.hash();
        byte[] verifyData = HandshakeMessages.parseFinished(message);
        byte[] expected = keySchedule.computeFinishedVerifyData(
                keySchedule.getServerHandshakeTrafficSecret(), hashBeforeFinished);
        if (!MessageDigest.isEqual(expected, verifyData)) {
            fail(sink, AlertDescription.DECRYPT_ERROR, "Server Finished verify-data mismatch");
            return;
        }
        if (echOffered && echRejected && !reportRejectedEch(sink)) {
            return;
        }
        transcript.update(message);
        hashThroughServerFinished = transcript.hash();
        keySchedule.deriveMasterSecret();
        keySchedule.deriveApplicationTrafficSecrets(hashThroughServerFinished);
        logApplicationSecrets(hashThroughServerFinished);

        // RFC 8446 section 4.3.2: respond to a requested client
        // certificate before our own Finished, so its verify-data covers
        // these messages too.
        if (clientCertRequestContext != null) {
            if (!sendClientCertificateResponse(sink)) {
                return;
            }
        }

        byte[] clientVerifyData = keySchedule.computeFinishedVerifyData(
                keySchedule.getClientHandshakeTrafficSecret(), transcript.hash());
        byte[] clientFinished = HandshakeMessages.buildFinished(clientVerifyData);
        transcript.update(clientFinished);
        resumptionMasterSecret = keySchedule.deriveResumptionMasterSecret(transcript.hash());
        state = State.COMPLETE;
        sink.handshakeDataReady(clientFinished);
        sink.applicationSecretsReady();
    }

    /**
     * Client role, ECH offered but rejected: the server has now proved it
     * holds the key for the offered config's {@code public_name} (its
     * certificate was verified against that name and its Finished checks
     * out), so its {@code retry_configs} may be trusted and are handed to
     * the configured listener. If ECH was required the handshake then aborts
     * with {@code ech_required} before anything is sent to that server.
     *
     * @return false if the handshake was aborted
     */
    private boolean reportRejectedEch(TlsEventSink sink) {
        EchRetryConfigsListener listener = config.getEchRetryConfigsListener();
        if (listener != null && echRetryConfigs != null && echRetryConfigs.length > 0) {
            listener.retryConfigsReceived(echRetryConfigs);
        }
        if (config.isEchRequired()) {
            fail(sink, AlertDescription.ECH_REQUIRED, "Server rejected Encrypted Client Hello");
            return false;
        }
        return true;
    }

    /**
     * Client role: sends {@code Certificate} (our chain, or empty if
     * {@link HandshakeConfig#getClientCredentials} is unset -- RFC 8446
     * section 4.4.2 permits this) in response to a requested
     * {@code CertificateRequest}, and {@code CertificateVerify} when a
     * non-empty chain was actually sent.
     *
     * @return false if a failure was reported (caller must return without
     *         proceeding to the client's own Finished)
     */
    private boolean sendClientCertificateResponse(TlsEventSink sink)
            throws GeneralSecurityException, HandshakeFormatException {
        ServerCredentials creds = config.getClientCredentials();
        SignatureScheme scheme = null;
        if (creds != null) {
            if (signingPreference(creds.getPrivateKey()).isEmpty()) {
                fail(sink, AlertDescription.INTERNAL_ERROR, "Unsupported client private key type");
                return false;
            }
            // RFC 8446 section 4.4.2: a client with no certificate the
            // server's signature_algorithms can accept sends none.
            scheme = selectSignatureScheme(creds.getPrivateKey(), clientCertRequestSchemes);
        }
        List<byte[]> der;
        if (scheme != null) {
            List<X509Certificate> chain = creds.getCertificateChain();
            der = new ArrayList<byte[]>(chain.size());
            for (int i = 0; i < chain.size(); i++) {
                try {
                    der.add(chain.get(i).getEncoded());
                } catch (CertificateEncodingException e) {
                    fail(sink, AlertDescription.INTERNAL_ERROR, "Could not encode client certificate: " + e.getMessage());
                    return false;
                }
            }
        } else {
            der = Collections.emptyList();
        }
        emitCertificateMessage(clientCertRequestContext, der, sink);

        if (!der.isEmpty()) {
            byte[] signedContent = HandshakeMessages.certificateVerifySignedContent(false, transcript.hash());
            byte[] signature = scheme.sign(creds.getPrivateKey(), signedContent, crypto);
            byte[] clientCertificateVerify = HandshakeMessages.buildCertificateVerify(scheme, signature);
            transcript.update(clientCertificateVerify);
            sink.handshakeDataReady(clientCertificateVerify);
        }
        return true;
    }

    private void onPostHandshakeMessageAsClient(int type, byte[] message, TlsEventSink sink)
            throws HandshakeFormatException {
        if (type == HandshakeMessages.HANDSHAKE_TYPE_NEW_SESSION_TICKET) {
            HandshakeMessages.NewSessionTicket nst = HandshakeMessages.parseNewSessionTicket(message);
            byte[] psk = keySchedule.deriveResumptionPsk(resumptionMasterSecret, nst.nonce);
            SessionTicket ticket = new SessionTicket(nst.ticket, nst.lifetimeSeconds, nst.ageAdd,
                    System.currentTimeMillis(), nst.maxEarlyDataSize, negotiatedSuite, psk);
            sink.sessionTicketReceived(ticket);
        } else if (type == HandshakeMessages.HANDSHAKE_TYPE_KEY_UPDATE) {
            onKeyUpdate(message, sink);
        } else {
            fail(sink, AlertDescription.UNEXPECTED_MESSAGE, "Unexpected post-handshake message type " + type);
        }
    }

    // ---- server role ----

    private void processAsServer(byte[] message, TlsEventSink sink)
            throws HandshakeFormatException, GeneralSecurityException {
        int type = message[0] & 0xff;
        switch (state) {
            case INITIAL:
                if (type != HandshakeMessages.HANDSHAKE_TYPE_CLIENT_HELLO) {
                    fail(sink, AlertDescription.UNEXPECTED_MESSAGE, "Expected ClientHello");
                    return;
                }
                onClientHello(message, sink);
                break;
            case WAIT_CLIENT_CERTIFICATE:
                if (type == HandshakeMessages.HANDSHAKE_TYPE_CERTIFICATE) {
                    onClientCertificate(message, sink);
                } else if (type == HandshakeMessages.HANDSHAKE_TYPE_COMPRESSED_CERTIFICATE) {
                    onCompressedClientCertificate(message, sink);
                } else {
                    fail(sink, AlertDescription.UNEXPECTED_MESSAGE, "Expected Certificate or CompressedCertificate");
                    return;
                }
                break;
            case WAIT_CLIENT_CERTIFICATE_VERIFY:
                if (type != HandshakeMessages.HANDSHAKE_TYPE_CERTIFICATE_VERIFY) {
                    fail(sink, AlertDescription.UNEXPECTED_MESSAGE, "Expected CertificateVerify");
                    return;
                }
                onCertificateVerify(message, sink, false);
                break;
            case WAIT_CLIENT_FINISHED:
                if (type != HandshakeMessages.HANDSHAKE_TYPE_FINISHED) {
                    fail(sink, AlertDescription.UNEXPECTED_MESSAGE, "Expected Finished");
                    return;
                }
                onClientFinished(message, sink);
                break;
            case COMPLETE:
                onPostHandshakeMessageAsServer(type, message, sink);
                break;
            default:
                fail(sink, AlertDescription.UNEXPECTED_MESSAGE, "Unexpected message in state " + state);
        }
    }

    private void onClientHello(byte[] message, TlsEventSink sink)
            throws HandshakeFormatException, GeneralSecurityException {
        byte[] clientHelloForTranscript = message;
        boolean dtls = config.getMode() == HandshakeMode.DTLS;
        HandshakeMessages.ClientHello ch = HandshakeMessages.parseClientHello(message, dtls);
        // The random of the ClientHello as sent (the outer one under ECH)
        // is what a packet trace is matched to in a key log.
        clientHelloRandom = ch.random;
        boolean echOuterOffered = ch.encryptedClientHelloOuter != null;
        if (config.isEchServerRequired() && !echOuterOffered) {
            fail(sink, AlertDescription.ECH_REQUIRED, "Client did not offer Encrypted Client Hello");
            return;
        }
        boolean echInnerAccepted = false;
        boolean echRejectWithRetryConfigs = false;
        if (echOuterOffered && !config.getEchServerKeys().isEmpty()) {
            try {
                EchServer.OpenResult opened = openEchOuter(message, ch.encryptedClientHelloOuter.configId);
                if (opened != null) {
                    clientHelloForTranscript = opened.getInnerClientHelloFramed();
                    echHpkeRecipient = opened.getHpkeRecipient();
                    ch = HandshakeMessages.parseClientHello(clientHelloForTranscript, dtls);
                    echInnerAccepted = true;
                } else {
                    echRejectWithRetryConfigs = true;
                }
            } catch (GeneralSecurityException e) {
                echRejectWithRetryConfigs = true;
            }
        } else if (echOuterOffered) {
            echRejectWithRetryConfigs = true;
        }
        if (ch.recordSizeLimitPresent) {
            peerRecordSizeLimit = ch.recordSizeLimit;
        }
        if (config.isCertificateCompressionEnabled()) {
            negotiatedCertCompression = CertificateCompressor.selectAlgorithm(
                    config.getCertificateCompressionAlgorithms(), ch.certificateCompressionAlgorithms);
        } else {
            negotiatedCertCompression = null;
        }
        if (!ch.supportsTls13) {
            fail(sink, AlertDescription.PROTOCOL_VERSION, "Client did not offer TLS 1.3");
            return;
        }
        negotiatedSuite = selectFirst(config.getCipherSuites(), ch.cipherSuites);
        if (negotiatedSuite == null) {
            fail(sink, AlertDescription.HANDSHAKE_FAILURE, "No mutually acceptable cipher suite");
            return;
        }
        if (serverRetryRequestedGroup != null && !negotiatedSuite.equals(retryCipherSuite)) {
            fail(sink, AlertDescription.ILLEGAL_PARAMETER, "Cipher suite changed across HelloRetryRequest");
            return;
        }
        peerServerName = ch.serverName;
        ServerCredentials resolvedCredentials = (config.getServerCredentialsResolver() != null)
                ? config.getServerCredentialsResolver().resolve(ch.serverName)
                : config.getServerCredentials();
        if (resolvedCredentials == null) {
            fail(sink, AlertDescription.INTERNAL_ERROR, "No server credentials configured");
            return;
        }

        // RFC 8446 section 4.1.4: select the negotiated group from what
        // both sides support, not merely from what the client sent a key
        // share for -- a mutually supported group the client only listed
        // in supported_groups (no matching share) is precisely the
        // "need a retry" condition, not a negotiation failure.
        NamedGroup group = null;
        if (config.isAcceptOfferedKeyShare()) {
            // Our own order of preference among the groups the client
            // sent a share for: no retry, and the client's choice of
            // what to compute up front is respected. The same rule runs
            // on the ClientHello that follows a retry, which carries
            // only the share the retry asked for, so the choice made the
            // first time (a retry for a cookie names the group chosen
            // from the shares on offer) is made again.
            for (NamedGroup candidate : config.getNamedGroups()) {
                if (ch.supportedGroups.contains(candidate) && ch.keyShares.containsKey(candidate)) {
                    group = candidate;
                    break;
                }
            }
        }
        if (group == null) {
            group = selectFirst(config.getNamedGroups(), ch.supportedGroups);
        }
        if (group == null) {
            fail(sink, AlertDescription.HANDSHAKE_FAILURE, "No mutually acceptable group");
            return;
        }
        CookieValidator validator = config.getCookieValidator();
        boolean needCookie = validator != null
                && (ch.cookie == null || !validator.validateCookie(ch.random, ch.cookie));
        boolean needGroupRetry = !ch.keyShares.containsKey(group);
        if ((needCookie || needGroupRetry) && serverRetryRequestedGroup == null) {
            byte[] cookie = needCookie ? validator.computeCookie(ch.random) : null;
            // The parameters carry the client's version information (RFC
            // 9368): a QUIC caller switches version on them, and must do
            // so before anything it sends for this handshake, this retry
            // request included. The second ClientHello's repeat of them is
            // not reported again.
            if (ch.quicTransportParameters != null) {
                sink.peerTransportParameters(ch.quicTransportParameters);
                peerTransportParametersReported = true;
            }
            sendHelloRetryRequest(group, ch.legacySessionId, negotiatedSuite, clientHelloForTranscript,
                    echInnerAccepted, sink, cookie);
            return;
        }
        if (needCookie) {
            fail(sink, AlertDescription.ILLEGAL_PARAMETER, "Invalid or missing cookie in followup ClientHello");
            return;
        }
        if (serverRetryRequestedGroup != null && !serverRetryRequestedGroup.equals(group)) {
            fail(sink, AlertDescription.ILLEGAL_PARAMETER, "Server-selected group changed across HelloRetryRequest");
            return;
        }
        if (needGroupRetry) {
            fail(sink, AlertDescription.ILLEGAL_PARAMETER,
                    "Client key share group still mismatched after HelloRetryRequest");
            return;
        }
        serverRetryRequestedGroup = null;
        negotiatedGroup = group;

        serverLocalTransportParameters = config.getTransportParameterConsistencyChecker()
                .localParametersFor(config.getLocalTransportParameters(), ch.quicTransportParameters);
        TicketPayload resumedPayload = tryResumePsk(ch, message);
        resumed = (resumedPayload != null);
        byte[] presentedPsk = resumed ? resumedPayload.psk : null;

        // A full handshake is authenticated by a signature the client
        // must be able to verify; settle that before answering at all.
        SignatureScheme serverSignatureScheme = null;
        if (!resumed) {
            PrivateKey serverKey = resolvedCredentials.getPrivateKey();
            if (signingPreference(serverKey).isEmpty()) {
                fail(sink, AlertDescription.INTERNAL_ERROR, "Unsupported server private key type");
                return;
            }
            serverSignatureScheme = selectSignatureScheme(serverKey, ch.signatureAlgorithms);
            if (serverSignatureScheme == null) {
                fail(sink, AlertDescription.HANDSHAKE_FAILURE,
                        "No mutually acceptable signature scheme for the server's key");
                return;
            }
        }

        if (transcript == null) {
            transcript = Transcript.create(negotiatedSuite, crypto);
        }
        transcript.update(clientHelloForTranscript);

        KeyExchange.ServerResult kxResult = KeyExchange.agreeAsServer(group, ch.keyShares.get(group), crypto);

        byte[] serverRandom = new byte[32];
        crypto.nextBytes(serverRandom);
        byte[] serverHello = HandshakeMessages.buildServerHello(serverRandom, ch.legacySessionId,
                negotiatedSuite, group, kxResult.getShareBytes(), resumed);
        if (echInnerAccepted) {
            serverHello = EchAcceptConfirmation.embedAcceptConfirmationInServerHello(
                    negotiatedSuite, clientHelloForTranscript, serverHello, crypto);
        }
        transcript.update(serverHello);
        // Delivered before any server flight so that a QUIC caller can
        // act on the peer's parameters (RFC 9368 compatible version
        // negotiation changes the version in use) before it derives the
        // handshake keys or sends the ServerHello.
        if (ch.quicTransportParameters != null && !peerTransportParametersReported) {
            sink.peerTransportParameters(ch.quicTransportParameters);
        }
        sink.handshakeDataReady(serverHello);

        keySchedule = new KeySchedule(negotiatedSuite, crypto);
        keySchedule.deriveEarlySecret(presentedPsk);
        keySchedule.deriveHandshakeSecret(kxResult.getSharedSecret(), transcript.hash());
        logHandshakeSecrets();
        sink.handshakeSecretsReady();

        negotiatedAlpn = selectFirst(config.getApplicationProtocols(), ch.alpnProtocols);
        if (ch.alpnExtensionPresent && !config.getApplicationProtocols().isEmpty() && negotiatedAlpn == null) {
            fail(sink, AlertDescription.NO_APPLICATION_PROTOCOL, "No mutually acceptable application protocol");
            return;
        }

        earlyDataAccepted = tryAcceptEarlyData(ch, message, resumedPayload, sink);

        byte[] echRetryList = echRejectWithRetryConfigs ? resolveEchRetryConfigList() : null;
        boolean advertiseRecordSizeLimit = ch.recordSizeLimitPresent && config.isRecordSizeLimitEnabled();
        byte[] encryptedExtensions = HandshakeMessages.buildEncryptedExtensions(
                negotiatedAlpn, serverLocalTransportParameters, earlyDataAccepted,
                advertiseRecordSizeLimit, localRecordSizeLimit, echRetryList);
        transcript.update(encryptedExtensions);
        sink.handshakeDataReady(encryptedExtensions);

        boolean requestClientCert = !resumed && config.getClientAuthPolicy() != ClientAuthPolicy.NONE;

        if (!resumed) {
            // RFC 8446 section 4.3.2: CertificateRequest precedes the
            // server's own Certificate.
            if (requestClientCert) {
                byte[] certificateRequest = HandshakeMessages.buildCertificateRequest(supportedSignatureSchemes());
                transcript.update(certificateRequest);
                sink.handshakeDataReady(certificateRequest);
            }

            List<X509Certificate> chain = resolvedCredentials.getCertificateChain();
            List<byte[]> der = new ArrayList<byte[]>(chain.size());
            for (int i = 0; i < chain.size(); i++) {
                try {
                    der.add(chain.get(i).getEncoded());
                } catch (CertificateEncodingException e) {
                    fail(sink, AlertDescription.INTERNAL_ERROR, "Could not encode server certificate: " + e.getMessage());
                    return;
                }
            }
            emitCertificateMessage(new byte[0], der, sink);

            SignatureScheme scheme = serverSignatureScheme;
            byte[] signedContent = HandshakeMessages.certificateVerifySignedContent(true, transcript.hash());
            byte[] signature = scheme.sign(resolvedCredentials.getPrivateKey(), signedContent, crypto);
            byte[] certificateVerify = HandshakeMessages.buildCertificateVerify(scheme, signature);
            transcript.update(certificateVerify);
            sink.handshakeDataReady(certificateVerify);
        }

        byte[] serverVerifyData = keySchedule.computeFinishedVerifyData(
                keySchedule.getServerHandshakeTrafficSecret(), transcript.hash());
        byte[] finished = HandshakeMessages.buildFinished(serverVerifyData);
        transcript.update(finished);
        sink.handshakeDataReady(finished);

        hashThroughServerFinished = transcript.hash();
        keySchedule.deriveMasterSecret();
        keySchedule.deriveApplicationTrafficSecrets(hashThroughServerFinished);
        logApplicationSecrets(hashThroughServerFinished);

        state = requestClientCert ? State.WAIT_CLIENT_CERTIFICATE : State.WAIT_CLIENT_FINISHED;
    }

    /**
     * Server role: sends a HelloRetryRequest requesting {@code group},
     * seeding the running transcript with RFC 8446 section 4.4.1's
     * {@code message_hash} substitution for the just-received
     * ClientHello1 -- {@code onClientHello} is re-entered naturally when
     * the followup ClientHello2 arrives (the state machine stays in
     * {@code INITIAL}).
     */
    private byte[] resolveEchRetryConfigList() {
        if (config.getEchRetryConfigList() != null) {
            return EchConfigListGrease.withServerGrease(config.getEchRetryConfigList(), crypto);
        }
        List<EchServerKey> keys = config.getEchServerKeys();
        if (!keys.isEmpty()) {
            EchConfig[] published = new EchConfig[keys.size()];
            for (int i = 0; i < published.length; i++) {
                published[i] = keys.get(i).getConfig();
            }
            return EchConfigListGrease.withServerGrease(EchConfig.encodeList(published), crypto);
        }
        return null;
    }

    /**
     * Opens a ClientHelloOuter with the key of the configured config whose
     * {@code config_id} the client named (RFC 9849 section 7). A HelloRetryRequest
     * follow-up reuses the config that opened the first flight. Several configs
     * may share an id, so each is tried in turn.
     *
     * @return the opened hello, or null if no configured config carries the id
     * @throws GeneralSecurityException if every config with the id fails to decrypt
     */
    private EchServer.OpenResult openEchOuter(byte[] message, int configId)
            throws HandshakeFormatException, GeneralSecurityException {
        if (echServerKeyInUse != null) {
            return EchServer.openInnerClientHello(message, echServerKeyInUse.getConfig(),
                    echServerKeyInUse.getPrivateKey(), echHpkeRecipient,
                    config.getMode() == HandshakeMode.DTLS, crypto);
        }
        GeneralSecurityException failure = null;
        List<EchServerKey> keys = config.getEchServerKeys();
        for (int i = 0; i < keys.size(); i++) {
            EchServerKey key = keys.get(i);
            if (key.getConfig().getConfigId() != configId) {
                continue;
            }
            try {
                EchServer.OpenResult opened = EchServer.openInnerClientHello(message, key.getConfig(),
                        key.getPrivateKey(), null,
                        config.getMode() == HandshakeMode.DTLS, crypto);
                echServerKeyInUse = key;
                return opened;
            } catch (GeneralSecurityException e) {
                failure = e;
            }
        }
        if (failure != null) {
            throw failure;
        }
        return null;
    }

    private void sendHelloRetryRequest(NamedGroup group, byte[] legacySessionId, CipherSuite cipherSuite,
            byte[] clientHello1ForTranscript, boolean echInnerAccepted, TlsEventSink sink, byte[] cookie)
            throws HandshakeFormatException {
        Transcript t = Transcript.create(cipherSuite, crypto);
        t.update(clientHello1ForTranscript);
        byte[] ch1Hash = t.hash();
        transcript = t;
        transcript.retry(ch1Hash);

        byte[] hrr = HandshakeMessages.buildHelloRetryRequest(legacySessionId, cipherSuite, group, cookie,
                echInnerAccepted);
        if (echInnerAccepted) {
            hrr = EchAcceptConfirmation.embedHelloRetryRequestConfirmation(cipherSuite, clientHello1ForTranscript, hrr,
                    crypto);
        }
        transcript.update(hrr);
        sink.handshakeDataReady(hrr);

        serverRetryRequestedGroup = group;
        retryCipherSuite = cipherSuite;
    }

    /**
     * Attempts PSK resumption against a parsed ClientHello's
     * {@code pre_shared_key} extension: opens the ticket identity against
     * every {@link HandshakeConfig#getTicketKeys} candidate key, verifies
     * the binder over the raw message's truncated bytes (the binders
     * list that ends the message sliced off directly, per
     * {@link HandshakeMessages#buildClientHelloTruncatedForBinder}'s
     * documentation), and checks the ticket has not exceeded its
     * lifetime. Falls through to a full handshake (returns null, no
     * alert) on any failure -- an unrecognised, expired, or
     * binder-mismatched PSK is not itself a protocol error.
     *
     * @return the opened ticket payload, or null for a full handshake
     */
    private TicketPayload tryResumePsk(HandshakeMessages.ClientHello ch, byte[] message) {
        if (ch.pskIdentity == null || ch.pskBinder == null || config.getTicketKeys() == null) {
            return null;
        }
        TicketPayload payload = null;
        List<byte[]> candidates = config.getTicketKeys().candidateKeys();
        for (int i = 0; i < candidates.size(); i++) {
            payload = TicketPayload.open(candidates.get(i), ch.pskIdentity, crypto);
            if (payload != null) {
                break;
            }
        }
        if (payload == null || message.length <= ch.pskBindersLength) {
            return null;
        }
        if (!config.getTransportParameterConsistencyChecker().acceptsTicketFrom(
                payload.rememberedTransportParameters, serverLocalTransportParameters)) {
            return null;
        }
        // RFC 8446 section 4.2.11: the PSK's associated hash algorithm
        // (fixed at issuance) must match the negotiated cipher suite's.
        if (!payload.cipherSuite.getHashAlgorithm().equals(negotiatedSuite.getHashAlgorithm())) {
            return null;
        }
        if (ch.pskBinder.length != payload.cipherSuite.getHashLength()) {
            return null;
        }
        // RFC 8446 section 4.2.11.2: the binder covers the ClientHello up
        // to the binders list, which ends the message
        byte[] truncated = Arrays.copyOfRange(message, 0, message.length - ch.pskBindersLength);
        Transcript truncatedTranscript = Transcript.create(payload.cipherSuite, crypto);
        truncatedTranscript.update(truncated);
        KeySchedule pskSchedule = new KeySchedule(payload.cipherSuite, crypto);
        byte[] expectedBinder = pskSchedule.computePskBinder(payload.psk, truncatedTranscript.hash());
        if (!MessageDigest.isEqual(expectedBinder, ch.pskBinder)) {
            return null;
        }
        int recoveredAgeMillis = ch.obfuscatedTicketAge - payload.ageAdd;
        long lifetimeMillis = ((long) payload.lifetimeSeconds) * 1000L;
        if (recoveredAgeMillis < 0 || recoveredAgeMillis > lifetimeMillis) {
            return null;
        }
        return payload;
    }

    /**
     * Decides whether to accept 0-RTT for an already-resumed ClientHello
     * (RFC 9001 section 4.6.1 / RFC 8446 section 4.2.10), and if so
     * derives and pushes the early traffic secret. Requires the client to
     * have requested it, this side to allow it, the ticket to actually
     * carry 0-RTT permission, the ticket's age to be within
     * {@link HandshakeConfig#getEarlyDataFreshnessMs}, the configured
     * {@link TransportParameterConsistencyChecker} to accept the
     * remembered-vs-current transport parameters (RFC 9000 section
     * 7.4.1), and the configured {@link AntiReplay} (if any) to accept
     * this identity.
     *
     * @param payload the opened ticket, or null if this is not a resumed handshake
     * @return true if 0-RTT was accepted
     */
    private boolean tryAcceptEarlyData(HandshakeMessages.ClientHello ch, byte[] message, TicketPayload payload,
            TlsEventSink sink) {
        if (payload == null || !ch.earlyDataRequested || !config.isEnableEarlyData()
                || payload.maxEarlyDataSize <= 0) {
            return false;
        }
        int recoveredAgeMillis = ch.obfuscatedTicketAge - payload.ageAdd;
        if (recoveredAgeMillis > config.getEarlyDataFreshnessMs()) {
            return false;
        }
        if (!config.getTransportParameterConsistencyChecker().isConsistent(
                payload.rememberedTransportParameters, serverLocalTransportParameters)) {
            return false;
        }
        if (config.getAntiReplay() != null && !config.getAntiReplay().checkAndRecord(ch.pskIdentity)) {
            return false;
        }
        Transcript chTranscript = Transcript.create(payload.cipherSuite, crypto);
        chTranscript.update(message);
        KeySchedule pskSchedule = new KeySchedule(payload.cipherSuite, crypto);
        byte[] earlyTrafficSecret = pskSchedule.deriveEarlyTrafficSecret(payload.psk, chTranscript.hash());
        keyLog(KeyLog.CLIENT_EARLY_TRAFFIC_SECRET, earlyTrafficSecret);
        sink.quicEarlyKeysReady(payload.cipherSuite, earlyTrafficSecret);
        return true;
    }

    /**
     * Server role: the client's response to a requested
     * {@code CertificateRequest} (RFC 8446 section 4.3.2, mTLS).
     * An empty chain fails under {@link ClientAuthPolicy#REQUIRE} (RFC
     * 8446 section 4.4.2 permits sending one, but this server does not
     * accept it under that policy) and otherwise proceeds straight to
     * {@code WAIT_CLIENT_FINISHED} with no peer chain to record. A
     * non-empty chain is parsed and checked against
     * {@link HandshakeConfig#getClientTrustManager} -- an untrusted chain
     * fails under {@link ClientAuthPolicy#REQUIRE}, but otherwise the
     * handshake proceeds regardless of trust outcome (matching
     * {@link ClientAuthPolicy#REQUEST}'s contract) to
     * {@code WAIT_CLIENT_CERTIFICATE_VERIFY}, since RFC 8446 still
     * requires the client's {@code CertificateVerify} whenever it sent a
     * non-empty chain, independent of whether this server trusts it.
     */
    private void onClientCertificate(byte[] message, TlsEventSink sink) throws HandshakeFormatException {
        transcript.update(message);
        processClientCertificateMessage(message, sink);
    }

    private void onCompressedClientCertificate(byte[] message, TlsEventSink sink) {
        processWholeCompressedCertificate(message, sink);
    }

    private void processClientCertificateMessage(byte[] message, TlsEventSink sink)
            throws HandshakeFormatException {
        byte[] context = HandshakeMessages.parseCertificateContext(message);
        List<byte[]> der = HandshakeMessages.parseCertificate(message);
        List<X509Certificate> chain;
        try {
            chain = CertificateVerifier.parseChain(der, crypto);
        } catch (CertificateException e) {
            fail(sink, AlertDescription.BAD_CERTIFICATE, "Malformed client certificate: " + e.getMessage());
            return;
        }
        processClientChain(context, chain, sink);
    }

    private void processClientChain(byte[] context, List<X509Certificate> chain, TlsEventSink sink) {
        if (context.length != 0) {
            fail(sink, AlertDescription.ILLEGAL_PARAMETER, "Client Certificate context does not match CertificateRequest");
            return;
        }
        if (chain.isEmpty()) {
            if (config.getClientAuthPolicy() == ClientAuthPolicy.REQUIRE) {
                fail(sink, AlertDescription.CERTIFICATE_REQUIRED, "Client did not present a certificate");
                return;
            }
            peerCertificateChain = null;
            state = State.WAIT_CLIENT_FINISHED;
            return;
        }

        CertificateVerifier.Result result = CertificateVerifier.verifyClientChain(chain, config.getClientTrustManager());
        if (!result.isOk() && config.getClientAuthPolicy() == ClientAuthPolicy.REQUIRE) {
            fail(sink, AlertDescription.BAD_CERTIFICATE, result.getError());
            return;
        }
        peerCertificateChain = chain;
        state = State.WAIT_CLIENT_CERTIFICATE_VERIFY;
    }

    private void onClientFinished(byte[] message, TlsEventSink sink) throws HandshakeFormatException {
        byte[] verifyData = HandshakeMessages.parseFinished(message);
        // Not hashThroughServerFinished -- the client's own Finished
        // verify-data covers the transcript through whatever it sent
        // right before its Finished, which (mTLS) may include its own
        // Certificate/CertificateVerify beyond the server's Finished.
        byte[] expected = keySchedule.computeFinishedVerifyData(
                keySchedule.getClientHandshakeTrafficSecret(), transcript.hash());
        if (!MessageDigest.isEqual(expected, verifyData)) {
            fail(sink, AlertDescription.DECRYPT_ERROR, "Client Finished verify-data mismatch");
            return;
        }
        transcript.update(message);
        resumptionMasterSecret = keySchedule.deriveResumptionMasterSecret(transcript.hash());
        state = State.COMPLETE;
        sink.applicationSecretsReady();
        issueSessionTicketIfConfigured(sink);
    }

    /**
     * Mints and sends one {@code NewSessionTicket}, if
     * {@link HandshakeConfig#getTicketKeys} is configured -- automatic,
     * unconditional on every completed server handshake, matching hopf.
     * Post-handshake: the ticket message is sent as ordinary handshake
     * data but deliberately never joins the transcript (nothing derived
     * from the transcript hash is computed after this point).
     */
    private void issueSessionTicketIfConfigured(TlsEventSink sink) {
        TicketKeys ticketKeys = config.getTicketKeys();
        if (ticketKeys == null) {
            return;
        }
        byte[] nonce = new byte[8];
        crypto.nextBytes(nonce);
        byte[] psk = keySchedule.deriveResumptionPsk(resumptionMasterSecret, nonce);

        byte[] ageAddBytes = new byte[4];
        crypto.nextBytes(ageAddBytes);
        int ageAdd = ((ageAddBytes[0] & 0xff) << 24) | ((ageAddBytes[1] & 0xff) << 16)
                | ((ageAddBytes[2] & 0xff) << 8) | (ageAddBytes[3] & 0xff);

        int lifetimeSeconds = 24 * 60 * 60;
        int maxEarlyDataSize = config.isEnableEarlyData() ? config.getMaxEarlyDataSize() : 0;

        TicketPayload payload = new TicketPayload(System.currentTimeMillis(), lifetimeSeconds, ageAdd, psk,
                maxEarlyDataSize, negotiatedSuite, serverLocalTransportParameters);
        byte[] identity = payload.seal(ticketKeys.getCurrentKey(), crypto);

        // RFC 9001 section 4.6.1: over QUIC the field is always 0xffffffff
        // (the sealed payload keeps the real limit), and a client treats any
        // other value as a connection error, so it ignored our 0-RTT tickets.
        int advertisedEarlyDataSize = maxEarlyDataSize > 0 && config.getMode() == HandshakeMode.QUIC
                ? -1 : maxEarlyDataSize;
        byte[] ticketMessage = HandshakeMessages.buildNewSessionTicket(lifetimeSeconds, ageAdd, nonce, identity,
                advertisedEarlyDataSize);
        sink.handshakeDataReady(ticketMessage);
    }

    private void onPostHandshakeMessageAsServer(int type, byte[] message, TlsEventSink sink)
            throws HandshakeFormatException {
        if (type == HandshakeMessages.HANDSHAKE_TYPE_KEY_UPDATE) {
            onKeyUpdate(message, sink);
        } else {
            fail(sink, AlertDescription.UNEXPECTED_MESSAGE, "Unexpected post-handshake message type " + type);
        }
    }

    /**
     * A post-handshake {@code KeyUpdate} (RFC 8446 section 4.6.3/7.2),
     * either role -- ratchets the peer's application traffic secret
     * forward, fires {@link TlsEventSink#applicationTrafficSecretUpdated}
     * with {@link KeyUpdateDirection#READ}, and -- if the peer requested a
     * reciprocal update -- sends our own {@code KeyUpdate} back before
     * returning, since RFC 8446 section 4.6.3 requires that to happen
     * before any further application data goes out. Rejected outright
     * outside {@link HandshakeMode#TCP_RECORD_LAYER}, since RFC 9001
     * section 4.6 forbids this message over QUIC entirely (QUIC has its
     * own, separate packet-level key update).
     */
    private void onKeyUpdate(byte[] message, TlsEventSink sink) throws HandshakeFormatException {
        if (config.getMode() != HandshakeMode.TCP_RECORD_LAYER) {
            fail(sink, AlertDescription.UNEXPECTED_MESSAGE, "KeyUpdate is not supported over QUIC (RFC 9001 section 4.6)");
            return;
        }
        int kind = HandshakeMessages.parseKeyUpdate(message);
        if (kind != HandshakeMessages.KEY_UPDATE_NOT_REQUESTED && kind != HandshakeMessages.KEY_UPDATE_REQUESTED) {
            fail(sink, AlertDescription.DECODE_ERROR, "Malformed KeyUpdateRequest");
            return;
        }
        byte[] newSecret = (config.getRole() == HandshakeRole.CLIENT)
                ? keySchedule.updateServerApplicationTrafficSecret()
                : keySchedule.updateClientApplicationTrafficSecret();
        sink.applicationTrafficSecretUpdated(KeyUpdateDirection.READ, newSecret);
        logUpdatedTrafficSecret(config.getRole() != HandshakeRole.CLIENT, newSecret);
        if (kind == HandshakeMessages.KEY_UPDATE_REQUESTED) {
            sendKeyUpdate(sink, false);
        }
    }

    /**
     * Builds, sends, and applies one outgoing {@code KeyUpdate}: ratchets
     * this role's own application traffic secret forward and fires
     * {@link TlsEventSink#applicationTrafficSecretUpdated} with
     * {@link KeyUpdateDirection#WRITE}. Wire bytes go out before the
     * secret changes, so the message itself is (correctly) protected
     * under the pre-update key.
     */
    private void sendKeyUpdate(TlsEventSink sink, boolean requestPeerUpdate) {
        int kind = requestPeerUpdate ? HandshakeMessages.KEY_UPDATE_REQUESTED : HandshakeMessages.KEY_UPDATE_NOT_REQUESTED;
        sink.handshakeDataReady(HandshakeMessages.buildKeyUpdate(kind));
        byte[] newSecret = (config.getRole() == HandshakeRole.CLIENT)
                ? keySchedule.updateClientApplicationTrafficSecret()
                : keySchedule.updateServerApplicationTrafficSecret();
        sink.applicationTrafficSecretUpdated(KeyUpdateDirection.WRITE, newSecret);
        logUpdatedTrafficSecret(config.getRole() == HandshakeRole.CLIENT, newSecret);
    }

    // ---- NSS key log ----

    private void keyLog(String label, byte[] secret) {
        KeyLog log = config.resolvedKeyLog();
        if (log != null && clientHelloRandom != null && secret != null) {
            log.log(label, clientHelloRandom, secret);
        }
    }

    private void logHandshakeSecrets() {
        keyLog(KeyLog.CLIENT_HANDSHAKE_TRAFFIC_SECRET, keySchedule.getClientHandshakeTrafficSecret());
        keyLog(KeyLog.SERVER_HANDSHAKE_TRAFFIC_SECRET, keySchedule.getServerHandshakeTrafficSecret());
    }

    private void logApplicationSecrets(byte[] hashThroughServerFinished) {
        if (config.resolvedKeyLog() == null) {
            return;
        }
        keyLog(KeyLog.clientTrafficSecret(0), keySchedule.getClientApplicationTrafficSecret());
        keyLog(KeyLog.serverTrafficSecret(0), keySchedule.getServerApplicationTrafficSecret());
        keyLog(KeyLog.EXPORTER_SECRET, keySchedule.deriveExporterMasterSecret(hashThroughServerFinished));
    }

    /**
     * Logs a ratcheted application traffic secret under the next
     * generation of its side.
     *
     * @param clientsSecret whether the client's (rather than the server's)
     *        secret moved on
     */
    private void logUpdatedTrafficSecret(boolean clientsSecret, byte[] secret) {
        if (clientsSecret) {
            clientTrafficSecretGeneration++;
            keyLog(KeyLog.clientTrafficSecret(clientTrafficSecretGeneration), secret);
        } else {
            serverTrafficSecretGeneration++;
            keyLog(KeyLog.serverTrafficSecret(serverTrafficSecretGeneration), secret);
        }
    }

    // ---- shared helpers ----

    /**
     * Verifies a peer's {@code CertificateVerify} against
     * {@link #peerCertificateChain}'s leaf -- the client verifying the
     * server's ({@code verifyingServer} true, from {@link #processAsClient}),
     * or the server verifying a requested client certificate's
     * ({@code verifyingServer} false, from {@link #processAsServer}, mTLS).
     * {@code verifyingServer} also picks the next state, since it already
     * exactly distinguishes the two call sites: the client still has the
     * server's own Finished to wait for; the server still has the
     * client's.
     */
    private void onCertificateVerify(byte[] message, TlsEventSink sink, boolean verifyingServer)
            throws HandshakeFormatException, GeneralSecurityException {
        byte[] hashBeforeThisMessage = transcript.hash();
        HandshakeMessages.CertificateVerify cv = HandshakeMessages.parseCertificateVerify(message);
        byte[] signedContent = HandshakeMessages.certificateVerifySignedContent(verifyingServer, hashBeforeThisMessage);
        // RFC 8446 section 4.4.3: the scheme must be one we offered that
        // is valid for a handshake signature (never RSASSA-PKCS1-v1_5)
        // and that belongs to the certificate's key. Everything this
        // engine knows is offered, so the offer itself needs no check.
        PublicKey peerKey = peerCertificateChain.get(0).getPublicKey();
        if (!cv.scheme.isHandshakeSignature() || !cv.scheme.isCompatible(peerKey)) {
            fail(sink, AlertDescription.ILLEGAL_PARAMETER,
                    "CertificateVerify scheme " + cv.scheme + " is not valid for the peer's key");
            return;
        }
        if (!supportedSignatureSchemes().contains(cv.scheme)) {
            fail(sink, AlertDescription.ILLEGAL_PARAMETER,
                    "CertificateVerify scheme " + cv.scheme + " was not offered");
            return;
        }
        boolean ok = cv.scheme.verify(peerKey, signedContent, cv.signature, crypto);
        if (!ok) {
            fail(sink, AlertDescription.DECRYPT_ERROR, "CertificateVerify signature did not verify");
            return;
        }
        transcript.update(message);
        state = verifyingServer ? State.WAIT_SERVER_FINISHED : State.WAIT_CLIENT_FINISHED;
    }

    /**
     * The schemes a key can sign a {@code CertificateVerify} with, most
     * preferred first: one for every key type but RSA, which may use
     * RSASSA-PSS with any of the three hashes.
     */
    private List<SignatureScheme> signingPreference(PrivateKey key) {
        List<SignatureScheme> schemes = new ArrayList<SignatureScheme>();
        List<SignatureScheme> supported = supportedSignatureSchemes();
        for (int i = 0; i < supported.size(); i++) {
            SignatureScheme scheme = supported.get(i);
            if (scheme.isHandshakeSignature() && scheme.isCompatible(key)) {
                schemes.add(scheme);
            }
        }
        return schemes;
    }

    /**
     * Selects the scheme to sign a {@code CertificateVerify} with: the
     * first one {@code key} can use that the peer listed in its
     * {@code signature_algorithms} (RFC 8446 section 4.4.3).
     *
     * @return the scheme, or null if the peer offered none this key can use
     */
    private SignatureScheme selectSignatureScheme(PrivateKey key, List<SignatureScheme> offered) {
        List<SignatureScheme> preference = signingPreference(key);
        return (offered != null) ? selectFirst(preference, offered) : null;
    }

    // Package-private (not private): a genuinely generic overlap-preference
    // rule, reused by Tls12HandshakeEngine for ALPN negotiation so both
    // engines share the exact same server-preference-wins tie-breaking.
    static <T> T selectFirst(List<T> preferenceOrder, List<T> offered) {
        for (int i = 0; i < preferenceOrder.size(); i++) {
            T candidate = preferenceOrder.get(i);
            if (offered.contains(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private void fail(TlsEventSink sink, AlertDescription alert, String message) {
        state = State.FAILED;
        sink.protocolError(new TlsProtocolError(alert, message));
    }

    /**
     * Requests a post-handshake key update (RFC 8446 section 4.6.3/7.2):
     * ratchets this side's own application traffic secret forward,
     * optionally asking the peer to reciprocate. Only meaningful once the
     * handshake has completed and in {@link HandshakeMode#TCP_RECORD_LAYER}
     * mode -- RFC 9001 section 4.6 forbids {@code KeyUpdate} over QUIC
     * entirely (QUIC has its own, separate packet-level key update); this
     * method returns {@code false} with no effect in every other case,
     * local API misuse rather than a peer-caused protocol error, so no
     * sink event fires for that.
     *
     * @param sink where to push resulting events
     * @param requestPeerUpdate whether to also request the peer update
     *                          its own sending keys
     * @return true if a KeyUpdate was actually sent
     */
    public boolean requestKeyUpdate(TlsEventSink sink, boolean requestPeerUpdate) {
        if (state != State.COMPLETE || config.getMode() != HandshakeMode.TCP_RECORD_LAYER) {
            return false;
        }
        sendKeyUpdate(sink, requestPeerUpdate);
        return true;
    }

    // ---- state accessors ----

    /**
     * Returns whether the handshake has completed successfully.
     *
     * @return true once application traffic secrets are available
     */
    public boolean isComplete() {
        return state == State.COMPLETE;
    }

    /**
     * Returns whether the handshake has failed.
     *
     * @return true if a protocol error has occurred
     */
    public boolean isFailed() {
        return state == State.FAILED;
    }

    /**
     * Returns whether this handshake resumed a previous session via PSK
     * (RFC 8446 section 2.2), valid once negotiated (after ServerHello on
     * the client side, after ClientHello on the server side).
     *
     * @return true if this is a resumed handshake
     */
    public boolean isResumed() {
        return resumed;
    }

    /**
     * Returns whether 0-RTT early data was accepted. Server role only --
     * always false for a client engine (use
     * {@link TlsEventSink#earlyDataAccepted} instead, which fires for
     * both roles' actual use).
     *
     * @return true if early data was accepted
     */
    public boolean wasEarlyDataAccepted() {
        return earlyDataAccepted;
    }

    /**
     * Returns the negotiated cipher suite, once known (after ServerHello
     * on the client side, after ClientHello on the server side).
     *
     * @return the negotiated cipher suite, or null if not yet negotiated
     */
    public CipherSuite getNegotiatedCipherSuite() {
        return negotiatedSuite;
    }

    /**
     * Returns the group the key exchange is performed over, once known
     * (after ServerHello on the client side, after the ClientHello that
     * carries a share for it on the server side).
     *
     * @return the negotiated group, or null if not yet negotiated
     */
    public NamedGroup getNegotiatedGroup() {
        return negotiatedGroup;
    }

    /**
     * Returns the negotiated ALPN application protocol, once known.
     *
     * @return the negotiated protocol name, or null if none was negotiated
     */
    public String getNegotiatedApplicationProtocol() {
        return negotiatedAlpn;
    }

    /**
     * Returns the server name the client asked for in the ClientHello
     * {@code server_name} extension (SNI), or null on a client or if none
     * was sent.
     *
     * @return the requested host name, or null
     */
    public String getPeerServerName() {
        return peerServerName;
    }

    /**
     * Returns the client handshake traffic secret, once
     * {@link TlsEventSink#handshakeSecretsReady} has fired.
     *
     * @return the client handshake traffic secret
     */
    public byte[] getClientHandshakeTrafficSecret() {
        return keySchedule == null ? null : keySchedule.getClientHandshakeTrafficSecret();
    }

    /**
     * Returns the server handshake traffic secret, once
     * {@link TlsEventSink#handshakeSecretsReady} has fired.
     *
     * @return the server handshake traffic secret
     */
    public byte[] getServerHandshakeTrafficSecret() {
        return keySchedule == null ? null : keySchedule.getServerHandshakeTrafficSecret();
    }

    /**
     * Returns the client application traffic secret, once
     * {@link TlsEventSink#applicationSecretsReady} has fired.
     *
     * @return the client application traffic secret
     */
    public byte[] getClientApplicationTrafficSecret() {
        return keySchedule == null ? null : keySchedule.getClientApplicationTrafficSecret();
    }

    /**
     * Returns the server application traffic secret, once
     * {@link TlsEventSink#applicationSecretsReady} has fired.
     *
     * @return the server application traffic secret
     */
    public byte[] getServerApplicationTrafficSecret() {
        return keySchedule == null ? null : keySchedule.getServerApplicationTrafficSecret();
    }

    /**
     * Returns the peer's certificate chain: the server's (always verified)
     * for the client role, or -- once {@link HandshakeConfig#getClientAuthPolicy}
     * requests it (mTLS) -- the client's for the server role, verified
     * only when {@link HandshakeConfig#getClientTrustManager} is
     * consulted, per {@link ClientAuthPolicy}'s own contract (an
     * unverified chain under {@link ClientAuthPolicy#REQUEST} is still
     * returned here as-is). Also null for a resumed handshake, which does
     * not exchange a certificate at all, and for the server role when the
     * client presented none under {@link ClientAuthPolicy#REQUEST}.
     *
     * @return the peer's certificate chain, leaf first, or null if not
     *         yet available or not applicable to this role/handshake
     */
    public List<X509Certificate> getPeerCertificateChain() {
        return peerCertificateChain;
    }

    /**
     * Returns the maximum plaintext fragment size to use when sending
     * records to the peer (RFC 8449), once known from the handshake.
     *
     * @return peer limit in bytes, at most {@link RecordSizeLimit#ABSOLUTE_MAX}
     */
    public int getOutboundPlaintextLimit() {
        return Math.min(RecordSizeLimit.ABSOLUTE_MAX, peerRecordSizeLimit);
    }

    /**
     * Returns the maximum plaintext record size this endpoint advertised
     * and enforces on inbound records.
     *
     * @return local inbound limit in bytes
     */
    public int getInboundPlaintextLimit() {
        return localRecordSizeLimit;
    }

    private byte[] certificateCompressionOffer() {
        if (!config.isCertificateCompressionEnabled()) {
            return null;
        }
        List<CertificateCompressionAlgorithm> algorithms = config.getCertificateCompressionAlgorithms();
        if (algorithms.isEmpty()) {
            return null;
        }
        byte[] ids = new byte[algorithms.size()];
        for (int i = 0; i < algorithms.size(); i++) {
            ids[i] = (byte) algorithms.get(i).getId();
        }
        return ids;
    }

    private void emitCertificateMessage(byte[] context, List<byte[]> der, TlsEventSink sink)
            throws HandshakeFormatException {
        byte[] certificate = HandshakeMessages.buildCertificate(context, der);
        if (negotiatedCertCompression != null && config.isCertificateCompressionEnabled()) {
            // RFC 8879 section 4: the Certificate message is compressed
            // without its handshake header, which CompressedCertificate replaces
            byte[] body = Arrays.copyOfRange(certificate, 4, certificate.length);
            byte[] compressed = CertificateCompressor.compress(negotiatedCertCompression, body);
            byte[] wire = HandshakeMessages.buildCompressedCertificate(negotiatedCertCompression,
                    body.length, compressed);
            transcript.update(wire);
            sink.handshakeDataReady(wire);
        } else {
            transcript.update(certificate);
            sink.handshakeDataReady(certificate);
        }
    }

}
