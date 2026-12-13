/*
 * CertificateVerifierAddressTest.java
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

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.security.cert.X509Certificate;

import org.bluezoo.gumdrop.testsupport.TestCertificates;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * A peer named by an IP address is identified by the certificate's iPAddress
 * subject alternative names, and by nothing else (RFC 9525).
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class CertificateVerifierAddressTest {

    // Carries dns:host.example, ip:127.0.0.1 and ip:::1
    private static X509Certificate certificate;
    // Also carries dns:192.0.2.5, which does not identify that address
    private static X509Certificate addressAsName;

    @BeforeClass
    public static void generateCertificates() throws Exception {
        certificate = TestCertificates.newEc256("host.example").getCertificate();
        addressAsName = TestCertificates.newEc256("192.0.2.5").getCertificate();
    }

    @Test
    public void ipv4AddressMatchesItsAddressName() {
        assertTrue(CertificateVerifier.matchesHostname(certificate, "127.0.0.1"));
    }

    @Test
    public void ipv6AddressMatchesHoweverItIsWritten() {
        assertTrue(CertificateVerifier.matchesHostname(certificate, "::1"));
        assertTrue(CertificateVerifier.matchesHostname(certificate, "0:0:0:0:0:0:0:1"));
        assertTrue(CertificateVerifier.matchesHostname(certificate, "[::1]"));
    }

    @Test
    public void anotherAddressDoesNotMatch() {
        assertFalse(CertificateVerifier.matchesHostname(certificate, "127.0.0.2"));
        assertFalse(CertificateVerifier.matchesHostname(certificate, "::2"));
    }

    @Test
    public void anAddressDoesNotMatchADnsName() {
        assertFalse(CertificateVerifier.matchesHostname(addressAsName, "192.0.2.5"));
    }

    @Test
    public void namesStillMatchNames() {
        assertTrue(CertificateVerifier.matchesHostname(certificate, "host.example"));
        assertFalse(CertificateVerifier.matchesHostname(certificate, "other.example"));
    }

}
