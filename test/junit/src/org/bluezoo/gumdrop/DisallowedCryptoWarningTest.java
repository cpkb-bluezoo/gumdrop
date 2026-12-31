/*
 * DisallowedCryptoWarningTest.java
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

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.text.MessageFormat;
import java.util.Locale;
import java.util.ResourceBundle;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.bluezoo.gumdrop.quic.QuicTransportFactory;
import org.bluezoo.gumdrop.telemetry.LogLevel;
import org.bluezoo.gumdrop.telemetry.TelemetryConfig;
import org.bluezoo.gumdrop.testsupport.RecordingExporter;
import org.bluezoo.gumdrop.testsupport.TestCertificates;
import org.bluezoo.gumdrop.tls.DtlsVersion;
import org.bluezoo.gumdrop.tls.TlsVersion;

/**
 * A server logs a warning when it starts, after the date NIST disallows
 * elliptic curves below 384 bits, if its configuration still uses them: a
 * key exchange group on such a curve, or a certificate key on one. Nothing
 * is logged before then, for a client, for a hybrid group, or when the
 * switch is off.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class DisallowedCryptoWarningTest {

    private static final String GROUPS = "warn.disallowed_crypto_groups";
    private static final String CERTIFICATE = "warn.disallowed_crypto_certificate";

    private static final Clock AFTER = Clock.fixed(Instant.parse("2028-01-01T00:00:00Z"), ZoneOffset.UTC);
    private static final Clock LAST_DAY = Clock.fixed(Instant.parse("2027-12-31T23:59:59Z"), ZoneOffset.UTC);

    private final RecordingExporter warnings = new RecordingExporter(LogLevel.WARN);

    private TelemetryConfig telemetry() {
        TelemetryConfig telemetry = new TelemetryConfig();
        telemetry.exporter(warnings);
        return telemetry;
    }

    private TcpTransportFactory tcp(TlsVersion version, String groups, TestCertificates.Identity identity,
            Clock clock) throws Exception {
        TcpTransportFactory f = new TcpTransportFactory();
        f.setTelemetryConfig(telemetry());
        f.setSecure(true);
        f.setTlsVersion(version);
        if (groups != null) {
            f.setNamedGroups(groups);
        }
        if (identity != null) {
            f.setServerCredentials(identity.credentials());
        }
        f.setTrustManager(TestCertificates.trustAll());
        f.setCryptoPolicyClock(clock);
        return f;
    }

    @Test
    public void tls13DefaultsAndAP256CertificateWarnAfterTheDate() throws Exception {
        tcp(TlsVersion.TLS_1_3, null, TestCertificates.ec256(), AFTER).start();
        assertEquals(1, warnings.named(GROUPS).size());
        assertEquals("x25519:secp256r1", warnings.named(GROUPS).get(0).getString("groups"));
        assertEquals("2027-12-31", warnings.named(GROUPS).get(0).getString("date"));
        assertEquals(1, warnings.named(CERTIFICATE).size());
        assertEquals("ECDSA P-256", warnings.named(CERTIFICATE).get(0).getString("key"));
        assertEquals("2027-12-31", warnings.named(CERTIFICATE).get(0).getString("date"));
        assertEquals(2, warnings.records.size());
    }

    @Test
    public void nothingIsLoggedOnTheLastDay() throws Exception {
        tcp(TlsVersion.TLS_1_3, null, TestCertificates.ec256(), LAST_DAY).start();
        assertEquals(0, warnings.records.size());
    }

    @Test
    public void groupsAndCertificateAtOrAbove384BitsAreSilent() throws Exception {
        tcp(TlsVersion.TLS_1_3, "SecP384r1MLKEM1024:X25519MLKEM768:secp384r1:secp521r1",
                TestCertificates.ec384(), AFTER).start();
        assertEquals(0, warnings.records.size());
    }

    @Test
    public void tls12DefaultsAreAllSmallCurves() throws Exception {
        tcp(TlsVersion.TLS_1_2, null, TestCertificates.ec384(), AFTER).start();
        assertEquals(1, warnings.named(GROUPS).size());
        assertEquals("x25519:secp256r1", warnings.named(GROUPS).get(0).getString("groups"));
        assertEquals(0, warnings.named(CERTIFICATE).size());
    }

    @Test
    public void tls12CanAvoidThemWithP384() throws Exception {
        tcp(TlsVersion.TLS_1_2, "secp384r1", TestCertificates.ec384(), AFTER).start();
        assertEquals(0, warnings.records.size());
    }

    @Test
    public void negotiatingServerReportsEachGroupOnce() throws Exception {
        tcp(TlsVersion.NEGOTIATE, "x25519:secp384r1", TestCertificates.ec384(), AFTER).start();
        assertEquals(1, warnings.named(GROUPS).size());
        assertEquals("x25519", warnings.named(GROUPS).get(0).getString("groups"));
    }

    @Test
    public void aClientOnlyFactoryIsNotWarned() throws Exception {
        tcp(TlsVersion.TLS_1_3, null, null, AFTER).start();
        assertEquals(0, warnings.records.size());
    }

    @Test
    public void theSwitchTurnsTheWarningOff() throws Exception {
        TcpTransportFactory f = tcp(TlsVersion.TLS_1_3, null, TestCertificates.ec256(), AFTER);
        f.setWarnDisallowedCrypto(false);
        f.start();
        assertEquals(0, warnings.records.size());
    }

    @Test
    public void theSystemPropertyTurnsTheWarningOffToo() throws Exception {
        String key = "gumdrop.warnDisallowedCrypto";
        String old = System.getProperty(key);
        System.setProperty(key, "false");
        try {
            tcp(TlsVersion.TLS_1_3, null, TestCertificates.ec256(), AFTER).start();
        } finally {
            if (old == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, old);
            }
        }
        assertEquals(0, warnings.records.size());
    }

    @Test
    public void everyLanguageNamesTheGroupsTheDateAndTheSwitch() {
        Locale[] locales = { Locale.ROOT, Locale.ENGLISH, Locale.GERMAN, new Locale("es"), Locale.FRENCH };
        for (int i = 0; i < locales.length; i++) {
            ResourceBundle bundle = ResourceBundle.getBundle("org.bluezoo.gumdrop.L10N", locales[i]);
            String groups = MessageFormat.format(bundle.getString(GROUPS), "x25519:secp256r1", "2027-12-31");
            assertTrue(locales[i] + ": " + groups, groups.contains("x25519:secp256r1")
                    && groups.contains("2027-12-31") && groups.contains("gumdrop.warnDisallowedCrypto=false"));
            String cert = MessageFormat.format(bundle.getString(CERTIFICATE), "ECDSA P-256", "2027-12-31");
            assertTrue(locales[i] + ": " + cert, cert.contains("ECDSA P-256")
                    && cert.contains("2027-12-31") && cert.contains("gumdrop.warnDisallowedCrypto=false"));
        }
    }

    @Test
    public void dtlsServerWarnsToo() throws Exception {
        UdpTransportFactory f = new UdpTransportFactory();
        f.setTelemetryConfig(telemetry());
        f.setSecure(true);
        f.setDtlsVersion(DtlsVersion.DTLS_1_3);
        f.setServerCredentials(TestCertificates.ec256().credentials());
        f.setTrustManager(TestCertificates.trustAll());
        f.setCryptoPolicyClock(AFTER);
        f.start();
        assertEquals(1, warnings.named(GROUPS).size());
        assertEquals(1, warnings.named(CERTIFICATE).size());
    }

    @Test
    public void quicServerWarnsAboutItsTls13GroupsAndCertificate() throws Exception {
        QuicTransportFactory f = new QuicTransportFactory();
        f.setTelemetryConfig(telemetry());
        f.setServerCredentials(TestCertificates.ec256().credentials());
        f.setCryptoPolicyClock(AFTER);
        f.start();
        assertEquals(1, warnings.named(GROUPS).size());
        assertEquals("x25519:secp256r1", warnings.named(GROUPS).get(0).getString("groups"));
        assertEquals(1, warnings.named(CERTIFICATE).size());
        assertTrue(warnings.records.size() >= 2);
    }
}
