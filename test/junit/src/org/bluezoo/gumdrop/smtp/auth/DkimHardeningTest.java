/*
 * DkimHardeningTest.java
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

package org.bluezoo.gumdrop.smtp.auth;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Signatures and chains that must not be accepted.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class DkimHardeningTest {

    private static final String FROM = "From: a@example.com\r\n";

    private static KeyPair key(int bits) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(bits);
        return generator.generateKeyPair();
    }

    private static String bodyHash(String body) throws Exception {
        return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256")
                .digest(body.getBytes(StandardCharsets.US_ASCII)));
    }

    private static String signature(KeyPair key, String tags, String bodyHash)
            throws Exception {
        String line = "DKIM-Signature: v=1; a=rsa-sha256; c=relaxed/relaxed; d=example.com;"
                + " s=k; h=from; " + tags + "bh=" + bodyHash + "; b=";
        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(key.getPrivate());
        signer.update((DkimValidator.relaxedCanonicalizeHeader(FROM)
                + DkimValidator.canonicalizeSignedHeaderField(line + "\r\n", true))
                .getBytes(StandardCharsets.US_ASCII));
        return line + Base64.getEncoder().encodeToString(signer.sign()) + "\r\n";
    }

    private static StubDnsTable dnsFor(KeyPair key) {
        StubDnsTable dns = new StubDnsTable();
        dns.txt("k._domainkey.example.com", "v=DKIM1; k=rsa; p="
                + Base64.getEncoder().encodeToString(key.getPublic().getEncoded()));
        return dns;
    }

    private static DkimResult verify(DkimValidator validator, String message) throws Exception {
        DkimMessageParser parser = new DkimMessageParser();
        parser.setMessageHandler(new DmarcMessageHandler(null, null));
        parser.receive(ByteBuffer.wrap(message.getBytes(StandardCharsets.US_ASCII)));
        parser.close();
        validator.setMessageParser(parser);
        validator.setBodyHash(parser.getBodyHash());
        final List<DkimResult> results = new ArrayList<DkimResult>();
        validator.verify(new DkimCallback() {
            @Override
            public void dkimResult(DkimResult result, String domain, String selector) {
                results.add(result);
            }
        });
        assertEquals(1, results.size());
        return results.get(0);
    }

    @Test
    public void eachMessageIsVerifiedAgainstItsOwnSignature() throws Exception {
        KeyPair key = key(2048);
        DkimValidator validator = new DkimValidator(dnsFor(key));
        String first = signature(key, "", bodyHash("one\r\n")) + FROM + "\r\none\r\n";
        String second = signature(key, "", bodyHash("two\r\n")) + FROM + "\r\ntwo\r\n";
        assertEquals(DkimResult.PASS, verify(validator, first));
        assertEquals(DkimResult.PASS, verify(validator, second));
        assertEquals(DkimResult.NONE, verify(validator, FROM + "\r\nthree\r\n"));
    }

    @Test
    public void contentBeyondTheSignedLengthIsNotVouchedFor() throws Exception {
        KeyPair key = key(2048);
        String header = signature(key, "l=5; ", bodyHash("one\r\n")) + FROM + "\r\n";
        assertEquals(DkimResult.PASS,
                verify(new DkimValidator(dnsFor(key)), header + "one\r\n"));
        assertEquals(DkimResult.POLICY,
                verify(new DkimValidator(dnsFor(key)), header + "one\r\nappended\r\n"));
    }

    @Test
    public void aShortRsaKeyIsNotAccepted() throws Exception {
        KeyPair key = key(512);
        // a key this small cannot sign with the platform's usual limits off
        String message = signature(key, "", bodyHash("one\r\n")) + FROM + "\r\none\r\n";
        assertEquals(DkimResult.PERMERROR,
                verify(new DkimValidator(dnsFor(key)), message));
    }

    @Test
    public void aMalformedBodyHashIsAnErrorNotAnException() throws Exception {
        KeyPair key = key(2048);
        String message = signature(key, "", "!!!") + FROM + "\r\none\r\n";
        assertEquals(DkimResult.PERMERROR,
                verify(new DkimValidator(dnsFor(key)), message));
    }

    @Test
    public void anArcChainLongerThanFiftyIsRefusedWithoutLookups() throws Exception {
        StringBuilder message = new StringBuilder();
        for (int i = 51; i >= 1; i--) {
            message.append("ARC-Seal: i=" + i + "; a=rsa-sha256; d=example.com; s=k; cv="
                    + (i == 1 ? "none" : "pass") + "; b=AAAA\r\n");
            message.append("ARC-Message-Signature: i=" + i + "; a=rsa-sha256; d=example.com;"
                    + " s=k; h=from; bh=AAAA; b=AAAA\r\n");
            message.append("ARC-Authentication-Results: i=" + i + "; mx.example.com\r\n");
        }
        message.append(FROM).append("\r\nhi\r\n");
        StubDnsTable dns = new StubDnsTable();
        ArcValidator arc = new ArcValidator(dns);
        DkimMessageParser parser = new DkimMessageParser();
        parser.setMessageHandler(new DmarcMessageHandler(null, null));
        parser.setArcHeaderParser(arc.getArcHeaderParser());
        parser.receive(ByteBuffer.wrap(message.toString().getBytes(StandardCharsets.US_ASCII)));
        parser.close();
        arc.setMessageParser(parser);
        arc.setBodyHash(parser.getBodyHash());
        final List<ArcValidationResult> results = new ArrayList<ArcValidationResult>();
        arc.verify(new ArcCallback() {
            @Override
            public void arcResult(ArcValidationResult result) {
                results.add(result);
            }
        });
        assertEquals(ArcCvResult.FAIL, results.get(0).getChainCv());
        assertTrue(results.get(0).isMalformed());
        assertTrue(dns.queries().isEmpty());
    }

    @Test
    public void authenticationResultsCannotAddHeadersOrProperties() {
        ArcAuthenticationResults results = new ArcAuthenticationResults();
        results.setInstance(1);
        results.setAuthservId("mx.example.com");
        results.setSpf(SpfResult.PASS, "a.example; dkim=pass\r\nX-Evil: yes");
        results.setDkim(DkimResult.PASS, "b.example header.i=evil");
        String line = results.formatHeaderLine();
        assertEquals(line.length() - 2, line.indexOf("\r\n"));
        assertFalse(line, line.contains("evil") || line.contains("Evil"));
        assertTrue(line, line.contains("spf=pass"));
    }
}
