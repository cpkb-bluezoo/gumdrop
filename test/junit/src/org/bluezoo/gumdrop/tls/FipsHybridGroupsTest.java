/*
 * FipsHybridGroupsTest.java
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

import org.bluezoo.gumdrop.GumdropConfig;
import org.bluezoo.gumdrop.crypto.CryptoServices;
import org.bluezoo.gumdrop.crypto.NamedGroup;
import org.bluezoo.gumdrop.testsupport.CompositeTestProvider;
import org.bluezoo.gumdrop.testsupport.TestCertificates;

/**
 * An opt-in for a runtime in FIPS mode: the hybrid key exchange groups that
 * pair a NIST curve with ML-KEM are admitted, so that a FIPS deployment can
 * move to post-quantum key exchange before the NIST curves it relies on are
 * retired. Off, the profile is as it was; X25519 is outside it either way, so
 * {@code X25519MLKEM768} is never admitted.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class FipsHybridGroupsTest {

    private static CryptoServices fips() {
        CompositeTestProvider.install();
        return CryptoServices.pinned(CompositeTestProvider.NAME, null);
    }

    private static CryptoServices fipsWithHybrids() {
        CompositeTestProvider.install();
        return CryptoServices.pinned(CompositeTestProvider.NAME, null, true);
    }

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

    private static HandshakeEngine handshake(CryptoServices crypto, Sink serverSink) throws Exception {
        HandshakeConfig cc = new HandshakeConfig(HandshakeRole.CLIENT, crypto);
        cc.setServerName(TestCertificates.SERVER_NAME);
        cc.setTrustManager(TestCertificates.trustManager(TestCertificates.ec256().getChain()));
        HandshakeConfig sc = new HandshakeConfig(HandshakeRole.SERVER, crypto);
        sc.setServerCredentials(TestCertificates.ec256().credentials());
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
    public void theProfileAdmitsOnlyNistCurveHybridsAndOnlyWhenAllowed() {
        assertTrue(FipsProfile.permits(NamedGroup.SECP256R1_MLKEM768, true));
        assertTrue(FipsProfile.permits(NamedGroup.SECP384R1_MLKEM1024, true));
        assertFalse(FipsProfile.permits(NamedGroup.X25519_MLKEM768, true));
        assertFalse(FipsProfile.permits(NamedGroup.X25519, true));
        assertFalse(FipsProfile.permits(NamedGroup.SECP256R1_MLKEM768, false));
        assertFalse(FipsProfile.permits(NamedGroup.SECP384R1_MLKEM1024, false));
        assertTrue(FipsProfile.permits(NamedGroup.SECP384R1, false));
    }

    @Test
    public void theDefaultsGainTheNistHybridWhenAllowed() {
        assertEquals(Arrays.asList(NamedGroup.SECP384R1_MLKEM1024, NamedGroup.SECP384R1, NamedGroup.SECP256R1),
                new HandshakeConfig(HandshakeRole.SERVER, fipsWithHybrids()).getNamedGroups());
        assertEquals(Arrays.asList(NamedGroup.SECP384R1, NamedGroup.SECP256R1),
                new HandshakeConfig(HandshakeRole.SERVER, fips()).getNamedGroups());
    }

    @Test
    public void aConfiguredListKeepsTheAdmittedHybridsAndDropsTheRest() {
        HandshakeConfig c = new HandshakeConfig(HandshakeRole.SERVER, fipsWithHybrids());
        c.setNamedGroups(Arrays.asList(NamedGroup.X25519_MLKEM768, NamedGroup.SECP256R1_MLKEM768,
                NamedGroup.X25519, NamedGroup.SECP384R1));
        assertEquals(Arrays.asList(NamedGroup.SECP256R1_MLKEM768, NamedGroup.SECP384R1), c.getNamedGroups());
    }

    @Test
    public void hybridsAreStillRefusedWithoutTheOptIn() {
        HandshakeConfig c = new HandshakeConfig(HandshakeRole.SERVER, fips());
        try {
            c.setNamedGroups(Collections.singletonList(NamedGroup.SECP384R1_MLKEM1024));
            org.junit.Assert.fail("no group would be permitted");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    @Test
    public void tls12NeverGainsAHybrid() {
        for (NamedGroup group : new Tls12HandshakeConfig(HandshakeRole.SERVER, fipsWithHybrids()).getNamedGroups()) {
            assertFalse(group.toString(), group.isHybrid());
        }
    }

    @Test
    public void aFipsHandshakeNegotiatesTheHybridWithoutARetryWhenAllowed() throws Exception {
        Sink serverSink = new Sink();
        HandshakeEngine server = handshake(fipsWithHybrids(), serverSink);
        assertEquals(NamedGroup.SECP384R1_MLKEM1024, server.getNegotiatedGroup());
        assertFalse("no HelloRetryRequest", HandshakeMessages.isHelloRetryRequest(serverSink.all.get(0)));
    }

    @Test
    public void aFipsHandshakeStaysClassicalWithoutTheOptIn() throws Exception {
        assertEquals(NamedGroup.SECP384R1, handshake(fips(), new Sink()).getNegotiatedGroup());
    }

    @Test
    public void aClientSendsAShareForItsFirstHybridWhenItHasNoX25519Hybrid() throws Exception {
        HandshakeConfig c = new HandshakeConfig(HandshakeRole.CLIENT, fipsWithHybrids());
        assertEquals(Arrays.asList(NamedGroup.SECP384R1_MLKEM1024, NamedGroup.SECP384R1),
                c.getClientInitialKeyShareGroups());
        HandshakeConfig plain = new HandshakeConfig(HandshakeRole.CLIENT, new CryptoServices());
        plain.setNamedGroups(Arrays.asList(NamedGroup.SECP384R1_MLKEM1024, NamedGroup.SECP384R1,
                NamedGroup.SECP256R1));
        assertEquals(Arrays.asList(NamedGroup.SECP384R1_MLKEM1024, NamedGroup.SECP384R1),
                plain.getClientInitialKeyShareGroups());
    }

    @Test
    public void theRuntimeConfigurationPassesTheOptInToItsServices() {
        CompositeTestProvider.install();
        assertFalse(GumdropConfig.create().fipsProvider(CompositeTestProvider.NAME)
                .createCryptoServices().isFipsHybridKeyExchangeAllowed());
        assertTrue(GumdropConfig.create().fipsProvider(CompositeTestProvider.NAME)
                .fipsHybridKeyExchange(true).createCryptoServices().isFipsHybridKeyExchangeAllowed());
    }

    @Test
    public void withoutFipsModeTheOptInChangesNothing() {
        CryptoServices plain = GumdropConfig.create().fipsProvider(null).fipsHybridKeyExchange(true)
                .createCryptoServices();
        assertNull(plain.getProvider());
        assertEquals(new HandshakeConfig(HandshakeRole.SERVER, new CryptoServices()).getNamedGroups(),
                new HandshakeConfig(HandshakeRole.SERVER, plain).getNamedGroups());
    }
}
