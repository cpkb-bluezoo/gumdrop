/*
 * DefaultGroupPolicyTest.java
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
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.bluezoo.gumdrop.crypto.CryptoServices;
import org.bluezoo.gumdrop.crypto.NamedGroup;
import org.bluezoo.gumdrop.testsupport.TestCertificates;

/**
 * The default TLS 1.3 key exchange groups: the 384-bit hybrid first, 384-bit
 * curves ahead of 256-bit ones, and a ClientHello that carries key shares
 * only for the groups a server is most likely to accept at once.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class DefaultGroupPolicyTest {

    private static final class Sink implements TlsEventSink {
        final List<byte[]> outbound = new ArrayList<byte[]>();
        final List<byte[]> all = new ArrayList<byte[]>();
        TlsProtocolError error;

        List<byte[]> drain() {
            List<byte[]> copy = new ArrayList<byte[]>(outbound);
            outbound.clear();
            return copy;
        }

        @Override
        public void handshakeDataReady(byte[] data) {
            outbound.add(data);
            all.add(data);
        }

        @Override
        public void handshakeSecretsReady() {
        }

        @Override
        public void applicationSecretsReady() {
        }

        @Override
        public void peerTransportParameters(byte[] parameters) {
        }

        @Override
        public void protocolError(TlsProtocolError err) {
            error = err;
        }

        @Override
        public void quicEarlyKeysReady(CipherSuite suite, byte[] secret) {
        }

        @Override
        public void earlyDataAccepted(boolean accepted) {
        }

        @Override
        public void sessionTicketReceived(SessionTicket ticket) {
        }
    }

    private static HandshakeConfig clientConfig() throws Exception {
        HandshakeConfig c = new HandshakeConfig(HandshakeRole.CLIENT, new CryptoServices());
        c.setServerName(TestCertificates.SERVER_NAME);
        c.setTrustManager(TestCertificates.trustManager(TestCertificates.ec256().getChain()));
        return c;
    }

    private static HandshakeConfig serverConfig(boolean acceptOffered) throws Exception {
        HandshakeConfig c = new HandshakeConfig(HandshakeRole.SERVER, new CryptoServices());
        c.setServerCredentials(TestCertificates.ec256().credentials());
        c.setAcceptOfferedKeyShare(acceptOffered);
        return c;
    }

    private static HandshakeMessages.ClientHello firstClientHello(HandshakeConfig config) throws Exception {
        HandshakeEngine client = new HandshakeEngine(config);
        Sink sink = new Sink();
        client.start(sink);
        return HandshakeMessages.parseClientHello(sink.all.get(0));
    }

    private static boolean serverSentRetryRequest(Sink serverSink) throws Exception {
        return HandshakeMessages.isHelloRetryRequest(serverSink.all.get(0));
    }

    /** Runs a handshake; returns the server engine. */
    private static HandshakeEngine handshake(HandshakeConfig cc, HandshakeConfig sc, Sink serverSink)
            throws Exception {
        HandshakeEngine client = new HandshakeEngine(cc);
        HandshakeEngine server = new HandshakeEngine(sc);
        Sink clientSink = new Sink();
        client.start(clientSink);
        List<byte[]> toServer = clientSink.drain();
        for (int round = 0; round < 20 && !(client.isComplete() && server.isComplete())
                && !client.isFailed() && !server.isFailed(); round++) {
            for (byte[] m : toServer) {
                server.processMessage(m, serverSink);
            }
            toServer = new ArrayList<byte[]>();
            for (byte[] m : serverSink.drain()) {
                client.processMessage(m, clientSink);
            }
            toServer.addAll(clientSink.drain());
        }
        assertNull("client error", clientSink.error);
        assertNull("server error", serverSink.error);
        assertTrue("client complete", client.isComplete());
        assertTrue("server complete", server.isComplete());
        return server;
    }

    @Test
    public void defaultOrderPrefersThe384BitHybridThen384BitCurves() throws Exception {
        assertEquals(Arrays.asList(NamedGroup.SECP384R1_MLKEM1024, NamedGroup.X25519_MLKEM768,
                NamedGroup.SECP384R1, NamedGroup.X25519, NamedGroup.SECP256R1),
                new HandshakeConfig(HandshakeRole.SERVER, new CryptoServices()).getNamedGroups());
    }

    @Test
    public void defaultClientSendsSharesOnlyForTheCommonHybridAndP384() throws Exception {
        HandshakeMessages.ClientHello hello = firstClientHello(clientConfig());
        assertEquals(Arrays.asList(NamedGroup.X25519_MLKEM768, NamedGroup.SECP384R1),
                new ArrayList<NamedGroup>(hello.keyShares.keySet()));
        // Every group is still advertised, so a server can ask for any of them.
        assertEquals(clientConfig().getNamedGroups(), hello.supportedGroups);
    }

    @Test
    public void clientWithNoneOfThoseGroupsSendsEveryShareAsBefore() throws Exception {
        HandshakeConfig c = clientConfig();
        c.setNamedGroups(Arrays.asList(NamedGroup.X25519, NamedGroup.SECP256R1));
        HandshakeMessages.ClientHello hello = firstClientHello(c);
        assertEquals(Arrays.asList(NamedGroup.X25519, NamedGroup.SECP256R1),
                new ArrayList<NamedGroup>(hello.keyShares.keySet()));
    }

    @Test
    public void explicitOmissionsStillApplyToTheSharesSent() throws Exception {
        HandshakeConfig c = clientConfig();
        c.setClientOmitInitialKeyShareGroups(Collections.singletonList(NamedGroup.SECP384R1));
        HandshakeMessages.ClientHello hello = firstClientHello(c);
        assertEquals(Collections.singletonList(NamedGroup.X25519_MLKEM768),
                new ArrayList<NamedGroup>(hello.keyShares.keySet()));
    }

    @Test
    public void defaultsNegotiateTheHybridWithoutARetryWhenOfferedSharesAreAccepted() throws Exception {
        Sink serverSink = new Sink();
        HandshakeEngine server = handshake(clientConfig(), serverConfig(true), serverSink);
        assertEquals(NamedGroup.X25519_MLKEM768, server.getNegotiatedGroup());
        assertFalse("no HelloRetryRequest", serverSentRetryRequest(serverSink));
    }

    @Test
    public void withoutAcceptingOfferedSharesThePreferredHybridCostsARetry() throws Exception {
        Sink serverSink = new Sink();
        HandshakeEngine server = handshake(clientConfig(), serverConfig(false), serverSink);
        assertEquals(NamedGroup.SECP384R1_MLKEM1024, server.getNegotiatedGroup());
        assertTrue("HelloRetryRequest", serverSentRetryRequest(serverSink));
    }

    @Test
    public void clientAnswersARetryForAGroupItDidNotSendAShareFor() throws Exception {
        // The server's first choice, SecP384r1MLKEM1024, had no share in the
        // first ClientHello; the client generates it for the retry.
        Sink serverSink = new Sink();
        HandshakeEngine server = handshake(clientConfig(), serverConfig(false), serverSink);
        assertEquals(NamedGroup.SECP384R1_MLKEM1024, server.getNegotiatedGroup());
    }

    @Test
    public void aCookieRetryKeepsTheGroupChosenForTheFirstHello() throws Exception {
        // The cookie retry names the group the server chose from the shares
        // on offer (X25519MLKEM768); the second ClientHello carries only
        // that share, and the server must choose it again, not its more
        // preferred SecP384r1MLKEM1024 that the client sent no share for.
        HandshakeConfig sc = serverConfig(true);
        sc.setCookieValidator(new CookieValidator() {
            @Override
            public byte[] computeCookie(byte[] clientHelloRandom) {
                return Arrays.copyOf(clientHelloRandom, 16);
            }

            @Override
            public boolean validateCookie(byte[] clientHelloRandom, byte[] cookie) {
                return Arrays.equals(cookie, Arrays.copyOf(clientHelloRandom, 16));
            }
        });
        Sink serverSink = new Sink();
        HandshakeEngine server = handshake(clientConfig(), sc, serverSink);
        assertEquals(NamedGroup.X25519_MLKEM768, server.getNegotiatedGroup());
        assertTrue("cookie retry", serverSentRetryRequest(serverSink));
    }

    @Test
    public void aServerWithOnlyP256IsReachedByRetryFromADefaultClient() throws Exception {
        HandshakeConfig sc = serverConfig(true);
        sc.setNamedGroups(Collections.singletonList(NamedGroup.SECP256R1));
        Sink serverSink = new Sink();
        HandshakeEngine server = handshake(clientConfig(), sc, serverSink);
        assertEquals(NamedGroup.SECP256R1, server.getNegotiatedGroup());
        assertTrue("HelloRetryRequest", serverSentRetryRequest(serverSink));
    }
}
