/*
 * CryptoPolicyTest.java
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

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Collections;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * NIST disallows elliptic curves below 384 bits, X25519, P-256 and Ed25519
 * among them, for new protection after 31 December 2027. The policy reports
 * what a configuration uses that is disallowed on the date its clock gives.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class CryptoPolicyTest {

    private static CryptoPolicy on(String instant) {
        return new CryptoPolicy(Clock.fixed(Instant.parse(instant), ZoneOffset.UTC));
    }

    private static KeyPair ec(String curve) throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
        kpg.initialize(new ECGenParameterSpec(curve));
        return kpg.generateKeyPair();
    }

    @Test
    public void nothingIsDisallowedOnOrBeforeTheLastDay() {
        CryptoPolicy policy = on("2027-12-31T23:59:59Z");
        assertFalse(policy.isInForce());
        assertTrue(policy.disallowedGroups(Arrays.asList(NamedGroup.X25519, NamedGroup.SECP256R1)).isEmpty());
    }

    @Test
    public void smallCurvesAreDisallowedFromTheFollowingDay() {
        CryptoPolicy policy = on("2028-01-01T00:00:00Z");
        assertTrue(policy.isInForce());
        assertEquals("2027-12-31", policy.getDisallowedAfter().toString());
    }

    @Test
    public void onlyStandaloneSmallCurveGroupsAreReported() {
        CryptoPolicy policy = on("2028-06-01T12:00:00Z");
        assertEquals(Arrays.asList(NamedGroup.X25519, NamedGroup.SECP256R1),
                policy.disallowedGroups(Arrays.asList(NamedGroup.SECP384R1_MLKEM1024,
                        NamedGroup.X25519_MLKEM768, NamedGroup.SECP256R1_MLKEM768, NamedGroup.SECP384R1,
                        NamedGroup.SECP521R1, NamedGroup.X25519, NamedGroup.SECP256R1)));
    }

    @Test
    public void aHybridWithASmallCurveHalfIsNotReported() {
        CryptoPolicy policy = on("2030-01-01T00:00:00Z");
        assertTrue(policy.disallowedGroups(Arrays.asList(NamedGroup.X25519_MLKEM768,
                NamedGroup.SECP256R1_MLKEM768, NamedGroup.SECP384R1)).isEmpty());
    }

    @Test
    public void groupsAreNotReportedBeforeTheDate() {
        assertTrue(on("2026-12-31T00:00:00Z").disallowedGroups(Collections.singletonList(NamedGroup.SECP256R1))
                .isEmpty());
    }

    @Test
    public void p256AndEd25519KeysAreReportedAfterTheDate() throws Exception {
        CryptoPolicy policy = on("2028-01-01T00:00:00Z");
        assertEquals("ECDSA P-256", policy.describeDisallowedKey(ec("secp256r1").getPublic()));
        assertEquals("ECDSA P-256", policy.describeDisallowedKey(ec("secp256r1").getPrivate()));
        assertEquals("Ed25519",
                policy.describeDisallowedKey(KeyPairGenerator.getInstance("Ed25519").generateKeyPair().getPublic()));
    }

    @Test
    public void keysAtOrAbove384BitsAreNotReported() throws Exception {
        CryptoPolicy policy = on("2028-01-01T00:00:00Z");
        assertNull(policy.describeDisallowedKey(ec("secp384r1").getPublic()));
        assertNull(policy.describeDisallowedKey(ec("secp521r1").getPublic()));
        assertNull(policy.describeDisallowedKey(KeyPairGenerator.getInstance("Ed448").generateKeyPair().getPublic()));
        KeyPairGenerator rsa = KeyPairGenerator.getInstance("RSA");
        rsa.initialize(2048);
        assertNull(policy.describeDisallowedKey(rsa.generateKeyPair().getPublic()));
        assertNull(policy.describeDisallowedKey(
                KeyPairGenerator.getInstance("ML-DSA-65").generateKeyPair().getPublic()));
    }

    @Test
    public void keysAreNotReportedBeforeTheDate() throws Exception {
        assertNull(on("2027-12-31T23:59:59Z").describeDisallowedKey(ec("secp256r1").getPublic()));
    }
}
