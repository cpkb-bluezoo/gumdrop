/*
 * HandshakeEngineLoopbackTest.java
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

import org.bluezoo.gumdrop.crypto.CryptoServices;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.net.ssl.X509TrustManager;

import org.junit.BeforeClass;
import org.junit.Test;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.bluezoo.gumdrop.crypto.CertificateVerifier;
import org.bluezoo.gumdrop.testsupport.RecordingKeyLog;
import org.bluezoo.gumdrop.testsupport.TestCertificates;
import org.bluezoo.gumdrop.crypto.Hpke;
import org.bluezoo.gumdrop.crypto.KeyExchange;
import org.bluezoo.gumdrop.crypto.NamedGroup;
import org.bluezoo.gumdrop.crypto.SignatureScheme;

/**
 * Drives two {@link HandshakeEngine}s -- a client and a server, talking
 * only through Java byte arrays, no transport of any kind -- through a
 * complete TLS 1.3 1-RTT handshake, proving the whole reactive engine
 * (key exchange including the ML-KEM/X25519 hybrid group, the key
 * schedule, certificate verification, {@code Finished} verify-data) is
 * internally consistent before it is ever wired into QUIC.
 *
 * <p>This is a smaller, faster proof point than a full QUIC end-to-end
 * test needs to be: the engine owns its own message framing via
 * {@code CryptoStreamBuffer}-shaped complete messages already, so no
 * transport, reassembly, or packet protection is needed to exercise the
 * handshake logic itself. {@link org.bluezoo.gumdrop.quic.QuicHandshakeEndToEndTest}
 * covers the same engine wired into real QUIC CRYPTO frames.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class HandshakeEngineLoopbackTest {

    private static final String SERVER_NAME = TestCertificates.SERVER_NAME;

    private static List<X509Certificate> ecChain;
    private static PrivateKey ecKey;
    private static List<X509Certificate> rsaChain;
    private static PrivateKey rsaKey;

    @BeforeClass
    public static void generateCertificates() throws Exception {
        TestCertificates.Identity ec = TestCertificates.ec256();
        ecChain = ec.getChain();
        ecKey = ec.getPrivateKey();
        TestCertificates.Identity rsa = TestCertificates.rsa2048();
        rsaChain = rsa.getChain();
        rsaKey = rsa.getPrivateKey();
    }

    /** Records every event a {@link HandshakeEngine} pushes, for assertions. */
    private static final class RecordingSink implements TlsEventSink {
        final List<byte[]> outbound = new ArrayList<byte[]>();
        /** All handshake bytes emitted (not cleared by {@link #drain()}). */
        final List<byte[]> allOutbound = new ArrayList<byte[]>();
        boolean handshakeSecretsReady;
        boolean applicationSecretsReady;
        TlsProtocolError error;
        byte[] peerTransportParameters;
        /** Which of the data and the peer's parameters was reported first. */
        String firstEvent;
        SessionTicket sessionTicket;
        CipherSuite earlyKeysSuite;
        byte[] earlyTrafficSecret;
        Boolean earlyDataAccepted;

        List<byte[]> drain() {
            List<byte[]> copy = new ArrayList<byte[]>(outbound);
            outbound.clear();
            return copy;
        }

        @Override
        public void handshakeDataReady(byte[] data) {
            if (firstEvent == null) {
                firstEvent = "data";
            }
            outbound.add(data);
            allOutbound.add(data);
        }

        @Override
        public void handshakeSecretsReady() {
            handshakeSecretsReady = true;
        }

        @Override
        public void applicationSecretsReady() {
            applicationSecretsReady = true;
        }

        @Override
        public void peerTransportParameters(byte[] parameters) {
            if (firstEvent == null) {
                firstEvent = "parameters";
            }
            peerTransportParameters = parameters;
        }

        @Override
        public void protocolError(TlsProtocolError err) {
            error = err;
        }

        @Override
        public void quicEarlyKeysReady(CipherSuite suite, byte[] secret) {
            earlyKeysSuite = suite;
            earlyTrafficSecret = secret;
        }

        @Override
        public void earlyDataAccepted(boolean accepted) {
            earlyDataAccepted = Boolean.valueOf(accepted);
        }

        @Override
        public void sessionTicketReceived(SessionTicket ticket) {
            sessionTicket = ticket;
        }
    }

    /**
     * Drives {@code client} and {@code server} to completion (or failure)
     * by ping-ponging {@link TlsEventSink#handshakeDataReady} output
     * between them, exactly as a caller reassembling a QUIC CRYPTO stream
     * into complete messages would.
     */
    private static void runHandshake(HandshakeEngine client, RecordingSink clientSink,
            HandshakeEngine server, RecordingSink serverSink) {
        client.start(clientSink);
        List<byte[]> toServer = clientSink.drain();
        int rounds = 0;
        while (!(client.isComplete() && server.isComplete()) && !client.isFailed() && !server.isFailed() && rounds < 20) {
            rounds++;
            for (byte[] message : toServer) {
                server.processMessage(message, serverSink);
                if (serverSink.error != null) {
                    return;
                }
            }
            List<byte[]> toClient = serverSink.drain();
            toServer.clear();
            for (byte[] message : toClient) {
                client.processMessage(message, clientSink);
                if (clientSink.error != null) {
                    return;
                }
            }
            toServer.addAll(clientSink.drain());
        }
    }

    private HandshakeConfig serverConfig(List<X509Certificate> chain, PrivateKey key) {
        HandshakeConfig config = new HandshakeConfig(HandshakeRole.SERVER, new CryptoServices());
        config.setServerCredentials(new ServerCredentials(chain, key));
        config.setApplicationProtocols(Collections.singletonList("h3"));
        config.setLocalTransportParameters(new byte[] { 1, 2, 3, 4 });
        return config;
    }

    private HandshakeConfig clientConfig(List<X509Certificate> trustedChain, String serverName) throws Exception {
        HandshakeConfig config = new HandshakeConfig(HandshakeRole.CLIENT, new CryptoServices());
        config.setServerName(serverName);
        config.setTrustManager(CertificateVerifier.trustManagerFromCertificates(trustedChain, new CryptoServices()));
        config.setApplicationProtocols(Collections.singletonList("h3"));
        config.setLocalTransportParameters(new byte[] { 5, 6, 7, 8 });
        return config;
    }

    @Test
    public void fullHandshakeCompletesWithMatchingSecretsAndAlpnAndTransportParameters() throws Exception {
        HandshakeEngine client = new HandshakeEngine(clientConfig(ecChain, SERVER_NAME));
        HandshakeEngine server = new HandshakeEngine(serverConfig(ecChain, ecKey));
        RecordingSink clientSink = new RecordingSink();
        RecordingSink serverSink = new RecordingSink();

        runHandshake(client, clientSink, server, serverSink);

        assertNull("client error", clientSink.error);
        assertNull("server error", serverSink.error);
        assertTrue("client complete", client.isComplete());
        assertTrue("server complete", server.isComplete());

        assertArrayEquals(client.getClientHandshakeTrafficSecret(), server.getClientHandshakeTrafficSecret());
        assertArrayEquals(client.getServerHandshakeTrafficSecret(), server.getServerHandshakeTrafficSecret());
        assertArrayEquals(client.getClientApplicationTrafficSecret(), server.getClientApplicationTrafficSecret());
        assertArrayEquals(client.getServerApplicationTrafficSecret(), server.getServerApplicationTrafficSecret());

        assertEquals("h3", client.getNegotiatedApplicationProtocol());
        assertEquals("h3", server.getNegotiatedApplicationProtocol());

        assertArrayEquals(new byte[] { 5, 6, 7, 8 }, serverSink.peerTransportParameters);
        assertArrayEquals(new byte[] { 1, 2, 3, 4 }, clientSink.peerTransportParameters);

        assertEquals(1, client.getPeerCertificateChain().size());
        assertEquals(ecChain.get(0), client.getPeerCertificateChain().get(0));
    }

    @Test
    public void p521CertificateSignsWithEcdsaSecp521r1() throws Exception {
        TestCertificates.Identity p521 = TestCertificates.ec521();
        HandshakeEngine client = new HandshakeEngine(clientConfig(p521.getChain(), SERVER_NAME));
        HandshakeEngine server = new HandshakeEngine(serverConfig(p521.getChain(), p521.getPrivateKey()));
        RecordingSink clientSink = new RecordingSink();
        RecordingSink serverSink = new RecordingSink();

        runHandshake(client, clientSink, server, serverSink);

        assertNull("client error", clientSink.error);
        assertNull("server error", serverSink.error);
        assertTrue("client complete", client.isComplete());
        assertTrue("server complete", server.isComplete());
        assertEquals(p521.getChain().get(0), client.getPeerCertificateChain().get(0));
    }

    /** A server reached by its address proves it with an iPAddress name, and is sent no SNI. */
    @Test
    public void anAddressIsVerifiedAndNotSentAsServerName() throws Exception {
        HandshakeEngine client = new HandshakeEngine(clientConfig(ecChain, "127.0.0.1"));
        HandshakeEngine server = new HandshakeEngine(serverConfig(ecChain, ecKey));
        RecordingSink clientSink = new RecordingSink();
        RecordingSink serverSink = new RecordingSink();

        runHandshake(client, clientSink, server, serverSink);

        assertNull("client error", clientSink.error);
        assertTrue("client complete", client.isComplete());
        assertNull("RFC 6066 section 3: no address literal in server_name", server.getPeerServerName());
    }

    @Test
    public void clientWithoutAlpnExtensionCompletesWhenServerHasProtocolsConfigured() throws Exception {
        HandshakeConfig sc = serverConfig(ecChain, ecKey);
        HandshakeConfig cc = new HandshakeConfig(HandshakeRole.CLIENT, new CryptoServices());
        cc.setServerName(SERVER_NAME);
        cc.setTrustManager(CertificateVerifier.trustManagerFromCertificates(ecChain, new CryptoServices()));
        cc.setLocalTransportParameters(new byte[] { 5, 6, 7, 8 });

        HandshakeEngine client = new HandshakeEngine(cc);
        HandshakeEngine server = new HandshakeEngine(sc);
        RecordingSink clientSink = new RecordingSink();
        RecordingSink serverSink = new RecordingSink();
        runHandshake(client, clientSink, server, serverSink);

        assertNull(serverSink.error);
        assertNull(clientSink.error);
        assertTrue(client.isComplete());
        assertTrue(server.isComplete());
        assertNull("RFC 7301: no ALPN when the client omits the extension",
                server.getNegotiatedApplicationProtocol());
        assertNull(client.getNegotiatedApplicationProtocol());
    }

    @Test
    public void handshakeCompletesWithRsaServerCredentials() throws Exception {
        HandshakeEngine client = new HandshakeEngine(clientConfig(rsaChain, SERVER_NAME));
        HandshakeEngine server = new HandshakeEngine(serverConfig(rsaChain, rsaKey));
        RecordingSink clientSink = new RecordingSink();
        RecordingSink serverSink = new RecordingSink();

        runHandshake(client, clientSink, server, serverSink);

        assertNull("client error", clientSink.error);
        assertTrue("client complete", client.isComplete());
        assertTrue("server complete", server.isComplete());
    }

    @Test
    public void handshakeCompletesForEveryGroupAndCipherSuite() throws Exception {
        for (NamedGroup group : NamedGroup.values()) {
            for (CipherSuite suite : CipherSuite.values()) {
                HandshakeConfig cc = clientConfig(ecChain, SERVER_NAME);
                cc.setNamedGroups(Collections.singletonList(group));
                cc.setCipherSuites(Collections.singletonList(suite));
                HandshakeConfig sc = serverConfig(ecChain, ecKey);
                sc.setNamedGroups(Collections.singletonList(group));
                sc.setCipherSuites(Collections.singletonList(suite));

                HandshakeEngine client = new HandshakeEngine(cc);
                HandshakeEngine server = new HandshakeEngine(sc);
                RecordingSink clientSink = new RecordingSink();
                RecordingSink serverSink = new RecordingSink();
                runHandshake(client, clientSink, server, serverSink);

                String label = group + "/" + suite;
                assertNull(label + " client error", clientSink.error);
                assertNull(label + " server error", serverSink.error);
                assertTrue(label + " client complete", client.isComplete());
                assertTrue(label + " server complete", server.isComplete());
                assertEquals(label, suite, client.getNegotiatedCipherSuite());
            }
        }
    }

    @Test
    public void wrongHostnameFailsClientVerification() throws Exception {
        HandshakeEngine client = new HandshakeEngine(clientConfig(ecChain, "wrong.example.com"));
        HandshakeEngine server = new HandshakeEngine(serverConfig(ecChain, ecKey));
        RecordingSink clientSink = new RecordingSink();
        RecordingSink serverSink = new RecordingSink();

        runHandshake(client, clientSink, server, serverSink);

        assertNotNull("expected client-side verification failure", clientSink.error);
        assertFalse(client.isComplete());
    }

    @Test
    public void untrustedChainFailsClientVerification() throws Exception {
        HandshakeConfig cc = clientConfig(ecChain, SERVER_NAME);
        X509TrustManager wrongTrustManager = CertificateVerifier.trustManagerFromCertificates(rsaChain, new CryptoServices());
        cc.setTrustManager(wrongTrustManager);
        HandshakeEngine client = new HandshakeEngine(cc);
        HandshakeEngine server = new HandshakeEngine(serverConfig(ecChain, ecKey));
        RecordingSink clientSink = new RecordingSink();
        RecordingSink serverSink = new RecordingSink();

        runHandshake(client, clientSink, server, serverSink);

        assertNotNull("expected client-side trust failure", clientSink.error);
        assertFalse(client.isComplete());
    }

    private static byte[] testTicketKey() {
        byte[] key = new byte[16];
        for (int i = 0; i < key.length; i++) {
            key[i] = (byte) (i + 1);
        }
        return key;
    }

    // ---- HelloRetryRequest (hand-built messages, per the phase-2 plan's own
    // testing notes: gumdrop's own client always offers a share for every
    // configured group, so a real gumdrop-to-gumdrop handshake never needs
    // a retry -- these drive each side's retry logic directly instead) ----

    @Test
    public void serverSendsHelloRetryRequestOnGroupMismatchThenCompletesAndRejectsASecondMismatch()
            throws Exception {
        HandshakeConfig sc = serverConfig(ecChain, ecKey);
        sc.setNamedGroups(Arrays.asList(NamedGroup.SECP256R1, NamedGroup.X25519));
        // These drive the retry itself: the server must ask for its
        // preferred group rather than accept the X25519 share on offer.
        sc.setAcceptOfferedKeyShare(false);
        sc.setCipherSuites(Collections.singletonList(CipherSuite.TLS_AES_128_GCM_SHA256));
        HandshakeEngine server = new HandshakeEngine(sc);
        RecordingSink serverSink = new RecordingSink();

        List<SignatureScheme> sigAlgs = Collections.singletonList(SignatureScheme.ECDSA_SECP256R1_SHA256);
        List<String> alpn = Collections.singletonList("h3");
        byte[] random = new byte[32];
        new SecureRandom().nextBytes(random);

        KeyExchange x25519Kx = KeyExchange.generate(NamedGroup.X25519, new CryptoServices());
        HandshakeMessages.ClientHelloParams ch1Params = new HandshakeMessages.ClientHelloParams();
        ch1Params.random = random;
        ch1Params.cipherSuites = Collections.singletonList(CipherSuite.TLS_AES_128_GCM_SHA256);
        ch1Params.groups = Arrays.asList(NamedGroup.X25519, NamedGroup.SECP256R1);
        ch1Params.keyShares = new LinkedHashMap<NamedGroup, byte[]>();
        ch1Params.keyShares.put(NamedGroup.X25519, x25519Kx.getShareBytes());
        ch1Params.signatureAlgorithms = sigAlgs;
        ch1Params.applicationProtocols = alpn;
        ch1Params.serverName = SERVER_NAME;
        byte[] ch1 = HandshakeMessages.buildClientHelloWithBinder(ch1Params, null);

        server.processMessage(ch1, serverSink);
        assertNull("server must retry, not fail, on a recoverable group mismatch: " + serverSink.error,
                serverSink.error);
        assertFalse(server.isComplete());
        List<byte[]> firstFlight = serverSink.drain();
        assertEquals(1, firstFlight.size());
        HandshakeMessages.HelloRetryRequest hrr = HandshakeMessages.parseHelloRetryRequest(firstFlight.get(0));
        assertEquals(NamedGroup.SECP256R1, hrr.selectedGroup);

        // A second ClientHello still missing SECP256R1's share must be rejected outright.
        server.processMessage(ch1, serverSink);
        assertNotNull("still-mismatched retry must fail", serverSink.error);
        assertEquals(AlertDescription.ILLEGAL_PARAMETER, serverSink.error.getAlert());
    }

    // RFC 9368 section 2.3: a QUIC server learns the client's version
    // information from its transport parameters and switches version before
    // it sends anything that carries handshake data. The parameters were
    // reported only with a ServerHello, so a HelloRetryRequest went out in
    // the old version and ngtcp2 discarded everything after it.
    @Test
    public void serverReportsThePeersTransportParametersBeforeAHelloRetryRequest() throws Exception {
        HandshakeConfig sc = serverConfig(ecChain, ecKey);
        sc.setNamedGroups(Arrays.asList(NamedGroup.SECP256R1, NamedGroup.X25519));
        // These drive the retry itself: the server must ask for its
        // preferred group rather than accept the X25519 share on offer.
        sc.setAcceptOfferedKeyShare(false);
        sc.setCipherSuites(Collections.singletonList(CipherSuite.TLS_AES_128_GCM_SHA256));
        HandshakeEngine server = new HandshakeEngine(sc);
        RecordingSink serverSink = new RecordingSink();

        byte[] random = new byte[32];
        new SecureRandom().nextBytes(random);
        KeyExchange x25519Kx = KeyExchange.generate(NamedGroup.X25519, new CryptoServices());
        HandshakeMessages.ClientHelloParams params = new HandshakeMessages.ClientHelloParams();
        params.random = random;
        params.cipherSuites = Collections.singletonList(CipherSuite.TLS_AES_128_GCM_SHA256);
        params.groups = Arrays.asList(NamedGroup.X25519, NamedGroup.SECP256R1);
        params.keyShares = new LinkedHashMap<NamedGroup, byte[]>();
        params.keyShares.put(NamedGroup.X25519, x25519Kx.getShareBytes());
        params.signatureAlgorithms = Collections.singletonList(SignatureScheme.ECDSA_SECP256R1_SHA256);
        params.applicationProtocols = Collections.singletonList("h3");
        params.serverName = SERVER_NAME;
        params.quicTransportParameters = new byte[] { 5, 6, 7, 8 };
        server.processMessage(HandshakeMessages.buildClientHelloWithBinder(params, null), serverSink);

        assertNull(serverSink.error);
        assertEquals("the retry request was sent", 1, serverSink.drain().size());
        assertArrayEquals(new byte[] { 5, 6, 7, 8 }, serverSink.peerTransportParameters);
        assertEquals("the parameters came before the retry request", "parameters", serverSink.firstEvent);
    }

    // A server that prefers a group the client sent no share for costs a
    // round trip (a HelloRetryRequest); with acceptOfferedKeyShare it uses
    // a group the client did send one for. picoquic (secp256r1) and
    // ngtcp2 (x25519) each offer a share for a different one of the two,
    // so no fixed server preference avoids the retry for both, and
    // peers disagree over which version it should carry.
    @Test
    public void serverUsesTheGroupOfferedAShareWhenAskedTo() throws Exception {
        HandshakeConfig sc = serverConfig(ecChain, ecKey);
        sc.setNamedGroups(Arrays.asList(NamedGroup.SECP256R1, NamedGroup.X25519));
        // These drive the retry itself: the server must ask for its
        // preferred group rather than accept the X25519 share on offer.
        sc.setAcceptOfferedKeyShare(false);
        sc.setCipherSuites(Collections.singletonList(CipherSuite.TLS_AES_128_GCM_SHA256));
        sc.setAcceptOfferedKeyShare(true);
        HandshakeEngine server = new HandshakeEngine(sc);
        RecordingSink serverSink = new RecordingSink();

        byte[] random = new byte[32];
        new SecureRandom().nextBytes(random);
        KeyExchange x25519Kx = KeyExchange.generate(NamedGroup.X25519, new CryptoServices());
        HandshakeMessages.ClientHelloParams params = new HandshakeMessages.ClientHelloParams();
        params.random = random;
        params.cipherSuites = Collections.singletonList(CipherSuite.TLS_AES_128_GCM_SHA256);
        params.groups = Arrays.asList(NamedGroup.X25519, NamedGroup.SECP256R1);
        params.keyShares = new LinkedHashMap<NamedGroup, byte[]>();
        params.keyShares.put(NamedGroup.X25519, x25519Kx.getShareBytes());
        params.signatureAlgorithms = Collections.singletonList(SignatureScheme.ECDSA_SECP256R1_SHA256);
        params.applicationProtocols = Collections.singletonList("h3");
        params.serverName = SERVER_NAME;
        server.processMessage(HandshakeMessages.buildClientHelloWithBinder(params, null), serverSink);

        assertNull(serverSink.error);
        List<byte[]> flight = serverSink.drain();
        assertFalse("no retry: the first message is a ServerHello",
                HandshakeMessages.isHelloRetryRequest(flight.get(0)));
    }

    @Test
    public void serverCompletesHandshakeAfterCorrectedClientHelloFollowingRetry() throws Exception {
        HandshakeConfig sc = serverConfig(ecChain, ecKey);
        sc.setNamedGroups(Arrays.asList(NamedGroup.SECP256R1, NamedGroup.X25519));
        // These drive the retry itself: the server must ask for its
        // preferred group rather than accept the X25519 share on offer.
        sc.setAcceptOfferedKeyShare(false);
        sc.setCipherSuites(Collections.singletonList(CipherSuite.TLS_AES_128_GCM_SHA256));
        HandshakeEngine server = new HandshakeEngine(sc);
        RecordingSink serverSink = new RecordingSink();

        List<SignatureScheme> sigAlgs = Collections.singletonList(SignatureScheme.ECDSA_SECP256R1_SHA256);
        List<String> alpn = Collections.singletonList("h3");
        byte[] random = new byte[32];
        new SecureRandom().nextBytes(random);

        KeyExchange x25519Kx = KeyExchange.generate(NamedGroup.X25519, new CryptoServices());
        HandshakeMessages.ClientHelloParams ch1Params = new HandshakeMessages.ClientHelloParams();
        ch1Params.random = random;
        ch1Params.cipherSuites = Collections.singletonList(CipherSuite.TLS_AES_128_GCM_SHA256);
        ch1Params.groups = Arrays.asList(NamedGroup.X25519, NamedGroup.SECP256R1);
        ch1Params.keyShares = new LinkedHashMap<NamedGroup, byte[]>();
        ch1Params.keyShares.put(NamedGroup.X25519, x25519Kx.getShareBytes());
        ch1Params.signatureAlgorithms = sigAlgs;
        ch1Params.applicationProtocols = alpn;
        ch1Params.serverName = SERVER_NAME;
        byte[] ch1 = HandshakeMessages.buildClientHelloWithBinder(ch1Params, null);

        server.processMessage(ch1, serverSink);
        List<byte[]> firstFlight = serverSink.drain();
        byte[] hrrBytes = firstFlight.get(0);

        KeyExchange secp256r1Kx = KeyExchange.generate(NamedGroup.SECP256R1, new CryptoServices());
        HandshakeMessages.ClientHelloParams ch2Params = new HandshakeMessages.ClientHelloParams();
        ch2Params.random = random;
        ch2Params.cipherSuites = ch1Params.cipherSuites;
        ch2Params.groups = ch1Params.groups;
        ch2Params.keyShares = new LinkedHashMap<NamedGroup, byte[]>();
        ch2Params.keyShares.put(NamedGroup.SECP256R1, secp256r1Kx.getShareBytes());
        ch2Params.signatureAlgorithms = sigAlgs;
        ch2Params.applicationProtocols = alpn;
        ch2Params.serverName = SERVER_NAME;
        byte[] ch2 = HandshakeMessages.buildClientHelloWithBinder(ch2Params, null);

        server.processMessage(ch2, serverSink);
        assertNull("server must accept the corrected ClientHello2: " + serverSink.error, serverSink.error);
        List<byte[]> secondFlight = serverSink.drain();
        assertEquals("ServerHello, EncryptedExtensions, Certificate, CertificateVerify, Finished",
                5, secondFlight.size());

        // Replay the client side of the same retry by hand, using the same
        // low-level primitives HandshakeEngine itself uses, to prove the
        // server's retry-continued transcript/key schedule actually
        // matches what a real peer would compute.
        Transcript clientTranscript = Transcript.create(CipherSuite.TLS_AES_128_GCM_SHA256, new CryptoServices());
        clientTranscript.update(ch1);
        byte[] ch1Hash = clientTranscript.hash();
        clientTranscript.retry(ch1Hash);
        clientTranscript.update(hrrBytes);
        clientTranscript.update(ch2);

        byte[] serverHelloBytes = secondFlight.get(0);
        HandshakeMessages.ServerHello sh = HandshakeMessages.parseServerHello(serverHelloBytes);
        assertEquals(NamedGroup.SECP256R1, sh.keyShareGroup);
        clientTranscript.update(serverHelloBytes);

        byte[] sharedSecret = secp256r1Kx.agree(sh.keyShareData);
        KeySchedule clientKeySchedule = new KeySchedule(CipherSuite.TLS_AES_128_GCM_SHA256, new CryptoServices());
        clientKeySchedule.deriveEarlySecret(null);
        clientKeySchedule.deriveHandshakeSecret(sharedSecret, clientTranscript.hash());
        assertArrayEquals(clientKeySchedule.getServerHandshakeTrafficSecret(),
                server.getServerHandshakeTrafficSecret());

        clientTranscript.update(secondFlight.get(1)); // EncryptedExtensions
        clientTranscript.update(secondFlight.get(2)); // Certificate
        clientTranscript.update(secondFlight.get(3)); // CertificateVerify

        byte[] hashBeforeServerFinished = clientTranscript.hash();
        byte[] finishedBytes = secondFlight.get(4);
        byte[] serverVerifyData = HandshakeMessages.parseFinished(finishedBytes);
        byte[] expectedServerVerifyData = clientKeySchedule.computeFinishedVerifyData(
                clientKeySchedule.getServerHandshakeTrafficSecret(), hashBeforeServerFinished);
        assertArrayEquals(expectedServerVerifyData, serverVerifyData);
        clientTranscript.update(finishedBytes);

        byte[] hashThroughServerFinished = clientTranscript.hash();
        clientKeySchedule.deriveMasterSecret();
        clientKeySchedule.deriveApplicationTrafficSecrets(hashThroughServerFinished);
        byte[] clientVerifyData = clientKeySchedule.computeFinishedVerifyData(
                clientKeySchedule.getClientHandshakeTrafficSecret(), hashThroughServerFinished);
        byte[] clientFinished = HandshakeMessages.buildFinished(clientVerifyData);

        server.processMessage(clientFinished, serverSink);
        assertNull("server must accept the client's Finished: " + serverSink.error, serverSink.error);
        assertTrue("server must complete the handshake after a successful retry", server.isComplete());
        assertArrayEquals(clientKeySchedule.getClientApplicationTrafficSecret(),
                server.getClientApplicationTrafficSecret());
    }

    @Test
    public void clientAcceptsHelloRetryRequestAndResendsNarrowedClientHelloThenRejectsASecondOne()
            throws Exception {
        HandshakeConfig cc = clientConfig(ecChain, SERVER_NAME);
        cc.setNamedGroups(Arrays.asList(NamedGroup.X25519, NamedGroup.SECP256R1));
        cc.setCipherSuites(Collections.singletonList(CipherSuite.TLS_AES_128_GCM_SHA256));
        HandshakeEngine client = new HandshakeEngine(cc);
        RecordingSink clientSink = new RecordingSink();

        client.start(clientSink);
        List<byte[]> ch1 = clientSink.drain();
        assertEquals(1, ch1.size());

        byte[] hrr = HandshakeMessages.buildHelloRetryRequest(new byte[0], CipherSuite.TLS_AES_128_GCM_SHA256,
                NamedGroup.SECP256R1, null);
        client.processMessage(hrr, clientSink);
        assertNull("first HelloRetryRequest must be accepted: " + clientSink.error, clientSink.error);
        assertFalse(client.isComplete());
        List<byte[]> ch2 = clientSink.drain();
        assertEquals(1, ch2.size());

        HandshakeMessages.ClientHello parsedCh2 = HandshakeMessages.parseClientHello(ch2.get(0));
        assertEquals("CH2 key_share narrowed to just the retry-requested group",
                1, parsedCh2.keyShares.size());
        assertTrue(parsedCh2.keyShares.containsKey(NamedGroup.SECP256R1));
        assertTrue("CH2 supported_groups unchanged", parsedCh2.supportedGroups.contains(NamedGroup.X25519));

        byte[] hrr2 = HandshakeMessages.buildHelloRetryRequest(new byte[0], CipherSuite.TLS_AES_128_GCM_SHA256,
                NamedGroup.X25519, null);
        client.processMessage(hrr2, clientSink);
        assertNotNull("a second HelloRetryRequest must be rejected", clientSink.error);
        assertEquals(AlertDescription.UNEXPECTED_MESSAGE, clientSink.error.getAlert());
    }

    // ---- session resumption / PSK / 0-RTT ----

    // ---- NSS key log ----

    @Test
    public void keyLogReceivesEverySecretOfAFullHandshakeOnBothSides() throws Exception {
        RecordingKeyLog clientLog = new RecordingKeyLog();
        RecordingKeyLog serverLog = new RecordingKeyLog();
        HandshakeConfig cc = clientConfig(ecChain, SERVER_NAME);
        cc.setKeyLog(clientLog);
        HandshakeConfig sc = serverConfig(ecChain, ecKey);
        sc.setKeyLog(serverLog);
        HandshakeEngine client = new HandshakeEngine(cc);
        HandshakeEngine server = new HandshakeEngine(sc);
        RecordingSink clientSink = new RecordingSink();
        RecordingSink serverSink = new RecordingSink();
        runHandshake(client, clientSink, server, serverSink);
        assertNull(clientSink.error);
        assertNull(serverSink.error);

        List<String> expected = Arrays.asList(
                KeyLog.CLIENT_HANDSHAKE_TRAFFIC_SECRET, KeyLog.SERVER_HANDSHAKE_TRAFFIC_SECRET,
                KeyLog.clientTrafficSecret(0), KeyLog.serverTrafficSecret(0), KeyLog.EXPORTER_SECRET);
        assertEquals(expected, clientLog.labels());
        assertEquals(expected, serverLog.labels());

        assertArrayEquals(client.getClientHandshakeTrafficSecret(), clientLog.secret(KeyLog.CLIENT_HANDSHAKE_TRAFFIC_SECRET));
        assertArrayEquals(client.getServerHandshakeTrafficSecret(), clientLog.secret(KeyLog.SERVER_HANDSHAKE_TRAFFIC_SECRET));
        assertArrayEquals(client.getClientApplicationTrafficSecret(), clientLog.secret(KeyLog.clientTrafficSecret(0)));
        assertArrayEquals(client.getServerApplicationTrafficSecret(), clientLog.secret(KeyLog.serverTrafficSecret(0)));
        assertArrayEquals(server.getClientApplicationTrafficSecret(), serverLog.secret(KeyLog.clientTrafficSecret(0)));
        assertArrayEquals("both sides derive the same exporter secret",
                clientLog.secret(KeyLog.EXPORTER_SECRET), serverLog.secret(KeyLog.EXPORTER_SECRET));
        assertEquals("exporter secret is one hash long", client.getClientHandshakeTrafficSecret().length,
                clientLog.secret(KeyLog.EXPORTER_SECRET).length);

        byte[] random = clientLog.entries.get(0).clientRandom;
        assertEquals("the ClientHello random keys every line", 32, random.length);
        for (RecordingKeyLog.Entry entry : clientLog.entries) {
            assertArrayEquals(random, entry.clientRandom);
        }
        for (RecordingKeyLog.Entry entry : serverLog.entries) {
            assertArrayEquals("the server logs the random it saw on the wire", random, entry.clientRandom);
        }
    }

    @Test
    public void keyLogReceivesTheEarlyTrafficSecretOfAResumedHandshake() throws Exception {
        byte[] ticketKey = testTicketKey();
        HandshakeConfig sc1 = serverConfig(ecChain, ecKey);
        sc1.setTicketKeys(new TicketKeys(ticketKey));
        sc1.setEnableEarlyData(true);
        HandshakeEngine client1 = new HandshakeEngine(clientConfig(ecChain, SERVER_NAME));
        HandshakeEngine server1 = new HandshakeEngine(sc1);
        RecordingSink clientSink1 = new RecordingSink();
        RecordingSink serverSink1 = new RecordingSink();
        runHandshake(client1, clientSink1, server1, serverSink1);
        assertNotNull(clientSink1.sessionTicket);

        RecordingKeyLog clientLog = new RecordingKeyLog();
        RecordingKeyLog serverLog = new RecordingKeyLog();
        HandshakeConfig sc2 = serverConfig(ecChain, ecKey);
        sc2.setTicketKeys(new TicketKeys(ticketKey));
        sc2.setEnableEarlyData(true);
        sc2.setKeyLog(serverLog);
        HandshakeConfig cc2 = clientConfig(ecChain, SERVER_NAME);
        cc2.setSessionTicket(clientSink1.sessionTicket);
        cc2.setEnableEarlyData(true);
        cc2.setKeyLog(clientLog);
        HandshakeEngine client2 = new HandshakeEngine(cc2);
        HandshakeEngine server2 = new HandshakeEngine(sc2);
        RecordingSink clientSink2 = new RecordingSink();
        RecordingSink serverSink2 = new RecordingSink();
        runHandshake(client2, clientSink2, server2, serverSink2);
        assertNull(clientSink2.error);
        assertNull(serverSink2.error);
        assertTrue(server2.wasEarlyDataAccepted());

        assertEquals("the client derives 0-RTT keys before anything else",
                KeyLog.CLIENT_EARLY_TRAFFIC_SECRET, clientLog.labels().get(0));
        assertArrayEquals(clientSink2.earlyTrafficSecret, clientLog.secret(KeyLog.CLIENT_EARLY_TRAFFIC_SECRET));
        assertArrayEquals(serverSink2.earlyTrafficSecret, serverLog.secret(KeyLog.CLIENT_EARLY_TRAFFIC_SECRET));
        assertTrue(clientLog.labels().contains(KeyLog.clientTrafficSecret(0)));
        assertTrue(serverLog.labels().contains(KeyLog.serverTrafficSecret(0)));
    }

    @Test
    public void resumptionWithEarlyDataRoundTripsWithMatchingSecretsBothSides() throws Exception {
        byte[] ticketKey = testTicketKey();

        HandshakeConfig sc1 = serverConfig(ecChain, ecKey);
        sc1.setTicketKeys(new TicketKeys(ticketKey));
        sc1.setEnableEarlyData(true);
        HandshakeConfig cc1 = clientConfig(ecChain, SERVER_NAME);
        HandshakeEngine client1 = new HandshakeEngine(cc1);
        HandshakeEngine server1 = new HandshakeEngine(sc1);
        RecordingSink clientSink1 = new RecordingSink();
        RecordingSink serverSink1 = new RecordingSink();
        runHandshake(client1, clientSink1, server1, serverSink1);

        assertNull(clientSink1.error);
        assertNull(serverSink1.error);
        assertTrue(client1.isComplete());
        assertTrue(server1.isComplete());
        assertFalse("first handshake is not resumed", client1.isResumed());
        assertNotNull("client must have received a session ticket", clientSink1.sessionTicket);
        SessionTicket ticket = clientSink1.sessionTicket;

        HandshakeConfig sc2 = serverConfig(ecChain, ecKey);
        sc2.setTicketKeys(new TicketKeys(ticketKey));
        sc2.setEnableEarlyData(true);
        HandshakeConfig cc2 = clientConfig(ecChain, SERVER_NAME);
        cc2.setSessionTicket(ticket);
        cc2.setEnableEarlyData(true);
        HandshakeEngine client2 = new HandshakeEngine(cc2);
        HandshakeEngine server2 = new HandshakeEngine(sc2);
        RecordingSink clientSink2 = new RecordingSink();
        RecordingSink serverSink2 = new RecordingSink();
        runHandshake(client2, clientSink2, server2, serverSink2);

        assertNull("client2 error", clientSink2.error);
        assertNull("server2 error", serverSink2.error);
        assertTrue("client2 complete", client2.isComplete());
        assertTrue("server2 complete", server2.isComplete());
        assertTrue("second handshake must be reported resumed (client)", client2.isResumed());
        assertTrue("second handshake must be reported resumed (server)", server2.isResumed());
        assertNull("a resumed handshake exchanges no certificate", client2.getPeerCertificateChain());

        assertNotNull("client 0-RTT secret", clientSink2.earlyTrafficSecret);
        assertNotNull("server 0-RTT secret", serverSink2.earlyTrafficSecret);
        assertArrayEquals("client and server must derive the same 0-RTT secret",
                clientSink2.earlyTrafficSecret, serverSink2.earlyTrafficSecret);
        assertEquals(clientSink2.earlyKeysSuite, serverSink2.earlyKeysSuite);
        assertEquals(Boolean.TRUE, clientSink2.earlyDataAccepted);
        assertTrue("server must report early data accepted", server2.wasEarlyDataAccepted());

        assertArrayEquals(client2.getClientHandshakeTrafficSecret(), server2.getClientHandshakeTrafficSecret());
        assertArrayEquals(client2.getServerHandshakeTrafficSecret(), server2.getServerHandshakeTrafficSecret());
        assertArrayEquals(client2.getClientApplicationTrafficSecret(), server2.getClientApplicationTrafficSecret());
        assertArrayEquals(client2.getServerApplicationTrafficSecret(), server2.getServerApplicationTrafficSecret());
    }

    @Test
    public void resumptionStillCompletesWhenServerDeclinesEarlyDataButClientRequestedIt() throws Exception {
        byte[] ticketKey = testTicketKey();

        HandshakeConfig sc1 = serverConfig(ecChain, ecKey);
        sc1.setTicketKeys(new TicketKeys(ticketKey));
        sc1.setEnableEarlyData(true);
        HandshakeConfig cc1 = clientConfig(ecChain, SERVER_NAME);
        HandshakeEngine client1 = new HandshakeEngine(cc1);
        HandshakeEngine server1 = new HandshakeEngine(sc1);
        RecordingSink clientSink1 = new RecordingSink();
        RecordingSink serverSink1 = new RecordingSink();
        runHandshake(client1, clientSink1, server1, serverSink1);
        SessionTicket ticket = clientSink1.sessionTicket;
        assertNotNull(ticket);

        HandshakeConfig sc2 = serverConfig(ecChain, ecKey);
        sc2.setTicketKeys(new TicketKeys(ticketKey));
        sc2.setEnableEarlyData(false); // server does not accept 0-RTT this time
        HandshakeConfig cc2 = clientConfig(ecChain, SERVER_NAME);
        cc2.setSessionTicket(ticket);
        cc2.setEnableEarlyData(true); // client still requests it, not knowing the server's policy
        HandshakeEngine client2 = new HandshakeEngine(cc2);
        HandshakeEngine server2 = new HandshakeEngine(sc2);
        RecordingSink clientSink2 = new RecordingSink();
        RecordingSink serverSink2 = new RecordingSink();
        runHandshake(client2, clientSink2, server2, serverSink2);

        assertNull(clientSink2.error);
        assertNull(serverSink2.error);
        assertTrue(client2.isComplete());
        assertTrue(server2.isComplete());
        assertTrue("resumption (skipping Certificate) must still work", client2.isResumed());
        assertTrue("resumption (skipping Certificate) must still work", server2.isResumed());
        assertNull("a resumed handshake exchanges no certificate", client2.getPeerCertificateChain());

        // The client commits to 0-RTT optimistically, before it knows the
        // server's answer (real 0-RTT semantics) -- so it still computes
        // and exports its own early secret. The server, configured not to
        // accept 0-RTT at all, must not.
        assertNotNull("client still speculatively derives 0-RTT keys", clientSink2.earlyTrafficSecret);
        assertNull("server must not export 0-RTT keys when early data is disabled", serverSink2.earlyTrafficSecret);
        assertEquals(Boolean.FALSE, clientSink2.earlyDataAccepted);
        assertFalse(server2.wasEarlyDataAccepted());
    }

    @Test
    public void antiReplayRejectsZeroRttOnASecondConnectionPresentingTheSameTicket() throws Exception {
        byte[] ticketKey = testTicketKey();

        HandshakeConfig sc1 = serverConfig(ecChain, ecKey);
        sc1.setTicketKeys(new TicketKeys(ticketKey));
        sc1.setEnableEarlyData(true);
        HandshakeConfig cc1 = clientConfig(ecChain, SERVER_NAME);
        HandshakeEngine client1 = new HandshakeEngine(cc1);
        HandshakeEngine server1 = new HandshakeEngine(sc1);
        RecordingSink clientSink1 = new RecordingSink();
        RecordingSink serverSink1 = new RecordingSink();
        runHandshake(client1, clientSink1, server1, serverSink1);
        SessionTicket ticket = clientSink1.sessionTicket;
        assertNotNull(ticket);

        AntiReplay antiReplay = new AntiReplay(30000);

        HandshakeConfig sc2 = serverConfig(ecChain, ecKey);
        sc2.setTicketKeys(new TicketKeys(ticketKey));
        sc2.setEnableEarlyData(true);
        sc2.setAntiReplay(antiReplay);
        HandshakeConfig cc2 = clientConfig(ecChain, SERVER_NAME);
        cc2.setSessionTicket(ticket);
        cc2.setEnableEarlyData(true);
        HandshakeEngine client2 = new HandshakeEngine(cc2);
        HandshakeEngine server2 = new HandshakeEngine(sc2);
        RecordingSink clientSink2 = new RecordingSink();
        RecordingSink serverSink2 = new RecordingSink();
        runHandshake(client2, clientSink2, server2, serverSink2);
        assertNull(serverSink2.error);
        assertTrue("first 0-RTT attempt with this ticket must be accepted", server2.wasEarlyDataAccepted());

        HandshakeConfig sc3 = serverConfig(ecChain, ecKey);
        sc3.setTicketKeys(new TicketKeys(ticketKey));
        sc3.setEnableEarlyData(true);
        sc3.setAntiReplay(antiReplay);
        HandshakeConfig cc3 = clientConfig(ecChain, SERVER_NAME);
        cc3.setSessionTicket(ticket);
        cc3.setEnableEarlyData(true);
        HandshakeEngine client3 = new HandshakeEngine(cc3);
        HandshakeEngine server3 = new HandshakeEngine(sc3);
        RecordingSink clientSink3 = new RecordingSink();
        RecordingSink serverSink3 = new RecordingSink();
        runHandshake(client3, clientSink3, server3, serverSink3);

        assertNull(clientSink3.error);
        assertNull(serverSink3.error);
        assertTrue("full handshake must still complete", client3.isComplete());
        assertTrue("full handshake must still complete", server3.isComplete());
        assertTrue("still resumed via PSK, just without 0-RTT", server3.isResumed());
        assertFalse("a replayed ticket identity must not be accepted for 0-RTT twice",
                server3.wasEarlyDataAccepted());
    }

    // ---- KeyUpdate (forbidden over QUIC, RFC 9001 section 4.6) ----

    @Test
    public void keyUpdateIsRejectedOverQuic() throws Exception {
        HandshakeEngine client = new HandshakeEngine(clientConfig(ecChain, SERVER_NAME));
        HandshakeEngine server = new HandshakeEngine(serverConfig(ecChain, ecKey));
        RecordingSink clientSink = new RecordingSink();
        RecordingSink serverSink = new RecordingSink();
        runHandshake(client, clientSink, server, serverSink);
        assertTrue(client.isComplete());
        assertTrue(server.isComplete());

        assertFalse("requestKeyUpdate is always a no-op over QUIC",
                client.requestKeyUpdate(clientSink, false));

        // handshake type 24 (KeyUpdate), length 1, body {0} (update_not_requested).
        byte[] keyUpdateMessage = { 24, 0, 0, 1, 0 };

        client.processMessage(keyUpdateMessage, clientSink);
        assertNotNull("client must reject a post-handshake KeyUpdate", clientSink.error);
        assertTrue(clientSink.error.getMessage().contains("QUIC"));

        server.processMessage(keyUpdateMessage, serverSink);
        assertNotNull("server must reject a post-handshake KeyUpdate", serverSink.error);
        assertTrue(serverSink.error.getMessage().contains("QUIC"));
    }

    // ---- client certificate authentication (mTLS) ----

    @Test
    public void clientCertificateRequiredAndPresentedCompletes() throws Exception {
        HandshakeConfig sc = serverConfig(ecChain, ecKey);
        sc.setClientAuthPolicy(ClientAuthPolicy.REQUIRE);
        sc.setClientTrustManager(CertificateVerifier.trustManagerFromCertificates(rsaChain, new CryptoServices()));
        HandshakeConfig cc = clientConfig(ecChain, SERVER_NAME);
        cc.setClientCredentials(new ServerCredentials(rsaChain, rsaKey));

        HandshakeEngine client = new HandshakeEngine(cc);
        HandshakeEngine server = new HandshakeEngine(sc);
        RecordingSink clientSink = new RecordingSink();
        RecordingSink serverSink = new RecordingSink();
        runHandshake(client, clientSink, server, serverSink);

        assertNull("client error", clientSink.error);
        assertNull("server error", serverSink.error);
        assertTrue(client.isComplete());
        assertTrue(server.isComplete());
        assertNotNull("server must see the client's certificate chain", server.getPeerCertificateChain());
        assertEquals(rsaChain.get(0), server.getPeerCertificateChain().get(0));
    }

    // ---- post-quantum and scheme-checked authentication ----

    @Test
    public void handshakeCompletesWithMlDsaServerCredentials() throws Exception {
        TestCertificates.KeyKind[] kinds = new TestCertificates.KeyKind[] {
            TestCertificates.KeyKind.ML_DSA_44, TestCertificates.KeyKind.ML_DSA_65,
            TestCertificates.KeyKind.ML_DSA_87
        };
        for (int i = 0; i < kinds.length; i++) {
            TestCertificates.Identity id = TestCertificates.newSelfSigned(kinds[i], SERVER_NAME);
            HandshakeEngine client = new HandshakeEngine(clientConfig(id.getChain(), SERVER_NAME));
            HandshakeEngine server = new HandshakeEngine(serverConfig(id.getChain(), id.getPrivateKey()));
            RecordingSink clientSink = new RecordingSink();
            RecordingSink serverSink = new RecordingSink();
            runHandshake(client, clientSink, server, serverSink);

            String label = kinds[i].toString();
            assertNull(label + " server error: " + serverSink.error, serverSink.error);
            assertNull(label + " client error: " + clientSink.error, clientSink.error);
            assertTrue(label, client.isComplete());
            assertTrue(label, server.isComplete());
            assertEquals(label, "ML-DSA", client.getPeerCertificateChain().get(0).getPublicKey().getAlgorithm());
        }
    }

    @Test
    public void handshakeCompletesWithEd25519ServerCredentials() throws Exception {
        TestCertificates.Identity id =
                TestCertificates.newSelfSigned(TestCertificates.KeyKind.ED25519, SERVER_NAME);
        HandshakeEngine client = new HandshakeEngine(clientConfig(id.getChain(), SERVER_NAME));
        HandshakeEngine server = new HandshakeEngine(serverConfig(id.getChain(), id.getPrivateKey()));
        RecordingSink clientSink = new RecordingSink();
        RecordingSink serverSink = new RecordingSink();
        runHandshake(client, clientSink, server, serverSink);
        assertNull("server error: " + serverSink.error, serverSink.error);
        assertNull("client error: " + clientSink.error, clientSink.error);
        assertTrue(client.isComplete());
    }

    @Test
    public void handshakeCompletesWithEcLeafIssuedByMlDsaCa() throws Exception {
        TestCertificates.Identity ca =
                TestCertificates.newCa(TestCertificates.KeyKind.ML_DSA_65, "PQ Test CA");
        TestCertificates.Identity leaf =
                TestCertificates.newIssued(ca, TestCertificates.KeyKind.EC_P256, SERVER_NAME);
        HandshakeEngine client = new HandshakeEngine(clientConfig(ca.getChain(), SERVER_NAME));
        HandshakeEngine server = new HandshakeEngine(serverConfig(leaf.getChain(), leaf.getPrivateKey()));
        RecordingSink clientSink = new RecordingSink();
        RecordingSink serverSink = new RecordingSink();
        runHandshake(client, clientSink, server, serverSink);
        assertNull("client error: " + clientSink.error, clientSink.error);
        assertTrue(client.isComplete());

        // The same leaf, offered to a client trusting a different ML-DSA
        // CA of the same name, must not validate.
        TestCertificates.Identity impostor =
                TestCertificates.newCa(TestCertificates.KeyKind.ML_DSA_65, "PQ Test CA");
        HandshakeEngine client2 = new HandshakeEngine(clientConfig(impostor.getChain(), SERVER_NAME));
        HandshakeEngine server2 = new HandshakeEngine(serverConfig(leaf.getChain(), leaf.getPrivateKey()));
        RecordingSink clientSink2 = new RecordingSink();
        runHandshake(client2, clientSink2, server2, new RecordingSink());
        assertNotNull(clientSink2.error);
        assertEquals(AlertDescription.BAD_CERTIFICATE, clientSink2.error.getAlert());
    }

    @Test
    public void mlDsaClientCertificateCompletes() throws Exception {
        TestCertificates.Identity id =
                TestCertificates.newSelfSigned(TestCertificates.KeyKind.ML_DSA_65, "pq-client");
        HandshakeConfig sc = serverConfig(ecChain, ecKey);
        sc.setClientAuthPolicy(ClientAuthPolicy.REQUIRE);
        sc.setClientTrustManager(CertificateVerifier.trustManagerFromCertificates(id.getChain(), new CryptoServices()));
        HandshakeConfig cc = clientConfig(ecChain, SERVER_NAME);
        cc.setClientCredentials(new ServerCredentials(id.getChain(), id.getPrivateKey()));

        HandshakeEngine client = new HandshakeEngine(cc);
        HandshakeEngine server = new HandshakeEngine(sc);
        RecordingSink clientSink = new RecordingSink();
        RecordingSink serverSink = new RecordingSink();
        runHandshake(client, clientSink, server, serverSink);
        assertNull("client error: " + clientSink.error, clientSink.error);
        assertNull("server error: " + serverSink.error, serverSink.error);
        assertTrue(server.isComplete());
        assertEquals(id.getChain().get(0), server.getPeerCertificateChain().get(0));
    }

    @Test
    public void serverFailsWhenClientOffersNoSchemeItsKeyCanSignWith() throws Exception {
        // RFC 8446 section 4.4.3: the CertificateVerify algorithm must be
        // one the client offered. An RSA server has nothing to offer a
        // client that only accepts ECDSA.
        HandshakeEngine server = new HandshakeEngine(serverConfig(rsaChain, rsaKey));
        RecordingSink serverSink = new RecordingSink();
        byte[] random = new byte[32];
        new SecureRandom().nextBytes(random);
        KeyExchange kx = KeyExchange.generate(NamedGroup.X25519, new CryptoServices());
        HandshakeMessages.ClientHelloParams params = new HandshakeMessages.ClientHelloParams();
        params.random = random;
        params.cipherSuites = Collections.singletonList(CipherSuite.TLS_AES_128_GCM_SHA256);
        params.groups = Collections.singletonList(NamedGroup.X25519);
        params.keyShares = new LinkedHashMap<NamedGroup, byte[]>();
        params.keyShares.put(NamedGroup.X25519, kx.getShareBytes());
        params.signatureAlgorithms = Collections.singletonList(SignatureScheme.ECDSA_SECP256R1_SHA256);
        params.applicationProtocols = Collections.singletonList("h3");
        params.serverName = SERVER_NAME;
        server.processMessage(HandshakeMessages.buildClientHelloWithBinder(params, null), serverSink);
        assertNotNull("server must not sign with a scheme the client did not offer", serverSink.error);
        assertEquals(AlertDescription.HANDSHAKE_FAILURE, serverSink.error.getAlert());
    }

    @Test
    public void clientRejectsCertificateVerifyUnderRsaPkcs1() throws Exception {
        // RFC 8446 section 4.4.3: RSASSA-PKCS1-v1_5 is never valid in a
        // TLS 1.3 CertificateVerify, however correct the signature.
        TlsProtocolError error = forgedCertificateVerify(rsaChain, rsaKey, SignatureScheme.RSA_PKCS1_SHA256);
        assertNotNull("a PKCS#1 v1.5 CertificateVerify was accepted", error);
        assertEquals(AlertDescription.ILLEGAL_PARAMETER, error.getAlert());
    }

    @Test
    public void clientRejectsCertificateVerifyUnderSchemeForAnotherCurve() throws Exception {
        // ecdsa_secp384r1_sha384 names the curve as well as the hash: a
        // P-256 key cannot sign under it in TLS 1.3.
        TlsProtocolError error = forgedCertificateVerify(ecChain, ecKey, SignatureScheme.ECDSA_SECP384R1_SHA384);
        assertNotNull("a CertificateVerify under the wrong curve's scheme was accepted", error);
        assertEquals(AlertDescription.ILLEGAL_PARAMETER, error.getAlert());
    }

    /**
     * Runs a handshake up to the server's Certificate, then hands the
     * client a CertificateVerify that is correctly signed by the server's
     * own key but under {@code scheme}. Returns the client's error, or
     * null if it accepted the message.
     */
    private TlsProtocolError forgedCertificateVerify(List<X509Certificate> chain, PrivateKey key,
            SignatureScheme scheme) throws Exception {
        HandshakeConfig cc = clientConfig(chain, SERVER_NAME);
        cc.setCipherSuites(Collections.singletonList(CipherSuite.TLS_AES_128_GCM_SHA256));
        HandshakeConfig sc = serverConfig(chain, key);
        sc.setCipherSuites(Collections.singletonList(CipherSuite.TLS_AES_128_GCM_SHA256));
        HandshakeEngine client = new HandshakeEngine(cc);
        HandshakeEngine server = new HandshakeEngine(sc);
        RecordingSink clientSink = new RecordingSink();
        RecordingSink serverSink = new RecordingSink();
        client.start(clientSink);
        byte[] clientHello = clientSink.drain().get(0);
        server.processMessage(clientHello, serverSink);
        // ServerHello, EncryptedExtensions, Certificate, CertificateVerify, Finished
        List<byte[]> flight = serverSink.drain();
        assertEquals(5, flight.size());

        Transcript transcript = Transcript.create(CipherSuite.TLS_AES_128_GCM_SHA256, new CryptoServices());
        transcript.update(clientHello);
        for (int i = 0; i < 3; i++) {
            transcript.update(flight.get(i));
            client.processMessage(flight.get(i), clientSink);
            assertNull(clientSink.error);
        }
        byte[] content = HandshakeMessages.certificateVerifySignedContent(true, transcript.hash());
        byte[] forged = HandshakeMessages.buildCertificateVerify(scheme, scheme.sign(key, content, new CryptoServices()));
        client.processMessage(forged, clientSink);
        return clientSink.error;
    }

    @Test
    public void clientCertificateRequiredButUntrustedFailsHandshake() throws Exception {
        HandshakeConfig sc = serverConfig(ecChain, ecKey);
        sc.setClientAuthPolicy(ClientAuthPolicy.REQUIRE);
        sc.setClientTrustManager(CertificateVerifier.trustManagerFromCertificates(ecChain, new CryptoServices())); // does not trust rsaChain
        HandshakeConfig cc = clientConfig(ecChain, SERVER_NAME);
        cc.setClientCredentials(new ServerCredentials(rsaChain, rsaKey));

        HandshakeEngine client = new HandshakeEngine(cc);
        HandshakeEngine server = new HandshakeEngine(sc);
        RecordingSink clientSink = new RecordingSink();
        RecordingSink serverSink = new RecordingSink();
        runHandshake(client, clientSink, server, serverSink);

        assertNotNull("server must reject an untrusted client certificate under REQUIRE", serverSink.error);
        assertFalse(server.isComplete());
    }

    @Test
    public void clientCertificateRequestedButNotPresentedStillCompletesUnderRequestPolicy() throws Exception {
        HandshakeConfig sc = serverConfig(ecChain, ecKey);
        sc.setClientAuthPolicy(ClientAuthPolicy.REQUEST);
        HandshakeConfig cc = clientConfig(ecChain, SERVER_NAME); // no clientCredentials configured

        HandshakeEngine client = new HandshakeEngine(cc);
        HandshakeEngine server = new HandshakeEngine(sc);
        RecordingSink clientSink = new RecordingSink();
        RecordingSink serverSink = new RecordingSink();
        runHandshake(client, clientSink, server, serverSink);

        assertNull("client error", clientSink.error);
        assertNull("server error", serverSink.error);
        assertTrue(client.isComplete());
        assertTrue(server.isComplete());
        assertNull("no client certificate was presented", server.getPeerCertificateChain());
    }

    // ---- SNI-based server credential dispatch ----

    @Test
    public void serverCredentialsResolverDispatchesBySni() throws Exception {
        final Map<String, ServerCredentials> byHost = new HashMap<String, ServerCredentials>();
        byHost.put("a.gumdrop.local", new ServerCredentials(ecChain, ecKey));
        byHost.put("b.gumdrop.local", new ServerCredentials(rsaChain, rsaKey));
        ServerCredentialsResolver resolver = new ServerCredentialsResolver() {
            @Override
            public ServerCredentials resolve(String serverName) {
                return byHost.get(serverName);
            }
        };

        HandshakeConfig sc1 = serverConfig(ecChain, ecKey);
        sc1.setServerCredentialsResolver(resolver);
        HandshakeConfig cc1 = clientConfig(ecChain, "a.gumdrop.local");
        cc1.setVerifyHostname(false);
        HandshakeEngine client1 = new HandshakeEngine(cc1);
        HandshakeEngine server1 = new HandshakeEngine(sc1);
        RecordingSink clientSink1 = new RecordingSink();
        RecordingSink serverSink1 = new RecordingSink();
        runHandshake(client1, clientSink1, server1, serverSink1);
        assertNull("client1 error", clientSink1.error);
        assertTrue(client1.isComplete());
        assertEquals("SNI \"a\" must resolve to the EC certificate",
                ecChain.get(0), client1.getPeerCertificateChain().get(0));

        HandshakeConfig sc2 = serverConfig(ecChain, ecKey);
        sc2.setServerCredentialsResolver(resolver);
        HandshakeConfig cc2 = clientConfig(rsaChain, "b.gumdrop.local");
        cc2.setVerifyHostname(false);
        HandshakeEngine client2 = new HandshakeEngine(cc2);
        HandshakeEngine server2 = new HandshakeEngine(sc2);
        RecordingSink clientSink2 = new RecordingSink();
        RecordingSink serverSink2 = new RecordingSink();
        runHandshake(client2, clientSink2, server2, serverSink2);
        assertNull("client2 error", clientSink2.error);
        assertTrue(client2.isComplete());
        assertEquals("SNI \"b\" must resolve to the RSA certificate",
                rsaChain.get(0), client2.getPeerCertificateChain().get(0));
    }

    @Test
    public void echClientHelloHandshakeCompletes() throws Exception {
        byte[] pkRm = hex("3948cfe0ad1ddb695d780e59077195da6c56506b027329794ab02bca80815c4d");
        byte[] skRm = hex("4612c550263fc8ad58375df3f557aac531d26850903e55a9f23f21d8534e8ac8");
        EchConfig ech = EchConfig.createV13(1, pkRm, "public." + SERVER_NAME, 64);

        HandshakeConfig cc = clientConfig(ecChain, SERVER_NAME);
        cc.setEchEnabled(true);
        cc.setEchConfig(ech);

        HandshakeConfig sc = serverConfig(ecChain, ecKey);
        sc.setEchServerKeys(ech, skRm);

        HandshakeEngine client = new HandshakeEngine(cc);
        HandshakeEngine server = new HandshakeEngine(sc);
        RecordingSink clientSink = new RecordingSink();
        RecordingSink serverSink = new RecordingSink();

        runHandshake(client, clientSink, server, serverSink);

        assertNull("client error", clientSink.error);
        assertNull("server error", serverSink.error);
        assertTrue("client complete", client.isComplete());
        assertTrue("server complete", server.isComplete());
        assertArrayEquals(client.getClientApplicationTrafficSecret(), server.getClientApplicationTrafficSecret());
    }

    @Test
    public void echHandshakeNegotiatesEachSupportedAeadFromAMultiSuiteConfig() throws Exception {
        byte[] pkRm = hex("3948cfe0ad1ddb695d780e59077195da6c56506b027329794ab02bca80815c4d");
        byte[] skRm = hex("4612c550263fc8ad58375df3f557aac531d26850903e55a9f23f21d8534e8ac8");
        int[] aeads = { Hpke.AEAD_AES_128_GCM, Hpke.AEAD_AES_256_GCM, Hpke.AEAD_CHACHA20_POLY1305 };
        for (int aead : aeads) {
            // An unsupported KDF is listed first, then every supported AEAD:
            // the client must skip the former and take the first usable pair.
            EchConfig ech = EchConfig.createV13(1, pkRm, "public." + SERVER_NAME, 64, new int[][] {
                    { 0x0002, Hpke.AEAD_AES_128_GCM },
                    { Hpke.KDF_HKDF_SHA256, aead },
                    { Hpke.KDF_HKDF_SHA256, Hpke.AEAD_AES_128_GCM } });
            HandshakeConfig cc = clientConfig(ecChain, SERVER_NAME);
            cc.setEchEnabled(true);
            cc.setEchConfig(ech);
            HandshakeConfig sc = serverConfig(ecChain, ecKey);
            sc.setEchServerKeys(ech, skRm);
            HandshakeEngine client = new HandshakeEngine(cc);
            HandshakeEngine server = new HandshakeEngine(sc);
            RecordingSink clientSink = new RecordingSink();
            RecordingSink serverSink = new RecordingSink();

            runHandshake(client, clientSink, server, serverSink);

            assertNull("aead " + aead + " client error", clientSink.error);
            assertNull("aead " + aead + " server error", serverSink.error);
            assertTrue("client complete", client.isComplete());
            assertTrue("server complete", server.isComplete());
            assertArrayEquals(client.getClientApplicationTrafficSecret(),
                    server.getClientApplicationTrafficSecret());
        }
    }

    private static final String ECH_PK1 = "3948cfe0ad1ddb695d780e59077195da6c56506b027329794ab02bca80815c4d";
    private static final String ECH_SK1 = "4612c550263fc8ad58375df3f557aac531d26850903e55a9f23f21d8534e8ac8";
    private static final String ECH_PK2 = "8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a";
    private static final String ECH_SK2 = "77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a";

    private HandshakeEngine[] runEchAgainstServerHolding(EchConfig clientConfigView, EchConfig[] serverConfigs,
            byte[][] serverKeys, RecordingSink clientSink, RecordingSink serverSink) throws Exception {
        HandshakeConfig cc = clientConfig(ecChain, SERVER_NAME);
        cc.setEchEnabled(true);
        cc.setEchConfig(clientConfigView);
        cc.setVerifyHostname(false);
        HandshakeConfig sc = serverConfig(ecChain, ecKey);
        for (int i = 0; i < serverConfigs.length; i++) {
            sc.addEchServerKey(serverConfigs[i], serverKeys[i]);
        }
        HandshakeEngine client = new HandshakeEngine(cc);
        HandshakeEngine server = new HandshakeEngine(sc);
        runHandshake(client, clientSink, server, serverSink);
        return new HandshakeEngine[] { client, server };
    }

    @Test
    public void echServerDecryptsWithTheKeyOfTheConfigIdTheClientOffered() throws Exception {
        EchConfig first = EchConfig.createV13(1, hex(ECH_PK1), "public." + SERVER_NAME, 64);
        EchConfig second = EchConfig.createV13(2, hex(ECH_PK2), "public." + SERVER_NAME, 64);
        EchConfig[] published = { first, second };
        byte[][] keys = { hex(ECH_SK1), hex(ECH_SK2) };
        // rotation: clients holding either the old or the new config must both succeed
        EchConfig[] clientViews = { first, second };
        for (int i = 0; i < clientViews.length; i++) {
            RecordingSink clientSink = new RecordingSink();
            RecordingSink serverSink = new RecordingSink();
            HandshakeEngine[] engines = runEchAgainstServerHolding(clientViews[i], published, keys,
                    clientSink, serverSink);
            assertNull("client error (config " + (i + 1) + ")", clientSink.error);
            assertNull("server error (config " + (i + 1) + ")", serverSink.error);
            assertTrue("client complete", engines[0].isComplete());
            assertTrue("server complete", engines[1].isComplete());
            assertArrayEquals(engines[0].getClientApplicationTrafficSecret(),
                    engines[1].getClientApplicationTrafficSecret());
        }
    }

    @Test
    public void echUnknownConfigIdIsRejectedWithRetryConfigsListingEveryPublishedConfig() throws Exception {
        EchConfig first = EchConfig.createV13(1, hex(ECH_PK1), SERVER_NAME, 64);
        EchConfig second = EchConfig.createV13(2, hex(ECH_PK2), SERVER_NAME, 64);
        // a stale config the server no longer holds a key for
        EchConfig stale = EchConfig.createV13(9, hex(ECH_PK1), SERVER_NAME, 64);
        RecordingSink clientSink = new RecordingSink();
        RecordingSink serverSink = new RecordingSink();
        HandshakeConfig cc = clientConfig(ecChain, SERVER_NAME);
        cc.setEchEnabled(true);
        cc.setEchConfig(stale);
        cc.setEchRequired(true);
        HandshakeConfig sc = serverConfig(ecChain, ecKey);
        sc.addEchServerKey(first, hex(ECH_SK1));
        sc.addEchServerKey(second, hex(ECH_SK2));
        HandshakeEngine client = new HandshakeEngine(cc);
        HandshakeEngine server = new HandshakeEngine(sc);

        runHandshake(client, clientSink, server, serverSink);

        assertNotNull("ech_required expected", clientSink.error);
        assertEquals(AlertDescription.ECH_REQUIRED, clientSink.error.getAlert());
        EchConfig[] listed = null;
        for (int i = 0; i < serverSink.allOutbound.size(); i++) {
            byte[] message = serverSink.allOutbound.get(i);
            if ((message[0] & 0xff) == HandshakeMessages.HANDSHAKE_TYPE_ENCRYPTED_EXTENSIONS) {
                listed = HandshakeMessages.parseEncryptedExtensions(message).echRetryConfigs;
            }
        }
        assertNotNull("server must send retry_configs", listed);
        List<Integer> ids = new ArrayList<Integer>();
        for (int i = 0; i < listed.length; i++) {
            ids.add(listed[i].getConfigId());
        }
        assertTrue("retry_configs lists config 1: " + ids, ids.contains(1));
        assertTrue("retry_configs lists config 2: " + ids, ids.contains(2));
    }

    @Test
    public void echRejectionWithoutServerKeysCompletesOnOuterHello() throws Exception {
        byte[] pkRm = hex("3948cfe0ad1ddb695d780e59077195da6c56506b027329794ab02bca80815c4d");
        EchConfig ech = EchConfig.createV13(1, pkRm, "public." + SERVER_NAME, 64);

        HandshakeConfig cc = clientConfig(ecChain, SERVER_NAME);
        cc.setEchEnabled(true);
        cc.setEchConfig(ech);
        cc.setVerifyHostname(false);

        HandshakeConfig sc = serverConfig(ecChain, ecKey);

        HandshakeEngine client = new HandshakeEngine(cc);
        HandshakeEngine server = new HandshakeEngine(sc);
        RecordingSink clientSink = new RecordingSink();
        RecordingSink serverSink = new RecordingSink();

        runHandshake(client, clientSink, server, serverSink);

        assertNull("client error", clientSink.error);
        assertNull("server error", serverSink.error);
        assertTrue(client.isComplete());
        assertTrue(server.isComplete());
        assertArrayEquals(client.getClientApplicationTrafficSecret(), server.getClientApplicationTrafficSecret());
    }

    @Test
    public void echRequiredOnClientAbortsWhenServerRejectsEch() throws Exception {
        byte[] pkRm = hex("3948cfe0ad1ddb695d780e59077195da6c56506b027329794ab02bca80815c4d");
        EchConfig ech = EchConfig.createV13(1, pkRm, SERVER_NAME, 64);

        HandshakeConfig cc = clientConfig(ecChain, SERVER_NAME);
        cc.setEchEnabled(true);
        cc.setEchConfig(ech);
        cc.setEchRequired(true);

        HandshakeConfig sc = serverConfig(ecChain, ecKey);

        HandshakeEngine client = new HandshakeEngine(cc);
        HandshakeEngine server = new HandshakeEngine(sc);
        RecordingSink clientSink = new RecordingSink();
        RecordingSink serverSink = new RecordingSink();

        runHandshake(client, clientSink, server, serverSink);

        assertNotNull(clientSink.error);
        assertEquals(AlertDescription.ECH_REQUIRED, clientSink.error.getAlert());
    }

    private static final class RetryRecorder implements EchRetryConfigsListener {
        EchConfig[] received;
        int calls;

        @Override
        public void retryConfigsReceived(EchConfig[] authenticatedConfigs) {
            calls++;
            received = authenticatedConfigs;
        }
    }

    private HandshakeEngine[] runRejectedEch(EchConfig offered, boolean required, RetryRecorder recorder,
            RecordingSink clientSink, RecordingSink serverSink) throws Exception {
        EchConfig current = EchConfig.createV13(1, hex(ECH_PK1), SERVER_NAME, 64);
        HandshakeConfig cc = clientConfig(ecChain, SERVER_NAME);
        cc.setEchEnabled(true);
        cc.setEchConfig(offered);
        cc.setEchRequired(required);
        cc.setEchRetryConfigsListener(recorder);
        HandshakeConfig sc = serverConfig(ecChain, ecKey);
        sc.addEchServerKey(current, hex(ECH_SK1));
        HandshakeEngine client = new HandshakeEngine(cc);
        HandshakeEngine server = new HandshakeEngine(sc);
        runHandshake(client, clientSink, server, serverSink);
        return new HandshakeEngine[] { client, server };
    }

    @Test
    public void echRequiredRejectionAbortsAfterAuthenticatingPublicNameAndReportsRetryConfigs() throws Exception {
        EchConfig stale = EchConfig.createV13(9, hex(ECH_PK1), SERVER_NAME, 64);
        RetryRecorder recorder = new RetryRecorder();
        RecordingSink clientSink = new RecordingSink();
        RecordingSink serverSink = new RecordingSink();

        runRejectedEch(stale, true, recorder, clientSink, serverSink);

        assertNotNull(clientSink.error);
        assertEquals(AlertDescription.ECH_REQUIRED, clientSink.error.getAlert());
        assertEquals("retry_configs reported once, after authentication", 1, recorder.calls);
        boolean listsCurrentConfig = false;
        for (int i = 0; i < recorder.received.length; i++) {
            listsCurrentConfig |= recorder.received[i].getConfigId() == 1;
        }
        assertTrue("the server's current config is among them", listsCurrentConfig);
    }

    @Test
    public void retryConfigsAreNotTrustedWhenThePublicNameDoesNotAuthenticate() throws Exception {
        // The offered config names a public_name the server's certificate is not valid for.
        EchConfig stale = EchConfig.createV13(9, hex(ECH_PK1), "wrong.example", 64);
        RetryRecorder recorder = new RetryRecorder();
        RecordingSink clientSink = new RecordingSink();
        RecordingSink serverSink = new RecordingSink();

        runRejectedEch(stale, true, recorder, clientSink, serverSink);

        assertNotNull(clientSink.error);
        assertEquals(AlertDescription.BAD_CERTIFICATE, clientSink.error.getAlert());
        assertEquals("unauthenticated retry_configs must never be reported", 0, recorder.calls);
    }

    @Test
    public void publicNameIsTakenFromTheOfferedConfigNotFromServerSuppliedRetryConfigs() throws Exception {
        // The offered config's public_name is one the server's certificate is
        // not valid for. A hostile server rewrites its EncryptedExtensions so
        // retry_configs begin with a config naming SERVER_NAME, which the
        // certificate does satisfy: it must not get to choose the name it is
        // verified against.
        EchConfig stale = EchConfig.createV13(9, hex(ECH_PK1), "wrong.example", 64);
        EchConfig hostile = EchConfig.createV13(1, hex(ECH_PK1), SERVER_NAME, 64);
        HandshakeConfig cc = clientConfig(ecChain, SERVER_NAME);
        cc.setEchEnabled(true);
        cc.setEchConfig(stale);
        cc.setEchRequired(true);
        RetryRecorder recorder = new RetryRecorder();
        cc.setEchRetryConfigsListener(recorder);
        HandshakeConfig sc = serverConfig(ecChain, ecKey);
        sc.addEchServerKey(EchConfig.createV13(1, hex(ECH_PK1), SERVER_NAME, 64), hex(ECH_SK1));
        HandshakeEngine client = new HandshakeEngine(cc);
        HandshakeEngine server = new HandshakeEngine(sc);
        RecordingSink clientSink = new RecordingSink();
        RecordingSink serverSink = new RecordingSink();

        client.start(clientSink);
        for (byte[] message : clientSink.drain()) {
            server.processMessage(message, serverSink);
        }
        for (byte[] message : serverSink.drain()) {
            byte[] delivered = message;
            if ((message[0] & 0xff) == HandshakeMessages.HANDSHAKE_TYPE_ENCRYPTED_EXTENSIONS) {
                HandshakeMessages.EncryptedExtensions original = HandshakeMessages.parseEncryptedExtensions(message);
                delivered = HandshakeMessages.buildEncryptedExtensions(original.selectedAlpn,
                        original.quicTransportParameters, false, false, 0,
                        EchConfig.encodeList(new EchConfig[] { hostile }));
            }
            client.processMessage(delivered, clientSink);
            if (clientSink.error != null) {
                break;
            }
        }

        assertNotNull("verification against the offered public_name must fail", clientSink.error);
        assertEquals(AlertDescription.BAD_CERTIFICATE, clientSink.error.getAlert());
        assertEquals(0, recorder.calls);
    }

    @Test
    public void echHelloRetryRequestThenCompletesWithMatchingSecrets() throws Exception {
        byte[] pkRm = hex("3948cfe0ad1ddb695d780e59077195da6c56506b027329794ab02bca80815c4d");
        byte[] skRm = hex("4612c550263fc8ad58375df3f557aac531d26850903e55a9f23f21d8534e8ac8");
        EchConfig ech = EchConfig.createV13(5, pkRm, "public." + SERVER_NAME, 64);

        HandshakeConfig sc = serverConfig(ecChain, ecKey);
        sc.setNamedGroups(Arrays.asList(NamedGroup.SECP256R1, NamedGroup.X25519));
        sc.setEchServerKeys(ech, skRm);

        HandshakeConfig cc = clientConfig(ecChain, SERVER_NAME);
        cc.setEchEnabled(true);
        cc.setEchConfig(ech);
        cc.setNamedGroups(Arrays.asList(NamedGroup.X25519, NamedGroup.SECP256R1));
        cc.setClientOmitInitialKeyShareGroups(Collections.singletonList(NamedGroup.SECP256R1));
        cc.setVerifyHostname(false);

        HandshakeEngine client = new HandshakeEngine(cc);
        HandshakeEngine server = new HandshakeEngine(sc);
        RecordingSink clientSink = new RecordingSink();
        RecordingSink serverSink = new RecordingSink();

        runHandshake(client, clientSink, server, serverSink);

        assertNull("client error", clientSink.error);
        assertNull("server error", serverSink.error);
        assertTrue(client.isComplete());
        assertTrue(server.isComplete());
        assertArrayEquals(client.getClientApplicationTrafficSecret(), server.getClientApplicationTrafficSecret());
    }

    @Test
    public void echGreaseCompletesWithoutServerKeys() throws Exception {
        HandshakeConfig cc = clientConfig(ecChain, SERVER_NAME);
        cc.setEchGreaseEnabled(true);
        cc.setVerifyHostname(false);

        HandshakeConfig sc = serverConfig(ecChain, ecKey);

        HandshakeEngine client = new HandshakeEngine(cc);
        HandshakeEngine server = new HandshakeEngine(sc);
        RecordingSink clientSink = new RecordingSink();
        RecordingSink serverSink = new RecordingSink();

        runHandshake(client, clientSink, server, serverSink);

        assertNull("client error", clientSink.error);
        assertNull("server error", serverSink.error);
        assertTrue(client.isComplete());
        assertTrue(server.isComplete());
    }

    @Test
    public void echServerRequiredRejectsClientWithoutEch() throws Exception {
        HandshakeConfig cc = clientConfig(ecChain, SERVER_NAME);
        HandshakeConfig sc = serverConfig(ecChain, ecKey);
        sc.setEchServerRequired(true);

        HandshakeEngine client = new HandshakeEngine(cc);
        HandshakeEngine server = new HandshakeEngine(sc);
        RecordingSink clientSink = new RecordingSink();
        RecordingSink serverSink = new RecordingSink();

        runHandshake(client, clientSink, server, serverSink);

        assertNotNull(serverSink.error);
        assertEquals(AlertDescription.ECH_REQUIRED, serverSink.error.getAlert());
    }

    private static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    @Test
    public void handshakeUsesCompressedCertificateWhenEnabled() throws Exception {
        HandshakeConfig sc = serverConfig(ecChain, ecKey);
        sc.setCertificateCompressionEnabled(true);
        HandshakeConfig cc = clientConfig(ecChain, SERVER_NAME);
        cc.setCertificateCompressionEnabled(true);
        HandshakeEngine client = new HandshakeEngine(cc);
        HandshakeEngine server = new HandshakeEngine(sc);
        RecordingSink clientSink = new RecordingSink();
        RecordingSink serverSink = new RecordingSink();

        runHandshake(client, clientSink, server, serverSink);

        assertNull("client error", clientSink.error);
        assertNull("server error", serverSink.error);
        assertTrue("client complete", client.isComplete());
        assertTrue("server complete", server.isComplete());
        assertTrue("server should emit CompressedCertificate (type 25)",
                containsHandshakeType(serverSink.allOutbound, 25));
    }

    private static void deliverStreamed(HandshakeEngine engine, byte[] message, int step,
            RecordingSink sink) {
        engine.beginStreamedMessage(java.util.Arrays.copyOfRange(message, 0, 4), sink);
        int pos = 4;
        while (pos < message.length && sink.error == null) {
            int n = Math.min(step, message.length - pos);
            engine.streamedMessageData(java.util.Arrays.copyOfRange(message, pos, pos + n), sink);
            pos += n;
        }
        if (sink.error == null) {
            engine.endStreamedMessage(sink);
        }
    }

    private static void runHandshakeStreamingCompressed(HandshakeEngine client, RecordingSink clientSink,
            HandshakeEngine server, RecordingSink serverSink, int step) {
        client.start(clientSink);
        List<byte[]> toServer = clientSink.drain();
        int rounds = 0;
        while (!(client.isComplete() && server.isComplete()) && !client.isFailed()
                && !server.isFailed() && rounds < 20) {
            rounds++;
            for (byte[] message : toServer) {
                server.processMessage(message, serverSink);
                if (serverSink.error != null) {
                    return;
                }
            }
            List<byte[]> toClient = serverSink.drain();
            toServer.clear();
            for (byte[] message : toClient) {
                if ((message[0] & 0xff) == 25) {
                    deliverStreamed(client, message, step, clientSink);
                } else {
                    client.processMessage(message, clientSink);
                }
                if (clientSink.error != null) {
                    return;
                }
            }
            toServer.addAll(clientSink.drain());
        }
    }

    @Test
    public void streamedCompressedCertificateOneByteAtATime() throws Exception {
        HandshakeConfig sc = serverConfig(ecChain, ecKey);
        sc.setCertificateCompressionEnabled(true);
        HandshakeConfig cc = clientConfig(ecChain, SERVER_NAME);
        cc.setCertificateCompressionEnabled(true);
        HandshakeEngine client = new HandshakeEngine(cc);
        HandshakeEngine server = new HandshakeEngine(sc);
        RecordingSink clientSink = new RecordingSink();
        RecordingSink serverSink = new RecordingSink();

        runHandshakeStreamingCompressed(client, clientSink, server, serverSink, 1);

        assertNull("client error", clientSink.error);
        assertNull("server error", serverSink.error);
        assertTrue("client complete", client.isComplete());
        assertTrue("server complete", server.isComplete());
    }

    @Test
    public void streamedCompressedCertificateOversizeRejectedDuringDecode() throws Exception {
        HandshakeConfig sc = serverConfig(ecChain, ecKey);
        sc.setCertificateCompressionEnabled(true);
        HandshakeConfig cc = clientConfig(ecChain, SERVER_NAME);
        cc.setCertificateCompressionEnabled(true);
        cc.setMaxDecompressedCertificateSize(64);
        HandshakeEngine client = new HandshakeEngine(cc);
        HandshakeEngine server = new HandshakeEngine(sc);
        RecordingSink clientSink = new RecordingSink();
        RecordingSink serverSink = new RecordingSink();

        runHandshakeStreamingCompressed(client, clientSink, server, serverSink, 7);

        assertTrue("client should fail", client.isFailed());
        assertTrue("client error mentions limit: " + clientSink.error,
                String.valueOf(clientSink.error).contains("limit"));
    }

    /**
     * The default preference is AES-GCM before ChaCha20-Poly1305, AES-256
     * first: on the processors servers run on, AES is hardware-accelerated
     * and constant-time, and costs both ends less than ChaCha20. It is the
     * order the JDK and OpenSSL use. ChaCha20 stays available for a client
     * that prefers or only offers it.
     */
    @Test
    public void defaultCipherSuitesPreferAesGcm() {
        List<CipherSuite> tls13 = new HandshakeConfig(HandshakeRole.SERVER, new CryptoServices()).getCipherSuites();
        assertEquals(Arrays.asList(
                CipherSuite.TLS_AES_256_GCM_SHA384,
                CipherSuite.TLS_AES_128_GCM_SHA256,
                CipherSuite.TLS_CHACHA20_POLY1305_SHA256), tls13);
        List<Tls12CipherSuite> tls12 = new Tls12HandshakeConfig(HandshakeRole.SERVER, new CryptoServices()).getCipherSuites();
        assertEquals(Arrays.asList(
                Tls12CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384,
                Tls12CipherSuite.TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384,
                Tls12CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256,
                Tls12CipherSuite.TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256,
                Tls12CipherSuite.TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256,
                Tls12CipherSuite.TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256), tls12);
    }

    /**
     * RFC 8446 section 4.2.11.2: the binder is computed over the ClientHello
     * up to and including the identities, so without the binders list and
     * without that list's own two-octet length; and a binder is as long as
     * the hash of the PSK's cipher suite, 48 octets for SHA-384.
     */
    @Test
    public void clientHelloIsTruncatedBeforeTheBindersListForEitherHash() throws Exception {
        int[] binderLengths = { 32, 48 };
        for (int i = 0; i < binderLengths.length; i++) {
            int n = binderLengths[i];
            HandshakeMessages.ClientHelloParams params = new HandshakeMessages.ClientHelloParams();
            params.random = new byte[32];
            params.cipherSuites = new HandshakeConfig(HandshakeRole.CLIENT, new CryptoServices()).getCipherSuites();
            params.groups = Collections.singletonList(NamedGroup.X25519);
            params.keyShares = new LinkedHashMap<NamedGroup, byte[]>();
            params.signatureAlgorithms = Collections.singletonList(SignatureScheme.ECDSA_SECP256R1_SHA256);
            params.applicationProtocols = Collections.<String>emptyList();
            params.pskIdentity = new byte[] { 9, 9, 9, 9, 9, 9, 9 };
            params.obfuscatedTicketAge = 0x01020304;
            byte[] binder = new byte[n];
            Arrays.fill(binder, (byte) 0x5a);
            byte[] full = HandshakeMessages.buildClientHelloWithBinder(params, binder);
            byte[] truncated = HandshakeMessages.buildClientHelloTruncatedForBinder(params, n);
            // binders list: two-octet length, one-octet binder length, binder
            assertEquals(full.length - (2 + 1 + n), truncated.length);
            assertArrayEquals(Arrays.copyOfRange(full, 0, truncated.length), truncated);
            // the identities end with the obfuscated ticket age
            assertArrayEquals(new byte[] { 1, 2, 3, 4 },
                    Arrays.copyOfRange(truncated, truncated.length - 4, truncated.length));
            HandshakeMessages.ClientHello parsed = HandshakeMessages.parseClientHello(full);
            assertEquals(2 + 1 + n, parsed.pskBindersLength);
            assertArrayEquals(binder, parsed.pskBinder);
        }
    }

    @Test
    public void defaultConfigurationsNegotiateAes256Gcm() throws Exception {
        HandshakeEngine client = new HandshakeEngine(clientConfig(ecChain, SERVER_NAME));
        HandshakeEngine server = new HandshakeEngine(serverConfig(ecChain, ecKey));
        RecordingSink clientSink = new RecordingSink();
        RecordingSink serverSink = new RecordingSink();
        runHandshake(client, clientSink, server, serverSink);
        assertTrue(server.isComplete());
        assertEquals(CipherSuite.TLS_AES_256_GCM_SHA384, server.getNegotiatedCipherSuite());
        assertEquals(CipherSuite.TLS_AES_256_GCM_SHA384, client.getNegotiatedCipherSuite());
    }

    /** A client that offers only ChaCha20-Poly1305 still gets it. */
    @Test
    public void clientOfferingOnlyChaCha20IsServed() throws Exception {
        HandshakeConfig cc = clientConfig(ecChain, SERVER_NAME);
        cc.setCipherSuites(Collections.singletonList(CipherSuite.TLS_CHACHA20_POLY1305_SHA256));
        HandshakeEngine client = new HandshakeEngine(cc);
        HandshakeEngine server = new HandshakeEngine(serverConfig(ecChain, ecKey));
        RecordingSink clientSink = new RecordingSink();
        RecordingSink serverSink = new RecordingSink();
        runHandshake(client, clientSink, server, serverSink);
        assertTrue(server.isComplete());
        assertEquals(CipherSuite.TLS_CHACHA20_POLY1305_SHA256, server.getNegotiatedCipherSuite());
    }

    /**
     * RFC 8879 section 3: a server signals that it compressed its certificate
     * by sending CompressedCertificate, never by echoing the
     * compress_certificate extension; RFC 8446 section 4.2 does not list that
     * extension for EncryptedExtensions, and OpenSSL aborts the handshake
     * with illegal_parameter when it sees it there.
     */
    @Test
    public void encryptedExtensionsOmitCompressCertificate() throws Exception {
        HandshakeConfig sc = serverConfig(ecChain, ecKey);
        sc.setCertificateCompressionEnabled(true);
        HandshakeConfig cc = clientConfig(ecChain, SERVER_NAME);
        cc.setCertificateCompressionEnabled(true);
        HandshakeEngine client = new HandshakeEngine(cc);
        HandshakeEngine server = new HandshakeEngine(sc);
        RecordingSink clientSink = new RecordingSink();
        RecordingSink serverSink = new RecordingSink();

        runHandshake(client, clientSink, server, serverSink);

        byte[] encryptedExtensions = null;
        for (int i = 0; i < serverSink.allOutbound.size(); i++) {
            byte[] message = serverSink.allOutbound.get(i);
            if ((message[0] & 0xff) == HandshakeMessages.HANDSHAKE_TYPE_ENCRYPTED_EXTENSIONS) {
                encryptedExtensions = message;
            }
        }
        assertNotNull("server sent EncryptedExtensions", encryptedExtensions);
        // handshake header (4), then the extensions vector length (2)
        int pos = 6;
        while (pos < encryptedExtensions.length) {
            int type = ((encryptedExtensions[pos] & 0xff) << 8) | (encryptedExtensions[pos + 1] & 0xff);
            int length = ((encryptedExtensions[pos + 2] & 0xff) << 8) | (encryptedExtensions[pos + 3] & 0xff);
            assertTrue("compress_certificate (27) must not appear in EncryptedExtensions", type != 0x001b);
            pos += 4 + length;
        }
        assertNull("client error", clientSink.error);
        assertTrue("client complete", client.isComplete());
        assertTrue("server still compresses its certificate",
                containsHandshakeType(serverSink.allOutbound, 25));
    }

    /**
     * RFC 8879 section 4: the algorithm of a CompressedCertificate must be
     * one the receiver offered.
     */
    @Test
    public void compressedCertificateWithUnofferedAlgorithmRejected() throws Exception {
        List<CertificateCompressionAlgorithm> offered = new ArrayList<CertificateCompressionAlgorithm>();
        offered.add(CertificateCompressionAlgorithm.ZLIB);
        CompressedCertificateReceiver receiver = new CompressedCertificateReceiver(offered, 1 << 16, 12, new CryptoServices());
        byte[] prefix = new byte[] { 0, (byte) CertificateCompressionAlgorithm.BROTLI.getId(), 0, 0, 9, 0, 0, 4 };
        try {
            receiver.write(prefix);
            fail("an algorithm that was not offered must be rejected");
        } catch (HandshakeFormatException expected) {
            assertTrue(receiver.isAlgorithmMismatch());
        }
    }

    /** RFC 8879 section 4: uint16 algorithm, uint24 uncompressed_length, then the compressed message. */
    @Test
    public void compressedCertificateUsesRfc8879Layout() {
        byte[] wire = HandshakeMessages.buildCompressedCertificate(
                CertificateCompressionAlgorithm.BROTLI, 300, new byte[] { 1, 2, 3 });
        assertArrayEquals(new byte[] {
                25, 0, 0, 11,       // CompressedCertificate, body length
                0, 2,               // algorithm: brotli
                0, 1, 44,           // uncompressed_length: 300
                0, 0, 3, 1, 2, 3    // compressed_certificate_message
        }, wire);
    }

    /**
     * RFC 8879 section 4: what is compressed is the Certificate message
     * itself, the body that follows the handshake header, and
     * uncompressed_length is the length of that. (OpenSSL reports a length
     * mismatch if the four-octet handshake header is compressed along with
     * it.)
     */
    @Test
    public void compressedCertificateCarriesTheCertificateMessageBody() throws Exception {
        HandshakeConfig sc = serverConfig(ecChain, ecKey);
        sc.setCertificateCompressionEnabled(true);
        sc.setCertificateCompressionAlgorithms(
                Collections.singletonList(CertificateCompressionAlgorithm.ZLIB));
        HandshakeConfig cc = clientConfig(ecChain, SERVER_NAME);
        cc.setCertificateCompressionEnabled(true);
        HandshakeEngine client = new HandshakeEngine(cc);
        HandshakeEngine server = new HandshakeEngine(sc);
        RecordingSink clientSink = new RecordingSink();
        RecordingSink serverSink = new RecordingSink();

        runHandshake(client, clientSink, server, serverSink);

        assertNull("client error", clientSink.error);
        byte[] wire = null;
        for (int i = 0; i < serverSink.allOutbound.size(); i++) {
            byte[] message = serverSink.allOutbound.get(i);
            if ((message[0] & 0xff) == 25) {
                wire = message;
            }
        }
        assertNotNull("server sent CompressedCertificate", wire);
        int uncompressedLength = ((wire[6] & 0xff) << 16) | ((wire[7] & 0xff) << 8) | (wire[8] & 0xff);
        java.util.zip.Inflater inflater = new java.util.zip.Inflater();
        inflater.setInput(wire, 12, wire.length - 12);
        byte[] body = new byte[uncompressedLength + 16];
        int n = inflater.inflate(body);
        assertTrue("all of the compressed message was read", inflater.finished());
        inflater.end();
        assertEquals("uncompressed_length is the length of what was compressed", uncompressedLength, n);
        // a server's Certificate message starts with an empty
        // certificate_request_context and then the certificate_list length,
        // which accounts for the rest of the message
        assertEquals("certificate_request_context length", 0, body[0]);
        int listLength = ((body[1] & 0xff) << 16) | ((body[2] & 0xff) << 8) | (body[3] & 0xff);
        assertEquals("certificate_list fills the message", n - 4, listLength);
    }

    /** RFC 8879 section 3: the offer is a one-octet-length vector of uint16 ids. */
    @Test
    public void clientHelloOffersCompressCertificateInRfc8879Layout() throws Exception {
        HandshakeConfig cc = clientConfig(ecChain, SERVER_NAME);
        cc.setCertificateCompressionEnabled(true);
        HandshakeEngine client = new HandshakeEngine(cc);
        RecordingSink clientSink = new RecordingSink();
        client.start(clientSink);
        byte[] clientHello = clientSink.drain().get(0);
        // extension 27, length 5: vector length 4, brotli (2), zlib (1)
        byte[] expected = new byte[] { 0, 0x1b, 0, 5, 4, 0, 2, 0, 1 };
        boolean found = false;
        for (int i = 0; i + expected.length <= clientHello.length && !found; i++) {
            found = Arrays.equals(expected, Arrays.copyOfRange(clientHello, i, i + expected.length));
        }
        assertTrue("ClientHello carries compress_certificate as a uint16 vector", found);
        assertArrayEquals(new int[] { 2, 1 },
                HandshakeMessages.parseClientHello(clientHello).certificateCompressionAlgorithms);
    }

    /** The offer OpenSSL sends: brotli, zlib, zstd. An id this server does not know is skipped. */
    @Test
    public void compressCertificateOfferWithUnknownAlgorithmIsParsed() throws Exception {
        int[] ids = HandshakeMessages.parseCertificateCompressionAlgorithms(
                new byte[] { 6, 0, 2, 0, 1, 0, 3 });
        assertArrayEquals(new int[] { 2, 1, 3 }, ids);
        assertEquals(CertificateCompressionAlgorithm.BROTLI, CertificateCompressor.selectAlgorithm(
                CertificateCompressor.defaultEnabledAlgorithms(), ids));
        assertEquals(CertificateCompressionAlgorithm.ZLIB, CertificateCompressor.selectAlgorithm(
                CertificateCompressor.defaultEnabledAlgorithms(), new int[] { 3, 1 }));
    }

    @Test
    public void malformedCompressCertificateOfferRejected() {
        byte[][] malformed = new byte[][] {
                { 3, 0, 2, 0 },         // odd vector length
                { 0 },                  // empty vector
                { 2, 0, 2, 0, 1 },      // octets after the vector
                { 4, 0, 2 }             // vector longer than the body
        };
        for (int i = 0; i < malformed.length; i++) {
            try {
                HandshakeMessages.parseCertificateCompressionAlgorithms(malformed[i]);
                fail("malformed offer " + i + " must be rejected");
            } catch (HandshakeFormatException expected) {
                // rejected
            }
        }
    }

    /** RFC 8879 section 4: the decompressed message must be exactly uncompressed_length long. */
    @Test
    public void compressedCertificateWithWrongUncompressedLengthRejected() throws Exception {
        List<byte[]> der = new ArrayList<byte[]>();
        for (int i = 0; i < ecChain.size(); i++) {
            der.add(ecChain.get(i).getEncoded());
        }
        byte[] message = HandshakeMessages.buildCertificate(new byte[0], der);
        byte[] certificate = Arrays.copyOfRange(message, 4, message.length);
        byte[] compressed = CertificateCompressor.compress(CertificateCompressionAlgorithm.ZLIB, certificate);
        int[] declared = new int[] { certificate.length - 1, certificate.length + 1 };
        for (int i = 0; i < declared.length; i++) {
            byte[] wire = HandshakeMessages.buildCompressedCertificate(
                    CertificateCompressionAlgorithm.ZLIB, declared[i], compressed);
            CompressedCertificateReceiver receiver = new CompressedCertificateReceiver(
                    CertificateCompressor.defaultEnabledAlgorithms(), 1 << 20, wire.length - 4, new CryptoServices());
            try {
                receiver.write(Arrays.copyOfRange(wire, 4, wire.length));
                receiver.finish();
                fail("declared length " + declared[i] + " for a " + certificate.length + " octet message");
            } catch (HandshakeFormatException expected) {
                assertTrue(expected.isBadCertificate());
            }
        }
        byte[] wire = HandshakeMessages.buildCompressedCertificate(
                CertificateCompressionAlgorithm.ZLIB, certificate.length, compressed);
        try {
            new CompressedCertificateReceiver(CertificateCompressor.defaultEnabledAlgorithms(),
                    certificate.length - 1, wire.length - 4, new CryptoServices()).write(Arrays.copyOfRange(wire, 4, wire.length));
            fail("a declared length over the limit must be rejected");
        } catch (HandshakeFormatException expected) {
            assertTrue(expected.getMessage().contains("limit"));
        }
    }

    private static boolean containsHandshakeType(List<byte[]> messages, int type) {
        for (int i = 0; i < messages.size(); i++) {
            byte[] msg = messages.get(i);
            if (msg != null && msg.length > 0 && (msg[0] & 0xff) == type) {
                return true;
            }
        }
        return false;
    }

}
